package dev.trooped.tvquickbars.ha.ws.handlers

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import dev.trooped.tvquickbars.BuildConfig
import dev.trooped.tvquickbars.background.BackgroundHaConnectionManager
import dev.trooped.tvquickbars.ha.ws.HaClientBridge
import dev.trooped.tvquickbars.ha.ws.TargetMatcher
import dev.trooped.tvquickbars.ha.ws.WsHandler
import dev.trooped.tvquickbars.persistence.AppPrefs
import dev.trooped.tvquickbars.utils.AppUpdateManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Handles remote management events from Home Assistant:
 * - `quickbars.config`: updates DND, quiet hours, default camera auto-hide, max PiP slots,
 *   RTSP latency mode, auto-dock, opacity, telemetry interval, device alias, or triggers OTA updates (`ota_update: true`).
 * - `quickbars.update`: triggers an immediate GitHub Release OTA check & APK install prompt on the TV.
 * - `quickbars.ping`: immediately emits `quickbars.telemetry` for live HA dashboard/watchdog checks.
 * - `quickbars.diagnostics`: emits `quickbars.diagnostics_result` with active codecs, slots, RAM, and errors.
 * - `quickbars.focus`: dismisses, expands, or cycles active PiP overlays remotely.
 */
class QuickBarsConfigHandler : WsHandler {
    private val TAG = "QuickBarsConfig"

    override fun canHandle(event: JSONObject): Boolean {
        val type = event.optString("event_type")
        return type == "quickbars.config" ||
            type == "quickbars.update" ||
            type == "quickbars.ping" ||
            type == "quickbars.diagnostics" ||
            type == "quickbars.focus"
    }

    override fun handle(event: JSONObject, ctx: HaClientBridge) {
        val context = ctx.getContext() ?: return
        val type = event.optString("event_type")
        val data = event.optJSONObject("data") ?: JSONObject()

        if (!TargetMatcher.matches(context, data)) {
            return
        }

        if (type == "quickbars.update") {
            triggerRemoteOtaUpdate(
                ctx = context.applicationContext,
                force = data.optBoolean("force", false) || data.optBoolean("force_ota", false),
                explicitUrl = data.optString("apk_url", "").trim().takeIf { it.isNotEmpty() },
                explicitTag = data.optString("version", "").trim().takeIf { it.isNotEmpty() }
            )
            return
        }

        if (type == "quickbars.ping") {
            BackgroundHaConnectionManager.publishTelemetryNow(context, trigger = "ping")
            return
        }

        if (type == "quickbars.diagnostics") {
            BackgroundHaConnectionManager.publishDiagnosticsNow(context)
            return
        }

        if (type == "quickbars.focus") {
            val action = data.optString("action", "dismiss").trim()
            if (action.isNotEmpty()) {
                BackgroundHaConnectionManager.handleRemoteFocus(action)
            }
            return
        }

        var changed = false
        if (data.has("dnd")) {
            AppPrefs.setDndEnabled(context, data.optBoolean("dnd", false))
            changed = true
        }
        if (data.has("auto_dock")) {
            AppPrefs.setAutoDockEnabled(context, data.optBoolean("auto_dock", true))
            changed = true
        }
        if (data.has("default_auto_hide")) {
            AppPrefs.setDefaultCameraAutoHideSeconds(context, data.optInt("default_auto_hide", 30))
            changed = true
        }
        if (data.has("pip_max_slots")) {
            AppPrefs.setPipMaxSlots(context, data.optInt("pip_max_slots", 4))
            changed = true
        }
        if (data.has("quiet_hours_enabled") || data.has("quiet_hours_start") || data.has("quiet_hours_end")) {
            val enabled = if (data.has("quiet_hours_enabled")) {
                data.optBoolean("quiet_hours_enabled")
            } else {
                AppPrefs.isQuietHoursEnabled(context)
            }
            val start = if (data.has("quiet_hours_start")) {
                data.optInt("quiet_hours_start")
            } else {
                AppPrefs.getQuietHoursStartHour(context)
            }
            val end = if (data.has("quiet_hours_end")) {
                data.optInt("quiet_hours_end")
            } else {
                AppPrefs.getQuietHoursEndHour(context)
            }
            AppPrefs.setQuietHoursConfig(context, enabled, start, end)
            changed = true
        }
        if (data.has("telemetry_interval")) {
            AppPrefs.setTelemetryIntervalSec(context, data.optInt("telemetry_interval", 60))
            changed = true
        }
        if (data.has("rtsp_latency")) {
            val lat = data.optString("rtsp_latency", "").trim()
            AppPrefs.setRtspLatencyMode(context, lat.takeIf { it.isNotEmpty() })
            changed = true
        }
        if (data.has("device_alias")) {
            val alias = data.optString("device_alias", "").trim()
            AppPrefs.setHaDeviceAlias(context, alias.takeIf { it.isNotEmpty() })
            TargetMatcher.invalidateCache()
            changed = true
        }
        val rawOpacity = normalizeOpacity(data)
        if (!rawOpacity.isNaN()) {
            val norm = (if (rawOpacity > 1.0) rawOpacity / 100.0 else rawOpacity).coerceIn(0.15, 1.0).toFloat()
            AppPrefs.setDefaultPipOpacity(context, norm)
            BackgroundHaConnectionManager.applyLiveOpacityToActivePips(norm)
            changed = true
        }
        val normSize = normalizeSizeConfig(data)
        if (normSize != null) {
            AppPrefs.setDefaultPipSize(context, normSize)
            BackgroundHaConnectionManager.applyLiveSizeToActivePips(normSize)
            changed = true
        }
        var shouldDismissActivePips = false
        if (data.has("pip_paused")) {
            val paused = data.optBoolean("pip_paused", false)
            AppPrefs.setPipPaused(context, paused)
            if (paused) shouldDismissActivePips = true
            changed = true
        } else if (data.has("pip_enabled")) {
            val enabled = data.optBoolean("pip_enabled", true)
            AppPrefs.setPipPaused(context, !enabled)
            if (!enabled) shouldDismissActivePips = true
            changed = true
        }
        if (data.has("sleep_until_epoch_sec") && !data.isNull("sleep_until_epoch_sec")) {
            val epochSec = data.optLong("sleep_until_epoch_sec", 0L)
            val untilMs = if (epochSec > 0L) epochSec * 1000L else 0L
            AppPrefs.setPipSleepUntilEpochMs(context, untilMs)
            if (untilMs > System.currentTimeMillis()) shouldDismissActivePips = true
            changed = true
        } else if (data.has("sleep_seconds") && !data.isNull("sleep_seconds")) {
            val secs = data.optInt("sleep_seconds", 0)
            AppPrefs.setPipSleepSeconds(context, secs)
            if (secs > 0) shouldDismissActivePips = true
            changed = true
        } else if (data.has("sleep_minutes") && !data.isNull("sleep_minutes")) {
            val mins = data.optInt("sleep_minutes", 0)
            AppPrefs.setPipSleepSeconds(context, mins * 60)
            if (mins > 0) shouldDismissActivePips = true
            changed = true
        }
        if (shouldDismissActivePips && AppPrefs.isPipSleepingOrPaused(context)) {
            BackgroundHaConnectionManager.handleRemoteFocus("close_all")
        }

        if (changed) {
            Log.i(TAG, "Applied remote config update from HA: $data")
            BackgroundHaConnectionManager.publishTelemetryNow(context, trigger = "config")
        }

        if (data.optBoolean("ota_update", false)) {
            triggerRemoteOtaUpdate(
                ctx = context.applicationContext,
                force = data.optBoolean("force_ota", false),
                explicitUrl = data.optString("apk_url", "").trim().takeIf { it.isNotEmpty() },
                explicitTag = data.optString("version", "").trim().takeIf { it.isNotEmpty() }
            )
        }
    }

