package dev.trooped.tvquickbars.camera

import android.app.ActivityManager
import android.content.Context
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Choreographer
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.annotation.MainThread
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import dev.trooped.tvquickbars.QuickBarsApp
import dev.trooped.tvquickbars.R
import dev.trooped.tvquickbars.background.BackgroundHaConnectionManager
import dev.trooped.tvquickbars.background.HAStateStore
import dev.trooped.tvquickbars.data.EntityItem
import dev.trooped.tvquickbars.persistence.AppPrefs
import dev.trooped.tvquickbars.persistence.SavedEntitiesManager
import dev.trooped.tvquickbars.persistence.SecurePrefsManager
import dev.trooped.tvquickbars.services.ComposeViewLifecycleOwner
import dev.trooped.tvquickbars.utils.QuickBarsTtsHelper
import dev.trooped.tvquickbars.utils.SharedHttpClients
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.roundToInt

data class PipDiagnosticsSnapshot(
    val activeSlots: List<String>,
    val codecs: Map<String, String>,
    val recentErrors: List<String>
)

/**
 * Manages Camera PiP surfaces on Android TV:
 *  - Independent multi-slot corner overlays (TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT)
 *  - Multi-camera combined grid/split overlays
 *  - RAM-aware concurrency cap on 2GB devices + auto-muting safeguards
 *  - Interactive remote focus / expand / corner-cycle & diagnostic snapshots
 */
