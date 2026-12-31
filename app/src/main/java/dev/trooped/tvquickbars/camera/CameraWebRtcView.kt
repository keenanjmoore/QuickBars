package dev.trooped.tvquickbars.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.TextureView
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.trooped.tvquickbars.utils.SharedHttpClients
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.EglRenderer
import org.webrtc.GlRectDrawer
import org.webrtc.IceCandidate
import org.webrtc.Logging
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpCapabilities
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.VideoTrack
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response

/**
 * Shared process-wide WebRTC EGL context, PeerConnectionFactory, WHEP HTTP client,
 * and serialized native teardown executor so per-PiP WebRTC teardown never blocks the UI thread.
 */
internal object WebRtcEngine {
    private const val TAG = "WebRtcEngine"

    @Volatile
    private var initialized = false
    private val initLock = Any()

    lateinit var eglBase: EglBase
        private set

    lateinit var factory: PeerConnectionFactory
        private set

    val releaseExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "QuickBars-WebRTC-Release").apply { isDaemon = true }
    }

    val signalingExecutor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "QuickBars-WebRTC-Sig").apply { isDaemon = true }
    }

    val signalingDispatcher = signalingExecutor.asCoroutineDispatcher()

    fun eglBaseOrNull(): EglBase? = if (initialized) eglBase else null

    val whepHttpClient by lazy {
        SharedHttpClients.base.newBuilder()
            .connectTimeout(1500, TimeUnit.MILLISECONDS)
            .readTimeout(13000, TimeUnit.MILLISECONDS)
            .callTimeout(14500, TimeUnit.MILLISECONDS)
            .build()
    }

    fun prewarmAsync(context: Context) {
        if (initialized) return
        val appCtx = context.applicationContext
        releaseExecutor.execute {
            runCatching { ensureInitialized(appCtx) }
                .onFailure { Log.w(TAG, "Background WebRTC prewarm failed: ${it.message}") }
        }
    }

    fun ensureInitialized(context: Context): Pair<EglBase, PeerConnectionFactory> {
        if (!initialized) {
            synchronized(initLock) {
                if (!initialized) {
                    val appCtx = context.applicationContext
                    PeerConnectionFactory.initialize(
                        PeerConnectionFactory.InitializationOptions.builder(appCtx)
                            .setEnableInternalTracer(false)
                            .createInitializationOptions()
                    )
                    runCatching { Logging.enableLogToDebugOutput(Logging.Severity.LS_WARNING) }
                    val egl = EglBase.create()
                    val decoderFactory = DefaultVideoDecoderFactory(egl.eglBaseContext)
                    val encoderFactory = DefaultVideoEncoderFactory(egl.eglBaseContext, false, true)
                    factory = PeerConnectionFactory.builder()
                        .setVideoDecoderFactory(decoderFactory)
                        .setVideoEncoderFactory(encoderFactory)
                        .createPeerConnectionFactory()
                    eglBase = egl
                    initialized = true
                    Log.i(TAG, "Initialized shared WebRTC EglBase + hardware PeerConnectionFactory")
                }
            }
        }
        return eglBase to factory
    }
}

/**
 * Lightweight TextureView + EglRenderer + VideoSink suitable for rounded/fading WindowManager overlays.
 */