    private fun triggerRemoteOtaUpdate(
        ctx: Context,
        force: Boolean,
        explicitUrl: String?,
        explicitTag: String?
    ) {
        if (!otaInFlight.compareAndSet(false, true)) {
            Log.i(TAG, "Remote OTA check already in flight; ignoring duplicate event")
            return
        }
        otaScope.launch {
            try {
                val apkUrl: String
                val tagName: String
                if (explicitUrl != null) {
                    apkUrl = explicitUrl
                    tagName = explicitTag ?: "latest"
                } else {
                    val rel = AppUpdateManager.fetchLatestGitHubRelease()
                    if (rel == null || rel.apkUrl.isNullOrBlank()) {
                        Log.w(TAG, "Remote OTA aborted: could not resolve latest GitHub release APK")
                        return@launch
                    }
                    if (!force && AppUpdateManager.compareSemVer(rel.versionName, BuildConfig.VERSION_NAME) <= 0) {
                        Log.i(TAG, "Remote OTA skipped: already running v${BuildConfig.VERSION_NAME} (latest ${rel.tagName})")
                        return@launch
                    }
                    apkUrl = rel.apkUrl
                    tagName = rel.tagName
                }

                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(ctx, "kjm Quickbars: Downloading $tagName…", Toast.LENGTH_SHORT).show()
                }
                val file = AppUpdateManager.downloadAndLaunchInstall(ctx, apkUrl, tagName)
                if (file == null) {
                    Log.w(TAG, "Remote OTA APK download failed for $tagName")
                    Handler(Looper.getMainLooper()).post {
                        Toast.makeText(ctx, "kjm Quickbars: Update download failed", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Remote OTA failed: ${t.message}", t)
            } finally {
                otaInFlight.set(false)
            }
        }
    }

    internal companion object {
        private val otaScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val otaInFlight = AtomicBoolean(false)

        fun normalizeOpacity(data: JSONObject): Double {
            return when {
                data.has("default_opacity") -> data.optDouble("default_opacity", Double.NaN)
                data.has("opacity") -> data.optDouble("opacity", Double.NaN)
                else -> Double.NaN
            }
        }

        fun normalizeSizeConfig(data: JSONObject): String? {
            for (key in listOf("default_size", "pip_size", "size")) {
                if (!data.has(key) || data.isNull(key)) continue
                AppPrefs.normalizePipSize(data.optString(key, ""))?.let { return it }
            }
            return null
        }
    }
}