class CameraPipController(
    private val context: Context,
    private val windowManager: WindowManager,
    private val runOnMain: (block: () -> Unit) -> Unit,
    private val showToast: (String) -> Unit,
    private val hostKey: String = "service"
) {
    private val TAG = "CameraPipController"
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val savedEntitiesManager by lazy { SavedEntitiesManager(context.applicationContext) }

    private class ActivePipInstance(
        var slotKey: String,
        val specState: MutableState<CameraPipSpec>,
        val view: ComposeView,
        val layoutParams: WindowManager.LayoutParams,
        val lifecycleOwner: ComposeViewLifecycleOwner,
        var hideRunnable: Runnable,
        val countdownResetMs: MutableState<Long> = mutableStateOf(System.currentTimeMillis()),
        val openedAtElapsedMsState: MutableState<Long> = mutableStateOf(SystemClock.elapsedRealtime()),
        var lastSwapElapsedMs: Long = SystemClock.elapsedRealtime(),
        var pendingSpec: CameraPipSpec? = null,
        var pendingSwapRunnable: Runnable? = null,
        var autoUnfocusRunnable: Runnable? = null,
        var fadeRunnable: Runnable? = null,
        var resumeFrameCallback: Choreographer.FrameCallback? = null,
        var hasRevealedFirstFrame: Boolean = false,
        var baseWidthDp: Int = 280,
        var baseHeightDp: Int = 158
    ) {
        val spec: CameraPipSpec get() = specState.value
        val effectiveSpec: CameraPipSpec get() = pendingSpec ?: specState.value
    }

    private val activeOverlays = LinkedHashMap<String, ActivePipInstance>()
    private val activeCodecsBySlot = ConcurrentHashMap<String, String>()
    private val recentErrors = ArrayDeque<String>(6)
    @Volatile private var lastPublishedActiveSlots: List<String>? = null
    @Volatile private var lastPublishedActiveCodecs: Map<String, String>? = null
    private var idleTrimRunnable: Runnable? = null
    private var showToastOnToggle: Boolean = false

    private fun cancelIdleSnapshotTrim() {
        idleTrimRunnable?.let { mainHandler.removeCallbacks(it) }
        idleTrimRunnable = null
    }

    private fun scheduleIdleSnapshotTrimIfEmpty() {
        if (activeOverlays.isNotEmpty()) return
        cancelIdleSnapshotTrim()
        val r = Runnable {
            idleTrimRunnable = null
            if (activeOverlays.isEmpty()) {
                val cleared = clearPrefetchedSnapshots()
                if (cleared > 0) {
                    Log.d(TAG, "Trimmed $cleared idle cached PiP snapshots")
                }
            }
        }
        idleTrimRunnable = r
        mainHandler.postDelayed(r, 45_000L)
    }

    private fun currentSlotForOwner(owner: ComposeViewLifecycleOwner): String? =
        activeOverlays.entries.firstOrNull { it.value.lifecycleOwner === owner }?.key

    fun hasActivePips(): Boolean = activeOverlays.isNotEmpty()

    fun isMostRecentExpanded(): Boolean = activeOverlays.values.lastOrNull()?.spec?.isFullscreen == true

    fun mostRecentHasActions(): Boolean = activeOverlays.values.lastOrNull()?.spec?.actions?.isNotEmpty() == true

    private fun cancelPendingSwap(instance: ActivePipInstance) {
        instance.pendingSwapRunnable?.let { mainHandler.removeCallbacks(it) }
        instance.pendingSwapRunnable = null
        instance.pendingSpec = null
    }

    @MainThread
    private fun flushPendingSlotSwaps() {
        val entries = activeOverlays.values.toList()
        for (inst in entries) {
            val next = inst.pendingSpec ?: continue
            inst.pendingSwapRunnable?.let { mainHandler.removeCallbacks(it) }
            inst.pendingSwapRunnable = null
            inst.pendingSpec = null
            replaceOverlayInPlace(inst, next)
        }
    }

    fun getDiagnosticsSnapshot(): PipDiagnosticsSnapshot {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            flushPendingSlotSwaps()
        }
        return PipDiagnosticsSnapshot(
            activeSlots = activeOverlays.map { (slot, inst) -> "$slot:${inst.spec.entityId}" },
            codecs = HashMap(activeCodecsBySlot),
            recentErrors = synchronized(recentErrors) { recentErrors.toList() }
        )
    }

    private fun recordError(slotKey: String, msg: String) {
        synchronized(recentErrors) {
            if (recentErrors.size >= 5) recentErrors.removeFirst()
            recentErrors.addLast("[$slotKey] $msg")
        }
    }

    /** Dismisses the most recently opened active PiP overlay. */
    @MainThread
    fun dismissMostRecentPip(): Unit = runOnMain {
        val lastKey = activeOverlays.keys.lastOrNull() ?: return@runOnMain
        hide(lastKey)
    }

    /** Toggles fullscreen expansion in-place with zero RTSP reconnect. */
    @MainThread
    fun toggleExpandMostRecentPip(): Unit = runOnMain {
        val lastEntry = activeOverlays.entries.lastOrNull() ?: return@runOnMain
        val instance = lastEntry.value
        val curSpec = instance.spec
        val expand = !curSpec.isFullscreen
        val nextSize = if (expand) {
            val density = context.resources.displayMetrics.density
            val screenW = context.resources.displayMetrics.widthPixels
            val screenH = context.resources.displayMetrics.heightPixels
            ((screenW / density) * 0.90f).roundToInt().coerceIn(320, 3840) to
                ((screenH / density) * 0.88f).roundToInt().coerceIn(180, 2160)
        } else {
            instance.baseWidthDp to instance.baseHeightDp
        }

        try {
            applySpecDimensionsToWindow(instance, nextSize.first, nextSize.second, expand)
            Log.i(TAG, "TOGGLE_EXPAND_INPLACE slot=${instance.slotKey} fullscreen=$expand")
        } catch (t: Throwable) {
            Log.w(TAG, "toggleExpandMostRecentPip failed: ${t.message}")
        }
    }

    private fun applySpecDimensionsToWindow(
        instance: ActivePipInstance,
        newW: Int,
        newH: Int,
        isFs: Boolean
    ) {
        if (!isFs) {
            instance.baseWidthDp = newW
            instance.baseHeightDp = newH
        }
        val updatedSpec = instance.spec.copy(
            isFullscreen = isFs,
            widthDp = newW,
            heightDp = newH
        )
        instance.specState.value = updatedSpec

        val lp = instance.layoutParams
        val density = context.resources.displayMetrics.density
        val padPx = (12f * 2f * density).roundToInt()
        val extraActionsPx = if (updatedSpec.actions.isNotEmpty()) (40f * density).roundToInt() else 0
        val screenW = context.resources.displayMetrics.widthPixels
        val screenH = context.resources.displayMetrics.heightPixels
        lp.width = ((updatedSpec.widthDp * density).roundToInt() + padPx).coerceAtMost((screenW * 0.95f).toInt())
        lp.height = ((updatedSpec.heightDp * density).roundToInt() + padPx + extraActionsPx).coerceAtMost((screenH * 0.95f).toInt())
        lp.gravity = if (isFs) Gravity.CENTER else gravityForCorner(updatedSpec.cornerPosition)
        val mPx = if (isFs) 0 else (updatedSpec.marginDp.coerceIn(0, 64) * density).roundToInt()
        lp.x = mPx
        lp.y = mPx

        if (instance.view.isAttachedToWindow) {
            windowManager.updateViewLayout(instance.view, lp)
        }
    }

    /** Moves the most recently opened PiP window to the next unoccupied corner, or swaps corners cleanly when full. */
    @MainThread
    fun cycleActivePipCorner(): Unit = runOnMain {
        flushPendingSlotSwaps()
        val lastEntry = activeOverlays.entries.lastOrNull() ?: return@runOnMain
        val oldKey = lastEntry.key
        val instance = lastEntry.value
        val corners = listOf("TOP_RIGHT", "BOTTOM_RIGHT", "BOTTOM_LEFT", "TOP_LEFT")
        val curIdx = corners.indexOf(instance.spec.cornerPosition).coerceAtLeast(0)
        val freeCorner = (1..corners.size)
            .map { corners[(curIdx + it) % corners.size] }
            .firstOrNull { c ->
                !activeOverlays.containsKey(c) && activeOverlays.values.none { it.spec.cornerPosition == c }
            }
        val nextCorner = freeCorner ?: corners[(curIdx + 1) % corners.size]
        if (nextCorner == oldKey && instance.spec.cornerPosition == nextCorner) return@runOnMain

        val occupantEntry = activeOverlays.entries.firstOrNull {
            it.key == nextCorner || it.value.spec.cornerPosition == nextCorner
        }
        val occupant = occupantEntry?.value
        val occupantKey = occupantEntry?.key
        try {
            if (occupant != null && occupantKey != null && occupant !== instance) {
                val occCorner = instance.spec.cornerPosition
                if (!instance.spec.isFullscreen) {
                    instance.layoutParams.gravity = gravityForCorner(nextCorner)
                    if (instance.view.isAttachedToWindow) {
                        windowManager.updateViewLayout(instance.view, instance.layoutParams)
                    }
                }
                if (!occupant.spec.isFullscreen) {
                    occupant.layoutParams.gravity = gravityForCorner(occCorner)
                    if (occupant.view.isAttachedToWindow) {
                        windowManager.updateViewLayout(occupant.view, occupant.layoutParams)
                    }
                }

                val instCodec = activeCodecsBySlot.remove(oldKey)
                val occCodec = activeCodecsBySlot.remove(occupantKey)
                if (instCodec != null) activeCodecsBySlot[nextCorner] = instCodec
                if (occCodec != null) activeCodecsBySlot[oldKey] = occCodec

                instance.slotKey = nextCorner
                occupant.slotKey = oldKey
                instance.specState.value = instance.spec.copy(cornerPosition = nextCorner, slotKey = nextCorner)
                occupant.specState.value = occupant.spec.copy(cornerPosition = occCorner, slotKey = oldKey)

                val reordered = LinkedHashMap<String, ActivePipInstance>(activeOverlays.size)
                for ((k, v) in activeOverlays) {
                    if (k != oldKey && k != occupantKey) {
                        reordered[k] = v
                    }
                }
                reordered[oldKey] = occupant
                reordered[nextCorner] = instance
                activeOverlays.clear()
                activeOverlays.putAll(reordered)

                if (instance.spec.isFullscreen) {
                    showToast("Corner: ${nextCorner.replace('_', ' ')}")
                }
                syncActiveTelemetry()
                Log.i(TAG, "CYCLE_CORNER from=$oldKey to=$nextCorner swapped=true fullscreen=${instance.spec.isFullscreen}")
            } else {
                if (!instance.spec.isFullscreen) {
                    instance.layoutParams.gravity = gravityForCorner(nextCorner)
                    if (instance.view.isAttachedToWindow) {
                        windowManager.updateViewLayout(instance.view, instance.layoutParams)
                    }
                }
                if (oldKey != nextCorner && !activeOverlays.containsKey(nextCorner)) {
                    activeOverlays.remove(oldKey)
                    val codec = activeCodecsBySlot.remove(oldKey)
                    if (codec != null) activeCodecsBySlot[nextCorner] = codec
                    instance.slotKey = nextCorner
                    instance.specState.value = instance.spec.copy(cornerPosition = nextCorner, slotKey = nextCorner)
                    activeOverlays[nextCorner] = instance
                } else {
                    instance.specState.value = instance.spec.copy(cornerPosition = nextCorner)
                }
                if (instance.spec.isFullscreen) {
                    showToast("Corner: ${nextCorner.replace('_', ' ')}")
                }
                syncActiveTelemetry()
                Log.i(TAG, "CYCLE_CORNER from=$oldKey to=$nextCorner swapped=false fullscreen=${instance.spec.isFullscreen}")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "cycleActivePipCorner failed: ${t.message}")
        }
    }

    /** Pins or unpins the most recent PiP overlay, cancelling or restoring its auto-hide and fade timers. */
    @MainThread
    fun togglePinMostRecentPip(): Unit = runOnMain {
        val instance = activeOverlays.values.lastOrNull() ?: return@runOnMain
        val nextPinned = !instance.spec.isPinned
        mainHandler.removeCallbacks(instance.hideRunnable)
        cancelFade(instance)
        instance.specState.value = instance.spec.copy(isPinned = nextPinned)
        if (nextPinned) {
            instance.hasRevealedFirstFrame = true
            val fullAlpha = instance.spec.opacity.coerceIn(0.15f, 1.0f)
            instance.layoutParams.alpha = fullAlpha
            if (instance.view.isAttachedToWindow) {
                runCatching { windowManager.updateViewLayout(instance.view, instance.layoutParams) }
            }
        } else {
            val timeout = instance.spec.autoHideTimeout
            if (instance.hasRevealedFirstFrame) {
                if (timeout > 0) {
                    mainHandler.postDelayed(instance.hideRunnable, timeout * 1000L)
                }
                startFadeAnimatorIfNeeded(instance)
            } else if (timeout > 0) {
                mainHandler.postDelayed(instance.hideRunnable, (timeout + 15L) * 1000L)
            }
        }
        showToast(if (nextPinned) "Camera pinned" else "Camera unpinned")
    }

    /** Toggles mute/unmute instantly on the active ExoPlayer without reconnecting. */
    @MainThread
    fun toggleMuteMostRecentPip(): Unit = runOnMain {
        val instance = activeOverlays.values.lastOrNull() ?: return@runOnMain
        val curSpec = instance.spec
        val nextMute = !curSpec.rtspProfile.muteAudio
        instance.specState.value = curSpec.copy(
            rtspProfile = curSpec.rtspProfile.copy(muteAudio = nextMute)
        )
        showToast(if (nextMute) "Camera muted" else "Camera audio unmuted")
    }

    /** Snoozes alerts for the active camera via quickbars.action -> HA blueprint Branch F and closes the PiP. */
    @MainThread
    fun snoozeMostRecentPip(): Unit = runOnMain {
        val instance = activeOverlays.values.lastOrNull() ?: return@runOnMain
        val entity = instance.spec.entityId
        val snapCam = instance.spec.snapshotUrl
            ?.substringAfter("/api/camera_proxy/", "")
            ?.substringBefore("?")
            ?.takeIf { it.startsWith("camera.") }
        BackgroundHaConnectionManager.fireQuickbarsAction(
            ctx = context,
            cid = instance.spec.cid ?: entity,
            actionId = "snooze_15m",
            label = instance.spec.title,
            entityId = entity,
            cameraEntity = snapCam
        )
        showToast("Snoozed ${instance.spec.title} for 15m")
        hide(instance.slotKey)
    }

    /** Temporarily grants window focus to in-PiP doorbell quick-action pills with 8s auto-release. */
    @MainThread
    fun toggleFocusActionsOnMostRecentPip(): Unit = runOnMain {
        val instance = activeOverlays.values.lastOrNull() ?: return@runOnMain
        if (instance.spec.actions.isEmpty()) return@runOnMain
        val nextFocused = !instance.spec.actionsFocused
        setInstanceFocusable(instance, nextFocused)
    }

    private fun setInstanceFocusable(instance: ActivePipInstance, focusable: Boolean) {
        instance.autoUnfocusRunnable?.let { mainHandler.removeCallbacks(it) }
        instance.autoUnfocusRunnable = null
        val lp = instance.layoutParams
        if (focusable) {
            lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            instance.view.isFocusableInTouchMode = true
            val r = Runnable { setInstanceFocusable(instance, false) }
            instance.autoUnfocusRunnable = r
            mainHandler.postDelayed(r, 8000L)
        } else {
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        try {
            if (instance.view.isAttachedToWindow) {
                windowManager.updateViewLayout(instance.view, lp)
                if (focusable) instance.view.requestFocus()
            }
            instance.specState.value = instance.spec.copy(actionsFocused = focusable)
        } catch (t: Throwable) {
            Log.w(TAG, "setInstanceFocusable($focusable) failed: ${t.message}")
        }
    }

    private fun gravityForCorner(corner: String): Int = when (corner) {
        "TOP_RIGHT" -> Gravity.TOP or Gravity.END
        "BOTTOM_LEFT" -> Gravity.BOTTOM or Gravity.START
        "BOTTOM_RIGHT" -> Gravity.BOTTOM or Gravity.END
        else -> Gravity.TOP or Gravity.START
    }

    /** Main entry point used by the service. */
    fun handleRequest(req: CameraRequest): Unit = runOnMain {
        try {
            showToastOnToggle = req.showToggleToast == true

            // ── Explicit Close & Extend-Only Actions (never blocked by DND or Sleep Guard) ──
            val action = req.action?.lowercase()
            if (action == "close_all") {
                hideAll()
                return@runOnMain
            }
            if (action == "close") {
                val target = req.slot ?: req.position ?: req.rtspUrl ?: req.cameraEntity ?: req.cameraAlias
                hide(target)
                return@runOnMain
            }
            if (action == "extend_only" || action == "extend") {
                extendExistingOverlayOnly(req)
                return@runOnMain
            }

            // ── Screen Sleep Guard: never leak HW decoders on sleeping TVs ──────
            val logLabel = req.customTitle ?: req.cameraEntity ?: req.cameraAlias ?: req.rtspUrl
            if (req.autoCloseOnSleep != false) {
                val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                if (pm != null && !pm.isInteractive) {
                    Log.i(TAG, "Display is off/asleep; skipping PiP open for $logLabel")
                    return@runOnMain
                }
            }

            // ── Popup Sleep / Off Guard (unless explicitly forced) ───────────────
            if (!req.force && AppPrefs.isPipSleepingOrPaused(context)) {
                Log.i(TAG, "Camera PiP suppressed by Popup Sleep/Off state: $logLabel")
                return@runOnMain
            }

            // ── DND & Quiet Hours Guard ─────────────────────────────────────────
            val prio = req.priority?.lowercase() ?: "normal"
            val bypassAll = prio == "critical"
            val bypassQuietHours = bypassAll || prio == "high"
            if (!bypassAll && AppPrefs.isDndEnabled(context)) {
                Log.i(TAG, "Camera PiP suppressed by Cinema DND: $logLabel")
                return@runOnMain
            }
            if (!bypassQuietHours && AppPrefs.isCurrentlyInQuietHours(context)) {
                Log.i(TAG, "Camera PiP suppressed by Quiet Hours: $logLabel")
                return@runOnMain
            }

            // ── Auto-Dock during Fullscreen Video Playback ──────────────────────
            val effectiveReq = if (AppPrefs.isAutoDockEnabled(context) && HAStateStore.isFullscreenMediaApp()) {
                val dockedSize = if (req.size == null && req.sizePxW == null) "small" else req.size
                val dockedPos = if (req.position == null) "top_right" else req.position
                req.copy(size = dockedSize, position = dockedPos)
            } else {
                req
            }

            // ── Optional Spoken Alert via Android TV TTS ────────────────────────
            if (!effectiveReq.speakText.isNullOrBlank()) {
                QuickBarsTtsHelper.speak(context, effectiveReq.speakText.trim())
            }

            // ── Multi-Camera Group Request (Grid / Split Dock) ──────────────────
            if (effectiveReq.cameras != null && effectiveReq.cameras.isNotEmpty()) {
                handleGroupRequest(effectiveReq)
                return@runOnMain
            }

            // ── Single Camera Request ───────────────────────────────────────────
            handleSingleRequest(effectiveReq)
        } catch (t: Throwable) {
            Log.e(TAG, "handleRequest failed: ${t.message}", t)
            showToast("Failed to open camera")
        }
    }

    /** Handles group requests combining multiple cameras into a single overlay window. */
    private fun handleGroupRequest(req: CameraRequest) {
        val subRequests = req.cameras ?: return
        val subSpecs = mutableListOf<CameraPipSpec>()
        val seenIds = LinkedHashSet<String>()

        for ((index, subReq) in subRequests.withIndex()) {
            val safeRtsp = asValidRtspOrNull(subReq.rtspUrl)?.let {
                stripGo2RtcQueryIfNeeded(sanitizeRtspUserInfo(it))
            }
            val mute = if (index > 0) true else (subReq.muteAudio ?: req.muteAudio ?: false)
            val mergedSubReq = subReq.copy(
                muteAudio = mute,
                showTitle = subReq.showTitle ?: req.showTitle,
                showLiveBadge = subReq.showLiveBadge ?: req.showLiveBadge,
                aspectRatio = subReq.aspectRatio ?: req.aspectRatio,
                rtspTransport = subReq.rtspTransport ?: req.rtspTransport,
                rtspLatency = subReq.rtspLatency ?: req.rtspLatency,
                useSoftwareDecoder = subReq.useSoftwareDecoder ?: req.useSoftwareDecoder,
                preferWebRtc = subReq.preferWebRtc ?: req.preferWebRtc
            )
            val subSpec = if (safeRtsp != null) {
                val ent = mergedSubReq.cameraEntity?.takeIf { it.isNotBlank() }?.let {
                    resolveCameraEntity(it, mergedSubReq.cameraAlias)
                }
                if (ent != null) {
                    buildCameraSpecWithOverrides(ent, mergedSubReq.copy(rtspUrl = safeRtsp))
                } else {
                    buildAdhocRtspSpec(mergedSubReq.copy(rtspUrl = safeRtsp))
                }
            } else {
                val entity = resolveCameraEntity(
                    cameraEntityId = mergedSubReq.cameraEntity?.takeIf { it.isNotBlank() },
                    aliasOrName = mergedSubReq.cameraAlias?.takeIf { it.isNotBlank() }
                ) ?: continue
                buildCameraSpecWithOverrides(entity, mergedSubReq)
            }
            if (seenIds.add(subSpec.entityId)) {
                subSpecs.add(subSpec)
            }
        }

        if (subSpecs.isEmpty()) {
            showToast("No playable cameras found in group")
            return
        }

        val maxGroupStreams = computeEffectiveMaxSlots()
        if (subSpecs.size > maxGroupStreams) {
            Log.w(TAG, "Capping group streams from ${subSpecs.size} to effective maxSlots ($maxGroupStreams)")
            subSpecs.subList(maxGroupStreams, subSpecs.size).clear()
        }
        if (subSpecs.size == 1) {
            val singleReq = req.copy(
                cameras = null,
                layout = null,
                muteAudio = req.muteAudio ?: subRequests.first().muteAudio
            )
            showSingleSpec(subSpecs.first(), singleReq)
            return
        }
        val reqLayout = req.layout
        val layout = if (subSpecs.size == 2 && (reqLayout == null || reqLayout.equals("grid", ignoreCase = true) || reqLayout.equals("auto", ignoreCase = true))) {
            "side_by_side"
        } else {
            reqLayout ?: if (subSpecs.size == 2) "side_by_side" else "grid"
        }
        val defaultCorner = "TOP_RIGHT"
        val corner = mapCornerOverride(req.position) ?: defaultCorner
        val slotKey = req.slot ?: corner
        val defaultSize = AppPrefs.getDefaultPipSize(context)
        val resolvedSizeKey = AppPrefs.normalizePipSize(req.size) ?: defaultSize
        val (wDp, hDp) = chooseSize(req, defaultSize, isGroup = true, groupCount = subSpecs.size, layout = layout)
        val autoHide = req.autoHideSec ?: 45
        val title = req.customTitle?.takeIf { !it.isNullish() }?.trim() ?: "Cameras (${subSpecs.size})"

        val baseGroupSpec = CameraPipSpec(
            url = subSpecs.first().url,
            authToken = subSpecs.first().authToken,
            entityId = "group:" + subSpecs.joinToString("+") { it.entityId },
            title = title,
            widthDp = wDp,
            heightDp = hDp,
            marginDp = 20,
            showTitle = req.showTitle ?: false,
            cornerPosition = corner,
            autoHideTimeout = autoHide,
            slotKey = slotKey,
            isGroup = true,
            groupSpecs = subSpecs,
            groupLayout = layout,
            autoCloseOnSleep = req.autoCloseOnSleep ?: true,
            isFullscreen = resolvedSizeKey == "fullscreen" || layout.equals("fullscreen", ignoreCase = true),
            cid = req.cid,
            actions = req.actions
        )
        val groupSpec = applyVisualOptions(baseGroupSpec, req)

        if (showToastOnToggle && !activeOverlays.containsKey(slotKey)) {
            showToast("$title → PIP")
        }
        val onRetrigger = req.onRetrigger ?: if (req.action.equals("toggle", true)) "toggle" else "extend"
        BackgroundHaConnectionManager.setLastCameraTitle(groupSpec.title)
        show(groupSpec, onRetrigger = onRetrigger, allowMultiple = req.allowMultiple)
    }

    /** Handles standard single camera requests. */
    private fun handleSingleRequest(req: CameraRequest) {
        // ── Ad-hoc RTSP stream ──────────────────────────────────────────────
        val safeRtsp = asValidRtspOrNull(req.rtspUrl)
        if (safeRtsp != null) {
            try {
                val spec = buildAdhocRtspSpec(req.copy(rtspUrl = safeRtsp))
                showSingleSpec(spec, req)
            } catch (_: Throwable) {
                showToast("Failed to open RTSP stream")
            }
            return
        }

        // ── Home Assistant Camera Entity ────────────────────────────────────
        val entity = resolveCameraEntity(
            cameraEntityId = req.cameraEntity?.takeIf { it.isNotBlank() },
            aliasOrName    = req.cameraAlias?.takeIf { it.isNotBlank() }
        ) ?: return

        val spec = buildCameraSpecWithOverrides(entity, req)

        val playable = spec.url.startsWith("http://", ignoreCase = true)
                || spec.url.startsWith("https://", ignoreCase = true)
                || spec.url.startsWith("rtsp://", ignoreCase = true)

        if (!playable) {
            showToast("Stream not found")
            return
        }

        showSingleSpec(spec, req)
    }

    private fun showSingleSpec(baseSpec: CameraPipSpec, req: CameraRequest) {
        val existingSlot = activeOverlays.entries.firstOrNull {
            it.value.effectiveSpec.entityId == baseSpec.entityId
        }?.key
        val subtitleSafe = req.subtitleSafe ?: (AppPrefs.isAutoDockEnabled(context) && HAStateStore.isFullscreenMediaApp())
        val rawPreferredCorner = mapCornerOverride(req.position) ?: baseSpec.cornerPosition
        val preferredCorner = if (subtitleSafe && req.position == null) {
            when (rawPreferredCorner) {
                "BOTTOM_RIGHT" -> "TOP_RIGHT"
                "BOTTOM_LEFT" -> "TOP_LEFT"
                else -> rawPreferredCorner
            }
        } else {
            rawPreferredCorner
        }
        val targetSlot = when {
            existingSlot != null -> existingSlot
            !req.slot.isNullOrBlank() -> req.slot
            req.allowMultiple -> allocateAvailableSlot(preferredCorner, subtitleSafe)
            else -> preferredCorner
        }
        val corner = mapCornerOverride(targetSlot) ?: preferredCorner

        val shouldMute = if (req.muteAudio != null) {
            req.muteAudio
        } else if (activeOverlays.isNotEmpty() && existingSlot == null) {
            true
        } else {
            baseSpec.rtspProfile.muteAudio
        }

        val finalSpec = applyVisualOptions(
            baseSpec.copy(
                cornerPosition = corner,
                slotKey = targetSlot,
                rtspProfile = baseSpec.rtspProfile.copy(muteAudio = shouldMute),
                autoCloseOnSleep = req.autoCloseOnSleep ?: baseSpec.autoCloseOnSleep
            ),
            req
        )

        val defaultRetrigger = if (req.action == null || req.action.equals("open", true)) "extend" else "toggle"
        val onRetrigger = req.onRetrigger?.lowercase() ?: defaultRetrigger

        if (!activeOverlays.containsKey(targetSlot) && showToastOnToggle) {
            showToast("${finalSpec.title} → PIP")
        }
        BackgroundHaConnectionManager.setLastCameraTitle(finalSpec.title)
        val initAlpha = computeInitialAlpha(finalSpec.opacity, finalSpec.fadeEndOpacity, finalSpec.isPinned, finalSpec.autoHideTimeout)
        Log.i(TAG, "OPEN_PIP slot=$targetSlot corner=$corner entity=${finalSpec.entityId} alpha=${finalSpec.opacity} initAlpha=$initAlpha activeCount=${activeOverlays.size + if (existingSlot == null && !activeOverlays.containsKey(targetSlot)) 1 else 0}")
        show(finalSpec, onRetrigger = onRetrigger, allowMultiple = req.allowMultiple)
    }

    /** Finds an available corner slot, avoiding bottom corners first when [subtitleSafe] is active. */
    private fun allocateAvailableSlot(preferredCorner: String, subtitleSafe: Boolean = false): String {
        val safePreferred = if (subtitleSafe && preferredCorner.startsWith("BOTTOM_")) {
            if (preferredCorner == "BOTTOM_RIGHT") "TOP_RIGHT" else "TOP_LEFT"
        } else {
            preferredCorner
        }
        if (!activeOverlays.containsKey(safePreferred)) {
            return safePreferred
        }
        val slots = listOf("TOP_RIGHT", "TOP_LEFT", "BOTTOM_RIGHT", "BOTTOM_LEFT")
        return slots.firstOrNull { !activeOverlays.containsKey(it) } ?: preferredCorner
    }

    private fun computeEffectiveMaxSlots(): Int {
        val configured = AppPrefs.getPipMaxSlots(context).coerceIn(1, 4)
        var totalRamMb = 4096L
        var availRamMb = 1024L
        runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val mi = ActivityManager.MemoryInfo()
            if (am != null) {
                am.getMemoryInfo(mi)
                totalRamMb = mi.totalMem / (1024L * 1024L)
                availRamMb = mi.availMem / (1024L * 1024L)
            }
        }
        val isTegraShield = isTegraOrShieldHardware(
            manufacturer = Build.MANUFACTURER,
            model = Build.MODEL,
            hardware = Build.HARDWARE,
            board = Build.BOARD
        )
        return resolveEffectiveMaxSlots(configured, totalRamMb, availRamMb, isTegraShield)
    }

    private fun prefetchSnapshotsForSpec(spec: CameraPipSpec) {
        if (spec.isGroup && spec.groupSpecs.isNotEmpty()) {
            spec.groupSpecs.forEach { child ->
                prefetchSnapshotWithFallbackAsync(child.fastSnapshotUrl, child.snapshotUrl, child.authToken)
            }
        } else {
            prefetchSnapshotWithFallbackAsync(spec.fastSnapshotUrl, spec.snapshotUrl, spec.authToken)
        }
    }

    private fun armHideAndFade(instance: ActivePipInstance, spec: CameraPipSpec) {
        val timeout = spec.autoHideTimeout
        if (shouldDeferRevealFade(spec)) {
            if (timeout > 0) {
                mainHandler.postDelayed(instance.hideRunnable, (timeout + 15L) * 1000L)
            }
        } else {
            if (timeout > 0) {
                mainHandler.postDelayed(instance.hideRunnable, timeout * 1000L)
            }
            startFadeAnimatorIfNeeded(instance)
        }
    }

    /**
     * Replaces an already-mounted corner slot overlay in place (via Compose `key(...)`) without
     * destroying or recreating the underlying `WindowManager` view root, avoiding rapid-storm
     * placeholder flickering and surface churn.
     */
    @MainThread
    private fun replaceOverlayInPlace(existing: ActivePipInstance, spec: CameraPipSpec) {
        cancelPendingSwap(existing)
        cancelFade(existing)
        mainHandler.removeCallbacks(existing.hideRunnable)
        activeCodecsBySlot.remove(existing.slotKey)
        existing.hasRevealedFirstFrame = false

        val nowElapsed = SystemClock.elapsedRealtime()
        existing.openedAtElapsedMsState.value = nowElapsed
        existing.lastSwapElapsedMs = nowElapsed
        existing.countdownResetMs.value = System.currentTimeMillis()
        prefetchSnapshotsForSpec(spec)

        if (!spec.isFullscreen) {
            existing.baseWidthDp = spec.widthDp
            existing.baseHeightDp = spec.heightDp
        }

        val density = context.resources.displayMetrics.density
        val padPx = (12f * 2f * density).roundToInt()
        val extraActionsPx = if (spec.actions.isNotEmpty()) (40f * density).roundToInt() else 0
        val screenW = context.resources.displayMetrics.widthPixels
        val screenH = context.resources.displayMetrics.heightPixels
        val finalW = ((spec.widthDp * density).roundToInt() + padPx).coerceAtMost((screenW * 0.95f).toInt())
        val finalH = ((spec.heightDp * density).roundToInt() + padPx + extraActionsPx).coerceAtMost((screenH * 0.95f).toInt())
        val marginPx = if (spec.isFullscreen) 0 else (spec.marginDp.coerceIn(0, 64) * density).roundToInt()

        existing.layoutParams.width = finalW
        existing.layoutParams.height = finalH
        existing.layoutParams.gravity = if (spec.isFullscreen) Gravity.CENTER else gravityForCorner(spec.cornerPosition)
        existing.layoutParams.x = marginPx
        existing.layoutParams.y = marginPx
        existing.layoutParams.alpha = computeInitialAlpha(spec.opacity, spec.fadeEndOpacity, spec.isPinned, spec.autoHideTimeout)

        existing.view.tag = spec
        existing.specState.value = spec
        if (existing.view.isAttachedToWindow) {
            runCatching { windowManager.updateViewLayout(existing.view, existing.layoutParams) }
        }
        armHideAndFade(existing, spec)
        syncActiveTelemetry()
    }

    @MainThread
    fun show(spec: CameraPipSpec, onRetrigger: String = "toggle", allowMultiple: Boolean = true): Unit = runOnMain {
        cancelIdleSnapshotTrim()
        if (!Settings.canDrawOverlays(context)) {
            showToast("Overlay permission required")
            return@runOnMain
        }

        val slotKey = spec.slotKey
        var closedOtherSlots = false
        if (!allowMultiple) {
            val otherKeys = activeOverlays.keys.filter { it != slotKey }
            for (otherKey in otherKeys) {
                teardownOverlay(otherKey, publishTelemetry = false)
                closedOtherSlots = true
            }
        }

        val existing = activeOverlays[slotKey]
        if (existing != null) {
            if (existing.effectiveSpec.entityId == spec.entityId) {
                existing.pendingSpec?.let { pending -> replaceOverlayInPlace(existing, pending) }
                when (onRetrigger.lowercase()) {
                    "ignore" -> {
                        if (closedOtherSlots) syncActiveTelemetry()
                        return@runOnMain
                    }
                    "extend" -> {
                        mainHandler.removeCallbacks(existing.hideRunnable)
                        val newTimeout = spec.autoHideTimeout
                        existing.specState.value = existing.spec.copy(
                            autoHideTimeout = newTimeout,
                            opacity = spec.opacity,
                            fadeEndOpacity = spec.fadeEndOpacity
                        )
                        if (spec.widthDp != existing.spec.widthDp ||
                            spec.heightDp != existing.spec.heightDp ||
                            spec.isFullscreen != existing.spec.isFullscreen
                        ) {
                            runCatching {
                                applySpecDimensionsToWindow(existing, spec.widthDp, spec.heightDp, spec.isFullscreen)
                            }.onFailure { t ->
                                Log.w(TAG, "extend resize failed for slot $slotKey: ${t.message}")
                            }
                        }
                        val waitFade = shouldDeferRevealFade(existing.spec)
                        if (existing.hasRevealedFirstFrame || !waitFade) {
                            existing.countdownResetMs.value = System.currentTimeMillis()
                            if (newTimeout > 0) {
                                mainHandler.postDelayed(existing.hideRunnable, newTimeout * 1000L)
                            }
                            startFadeAnimatorIfNeeded(existing)
                        } else if (newTimeout > 0) {
                            mainHandler.postDelayed(existing.hideRunnable, (newTimeout + 15L) * 1000L)
                        }
                        if (closedOtherSlots) syncActiveTelemetry()
                        Log.d(TAG, "Extended active PiP countdown in slot $slotKey to ${newTimeout}s (revealed=${existing.hasRevealedFirstFrame})")
                        return@runOnMain
                    }
                    "restart" -> teardownOverlay(slotKey, publishTelemetry = false)
                    else -> {
                        teardownOverlay(slotKey, publishTelemetry = true)
                        return@runOnMain
                    }
                }
            } else if (existing.spec.actions.isEmpty() == spec.actions.isEmpty() && existing.view.isAttachedToWindow) {
                val elapsed = SystemClock.elapsedRealtime() - existing.lastSwapElapsedMs
                if (elapsed < 90L) {
                    existing.pendingSpec = spec
                    existing.pendingSwapRunnable?.let { mainHandler.removeCallbacks(it) }
                    val r = Runnable {
                        if (activeOverlays[existing.slotKey] === existing) {
                            val next = existing.pendingSpec
                            if (next != null) {
                                replaceOverlayInPlace(existing, next)
                            }
                        }
                    }
                    existing.pendingSwapRunnable = r
                    mainHandler.postDelayed(r, 65L)
                    if (closedOtherSlots) syncActiveTelemetry()
                    return@runOnMain
                } else {
                    replaceOverlayInPlace(existing, spec)
                    return@runOnMain
                }
            } else {
                teardownOverlay(slotKey, publishTelemetry = false)
            }
        }

        // Hardware Decoder Concurrency Guard (RAM-aware cap)
        val maxSlots = computeEffectiveMaxSlots()
        while (activeOverlays.size >= maxSlots) {
            val oldestKey = activeOverlays.keys.firstOrNull() ?: break
            Log.w(TAG, "Reached effective maxSlots ($maxSlots); recycling oldest slot: $oldestKey")
            teardownOverlay(oldestKey, publishTelemetry = false)
        }

        val lifecycleOwner = ComposeViewLifecycleOwner()
        lifecycleOwner.create()

        val openedAtElapsedMsState = mutableStateOf(SystemClock.elapsedRealtime())
        prefetchSnapshotsForSpec(spec)

        val hideRunnable = Runnable { currentSlotForOwner(lifecycleOwner)?.let { hide(it) } }
        val countdownResetMs = mutableStateOf(System.currentTimeMillis())
        val specState = mutableStateOf(spec)
        val resumeFrameCallback = Choreographer.FrameCallback {
            if (currentSlotForOwner(lifecycleOwner) != null) {
                lifecycleOwner.resume()
            }
        }

        val themed = ContextThemeWrapper(context, R.style.Theme_HAQuickBars)
        val view = ComposeView(themed).apply {
            tag = spec
            setViewCompositionStrategy(
                androidx.compose.ui.platform.ViewCompositionStrategy.DisposeOnDetachedFromWindow
            )
            isFocusableInTouchMode = spec.actions.isNotEmpty()
            if (spec.actions.isNotEmpty()) {
                setOnKeyListener { _, keyCode, ev ->
                    if (ev.action == KeyEvent.ACTION_UP && keyCode == KeyEvent.KEYCODE_BACK) {
                        currentSlotForOwner(lifecycleOwner)?.let { hide(it) }
                        true
                    } else false
                }
            }
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    lifecycleOwner.attachToView(this@apply)
                    setContent {
                        MaterialTheme {
                            val curSpec = specState.value
                            val align = if (curSpec.isFullscreen) {
                                Alignment.Center
                            } else {
                                when (curSpec.cornerPosition) {
                                    "TOP_RIGHT" -> Alignment.TopEnd
                                    "BOTTOM_LEFT" -> Alignment.BottomStart
                                    "BOTTOM_RIGHT" -> Alignment.BottomEnd
                                    else -> Alignment.TopStart
                                }
                            }
                            Box(Modifier.fillMaxSize(), contentAlignment = align) {
                                Box(Modifier.padding(12.dp)) {
                                    CameraPipOverlay(
                                        spec = curSpec,
                                        countdownResetKey = countdownResetMs.value,
                                        openedAtElapsedMs = openedAtElapsedMsState.value,
                                        onClose = { currentSlotForOwner(lifecycleOwner)?.let { hide(it) } },
                                        onActionClick = { act ->
                                            val snapCam = curSpec.snapshotUrl
                                                ?.substringAfter("/api/camera_proxy/", "")
                                                ?.substringBefore("?")
                                                ?.takeIf { it.startsWith("camera.") }
                                            BackgroundHaConnectionManager.fireQuickbarsAction(
                                                context,
                                                curSpec.cid,
                                                act.id,
                                                act.label,
                                                curSpec.entityId,
                                                cameraEntity = snapCam
                                            )
                                            if (act.id.equals("dismiss", ignoreCase = true) ||
                                                act.id.equals("snooze_15m", ignoreCase = true)
                                            ) {
                                                currentSlotForOwner(lifecycleOwner)?.let { hide(it) }
                                            }
                                        },
                                        onCodecActive = { codec ->
                                            if (!codec.isNullOrBlank()) {
                                                runOnMain {
                                                    val curSlot = currentSlotForOwner(lifecycleOwner)
                                                    if (curSlot != null && activeCodecsBySlot[curSlot] != codec) {
                                                        activeCodecsBySlot[curSlot] = codec
                                                        syncActiveTelemetry()
                                                    }
                                                }
                                            }
                                        },
                                        onSnapshotReady = {
                                            currentSlotForOwner(lifecycleOwner)?.let { handleSnapshotReady(it) }
                                        },
                                        onFirstFrameMs = { ttff ->
                                            currentSlotForOwner(lifecycleOwner)?.let { handleFirstFrameLoaded(it, ttff) }
                                        },
                                        onPlaybackError = { err ->
                                            currentSlotForOwner(lifecycleOwner)?.let { recordError(it, err) }
                                        }
                                    )
                                }
                            }
                        }
                    }
                    Choreographer.getInstance().postFrameCallback(resumeFrameCallback)
                    v.removeOnAttachStateChangeListener(this)
                }
                override fun onViewDetachedFromWindow(v: View) {}
            })
        }

        val density = context.resources.displayMetrics.density
        val padPx = (12f * 2f * density).roundToInt()
        val wPx = (spec.widthDp * density).roundToInt() + padPx
        val extraActionsPx = if (spec.actions.isNotEmpty()) (40f * density).roundToInt() else 0
        val hPx = (spec.heightDp * density).roundToInt() + padPx + extraActionsPx

        val screenW = context.resources.displayMetrics.widthPixels
        val screenH = context.resources.displayMetrics.heightPixels
        val finalW = wPx.coerceAtMost((screenW * 0.95f).toInt())
        val finalH = hPx.coerceAtMost((screenH * 0.95f).toInt())
        val marginPx = if (spec.isFullscreen) 0 else (spec.marginDp.coerceIn(0, 64) * density).roundToInt()

        val baseFlags =
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        val finalFlags = if (spec.actions.isNotEmpty()) {
            baseFlags
        } else {
            baseFlags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }

        val params = WindowManager.LayoutParams(
            finalW,
            finalH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            finalFlags,
            PixelFormat.TRANSLUCENT
        ).apply {
            windowAnimations = 0
            gravity = if (spec.isFullscreen) Gravity.CENTER else gravityForCorner(spec.cornerPosition)
            x = marginPx
            y = marginPx
            alpha = computeInitialAlpha(spec.opacity, spec.fadeEndOpacity, spec.isPinned, spec.autoHideTimeout)
        }

        val (initBaseW, initBaseH) = if (!spec.isFullscreen) {
            spec.widthDp to spec.heightDp
        } else {
            val fallbackSize = AppPrefs.getDefaultPipSize(context).let { if (it == "fullscreen") "large" else it }
            chooseSize(
                CameraRequest(size = fallbackSize),
                fallbackSize,
                isGroup = spec.isGroup,
                groupCount = spec.groupSpecs.size,
                layout = spec.groupLayout
            )
        }

        val instance: ActivePipInstance
        try {
            windowManager.addView(view, params)
            instance = ActivePipInstance(
                slotKey = slotKey,
                specState = specState,
                view = view,
                layoutParams = params,
                lifecycleOwner = lifecycleOwner,
                hideRunnable = hideRunnable,
                countdownResetMs = countdownResetMs,
                openedAtElapsedMsState = openedAtElapsedMsState,
                lastSwapElapsedMs = openedAtElapsedMsState.value,
                resumeFrameCallback = resumeFrameCallback,
                baseWidthDp = initBaseW,
                baseHeightDp = initBaseH
            )
            activeOverlays[slotKey] = instance
            syncActiveTelemetry()
        } catch (e: Exception) {
            Log.e(TAG, "Error adding camera overlay to WindowManager for slot $slotKey", e)
            Choreographer.getInstance().removeFrameCallback(resumeFrameCallback)
            try { view.disposeComposition() } catch (_: Throwable) {}
            try { lifecycleOwner.destroy() } catch (_: Throwable) {}
            return@runOnMain
        }

        armHideAndFade(instance, spec)
    }

    @MainThread
    fun hide(target: String? = null): Unit = runOnMain {
        if (target == null) {
            if (activeOverlays.size == 1) {
                teardownOverlay(activeOverlays.keys.first())
            } else {
                hideAll()
            }
            return@runOnMain
        }

        if (activeOverlays.containsKey(target)) {
            teardownOverlay(target)
            return@runOnMain
        }

        val cornerKey = mapCornerOverride(target)
        if (cornerKey != null && activeOverlays.containsKey(cornerKey)) {
            teardownOverlay(cornerKey)
            return@runOnMain
        }

        val matchKey = activeOverlays.entries.firstOrNull { (_, instance) ->
            instance.spec.entityId.equals(target, ignoreCase = true) ||
                instance.spec.title.equals(target, ignoreCase = true) ||
                instance.spec.url.equals(target, ignoreCase = true) ||
                (instance.spec.snapshotUrl?.contains("/$target", ignoreCase = true) == true) ||
                instance.spec.groupSpecs.any {
                    it.entityId.equals(target, ignoreCase = true) ||
                        it.url.equals(target, ignoreCase = true) ||
                        (it.snapshotUrl?.contains("/$target", ignoreCase = true) == true)
                }
        }?.key

        if (matchKey != null) {
            teardownOverlay(matchKey)
        }
    }

    /**
     * Resets the auto-hide countdown on an already-visible PiP overlay without ever opening
     * a new overlay (so manually dismissed pop-ups stay closed during sustained motion/person activity).
     */
    @MainThread
    private fun extendExistingOverlayOnly(req: CameraRequest) {
        flushPendingSlotSwaps()
        val safeRtsp = asValidRtspOrNull(req.rtspUrl)
        val camEnt = req.cameraEntity?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", true) }
        val alias = req.cameraAlias?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", true) }
        val normSlot = mapCornerOverride(req.slot ?: req.position)
            ?: req.slot?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", true) }

        fun matchesFeed(spec: CameraPipSpec): Boolean {
            val rtspMatch = safeRtsp != null && (
                spec.url.equals(safeRtsp, ignoreCase = true) ||
                    spec.groupSpecs.any { it.url.equals(safeRtsp, ignoreCase = true) }
                )
            val camMatch = camEnt != null && (
                spec.entityId.equals(camEnt, ignoreCase = true) ||
                    (spec.snapshotUrl?.contains("/$camEnt", ignoreCase = true) == true) ||
                    spec.groupSpecs.any {
                        it.entityId.equals(camEnt, ignoreCase = true) ||
                            (it.snapshotUrl?.contains("/$camEnt", ignoreCase = true) == true)
                    }
                )
            val aliasMatch = alias != null && (
                spec.entityId.equals(alias, ignoreCase = true) ||
                    spec.title.equals(alias, ignoreCase = true)
                )
            return rtspMatch || camMatch || aliasMatch
        }

        val instance: ActivePipInstance? = if (safeRtsp != null || camEnt != null || alias != null) {
            normSlot?.let { activeOverlays[it] }?.takeIf { matchesFeed(it.spec) || it.spec.isGroup }
                ?: activeOverlays.values.firstOrNull { matchesFeed(it.spec) }
        } else {
            normSlot?.let { activeOverlays[it] }
        }

        if (instance == null) {
            Log.i(TAG, "EXTEND_ONLY_SKIP slot=$normSlot entity=$camEnt rtsp=$safeRtsp")
            return
        }
        if (instance.spec.isPinned) {
            Log.i(TAG, "EXTEND_ONLY_SKIP_PINNED slot=${instance.slotKey} entity=${instance.spec.entityId}")
            return
        }

        val newTimeout = (req.autoHideSec ?: instance.spec.autoHideTimeout).coerceAtLeast(1)
        mainHandler.removeCallbacks(instance.hideRunnable)
        instance.specState.value = instance.spec.copy(autoHideTimeout = newTimeout)
        val waitFade = shouldDeferRevealFade(instance.spec)
        if (instance.hasRevealedFirstFrame || !waitFade) {
            instance.countdownResetMs.value = System.currentTimeMillis()
            mainHandler.postDelayed(instance.hideRunnable, newTimeout * 1000L)
            startFadeAnimatorIfNeeded(instance, preserveCurrentAlpha = true)
        } else {
            mainHandler.postDelayed(instance.hideRunnable, (newTimeout + 15L) * 1000L)
        }
        Log.i(TAG, "EXTEND_ONLY slot=${instance.slotKey} entity=${instance.spec.entityId} autoHide=${newTimeout}s revealed=${instance.hasRevealedFirstFrame}")
    }

    @MainThread
    fun updateActiveOpacity(opacity: Float): Unit = runOnMain {
        flushPendingSlotSwaps()
        val normalized = if (opacity > 1.0f) opacity / 100.0f else opacity
        val clamped = normalized.coerceIn(0.15f, 1.0f)
        for ((slotKey, instance) in activeOverlays) {
            try {
                cancelFade(instance)
                instance.layoutParams.alpha = clamped
                if (instance.view.isAttachedToWindow) {
                    windowManager.updateViewLayout(instance.view, instance.layoutParams)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "updateActiveOpacity failed for $slotKey: ${t.message}")
            }
        }
        Log.i(TAG, "LIVE_OPACITY alpha=$clamped slots=${activeOverlays.size}")
    }

    @MainThread
    fun updateActiveSize(sizeRaw: String): Unit = runOnMain {
        flushPendingSlotSwaps()
        val norm = AppPrefs.normalizePipSize(sizeRaw) ?: return@runOnMain
        val isFs = norm == "fullscreen"
        for ((slotKey, instance) in activeOverlays) {
            try {
                val cur = instance.spec
                val (newW, newH) = chooseSize(
                    CameraRequest(size = norm),
                    norm,
                    isGroup = cur.isGroup,
                    groupCount = cur.groupSpecs.size,
                    layout = cur.groupLayout
                )
                applySpecDimensionsToWindow(instance, newW, newH, isFs)
            } catch (t: Throwable) {
                Log.w(TAG, "updateActiveSize failed for $slotKey: ${t.message}")
            }
        }
        Log.i(TAG, "LIVE_SIZE size=$norm slots=${activeOverlays.size}")
    }

    @MainThread
    fun hideAutoCloseOverlays(): Unit = runOnMain {
        val keysToClose = activeOverlays.entries
            .filter { it.value.spec.autoCloseOnSleep }
            .map { it.key }
        for (key in keysToClose) {
            teardownOverlay(key, publishTelemetry = false)
        }
        if (keysToClose.isNotEmpty()) syncActiveTelemetry()
    }

    @MainThread
    fun hideAll(): Unit = runOnMain {
        val keys = activeOverlays.keys.toList()
        for (key in keys) {
            teardownOverlay(key, publishTelemetry = false)
        }
        if (keys.isNotEmpty()) syncActiveTelemetry()
    }

    private fun prefetchSnapshotWithFallbackAsync(
        fastSnapshotUrl: String?,
        snapshotUrl: String?,
        authToken: String?
    ) {
        if (fastSnapshotUrl.isNullOrBlank() && snapshotUrl.isNullOrBlank()) return
        val isNestFastSnap = isNestFastSnapshotUrl(fastSnapshotUrl)
        ioScope.launch {
            if (!fastSnapshotUrl.isNullOrBlank()) {
                val fastBytes = fetchOrAwaitSnapshotBytes(
                    url = fastSnapshotUrl,
                    isFastFrame = true,
                    validateJpeg = true
                )
                if (fastBytes != null) return@launch
            }
            if (!snapshotUrl.isNullOrBlank()) {
                fetchOrAwaitSnapshotBytes(
                    url = snapshotUrl,
                    isFastFrame = false,
                    authToken = authToken,
                    validateJpeg = isNestFastSnap
                )
            }
        }
    }

    private fun syncActiveTelemetry() {
        val activeIds = activeOverlays.values.map { it.spec.entityId }
        val activeSlots = activeOverlays.map { (slot, inst) -> "$slot:${inst.spec.entityId}" }
        val codecsSnap = HashMap(activeCodecsBySlot)
        BackgroundHaConnectionManager.updateWifiLockForPips(context, activeOverlays.isNotEmpty())
        HAStateStore.setActivePipIds(activeIds, hostKey)
        HAStateStore.setActivePipSlots(activeSlots, hostKey)
        HAStateStore.setActivePipCodecs(codecsSnap, hostKey)
        if (activeSlots == lastPublishedActiveSlots && codecsSnap == lastPublishedActiveCodecs) return
        lastPublishedActiveSlots = activeSlots
        lastPublishedActiveCodecs = codecsSnap
        BackgroundHaConnectionManager.publishTelemetryNow(context, trigger = "pip_change")
    }

    private fun teardownOverlay(slotKey: String, publishTelemetry: Boolean = true) {
        val instance = activeOverlays.remove(slotKey) ?: return
        cancelPendingSwap(instance)
        activeCodecsBySlot.remove(slotKey)
        cancelFade(instance)
        mainHandler.removeCallbacks(instance.hideRunnable)
        instance.autoUnfocusRunnable?.let { mainHandler.removeCallbacks(it) }
        instance.resumeFrameCallback?.let { Choreographer.getInstance().removeFrameCallback(it) }
        instance.resumeFrameCallback = null

        val view = instance.view
        val owner = instance.lifecycleOwner

        try { owner.pause() } catch (_: Throwable) {}
        try { view.disposeComposition() } catch (_: Throwable) {}

        // Unconditionally attempt removal so non-attached Views cannot leak a ViewRootImpl
        try {
            windowManager.removeViewImmediate(view)
        } catch (t: Throwable) {
            if (view.isAttachedToWindow) {
                Log.w(TAG, "removeViewImmediate failed for $slotKey, fallback to removeView: ${t.message}")
                try { windowManager.removeView(view) } catch (_: Throwable) {}
            }
        }
        try { owner.destroy() } catch (_: Throwable) {}
        if (publishTelemetry) syncActiveTelemetry()
        scheduleIdleSnapshotTrimIfEmpty()
    }

    @MainThread
    fun destroy() = runOnMain {
        hideAll()
    }

    private fun String?.isNullish(): Boolean =
        this == null || this.isBlank() || this.trim().equals("null", ignoreCase = true)

    private fun asValidRtspOrNull(raw: String?): String? {
        val url = raw?.trim() ?: return null
        if (!url.startsWith("rtsp://", ignoreCase = true)) return null
        val u = Uri.parse(url)
        return if (!u.host.isNullOrBlank()) url else null
    }

    private fun buildAdhocRtspSpec(req: CameraRequest): CameraPipSpec {
        val raw = requireNotNull(req.rtspUrl) { "rtspUrl is required" }.trim()
        val effectiveMute = req.muteAudio ?: false
        val sanitized = formatGo2RtcUrl(sanitizeRtspUserInfo(raw), effectiveMute)

        val entityId = buildRtspEntityId(req.copy(rtspUrl = sanitized))
        val defaultCorner = "TOP_LEFT"
        val defaultSize = AppPrefs.getDefaultPipSize(context)
        val resolvedSizeKey = AppPrefs.normalizePipSize(req.size) ?: defaultSize
        val corner = mapCornerOverride(req.position) ?: defaultCorner
        val (wDp, hDp) = chooseSize(req, defaultSize)
        val autoHide = req.autoHideSec ?: AppPrefs.getDefaultCameraAutoHideSeconds(context)
        val showTitle = req.showTitle ?: false
        val title = req.customTitle?.takeIf { !it.isNullish() }?.trim() ?: "Camera"

        val transport = when (req.rtspTransport?.lowercase()) {
            "udp" -> TransportProtocol.UDP
            "tcp" -> TransportProtocol.TCP
            "auto" -> TransportProtocol.AUTO
            else -> TransportProtocol.TCP
        }

        val latencyStr = req.rtspLatency?.takeIf { it.isNotBlank() } ?: AppPrefs.getRtspLatencyMode(context)
        val latency = when (latencyStr?.lowercase()) {
            "low" -> StreamLatency.LOW_LATENCY
            "high" -> StreamLatency.HIGH_STABILITY
            "balanced" -> StreamLatency.BALANCED
            else -> StreamLatency.BALANCED
        }

        val profile = RtspProfile(
            transport = transport,
            latency = latency,
            useSoftwareDecoder = req.useSoftwareDecoder ?: false,
            muteAudio = req.muteAudio ?: false
        )

        val snapshotEntityId = req.snapshotEntity?.takeIf { it.startsWith("camera.", ignoreCase = true) }
            ?: req.cameraEntity?.takeIf { it.startsWith("camera.", ignoreCase = true) }
        val (snapshot, snapshotToken) = buildHaSnapshotUrlAndToken(snapshotEntityId)
        val fallbackMjpeg = if (isGo2RtcNestStream(sanitized)) null else buildHaMjpegUrl(snapshotEntityId)
        val preferWebRtc = req.preferWebRtc ?: shouldPreferWebRtcByDefault(sanitized)
        val (derivedWebRtc, derivedFastSnap) = deriveFleetdEndpoints(sanitized, preferWebRtc = preferWebRtc)
        val resolvedWebRtcUrl = req.webrtcUrl?.takeIf { it.isNotBlank() }
            ?: if (preferWebRtc) derivedWebRtc else null

        return applyVisualOptions(
            CameraPipSpec(
                url = sanitized,
                authToken = snapshotToken,
                entityId = entityId,
                title = title,
                widthDp = wDp,
                heightDp = hDp,
                marginDp = 20,
                showTitle = showTitle,
                cornerPosition = corner,
                autoHideTimeout = autoHide,
                rtspProfile = profile,
                slotKey = req.slot ?: corner,
                autoCloseOnSleep = req.autoCloseOnSleep ?: true,
                snapshotUrl = snapshot,
                fallbackMjpegUrl = fallbackMjpeg,
                isFullscreen = resolvedSizeKey == "fullscreen",
                cid = req.cid,
                actions = req.actions,
                webrtcUrl = resolvedWebRtcUrl,
                fastSnapshotUrl = derivedFastSnap
            ),
            req
        )
    }

    private fun normalizedHaBaseUrl(): String? {
        var baseUrl = SecurePrefsManager.getHAUrl(context)?.trim()?.takeIf { it.isNotBlank() } ?: return null
        if (!baseUrl.startsWith("http://") && !baseUrl.startsWith("https://")) {
            baseUrl = if (baseUrl.contains(":")) "http://$baseUrl" else "http://$baseUrl:8123"
        }
        return baseUrl.trimEnd('/')
    }

    private fun buildHaSnapshotUrlAndToken(entityId: String?): Pair<String?, String?> {
        val eid = entityId?.trim()?.takeIf { it.startsWith("camera.", ignoreCase = true) } ?: return null to null
        val base = normalizedHaBaseUrl() ?: return null to null
        val token = SecurePrefsManager.getHAToken(context)
        return "$base/api/camera_proxy/$eid" to token
    }

    private fun buildHaMjpegUrl(entityId: String?): String? {
        val eid = entityId?.trim()?.takeIf { it.startsWith("camera.", ignoreCase = true) } ?: return null
        val base = normalizedHaBaseUrl() ?: return null
        return "$base/api/camera_proxy_stream/$eid"
    }

    private fun applyVisualOptions(base: CameraPipSpec, req: CameraRequest): CameraPipSpec {
        val borderColor = req.borderColor?.trim()?.takeIf { it.isNotEmpty() } ?: base.borderColorHex
        val resolvedBorderWidth = (req.borderWidthDp ?: base.borderWidthDp).coerceIn(0, 8)
        val reqNormSize = AppPrefs.normalizePipSize(req.size)
        val fullscreen = when {
            reqNormSize == "fullscreen" -> true
            req.layout.equals("fullscreen", ignoreCase = true) -> true
            reqNormSize != null -> false
            else -> base.isFullscreen
        }
        val rawOpacity = req.opacity ?: AppPrefs.getDefaultPipOpacity(context)
        val normOpacity = (if (rawOpacity > 1.0f) rawOpacity / 100.0f else rawOpacity).coerceIn(0.15f, 1.0f)
        val rawFadeEnd = req.fadeEndOpacity ?: base.fadeEndOpacity
        val normFade = rawFadeEnd?.let { (if (it > 1.0f) it / 100.0f else it).coerceIn(0.15f, 1.0f) }
        val subSafe = req.subtitleSafe ?: base.subtitleSafe
        return base.copy(
            borderColorHex = borderColor,
            borderWidthDp = resolvedBorderWidth,
            cornerRadiusDp = (req.cornerRadiusDp ?: base.cornerRadiusDp).coerceIn(0, 24),
            opacity = normOpacity,
            marginDp = (req.marginDp ?: base.marginDp).coerceIn(0, 64),
            showLiveBadge = req.showLiveBadge ?: base.showLiveBadge,
            showTimestamp = req.showTimestamp ?: base.showTimestamp,
            showCountdownBar = req.showCountdownBar ?: base.showCountdownBar,
            isFullscreen = fullscreen,
            cid = req.cid ?: base.cid,
            actions = if (req.actions.isNotEmpty()) req.actions else base.actions,
            priority = req.priority?.lowercase() ?: base.priority,
            subtitleSafe = subSafe,
            fadeEndOpacity = normFade,
            aspectRatio = req.aspectRatio?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: base.aspectRatio
        )
    }

    private fun shouldDeferRevealFade(spec: CameraPipSpec): Boolean {
        val start = spec.opacity.coerceIn(0.15f, 1.0f)
        val end = spec.fadeEndOpacity?.coerceIn(0.15f, 1.0f) ?: return false
        return !spec.isPinned && spec.autoHideTimeout > 0 && end < start - 0.01f
    }

    /**
     * Reveals a deferred-fade PiP window at full `spec.opacity` as soon as its Snapshot-First
     * frame (or debug fallback) renders, while keeping the full display/fade timer parked until
     * the live RTSP first frame arrives.
     */
    private fun handleSnapshotReady(slotKey: String) = runOnMain {
        val instance = activeOverlays[slotKey] ?: return@runOnMain
        if (instance.hasRevealedFirstFrame) return@runOnMain
        val revealAlpha = instance.spec.opacity.coerceIn(0.15f, 1.0f)
        if (abs(instance.layoutParams.alpha - revealAlpha) >= 0.01f) {
            instance.layoutParams.alpha = revealAlpha
            if (instance.view.isAttachedToWindow) {
                runCatching { windowManager.updateViewLayout(instance.view, instance.layoutParams) }
            }
            Log.i(TAG, "PIP_SNAPSHOT_REVEAL slot=$slotKey alpha=$revealAlpha")
        }
    }

    /**
     * Reveals a fading PiP window at full `spec.opacity` (`100%`) as soon as its live feed renders
     * its first frame, re-arms the full display countdown, and starts the fade toward `fadeEndOpacity`.
     */
    private fun handleFirstFrameLoaded(slotKey: String, ttffMs: Long) = runOnMain {
        HAStateStore.setLastTtffMs(ttffMs)
        val instance = activeOverlays[slotKey] ?: return@runOnMain
        Log.i(TAG, "PIP_TTFF slot=$slotKey entity=${instance.spec.entityId} ttffMs=$ttffMs")
        if (instance.hasRevealedFirstFrame) return@runOnMain
        instance.hasRevealedFirstFrame = true
        if (shouldDeferRevealFade(instance.spec)) {
            mainHandler.removeCallbacks(instance.hideRunnable)
            val timeout = instance.spec.autoHideTimeout
            if (timeout > 0) {
                mainHandler.postDelayed(instance.hideRunnable, timeout * 1000L)
            }
            instance.countdownResetMs.value = System.currentTimeMillis()
            startFadeAnimatorIfNeeded(instance)
        }
    }

    private fun cancelFade(instance: ActivePipInstance) {
        instance.fadeRunnable?.let { mainHandler.removeCallbacks(it) }
        instance.fadeRunnable = null
    }

    /**
     * Linearly fades an active PiP window from `spec.opacity` down to `spec.fadeEndOpacity` over
     * wall-clock `autoHideTimeout` seconds (`SystemClock.elapsedRealtime`), independent of Android's
     * global `ANIMATOR_DURATION_SCALE` setting.
     */
    private fun startFadeAnimatorIfNeeded(
        instance: ActivePipInstance,
        preserveCurrentAlpha: Boolean = false
    ) {
        cancelFade(instance)

        val fullStartAlpha = instance.spec.opacity.coerceIn(0.15f, 1.0f)
        val endAlpha = instance.spec.fadeEndOpacity
        val timeoutSec = instance.spec.autoHideTimeout
        if (endAlpha == null || instance.spec.isPinned || timeoutSec <= 0 || endAlpha >= fullStartAlpha - 0.01f) {
            if (!preserveCurrentAlpha && abs(instance.layoutParams.alpha - fullStartAlpha) >= 0.01f) {
                instance.layoutParams.alpha = fullStartAlpha
                if (instance.view.isAttachedToWindow) {
                    runCatching { windowManager.updateViewLayout(instance.view, instance.layoutParams) }
                }
            }
            return
        }

        val startAlpha = computeEffectiveFadeStartAlpha(
            configuredOpacity = fullStartAlpha,
            fadeEndOpacity = endAlpha,
            currentWindowAlpha = instance.layoutParams.alpha,
            preserveCurrentAlpha = preserveCurrentAlpha
        )
        if (abs(instance.layoutParams.alpha - startAlpha) >= 0.01f) {
            instance.layoutParams.alpha = startAlpha
            if (instance.view.isAttachedToWindow) {
                runCatching { windowManager.updateViewLayout(instance.view, instance.layoutParams) }
            }
        }
        if (startAlpha <= endAlpha + 0.01f) {
            if (abs(instance.layoutParams.alpha - endAlpha) >= 0.01f) {
                instance.layoutParams.alpha = endAlpha
                if (instance.view.isAttachedToWindow) {
                    runCatching { windowManager.updateViewLayout(instance.view, instance.layoutParams) }
                }
            }
            return
        }

        val startElapsed = SystemClock.elapsedRealtime()
        val durationMs = timeoutSec * 1000L
        var lastApplied = startAlpha
        val tick = object : Runnable {
            override fun run() {
                if (activeOverlays[instance.slotKey] !== instance) {
                    instance.fadeRunnable = null
                    return
                }
                val elapsed = (SystemClock.elapsedRealtime() - startElapsed).coerceAtLeast(0L)
                val v = computeFadeAlpha(startAlpha, endAlpha, elapsed, durationMs)
                if (abs(v - lastApplied) >= 0.02f || elapsed >= durationMs) {
                    lastApplied = v
                    instance.layoutParams.alpha = v
                    if (instance.view.isAttachedToWindow) {
                        runCatching { windowManager.updateViewLayout(instance.view, instance.layoutParams) }
                    }
                }
                if (elapsed < durationMs) {
                    mainHandler.postDelayed(this, 250L)
                } else {
                    instance.fadeRunnable = null
                }
            }
        }
        instance.fadeRunnable = tick
        mainHandler.postDelayed(tick, 250L)
        Log.i(TAG, "FADE_OPACITY_START slot=${instance.slotKey} from=$startAlpha to=$endAlpha durationSec=$timeoutSec")
    }

    internal companion object {
        private val snapshotCache = ConcurrentHashMap<String, Pair<Long, ByteArray>>()
        private val inflightSnapshots = ConcurrentHashMap<String, CompletableDeferred<ByteArray?>>()
        private val validStreamNameRegex = Regex("^[A-Za-z0-9_]+$")
        private val prefetchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val WARM_H264_FALLBACK_MAP = mapOf(
            "porch_zoom_hd" to "porch_left",
            "porch_wide_4k" to "porch_left",
            "porch_zoom" to "porch_left",
            "porch_right" to "porch_left",
            "grill_zoom_hd" to "grill_corner_left",
            "grill_wide_4k" to "grill_corner_left",
            "grill_zoom" to "grill_corner_left",
            "grill_corner_right" to "grill_corner_left"
        )
        private val WIDE_SNAPSHOT_STREAM_MAP = mapOf(
            "porch_wide" to "porch_left",
            "porch_wide_4k" to "porch_left",
            "porch_zoom" to "porch_left",
            "porch_zoom_hd" to "porch_left",
            "porch_right" to "porch_left",
            "grill_wide" to "grill_corner_left",
            "grill_wide_4k" to "grill_corner_left",
            "grill_zoom" to "grill_corner_left",
            "grill_zoom_hd" to "grill_corner_left",
            "grill_corner_right" to "grill_corner_left"
        )

        internal fun resolveWideSnapshotStream(stream: String): String =
            WIDE_SNAPSHOT_STREAM_MAP[stream] ?: stream

        internal fun shouldPreferWebRtcByDefault(rtspUrl: String?): Boolean =
            isGo2RtcNestStream(rtspUrl)

        internal fun isTegraOrShieldHardware(
            manufacturer: String?,
            model: String?,
            hardware: String?,
            board: String?
        ): Boolean {
            val combined = listOfNotNull(manufacturer, model, hardware, board).joinToString(" ").lowercase()
            return combined.contains("nvidia") ||
                combined.contains("shield") ||
                combined.contains("tegra") ||
                combined.contains("mdarcy") ||
                combined.contains("darcy") ||
                combined.contains("sif")
        }

        internal fun resolveEffectiveMaxSlots(
            configured: Int,
            totalRamMb: Long,
            availRamMb: Long,
            isTegraShield: Boolean
        ): Int {
            val cfg = configured.coerceIn(1, 4)
            if (isTegraShield) {
                return if (availRamMb in 1..160) minOf(cfg, 2) else cfg
            }
            return if (totalRamMb in 1..2500) minOf(cfg, 2) else cfg
        }

        private fun monotonicNowMs(): Long =
            try {
                SystemClock.elapsedRealtime()
            } catch (_: Throwable) {
                System.nanoTime() / 1_000_000L
            }

        internal fun hasFreshPrefetchedSnapshot(url: String?, maxAgeMs: Long = 2_000L): Boolean {
            if (url.isNullOrBlank()) return false
            val entry = snapshotCache[url] ?: return false
            return monotonicNowMs() - entry.first <= maxAgeMs
        }

        /**
         * Starts single-flight `<2ms` RAM JPEG snapshot prefetches immediately on the calling
         * WS IO thread before switching to Main for overlay window construction.
         */
        internal fun prefetchFastSnapshotsForRequest(req: CameraRequest) {
            val urls = LinkedHashSet<String>()
            deriveFleetdEndpoints(
                req.rtspUrl,
                preferWebRtc = req.preferWebRtc ?: shouldPreferWebRtcByDefault(req.rtspUrl)
            ).second?.let { urls += it }
            req.cameras?.forEach { sub ->
                deriveFleetdEndpoints(
                    sub.rtspUrl,
                    preferWebRtc = sub.preferWebRtc ?: req.preferWebRtc ?: shouldPreferWebRtcByDefault(sub.rtspUrl)
                ).second?.let { urls += it }
            }
            for (fastUrl in urls) {
                if (hasFreshPrefetchedSnapshot(fastUrl)) continue
                prefetchScope.launch {
                    fetchOrAwaitSnapshotBytes(url = fastUrl, isFastFrame = true, validateJpeg = true)
                }
            }
        }

        /**
         * Rewrites HEVC or cold sub-stream `go2rtc` RTSP paths (`porch_zoom_hd`, `grill_zoom_hd`, etc.)
         * onto their persistently pre-warmed H.264 stream (`porch_left`, `grill_corner_left`) so Media3
         * RTSP fallback always receives valid `a=fmtp` parameter sets.
         */
        internal fun mapRtspToWarmH264Fallback(rtspUrl: String): String {
            val raw = rtspUrl.trim()
            if (!raw.startsWith("rtsp://", ignoreCase = true) || !raw.contains(":8554/")) return rtspUrl
            val idx8554 = raw.indexOf(":8554/")
            val prefix = raw.substring(0, idx8554 + 6)
            val tail = raw.substring(idx8554 + 6)
            val qIdx = tail.indexOf('?')
            val stream = (if (qIdx >= 0) tail.substring(0, qIdx) else tail).trimEnd('/')
            val query = if (qIdx >= 0) tail.substring(qIdx) else ""
            val mapped = WARM_H264_FALLBACK_MAP[stream] ?: return rtspUrl
            return "$prefix$mapped$query"
        }

        /**
         * Aggregates active per-tile codecs inside a MultiCameraPipOverlay (e.g., `rtsp:h265+h264`
         * or `webrtc:h265+h264`) so telemetry retains mixed-codec visibility across 2x2 Quad Grids.
         */
        internal fun aggregateGroupCodecs(codecs: Collection<String>): String? {
            val distinct = codecs.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            if (distinct.isEmpty()) return null
            if (distinct.size == 1) return distinct.first()
            val allWebRtc = distinct.all { it.startsWith("webrtc:") }
            val allRtsp = !allWebRtc && distinct.all { it.startsWith("rtsp:") }
            val parts = when {
                allWebRtc -> distinct.map { it.removePrefix("webrtc:") }
                allRtsp -> distinct.map { it.removePrefix("rtsp:") }
                else -> distinct
            }
            val ordered = parts.sortedWith(
                compareBy<String>(
                    {
                        val lower = it.lowercase()
                        when {
                            lower.startsWith("rtsp:") -> 0
                            lower.startsWith("webrtc:") -> 1
                            else -> 2
                        }
                    },
                    {
                        val raw = it.substringAfter(':').lowercase()
                        when (raw) {
                            "h265", "hevc" -> 0
                            "h264" -> 1
                            else -> 2
                        }
                    },
                    { it.lowercase() }
                )
            )
            return when {
                allWebRtc -> "webrtc:${ordered.joinToString("+")}"
                allRtsp -> "rtsp:${ordered.joinToString("+")}"
                else -> ordered.joinToString("+")
            }
        }

        internal fun isGo2RtcNestStream(rtspUrl: String?): Boolean =
            !rtspUrl.isNullOrBlank() && rtspUrl.contains(":8554/nest_", ignoreCase = true)

        /**
         * Derives local `kjm_quickbars_fleetd` (`:8788`) WHEP WebRTC (for Nest streams or explicit
         * `preferWebRtc`) + wide-lens `<2ms` RAM JPEG endpoints for `go2rtc` `:8554/<stream>` URLs.
         */
        internal fun deriveFleetdEndpoints(
            rtspUrl: String?,
            preferWebRtc: Boolean = shouldPreferWebRtcByDefault(rtspUrl),
            fleetdPort: Int = 8788
        ): Pair<String?, String?> {
            val raw = rtspUrl?.trim()?.takeIf { it.isNotBlank() } ?: return null to null
            if (!raw.startsWith("rtsp://", ignoreCase = true)) return null to null
            val uri = runCatching { java.net.URI(sanitizeRtspUserInfo(raw)) }.getOrNull() ?: return null to null
            val host = uri.host?.takeIf { it.isNotBlank() } ?: return null to null
            if (uri.port != 8554) return null to null
            val stream = uri.path?.trimStart('/')?.substringBefore('/')?.trim() ?: return null to null
            if (!validStreamNameRegex.matches(stream)) return null to null
            val webrtc = if (preferWebRtc) "http://$host:$fleetdPort/api/v1/webrtc?src=$stream" else null
            val fastSnap = if (stream.equals("quad_mosaic", ignoreCase = true)) {
                null
            } else {
                val snapStream = resolveWideSnapshotStream(stream)
                "http://$host:$fleetdPort/api/v1/frame/$snapStream"
            }
            return webrtc to fastSnap
        }

        internal fun baseDimensionsForSizeKey(sizeKey: String): Pair<Int, Int> = when (sizeKey.lowercase()) {
            "small" -> 200 to 112
            "medium" -> 280 to 158
            "large" -> 360 to 202
            "xl", "extra_large", "xlarge", "x_large" -> 480 to 270
            else -> 280 to 158
        }

        internal fun computeFadeAlpha(startAlpha: Float, endAlpha: Float, elapsedMs: Long, durationMs: Long): Float {
            if (durationMs <= 0L) return endAlpha
            val frac = (elapsedMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
            return startAlpha + (endAlpha - startAlpha) * frac
        }

        internal fun computeEffectiveFadeStartAlpha(
            configuredOpacity: Float,
            fadeEndOpacity: Float,
            currentWindowAlpha: Float,
            preserveCurrentAlpha: Boolean
        ): Float {
            val fullStart = configuredOpacity.coerceIn(0.15f, 1.0f)
            val end = fadeEndOpacity.coerceIn(0.15f, fullStart)
            return if (preserveCurrentAlpha) {
                currentWindowAlpha.coerceIn(end, fullStart)
            } else {
                fullStart
            }
        }

        internal fun computeInitialAlpha(
            opacity: Float,
            fadeEndOpacity: Float?,
            isPinned: Boolean,
            autoHideTimeout: Int
        ): Float {
            val start = opacity.coerceIn(0.15f, 1.0f)
            val end = fadeEndOpacity?.coerceIn(0.15f, 1.0f)
            return if (!isPinned && autoHideTimeout > 0 && end != null && end < start - 0.01f) {
                minOf(start, maxOf(end, 0.72f))
            } else {
                start
            }
        }

        fun putPrefetchedSnapshot(url: String, bytes: ByteArray) {
            if (snapshotCache.size > 8) {
                val oldest = snapshotCache.entries.minByOrNull { it.value.first }?.key
                if (oldest != null) snapshotCache.remove(oldest)
            }
            snapshotCache[url] = monotonicNowMs() to bytes
        }

        fun getFreshPrefetchedSnapshot(url: String?, maxAgeMs: Long = 2_500L): ByteArray? {
            if (url.isNullOrBlank()) return null
            val entry = snapshotCache[url] ?: return null
            return if (monotonicNowMs() - entry.first <= maxAgeMs) entry.second else null
        }

        fun consumePrefetchedSnapshot(url: String?): ByteArray? =
            getFreshPrefetchedSnapshot(url, maxAgeMs = 10_000L)

        /**
         * Coalesces concurrent HTTP snapshot fetches for the same URL across WS prefetch,
         * controller preload, and player UI startup into a single IO request.
         */
        suspend fun fetchOrAwaitSnapshotBytes(
            url: String?,
            isFastFrame: Boolean,
            authToken: String? = null,
            validateJpeg: Boolean = isFastFrame
        ): ByteArray? {
            val cleanUrl = url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            getFreshPrefetchedSnapshot(cleanUrl)?.let { return it }

            var isOwner = false
            val deferred = inflightSnapshots[cleanUrl] ?: run {
                val created = CompletableDeferred<ByteArray?>()
                val raced = inflightSnapshots.putIfAbsent(cleanUrl, created)
                if (raced == null) {
                    isOwner = true
                    created
                } else {
                    raced
                }
            }
            if (!isOwner) {
                return runCatching { deferred.await() }.getOrNull()
            }

            return withContext(Dispatchers.IO) {
                var result: ByteArray? = null
                try {
                    getFreshPrefetchedSnapshot(cleanUrl)?.let { cached ->
                        result = cached
                        return@withContext cached
                    }
                    val reqUrl = if (isFastFrame) {
                        cleanUrl
                    } else {
                        val sep = if (cleanUrl.contains('?')) '&' else '?'
                        "${cleanUrl}${sep}t=${System.currentTimeMillis()}"
                    }
                    val reqBuilder = Request.Builder().url(reqUrl)
                    if (!isFastFrame && !authToken.isNullOrBlank()) {
                        reqBuilder.header("Authorization", "Bearer $authToken")
                    }
                    val client = when {
                        isFastFrame && isNestFastSnapshotUrl(cleanUrl) -> nestFastFrameHttpClient
                        isFastFrame -> fastFrameHttpClient
                        else -> SharedHttpClients.mediaFetch
                    }
                    result = runCatching {
                        client.newCall(reqBuilder.build()).execute().use { resp ->
                            if (!resp.isSuccessful) return@use null
                            val raw = resp.body?.bytes()
                            val valid = if (validateJpeg) isValidJpegBytes(raw) else (raw != null && raw.isNotEmpty())
                            if (valid) {
                                putPrefetchedSnapshot(cleanUrl, raw!!)
                                raw
                            } else null
                        }
                    }.getOrNull()
                    result
                } finally {
                    inflightSnapshots.remove(cleanUrl, deferred)
                    deferred.complete(result)
                }
            }
        }

        fun prefetchedSnapshotCount(): Int = snapshotCache.size

        fun clearPrefetchedSnapshots(): Int {
            val count = snapshotCache.size
            snapshotCache.clear()
            return count
        }

        /**
         * Normalizes go2rtc RTSP URLs for AndroidX Media3 playback.
         *
         * Media3's RtspClient resolves SDP control attributes (`a=control:trackID=0`)
         * relative to `rtsp://.../stream?video` into `.../stream/trackID=0?video`,
         * which go2rtc rejects with `SETUP 400`. Audio muting is enforced via
         * Media3 track selection and player volume instead.
         */
        internal fun formatGo2RtcUrl(rtspUrl: String, muteAudio: Boolean): String {
            return stripGo2RtcQueryIfNeeded(rtspUrl)
        }

        internal fun stripGo2RtcQueryIfNeeded(rtspUrl: String): String {
            val qIdx = rtspUrl.indexOf('?')
            if (qIdx == -1) return rtspUrl
            val beforeQ = rtspUrl.substring(0, qIdx)
            val q = rtspUrl.substring(qIdx + 1)
            if (beforeQ.contains(":8554/") && (q == "video" || q == "audio" || q == "video&audio")) {
                return beforeQ
            }
            return rtspUrl
        }

        internal fun sanitizeRtspUserInfo(url: String): String {
            if (!url.startsWith("rtsp://", ignoreCase = true)) return url
            val withoutScheme = url.substring(7)
            val at = withoutScheme.lastIndexOf('@')
            if (at <= 0) return url

            val userInfo = withoutScheme.substring(0, at)
            val rest = withoutScheme.substring(at + 1)

            val colonIdx = userInfo.indexOf(':')
            val userRaw = if (colonIdx >= 0) userInfo.substring(0, colonIdx) else userInfo
            val passRaw = if (colonIdx >= 0) userInfo.substring(colonIdx + 1) else null

            val userEnc = encodeUserInfoComponent(userRaw)
            val passEnc = passRaw?.let { encodeUserInfoComponent(it) }

            val rebuiltUserInfo = if (passEnc != null) "$userEnc:$passEnc" else userEnc
            return "rtsp://$rebuiltUserInfo@$rest"
        }

        private fun isHexDigit(c: Char): Boolean =
            c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

        internal fun encodeUserInfoComponent(s: String): String {
            val unreserved = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"
            val sb = StringBuilder(s.length * 3)
            var i = 0
            while (i < s.length) {
                val ch = s[i]
                if (ch == '%' && i + 2 < s.length && isHexDigit(s[i + 1]) && isHexDigit(s[i + 2])) {
                    sb.append(s, i, i + 3)
                    i += 3
                    continue
                }
                if (unreserved.indexOf(ch) >= 0) {
                    sb.append(ch)
                } else {
                    val bytes = ch.toString().toByteArray(Charsets.UTF_8)
                    for (b in bytes) {
                        val v = b.toInt() and 0xFF
                        sb.append('%')
                        sb.append("0123456789ABCDEF"[v ushr 4])
                        sb.append("0123456789ABCDEF"[v and 0x0F])
                    }
                }
                i++
            }
            return sb.toString()
        }
    }

    private fun buildRtspEntityId(req: CameraRequest): String {
        req.cameraAlias?.takeIf { it.isNotBlank() }?.let { return "rtsp:alias:$it" }
        val u = Uri.parse(requireNotNull(req.rtspUrl))
        val host = u.host ?: "unknown"
        val port = if (u.port != -1) u.port else 554
        val path = (u.encodedPath ?: "").ifEmpty { "/" }
        return "rtsp:url:$host:$port$path"
    }

    private fun resolveCameraEntity(
        cameraEntityId: String?,
        aliasOrName: String?
    ): EntityItem? {
        val e = savedEntitiesManager.findCameraEntityFast(cameraEntityId, aliasOrName)

        if (e == null && !cameraEntityId.isNullOrBlank() && cameraEntityId.trim().startsWith("camera.", ignoreCase = true)) {
            val trimmedId = cameraEntityId.trim()
            val fromStore = HAStateStore.entitiesById.value[trimmedId]
            return fromStore ?: EntityItem(
                id = trimmedId,
                friendlyName = trimmedId.substringAfter("camera.").replace('_', ' ').replaceFirstChar { it.uppercase() },
                isSaved = false,
                isAvailable = true
            )
        }

        if (e == null) {
            Toast.makeText(context, "Camera not found: ${cameraEntityId ?: aliasOrName ?: "(none)"}", Toast.LENGTH_SHORT).show()
            return null
        }
        return e
    }

    private fun buildCameraSpecWithOverrides(
        entity: EntityItem,
        req: CameraRequest
    ): CameraPipSpec {
        val effectiveMute = req.muteAudio ?: false
        val rtsp = req.rtspUrl?.takeIf { it.isNotBlank() }?.let {
            formatGo2RtcUrl(sanitizeRtspUserInfo(it), effectiveMute)
        }
        val cleanBase = normalizedHaBaseUrl() ?: ""
        val authToken = SecurePrefsManager.getHAToken(context)
        val snapshotEntityId = req.snapshotEntity?.takeIf { it.startsWith("camera.", ignoreCase = true) } ?: entity.id
        val (snapshotUrl, snapshotToken) = buildHaSnapshotUrlAndToken(snapshotEntityId)
        val fallbackMjpeg = if (isGo2RtcNestStream(rtsp)) null else buildHaMjpegUrl(snapshotEntityId)
        val (finalUrl, finalToken) = if (rtsp != null) {
            rtsp to snapshotToken
        } else {
            "${cleanBase}/api/camera_proxy_stream/${entity.id}" to authToken
        }

        val defaultCorner = (entity.lastKnownState["pip_corner"] as? String) ?: "TOP_LEFT"
        val defaultSize = (entity.lastKnownState["pip_size"] as? String) ?: AppPrefs.getDefaultPipSize(context)
        val resolvedSizeKey = AppPrefs.normalizePipSize(req.size)
            ?: AppPrefs.normalizePipSize(defaultSize)
            ?: AppPrefs.getDefaultPipSize(context)
        val defaultTitle = (entity.lastKnownState["show_title"] as? Boolean) ?: false
        val defaultAuto = ((entity.lastKnownState["auto_hide_timeout"] as? Number)?.toInt())
            ?: ((entity.lastKnownState["auto_hide_timeout"] as? String)?.toIntOrNull())
            ?: AppPrefs.getDefaultCameraAutoHideSeconds(context)

        val corner = mapCornerOverride(req.position) ?: defaultCorner
        val (wDp, hDp) = chooseSize(req, defaultSize)
        val autoHide = req.autoHideSec ?: defaultAuto
        val showTitle = req.showTitle ?: defaultTitle

        val cn = entity.customName
        val fn = entity.friendlyName
        val safeTitle = when {
            !req.customTitle.isNullish() -> req.customTitle!!.trim()
            !cn.isNullOrBlank() && !cn.equals("null", true) -> cn
            !fn.isNullOrBlank() && !fn.equals("null", true) -> fn
            else -> "Camera"
        }

        val transport = when (req.rtspTransport?.lowercase()) {
            "udp" -> TransportProtocol.UDP
            "tcp" -> TransportProtocol.TCP
            "auto" -> TransportProtocol.AUTO
            else -> TransportProtocol.TCP
        }

        val latencyStr = req.rtspLatency?.takeIf { it.isNotBlank() } ?: AppPrefs.getRtspLatencyMode(context)
        val latency = when (latencyStr?.lowercase()) {
            "low" -> StreamLatency.LOW_LATENCY
            "high" -> StreamLatency.HIGH_STABILITY
            "balanced" -> StreamLatency.BALANCED
            else -> StreamLatency.BALANCED
        }

        val profile = RtspProfile(
            transport = transport,
            latency = latency,
            useSoftwareDecoder = req.useSoftwareDecoder ?: false,
            muteAudio = req.muteAudio ?: false
        )

        val preferWebRtc = req.preferWebRtc ?: shouldPreferWebRtcByDefault(rtsp)
        val (derivedWebRtc, derivedFastSnap) = if (rtsp != null) {
            deriveFleetdEndpoints(rtsp, preferWebRtc = preferWebRtc)
        } else {
            null to null
        }
        val resolvedWebRtcUrl = req.webrtcUrl?.takeIf { it.isNotBlank() }
            ?: if (preferWebRtc) derivedWebRtc else null

        return applyVisualOptions(
            CameraPipSpec(
                url = finalUrl,
                authToken = finalToken,
                entityId = entity.id,
                title = safeTitle,
                widthDp = wDp,
                heightDp = hDp,
                marginDp = 20,
                showTitle = showTitle,
                cornerPosition = corner,
                autoHideTimeout = autoHide,
                rtspProfile = profile,
                slotKey = req.slot ?: corner,
                autoCloseOnSleep = req.autoCloseOnSleep ?: true,
                snapshotUrl = snapshotUrl,
                fallbackMjpegUrl = fallbackMjpeg,
                isFullscreen = resolvedSizeKey == "fullscreen",
                cid = req.cid,
                actions = req.actions,
                webrtcUrl = resolvedWebRtcUrl,
                fastSnapshotUrl = derivedFastSnap
            ),
            req
        )
    }

    private fun mapCornerOverride(pos: String?): String? = when (pos?.trim()?.lowercase()) {
        null, "" -> null
        "top_left" -> "TOP_LEFT"
        "top_right" -> "TOP_RIGHT"
        "bottom_left" -> "BOTTOM_LEFT"
        "bottom_right" -> "BOTTOM_RIGHT"
        else -> null
    }

    private fun chooseSize(
        req: CameraRequest,
        defaultSize: String,
        isGroup: Boolean = false,
        groupCount: Int = 1,
        layout: String = "grid"
    ): Pair<Int, Int> {
        val density = context.resources.displayMetrics.density
        val screenW = context.resources.displayMetrics.widthPixels
        val screenH = context.resources.displayMetrics.heightPixels

        val resolvedKey = AppPrefs.normalizePipSize(req.size)
            ?: AppPrefs.normalizePipSize(defaultSize)
            ?: AppPrefs.getDefaultPipSize(context)

        if (resolvedKey == "fullscreen" || req.layout.equals("fullscreen", ignoreCase = true)) {
            val wDp = ((screenW / density) * 0.90f).roundToInt().coerceIn(320, 3840)
            val hDp = ((screenH / density) * 0.88f).roundToInt().coerceIn(180, 2160)
            return wDp to hDp
        }

        if (req.sizePxW != null && req.sizePxH != null) {
            val wDp = (req.sizePxW / density).roundToInt().coerceIn(120, 3840)
            val hDp = (req.sizePxH / density).roundToInt().coerceIn(90, 2160)
            return wDp to hDp
        }

        val rawBase = baseDimensionsForSizeKey(resolvedKey)

        val base = when (req.aspectRatio?.trim()?.lowercase()) {
            "4:3", "4/3" -> rawBase.first to (rawBase.first * 3 / 4)
            "1:1", "square" -> rawBase.first to rawBase.first
            else -> rawBase
        }

        val unClamped = if (!isGroup || groupCount <= 1) {
            base
        } else {
            when {
                layout == "side_by_side" || (layout == "auto" && groupCount == 2) -> {
                    (base.first * 2 + 8) to base.second
                }
                layout == "stacked" -> {
                    base.first to (base.second * 2 + 8)
                }
                else -> {
                    if (groupCount <= 2) {
                        (base.first * 2 + 8) to base.second
                    } else {
                        (base.first * 2 + 8) to (base.second * 2 + 8)
                    }
                }
            }
        }

        val maxW = ((screenW * 0.92f) / density).roundToInt().coerceAtLeast(160)
        val maxH = ((screenH * 0.88f) / density).roundToInt().coerceAtLeast(90)
        val scale = minOf(
            1.0f,
            maxW.toFloat() / unClamped.first.coerceAtLeast(1),
            maxH.toFloat() / unClamped.second.coerceAtLeast(1)
        )
        return if (scale < 1.0f) {
            (unClamped.first * scale).roundToInt().coerceAtLeast(120) to
                (unClamped.second * scale).roundToInt().coerceAtLeast(90)
        } else {
            unClamped
        }
    }
}