internal class WebRtcTextureView(
    context: Context,
    private val requiredStableFrames: Int = 1
) :
    TextureView(context),
    TextureView.SurfaceTextureListener,
    VideoSink {

    private val eglRenderer = EglRenderer("QuickBarsWebRtc-${System.identityHashCode(this)}")
    private val mainHandler = Handler(Looper.getMainLooper())
    private val rendererInitialized = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private val rendererReleaseQueued = AtomicBoolean(false)
    private val firstFrameReported = AtomicBoolean(false)
    private val frameStateLock = Any()
    private val surfaceLock = Any()

    private var eglReleased = false
    private var pendingReleaseSurface: SurfaceTexture? = null
    private var stableFrames = 0

    @Volatile
    private var lastW = 0

    @Volatile
    private var lastH = 0

    @Volatile
    var onFirstFrameRendered: (() -> Unit)? = null

    @Volatile
    var onVideoSizeChanged: ((Int, Int) -> Unit)? = null

    init {
        isOpaque = false
        surfaceTextureListener = this
    }

    fun markDetaching() {
        released.set(true)
        onFirstFrameRendered = null
        onVideoSizeChanged = null
    }

    fun attach(eglContext: EglBase.Context) {
        if (released.get()) return
        if (rendererInitialized.compareAndSet(false, true)) {
            eglRenderer.init(eglContext, EglBase.CONFIG_PLAIN, GlRectDrawer())
            synchronized(surfaceLock) {
                if (!released.get() && !eglReleased && isAvailable) {
                    surfaceTexture?.let { st ->
                        eglRenderer.createEglSurface(st)
                    }
                }
            }
        }
    }

    override fun onFrame(frame: VideoFrame?) {
        if (frame == null || released.get() || !rendererInitialized.get()) return
        eglRenderer.onFrame(frame)
        val w = frame.rotatedWidth
        val h = frame.rotatedHeight
        var reportSize = false
        var shouldReportFirst = false
        synchronized(frameStateLock) {
            if (w > 0 && h > 0 && (w != lastW || h != lastH)) {
                lastW = w
                lastH = h
                stableFrames = 1
                reportSize = true
            } else {
                stableFrames += 1
            }
            if (stableFrames >= requiredStableFrames.coerceAtLeast(1)) {
                shouldReportFirst = firstFrameReported.compareAndSet(false, true)
            }
        }
        if (reportSize) {
            mainHandler.post { onVideoSizeChanged?.invoke(w, h) }
        }
        if (shouldReportFirst) {
            mainHandler.post { onFirstFrameRendered?.invoke() }
        }
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        synchronized(surfaceLock) {
            if (!released.get() && rendererInitialized.get() && !eglReleased) {
                eglRenderer.createEglSurface(surface)
            }
        }
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        synchronized(surfaceLock) {
            if (!rendererInitialized.get() || eglReleased) {
                return true
            }
            pendingReleaseSurface = surface
        }
        runCatching { eglRenderer.releaseEglSurface {} }
        return false
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit

    fun releaseRendererAsync(executor: Executor = WebRtcEngine.releaseExecutor) {
        markDetaching()
        if (!rendererReleaseQueued.compareAndSet(false, true)) return
        executor.execute {
            if (rendererInitialized.get()) {
                val latch = CountDownLatch(1)
                runCatching {
                    eglRenderer.releaseEglSurface { latch.countDown() }
                    latch.await(300L, TimeUnit.MILLISECONDS)
                }
                runCatching { eglRenderer.release() }
            }
            val surfaceToRelease = synchronized(surfaceLock) {
                eglReleased = true
                val s = pendingReleaseSurface
                pendingReleaseSurface = null
                s
            }
            if (surfaceToRelease != null) {
                runCatching { surfaceToRelease.release() }
            }
            mainHandler.post { surfaceTextureListener = null }
        }
    }
}

private data class WhepHttpResult(
    val statusCode: Int,
    val answerSdp: String?,
    val error: String?
)

private class VideoTrackRef {
    var track: VideoTrack? = null
}

/**
 * Thread-safe lifecycle gate pairing PeerConnection creation, active JNI calls, and async
 * native disposal so concurrent overlay eviction never dereferences a disposed native handle.
 */
internal class SafePeerConnectionHandle<T>(
    private val closeAndDispose: (T) -> Unit
) {
    private val lock = Any()
    private var instance: T? = null
    @Volatile private var disposed = false

    val isDisposed: Boolean
        get() = disposed

    fun attachOrRelease(created: T, executor: Executor): Boolean {
        val alreadyDisposed = synchronized(lock) {
            if (disposed) {
                true
            } else {
                instance = created
                false
            }
        }
        if (alreadyDisposed) {
            executor.execute {
                synchronized(lock) {
                    closeAndDispose(created)
                }
            }
            return false
        }
        return true
    }

    fun <R> withActive(block: (T) -> R): R? {
        synchronized(lock) {
            val cur = instance
            if (disposed || cur == null) return null
            return block(cur)
        }
    }

    fun releaseAsync(executor: Executor) {
        val target = synchronized(lock) {
            if (disposed) return
            disposed = true
            val cur = instance
            instance = null
            cur
        } ?: return
        executor.execute {
            synchronized(lock) {
                closeAndDispose(target)
            }
        }
    }
}

/**
 * Direct native WebRTC (org.webrtc) WHEP PiP player talking to `kjm_quickbars_fleetd` `/api/v1/webrtc?src=<stream>`.
 * Shows a `<2ms` cached JPEG snapshot first, gathers LAN host ICE candidates without STUN,
 * and falls back seamlessly to RTSP or MJPEG when signaling/ICE fails.
 */
@Composable
internal fun CameraWebRtcView(
    webrtcUrl: String,
    rtspFallbackUrl: String,
    config: RtspProfile,
    snapshotUrl: String? = null,
    fastSnapshotUrl: String? = null,
    authToken: String? = null,
    showLiveBadge: Boolean = true,
    aspectRatio: String = "auto",
    targetPxW: Int = 560,
    targetPxH: Int = 316,
    openedAtElapsedMs: Long = SystemClock.elapsedRealtime(),
    canFallbackToMjpeg: Boolean = false,
    onFallback: (immediateMjpeg: Boolean) -> Unit = {},
    onCodecActive: (String?) -> Unit = {},
    onSnapshotReady: () -> Unit = {},
    onFirstFrameMs: (Long) -> Unit = {},
    onPlaybackError: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val tag = "CameraWebRtcView"

    var activeWebrtcUrl by remember(webrtcUrl) { mutableStateOf(webrtcUrl) }
    var triedH264WebRtcRetry by remember(webrtcUrl) { mutableStateOf(false) }
    var forceUdpForHevc by remember(webrtcUrl) { mutableStateOf(false) }
    val attemptKey = "$activeWebrtcUrl|udpOnly=$forceUdpForHevc"

    var isFirstFrameRendered by remember(attemptKey) { mutableStateOf(false) }
    var negotiatedCodec by remember(attemptKey) { mutableStateOf("webrtc:h264") }
    var selectedTransport by remember(attemptKey) { mutableStateOf("udp") }
    var snapshotBmp by remember(fastSnapshotUrl, snapshotUrl) { mutableStateOf<Bitmap?>(null) }
    var videoW by remember(attemptKey) { mutableStateOf(0) }
    var videoH by remember(attemptKey) { mutableStateOf(0) }

    val latestOnFallback by rememberUpdatedState(onFallback)
    val latestOnCodecActive by rememberUpdatedState(onCodecActive)
    val latestOnSnapshotReady by rememberUpdatedState(onSnapshotReady)
    val latestOnFirstFrame by rememberUpdatedState(onFirstFrameMs)
    val latestOnError by rememberUpdatedState(onPlaybackError)

    val isNestStream = remember(activeWebrtcUrl, rtspFallbackUrl) {
        activeWebrtcUrl.contains("nest_", ignoreCase = true) ||
            rtspFallbackUrl.contains("/nest_", ignoreCase = true)
    }

    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val textureView = remember(attemptKey) {
        val settleFrames = if (preferH265ForUrl(activeWebrtcUrl)) 4 else 1
        WebRtcTextureView(context, requiredStableFrames = settleFrames)
    }
    val trackLock = remember(attemptKey, config.muteAudio) { Any() }
    val attachedVideoTrackRef = remember(attemptKey, config.muteAudio) { VideoTrackRef() }
    val fallbackTriggered = remember(attemptKey, config.muteAudio) { AtomicBoolean(false) }
    val disposed = remember(attemptKey, config.muteAudio) { AtomicBoolean(false) }

    fun triggerFallback(immediateMjpeg: Boolean, reason: String) {
        mainHandler.post {
            if (disposed.get()) return@post
            if (fallbackTriggered.compareAndSet(false, true)) {
                if (!immediateMjpeg && preferH265ForUrl(activeWebrtcUrl) && !forceUdpForHevc && selectedTransport == "tcp") {
                    Log.w(tag, "RETRY_WEBRTC_HEVC_UDP url=$activeWebrtcUrl reason=$reason")
                    forceUdpForHevc = true
                    return@post
                }
                if (!triedH264WebRtcRetry && !immediateMjpeg) {
                    val h264Retry = mapWebRtcUrlToH264Retry(activeWebrtcUrl)
                    if (h264Retry != null) {
                        Log.w(tag, "RETRY_WEBRTC_H264 from=$activeWebrtcUrl to=$h264Retry reason=$reason")
                        triedH264WebRtcRetry = true
                        activeWebrtcUrl = h264Retry
                        return@post
                    }
                }
                Log.w(tag, "FALLBACK url=$activeWebrtcUrl immediateMjpeg=$immediateMjpeg reason=$reason")
                latestOnError(reason)
                latestOnFallback(immediateMjpeg)
            }
        }
    }

    // Load <2ms sidecar RAM snapshot first (falling back to HA camera_proxy if unavailable)
    LaunchedEffect(fastSnapshotUrl, snapshotUrl, authToken, targetPxW, targetPxH) {
        val decoded = loadFastOrHaSnapshotBitmap(
            fastSnapshotUrl = fastSnapshotUrl,
            snapshotUrl = snapshotUrl,
            authToken = authToken,
            targetPxW = targetPxW,
            targetPxH = targetPxH
        )
        if (decoded != null) {
            val prev = snapshotBmp
            snapshotBmp = decoded
            if (prev != null && prev !== decoded && !prev.isRecycled) {
                runCatching { prev.recycle() }
            }
            latestOnSnapshotReady()
        }
    }

    DisposableEffect(fastSnapshotUrl, snapshotUrl) {
        onDispose {
            val bmp = snapshotBmp
            snapshotBmp = null
            if (bmp != null && !bmp.isRecycled) {
                runCatching { bmp.recycle() }
            }
        }
    }

    // Transient ducking audio focus ONLY when audio is explicitly unmuted so HDMI Atmos passthrough stays untouched.
    DisposableEffect(webrtcUrl, config.muteAudio) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        var focusReq: AudioFocusRequest? = null
        if (!config.muteAudio && am != null) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .build()
            focusReq = req
            runCatching { am.requestAudioFocus(req) }
        }
        onDispose {
            focusReq?.let { r -> runCatching { am?.abandonAudioFocusRequest(r) } }
        }
    }

    // Wire TextureView callbacks (ordered off-UI EGL/Surface release happens via WebRtcEngine.releaseExecutor)
    DisposableEffect(attemptKey) {
        textureView.onVideoSizeChanged = { w, h ->
            videoW = w
            videoH = h
        }
        textureView.onFirstFrameRendered = {
            if (!isFirstFrameRendered) {
                isFirstFrameRendered = true
                latestOnCodecActive(negotiatedCodec)
                val ttff = (SystemClock.elapsedRealtime() - openedAtElapsedMs).coerceAtLeast(1L)
                latestOnFirstFrame(ttff)
                Log.i(tag, "WEBRTC_FIRST_FRAME url=$activeWebrtcUrl codec=$negotiatedCodec transport=$selectedTransport size=${videoW}x${videoH} ttffMs=$ttff")
            }
        }

        onDispose {
            textureView.onFirstFrameRendered = null
            textureView.onVideoSizeChanged = null
        }
    }

    val pcHandle = remember(attemptKey, config.muteAudio) {
        SafePeerConnectionHandle<PeerConnection> { pc ->
            runCatching { pc.close() }
            runCatching { pc.dispose() }
        }
    }

    // Registered BEFORE LaunchedEffect so LIFO teardown cancels coroutines before native disposal.
    DisposableEffect(attemptKey, config.muteAudio) {
        onDispose {
            disposed.set(true)
            textureView.markDetaching()
            val vt = synchronized(trackLock) {
                val cur = attachedVideoTrackRef.track
                attachedVideoTrackRef.track = null
                cur
            }
            if (vt != null) {
                runCatching { vt.removeSink(textureView) }
            }
            pcHandle.releaseAsync(WebRtcEngine.releaseExecutor)
            textureView.releaseRendererAsync(WebRtcEngine.releaseExecutor)
        }
    }

    LaunchedEffect(attemptKey, config.muteAudio) {
        if (disposed.get() || pcHandle.isDisposed) return@LaunchedEffect

        val initPair = withContext(WebRtcEngine.signalingDispatcher) {
            runCatching { WebRtcEngine.ensureInitialized(context) }
                .onFailure { Log.e(tag, "WebRTC init failed: ${it.message}", it) }
                .getOrNull()
        }
        val eglBase = initPair?.first
        val factory = initPair?.second
        if (disposed.get() || pcHandle.isDisposed) return@LaunchedEffect
        if (eglBase == null || factory == null) {
            triggerFallback(immediateMjpeg = false, reason = "WEBRTC_INIT_ERROR")
            return@LaunchedEffect
        }
        textureView.attach(eglBase.eglBaseContext)

        fun attachTrackIfVideo(track: MediaStreamTrack?) {
            if (disposed.get() || pcHandle.isDisposed) return
            val vt = track as? VideoTrack ?: return
            synchronized(trackLock) {
                if (disposed.get() || pcHandle.isDisposed) return
                val prev = attachedVideoTrackRef.track
                if (prev === vt) return
                if (prev != null) {
                    runCatching { prev.removeSink(textureView) }
                }
                attachedVideoTrackRef.track = vt
                runCatching {
                    vt.setEnabled(true)
                    vt.addSink(textureView)
                }
            }
        }

        val preferH265 = preferH265ForUrl(activeWebrtcUrl)
        val wantIceTcp = preferH265 && !forceUdpForHevc

        val parsedResult = withContext(WebRtcEngine.signalingDispatcher) {
            val iceComplete = CompletableDeferred<Unit>()
            val lanUdpReady = CompletableDeferred<Unit>()
            val lanTcpReady = CompletableDeferred<Unit>()

            val rtcConfig = PeerConnection.RTCConfiguration(emptyList()).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
            }

            val pc = factory.createPeerConnection(
                rtcConfig,
                object : PeerConnection.Observer {
                    override fun onSignalingChange(newState: PeerConnection.SignalingState?) = Unit

                    override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
                        if (disposed.get() || pcHandle.isDisposed) return
                        if (newState == PeerConnection.IceConnectionState.FAILED) {
                            triggerFallback(immediateMjpeg = false, reason = "ICE_FAILED")
                        } else if (newState == PeerConnection.IceConnectionState.CLOSED && !isFirstFrameRendered) {
                            triggerFallback(immediateMjpeg = false, reason = "ICE_CLOSED")
                        }
                    }

                    override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit

                    override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState?) {
                        if (newState == PeerConnection.IceGatheringState.COMPLETE) {
                            iceComplete.complete(Unit)
                        }
                    }

                    override fun onIceCandidate(candidate: IceCandidate?) {
                        if (candidate != null) {
                            val candLine = "a=" + candidate.sdp.removePrefix("a=")
                            if (isLanIpv4CandidateLine(candLine, "udp")) {
                                lanUdpReady.complete(Unit)
                            }
                            if (isLanIpv4CandidateLine(candLine, "tcp")) {
                                lanTcpReady.complete(Unit)
                            }
                        }
                    }

                    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit

                    override fun onAddStream(stream: MediaStream?) {
                        stream?.videoTracks?.firstOrNull()?.let { attachTrackIfVideo(it) }
                    }

                    override fun onRemoveStream(stream: MediaStream?) = Unit

                    override fun onDataChannel(dataChannel: DataChannel?) = Unit

                    override fun onRenegotiationNeeded() = Unit

                    override fun onTrack(transceiver: RtpTransceiver?) {
                        attachTrackIfVideo(transceiver?.receiver?.track())
                    }
                }
            )

            if (pc == null) {
                triggerFallback(immediateMjpeg = false, reason = "PEER_CONNECTION_NULL")
                return@withContext null
            }
            if (!pcHandle.attachOrRelease(pc, WebRtcEngine.releaseExecutor)) {
                return@withContext null
            }

            val recvOnly = RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
            val videoTransceiver = pcHandle.withActive { curPc ->
                val vTx = curPc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO, recvOnly)
                applyHardwareCodecPreferences(factory, vTx, preferH265 = preferH265)
                if (!config.muteAudio) {
                    curPc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO, recvOnly)
                }
                vTx
            } ?: return@withContext null
            attachTrackIfVideo(videoTransceiver?.receiver?.track())

            val offer = createOfferSuspend(pcHandle)
            if (disposed.get() || pcHandle.isDisposed) return@withContext null
            if (offer == null) {
                triggerFallback(immediateMjpeg = false, reason = "CREATE_OFFER_FAILED")
                return@withContext null
            }

            val setLocalErr = setLocalDescriptionSuspend(pcHandle, offer)
            if (disposed.get() || pcHandle.isDisposed) return@withContext null
            if (setLocalErr != null) {
                triggerFallback(immediateMjpeg = false, reason = "SET_LOCAL_SDP: $setLocalErr")
                return@withContext null
            }

            if (wantIceTcp) {
                withTimeoutOrNull(380L) {
                    lanTcpReady.await()
                }
            } else {
                withTimeoutOrNull(120L) {
                    lanUdpReady.await()
                }
            }

            if (disposed.get() || pcHandle.isDisposed) return@withContext null
            val localOfferSdp = pcHandle.withActive { it.localDescription?.description ?: offer.description }
                ?: return@withContext null
            val whepResp = postWhepOffer(activeWebrtcUrl, localOfferSdp, disposed)
            if (disposed.get() || pcHandle.isDisposed) return@withContext null
            if (whepResp.answerSdp.isNullOrBlank()) {
                val isClientOrGatewayErr = whepResp.statusCode in 400..499 || whepResp.statusCode == 502
                val hasRtspFallback = rtspFallbackUrl.startsWith("rtsp://", ignoreCase = true)
                val fastMjpeg = isNestStream && !hasRtspFallback && canFallbackToMjpeg && isClientOrGatewayErr
                triggerFallback(
                    immediateMjpeg = fastMjpeg,
                    reason = whepResp.error ?: "WHEP HTTP ${whepResp.statusCode}"
                )
                return@withContext null
            }
            if (wantIceTcp) {
                preferTcpCandidatesIfAvailable(localOfferSdp, whepResp.answerSdp)
            } else {
                whepResp.answerSdp to "udp"
            }
        } ?: return@LaunchedEffect

        val parsedAnswer = parsedResult.first
        selectedTransport = parsedResult.second

        if (disposed.get() || pcHandle.isDisposed) return@LaunchedEffect
        negotiatedCodec = parseNegotiatedVideoCodecFromSdp(parsedAnswer)
        if (isFirstFrameRendered) {
            latestOnCodecActive(negotiatedCodec)
        }

        val setRemoteErr = withContext(WebRtcEngine.signalingDispatcher) {
            setRemoteDescriptionSuspend(
                pcHandle,
                SessionDescription(SessionDescription.Type.ANSWER, parsedAnswer)
            )
        }
        if (disposed.get() || pcHandle.isDisposed) return@LaunchedEffect
        if (setRemoteErr != null) {
            Log.w(
                tag,
                "SET_REMOTE_SDP failed ($setRemoteErr) len=${parsedAnswer.length} endsCrlf=${parsedAnswer.endsWith("\r\n")} head=${parsedAnswer.take(160).replace("\r\n", "|")}"
            )
            triggerFallback(immediateMjpeg = false, reason = "SET_REMOTE_SDP: $setRemoteErr")
            return@LaunchedEffect
        }

        // Watchdog for first rendered frame
        val watchdogMs = if (isNestStream) 12500L else 5500L
        delay(watchdogMs)
        if (!isFirstFrameRendered && !disposed.get() && !pcHandle.isDisposed) {
            triggerFallback(immediateMjpeg = false, reason = "FIRST_FRAME_TIMEOUT_${watchdogMs}MS")
        }
    }

    val snapshotAlpha by animateFloatAsState(
        targetValue = if (!isFirstFrameRendered && snapshotBmp != null) 1f else 0f,
        animationSpec = tween(180),
        label = "webrtcSnapshotFade"
    )

    val surfaceMod = if (aspectRatio == "auto" && videoW > 0 && videoH > 0) {
        val vr = videoW.toFloat() / videoH.toFloat()
        val wr = targetPxW.toFloat() / targetPxH.coerceAtLeast(1).toFloat()
        if (kotlin.math.abs(vr - wr) > 0.08f) Modifier.aspectRatio(vr) else Modifier.fillMaxSize()
    } else {
        Modifier.fillMaxSize()
    }

    Box(modifier = modifier.background(Color.Black), contentAlignment = Alignment.Center) {
        key(attemptKey) {
            AndroidView(
                factory = {
                    textureView.apply {
                        WebRtcEngine.eglBaseOrNull()?.let { attach(it.eglBaseContext) }
                    }
                },
                onRelease = { view ->
                    view.releaseRendererAsync(WebRtcEngine.releaseExecutor)
                },
                modifier = surfaceMod
            )
        }

        if (snapshotBmp != null && snapshotAlpha > 0.01f) {
            Image(
                bitmap = snapshotBmp!!.asImageBitmap(),
                contentDescription = null,
                modifier = surfaceMod.alpha(snapshotAlpha),
                contentScale = androidx.compose.ui.layout.ContentScale.Crop
            )
        } else if (!isFirstFrameRendered && snapshotBmp == null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .align(Alignment.Center)
                    .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = Color(0xFF38BDF8)
                )
                Text(
                    text = "Connecting…",
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White.copy(alpha = 0.9f)
                )
            }
        }

        if (showLiveBadge && isFirstFrameRendered) {
            PipLiveBadge(
                label = "LIVE",
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
            )
        }
    }
}

private suspend fun createOfferSuspend(pcHandle: SafePeerConnectionHandle<PeerConnection>): SessionDescription? =
    suspendCancellableCoroutine { cont ->
        val started = pcHandle.withActive { pc ->
            pc.createOffer(
                object : SdpObserver {
                    override fun onCreateSuccess(sdp: SessionDescription?) {
                        if (cont.isActive) cont.resume(sdp)
                    }

                    override fun onSetSuccess() = Unit

                    override fun onCreateFailure(error: String?) {
                        if (cont.isActive) cont.resume(null)
                    }

                    override fun onSetFailure(error: String?) = Unit
                },
                MediaConstraints()
            )
        }
        if (started == null && cont.isActive) {
            cont.resume(null)
        }
    }

private suspend fun setLocalDescriptionSuspend(
    pcHandle: SafePeerConnectionHandle<PeerConnection>,
    sdp: SessionDescription
): String? =
    suspendCancellableCoroutine { cont ->
        val started = pcHandle.withActive { pc ->
            pc.setLocalDescription(
                object : SdpObserver {
                    override fun onCreateSuccess(sdp: SessionDescription?) = Unit

                    override fun onSetSuccess() {
                        if (cont.isActive) cont.resume(null)
                    }

                    override fun onCreateFailure(error: String?) = Unit

                    override fun onSetFailure(error: String?) {
                        if (cont.isActive) cont.resume(error ?: "setLocalDescription failed")
                    }
                },
                sdp
            )
        }
        if (started == null && cont.isActive) {
            cont.resume("DISPOSED")
        }
    }

private suspend fun setRemoteDescriptionSuspend(
    pcHandle: SafePeerConnectionHandle<PeerConnection>,
    sdp: SessionDescription
): String? =
    suspendCancellableCoroutine { cont ->
        val started = pcHandle.withActive { pc ->
            pc.setRemoteDescription(
                object : SdpObserver {
                    override fun onCreateSuccess(sdp: SessionDescription?) = Unit

                    override fun onSetSuccess() {
                        if (cont.isActive) cont.resume(null)
                    }

                    override fun onCreateFailure(error: String?) = Unit

                    override fun onSetFailure(error: String?) {
                        if (cont.isActive) cont.resume(error ?: "setRemoteDescription failed")
                    }
                },
                sdp
            )
        }
        if (started == null && cont.isActive) {
            cont.resume("DISPOSED")
        }
    }

private suspend fun postWhepOffer(
    webrtcUrl: String,
    offerSdp: String,
    disposed: AtomicBoolean
): WhepHttpResult = suspendCancellableCoroutine { cont ->
    if (disposed.get()) {
        if (cont.isActive) cont.resume(WhepHttpResult(0, null, "DISPOSED"))
        return@suspendCancellableCoroutine
    }
    val mediaType = "application/sdp; charset=utf-8".toMediaType()
    val req = Request.Builder()
        .url(webrtcUrl)
        .header("Accept", "application/sdp, application/json")
        .post(offerSdp.toRequestBody(mediaType))
        .build()
    val call = WebRtcEngine.whepHttpClient.newCall(req)
    cont.invokeOnCancellation {
        runCatching { call.cancel() }
    }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (cont.isActive) {
                cont.resume(WhepHttpResult(0, null, e.message ?: "WHEP request failed"))
            }
        }

        override fun onResponse(call: Call, response: Response) {
            response.use { resp ->
                val rawBody = runCatching { resp.body?.string().orEmpty() }.getOrDefault("")
                val result = if (!resp.isSuccessful) {
                    WhepHttpResult(
                        statusCode = resp.code,
                        answerSdp = null,
                        error = "HTTP ${resp.code}: ${rawBody.take(120)}"
                    )
                } else {
                    val trimmedStart = rawBody.trimStart()
                    val rawSdp = if (trimmedStart.startsWith("{")) {
                        runCatching { JSONObject(trimmedStart).optString("sdp", "") }.getOrNull().orEmpty()
                    } else {
                        rawBody
                    }
                    val parsedSdp = normalizeSdpCrlf(rawSdp)
                    if (parsedSdp.isBlank() || !parsedSdp.contains("v=")) {
                        WhepHttpResult(resp.code, null, "Empty/invalid SDP answer")
                    } else {
                        WhepHttpResult(resp.code, parsedSdp, null)
                    }
                }
                if (cont.isActive) {
                    cont.resume(result)
                }
            }
        }
    })
}

internal fun normalizeSdpCrlf(raw: String): String {
    val lines = raw.replace("\r\n", "\n")
        .replace('\r', '\n')
        .split('\n')
        .map { it.trimEnd() }
        .filter { it.isNotBlank() }
    if (lines.isEmpty()) return ""
    return lines.joinToString("\r\n", postfix = "\r\n")
}

internal fun isLanIpv4CandidateLine(line: String, protocol: String): Boolean {
    val trimmed = line.trim()
    if (!trimmed.startsWith("a=candidate:", ignoreCase = true)) return false
    val tokens = trimmed.split(' ').filter { it.isNotBlank() }
    val protoToken = tokens.getOrNull(2)?.lowercase() ?: return false
    val ipToken = tokens.getOrNull(4) ?: return false
    if (protoToken != protocol.lowercase()) return false
    if (ipToken == "127.0.0.1" || ipToken.contains(":")) return false
    return true
}

internal fun preferTcpCandidatesIfAvailable(offerSdp: String, answerSdp: String): Pair<String, String> {
    val offerLines = normalizeSdpCrlf(offerSdp).split("\r\n")
    val answerLines = normalizeSdpCrlf(answerSdp).split("\r\n").filter { it.isNotBlank() }
    val offerHasTcp = offerLines.any { isLanIpv4CandidateLine(it, "tcp") }
    val answerHasTcp = answerLines.any { isLanIpv4CandidateLine(it, "tcp") }
    if (!offerHasTcp || !answerHasTcp) {
        return normalizeSdpCrlf(answerSdp) to "udp"
    }
    val filtered = answerLines.filterNot { line ->
        line.startsWith("a=candidate:", ignoreCase = true) &&
            (line.split(' ').getOrNull(2)?.equals("udp", ignoreCase = true) == true)
    }
    val rebuilt = normalizeSdpCrlf(filtered.joinToString("\r\n"))
    return if (rebuilt.isNotBlank()) rebuilt to "tcp" else normalizeSdpCrlf(answerSdp) to "udp"
}

internal fun preferH265ForUrl(webrtcUrl: String): Boolean {
    val lower = webrtcUrl.lowercase()
    return lower.contains("_hd") ||
        lower.contains("_h265") ||
        lower.contains("_hevc") ||
        lower.contains("_4k") ||
        lower.contains("_main") ||
        lower.contains("codec=h265")
}

private val WEBRTC_H264_RETRY_STREAMS = mapOf(
    "porch_zoom_hd" to "porch_zoom",
    "porch_wide_4k" to "porch_wide",
    "grill_zoom_hd" to "grill_zoom",
    "grill_wide_4k" to "grill_wide"
)

internal fun mapWebRtcUrlToH264Retry(webrtcUrl: String): String? {
    for ((hevcStream, h264Stream) in WEBRTC_H264_RETRY_STREAMS) {
        if (webrtcUrl.contains("src=$hevcStream")) {
            return webrtcUrl.replace("src=$hevcStream", "src=$h264Stream")
        }
        if (webrtcUrl.endsWith("/$hevcStream")) {
            return webrtcUrl.removeSuffix(hevcStream) + h264Stream
        }
    }
    return null
}

private fun applyHardwareCodecPreferences(
    factory: PeerConnectionFactory,
    transceiver: RtpTransceiver,
    preferH265: Boolean
) {
    runCatching {
        val allCodecs = factory.getRtpReceiverCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO)?.codecs
            ?: return@runCatching
        val h265 = ArrayList<RtpCapabilities.CodecCapability>(4)
        val h264 = ArrayList<RtpCapabilities.CodecCapability>(4)
        val aux = ArrayList<RtpCapabilities.CodecCapability>(4)
        for (c in allCodecs) {
            val mime = c.mimeType?.lowercase().orEmpty()
            val name = c.name?.lowercase().orEmpty()
            when {
                mime == "video/h265" || mime == "video/hevc" || name == "h265" || name == "hevc" -> h265.add(c)
                mime == "video/h264" || name == "h264" -> h264.add(c)
                mime == "video/rtx" || mime == "video/red" || mime == "video/ulpfec" || mime == "video/flexfec-03" -> aux.add(c)
            }
        }
        if (h265.isEmpty() && h264.isEmpty()) return@runCatching
        val ordered = ArrayList<RtpCapabilities.CodecCapability>(allCodecs.size)
        if (preferH265) {
            ordered.addAll(h265)
            ordered.addAll(h264)
        } else {
            ordered.addAll(h264)
            ordered.addAll(h265)
        }
        ordered.addAll(aux)
        transceiver.setCodecPreferences(ordered)
    }
}

internal fun parseNegotiatedVideoCodecFromSdp(answerSdp: String?): String {
    if (answerSdp.isNullOrBlank()) return "webrtc:h264"
    val videoPts = mutableListOf<String>()
    val rtpmapByPt = HashMap<String, String>()
    var inVideo = false
    for (rawLine in answerSdp.replace("\r\n", "\n").replace('\r', '\n').split('\n')) {
        val line = rawLine.trim()
        if (line.startsWith("m=")) {
            inVideo = line.startsWith("m=video ")
            if (inVideo) {
                val parts = line.split(' ').filter { it.isNotBlank() }
                if (parts.size > 3) {
                    videoPts.clear()
                    videoPts.addAll(parts.subList(3, parts.size))
                }
            }
            continue
        }
        if (inVideo && line.startsWith("a=rtpmap:", ignoreCase = true)) {
            val rest = line.substring(9).trim()
            val spaceIdx = rest.indexOf(' ')
            if (spaceIdx > 0) {
                val pt = rest.substring(0, spaceIdx).trim()
                val codec = rest.substring(spaceIdx + 1).substringBefore('/').trim().lowercase()
                rtpmapByPt[pt] = codec
            }
        }
    }
    for (pt in videoPts) {
        when (rtpmapByPt[pt]) {
            "h265", "hevc" -> return "webrtc:h265"
            "h264" -> return "webrtc:h264"
            "av1" -> return "webrtc:av1"
            "vp9" -> return "webrtc:vp9"
            "vp8" -> return "webrtc:vp8"
        }
    }
    return "webrtc:h264"
}
