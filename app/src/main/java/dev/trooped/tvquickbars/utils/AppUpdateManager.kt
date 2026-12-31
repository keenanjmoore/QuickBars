package dev.trooped.tvquickbars.utils

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.FileProvider
import dev.trooped.tvquickbars.ui.dialog.ChangeItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File

data class GitHubReleaseInfo(
    val tagName: String,
    val versionName: String,
    val apkUrl: String?,
    val htmlUrl: String?,
    val notes: String
)

/**
 * Manages application versioning information, mapping internal version codes to display names
 * and maintaining a comprehensive registry of changelog entries plus GitHub Release checks.
 */
object AppUpdateManager {
    // Map of version code to version name for display
    private val versionNames = mapOf(
        15 to "1.1",
        17 to "1.2",
        18 to "1.2.1",
        19 to "1.2.2",
        20 to "1.2.3",
        21 to "1.2.4",
        22 to "1.3",
        23 to "1.3.1",
        24 to "1.3.2",
        25 to "1.3.3",
        26 to "1.3.4",
        27 to "1.3.5",
        28 to "1.3.6",
        29 to "1.4.0",
        30 to "1.4.1",
        31 to "1.5.0",
        32 to "1.5.1",
        33 to "1.6.0",
        34 to "1.6.1",
        35 to "1.7.0",
        36 to "1.8.0",
        37 to "1.8.1",
        38 to "1.8.2",
        39 to "1.8.3",
        40 to "1.8.4",
        41 to "1.8.5",
        42 to "1.8.6",
        43 to "1.8.7",
        44 to "1.8.8",
        45 to "1.9.0",
        46 to "1.9.1",
        47 to "1.9.2",
        48 to "1.9.3",
        49 to "1.9.5",
        50 to "1.9.6",
        51 to "1.9.7",
        52 to "1.9.8",
        53 to "1.9.9",
        54 to "2.0.0",
        55 to "2.0.1",
        56 to "2.0.2",
        57 to "2.0.3",
        58 to "2.0.4",
        59 to "2.0.5"
    )

    fun getVersionName(versionCode: Int): String {
        return versionNames[versionCode] ?: "Unknown"
    }

    fun compareSemVer(remote: String, local: String): Int {
        val rParts = remote.trim().removePrefix("v").split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val lParts = local.trim().removePrefix("v").split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val maxLen = maxOf(rParts.size, lParts.size)
        for (i in 0 until maxLen) {
            val r = rParts.getOrElse(i) { 0 }
            val l = lParts.getOrElse(i) { 0 }
            if (r != l) return r.compareTo(l)
        }
        return 0
    }

    suspend fun fetchLatestGitHubRelease(repo: String = "keenanjmoore/QuickBars"): GitHubReleaseInfo? =
        withContext(Dispatchers.IO) {
            runCatching {
                val req = Request.Builder()
                    .url("https://api.github.com/repos/$repo/releases/latest")
                    .header("Accept", "application/vnd.github+json")
                    .build()
                SharedHttpClients.base.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@runCatching null
                    val json = JSONObject(resp.body?.string() ?: return@runCatching null)
                    val tag = json.optString("tag_name", "").trim()
                    if (tag.isEmpty()) return@runCatching null
                    var apkUrl: String? = null
                    val assets = json.optJSONArray("assets")
                    if (assets != null) {
                        for (i in 0 until assets.length()) {
                            val asset = assets.optJSONObject(i) ?: continue
                            val name = asset.optString("name", "")
                            if (name.endsWith(".apk", ignoreCase = true) &&
                                !name.contains("shieldlocator", ignoreCase = true)
                            ) {
                                apkUrl = asset.optString("browser_download_url", "").takeIf { it.isNotBlank() }
                                break
                            }
                        }
                    }
                    GitHubReleaseInfo(
                        tagName = tag,
                        versionName = tag.removePrefix("v"),
                        apkUrl = apkUrl,
                        htmlUrl = json.optString("html_url", "").takeIf { it.isNotBlank() },
                        notes = json.optString("body", "").take(300)
                    )
                }
            }.getOrNull()
        }

    /**
     * Downloads an APK release asset into cache/updates and launches Android's PackageInstaller.
     * Safe to invoke from both SettingsFragment and background WebSocket OTA handlers.
     */
    suspend fun downloadAndLaunchInstall(
        ctx: Context,
        apkUrl: String,
        tagName: String
    ): File? {
        val appCtx = ctx.applicationContext
        val apkFile = withContext(Dispatchers.IO) {
            runCatching {
                val outDir = File(appCtx.cacheDir, "updates").apply { mkdirs() }
                val target = File(outDir, "kjm-Quickbars-$tagName.apk")
                val req = Request.Builder().url(apkUrl).build()
                SharedHttpClients.apkDownload.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@runCatching null
                    resp.body?.byteStream()?.use { input ->
                        target.outputStream().use { output -> input.copyTo(output) }
                    } ?: return@runCatching null
                }
                target
            }.onFailure {
                Log.e("AppUpdateManager", "APK download failed for $apkUrl", it)
            }.getOrNull()
        }
        if (apkFile == null || !apkFile.exists()) return null

        withContext(Dispatchers.Main) {
            val uri = FileProvider.getUriForFile(appCtx, "${appCtx.packageName}.fileprovider", apkFile)
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            appCtx.startActivity(installIntent)
        }
        return apkFile
    }

    // Returns changes for a specific version
    fun getChangesForVersion(versionCode: Int): List<ChangeItem> {
        return when (versionCode) {
            58 -> listOf(
                ChangeItem(
                    title = "Active ICE-TCP HEVC Negotiation & Clean Deferred Surface Teardown",
                    description = "Enables PeerConnection TcpCandidatePolicy so go2rtc passive TCP :8555 candidates trigger outbound lossless ICE-TCP on HEVC streams without blocking on local offer TCP gathering, and defers EGLSurface release cleanly behind MediaCodec disposal on releaseExecutor."
                )
            )

            57 -> listOf(
                ChangeItem(
                    title = "Lossless HEVC ICE-TCP, Clean Off-UI Teardown & Smooth Hold-Fade",
                    description = "Prefers lossless LAN ICE-TCP transport with UDP fallback for H.265 WebRTC feeds, waits for 4 stable decoded HEVC frames before crossfading off the cached JPEG snapshot to prevent startup green flashes, moves EglRenderer and SurfaceTexture disposal strictly after PeerConnection teardown off the UI thread, and keeps Hold-Until-Clear opacity continuity smooth without bouncing back to full opacity."
                )
            )

            56 -> listOf(
                ChangeItem(
                    title = "Off-UI WebRTC Signaling, Single-Flight Snapshots & Resilient Fallbacks",
                    description = "Moves WebRTC PeerConnection and SDP negotiation onto a dedicated background dispatcher to eliminate main-thread frame drops on 4-corner bursts, coalesces concurrent snapshot fetches per URL, adds H.264 WebRTC and warm-H.264 RTSP fallback paths for HEVC streams, keeps cold-connecting PiP windows readable before fade-out, and reports combined codecs across 2x2 Quad Grids."
                )
            )

            55 -> listOf(
                ChangeItem(
                    title = "WebRTC M144 R8 JNI Zero Fix & Shield Cached-Process Cap",
                    description = "Preserves org.jni_zero.JniInit and @CalledByNative members under R8 release shrinking so WebRTC M144 native H.265/HEVC WHEP initializes cleanly on 32-bit and 64-bit NVIDIA Shields, and configures Android 11 device_config max_cached_processes=1."
                )
            )

            54 -> listOf(
                ChangeItem(
                    title = "Native WebRTC H.265 (HEVC) WHEP & Shield RAM Trim",
                    description = "Upgrades embedded WebRTC to io.github.webrtc-sdk:android:144.7559.15 with full native H.265/HEVC RTP depacketization and hardware MediaCodec preferences for 1080p Reolink TrackMix Telephoto Zoom streams alongside H.264 Doorbell/Nest feeds, accelerates LAN ICE gathering, and frees idle snapshot buffers under Android memory trim."
                )
            )

            53 -> listOf(
                ChangeItem(
                    title = "4-Corner Shield Tube Support & Coalesced Slot Swaps",
                    description = "Unlocks up to 4 concurrent hardware H.264/WebRTC corner streams on NVIDIA Shield devices while retaining 2-slot safety under severe memory pressure, coalesces rapid <90ms slot replacements in place without recreating overlays or flashing intermediate thumbnails, and enables native 2x2 Quad Grid across all Shield models."
                )
            )

            52 -> listOf(
                ChangeItem(
                    title = "Immediate PiP Overlay Visibility & Hold-Until-Clear",
                    description = "Removes initial AnimatedVisibility concealment around hardware video surfaces, switches WindowManager root to fillMaxSize() for immediate composition, cancels queued Toasts cleanly with remote show_toast defaulting to false, and adds action=\"extend_only\" for Hold-Until-Clear post-stop countdowns that respect manual dismissal."
                )
            )

            51 -> listOf(
                ChangeItem(
                    title = "Allow-Multiple Enforcement, Corner Swap & Telemetry Sync",
                    description = "Closes other active PiPs when allow_multiple is false across single and group views, caps combined group streams to device hardware limits on 2 GB TVs, cleanly swaps corners without reconnecting streams when all four corners are full, and batches replacement/close teardown telemetry atomically."
                )
            )

            50 -> listOf(
                ChangeItem(
                    title = "Burst Eviction Crash Fix & WebSocket Serialization",
                    description = "Guards ComposeViewLifecycleOwner and Choreographer resume callbacks against sub-16ms VSYNC FIFO eviction races, serializes BackgroundHaConnectionManager start/stop and HomeAssistantClient command IDs to prevent post-OTA duplicate sockets and id_reuse errors, and deduplicates quickbars.open context IDs."
                )
            )

            49 -> listOf(
                ChangeItem(
                    title = "Live Active-Slot Telemetry & WebRTC Dispose Fix",
                    description = "Publishes live active_slots and active codecs in telemetry heartbeats and pip_change events, and suppresses spurious ICE_CLOSED errors when closing or recycling a WebRTC PiP before its first frame renders."
                )
            )

            48 -> listOf(
                ChangeItem(
                    title = "Reliable Nest WebRTC & RTSP PiP Pop-ups",
                    description = "Extends cold Nest SDM WHEP and snapshot timeouts (12s / 7s), preserves go2rtc RTSP fallback instead of hanging on Home Assistant's proxy stream, and filters static Nest grey placeholder snapshots."
                )
            )

            47 -> listOf(
                ChangeItem(
                    title = "Native WebRTC WHEP Answer CRLF Fix",
                    description = "Preserves trailing CRLF terminators on go2rtc WHEP SDP answers so org.webrtc.PeerConnection.setRemoteDescription succeeds cleanly on the first attempt, adds 5s fast-fail for hung Nest SDM calls, and improves WebRTC surface teardown ordering."
                )
            )

            46 -> listOf(
                ChangeItem(
                    title = "Instant WebRTC Engine Pre-Warm & Fast LAN ICE",
                    description = "Pre-warms EglBase/PeerConnectionFactory on startup, shorts LAN UDP ICE gathering to ~15ms, prefetches <2ms RAM snapshots before Main-thread dispatch, eliminates full entity list cloning on camera lookup, and fixes quickbars.update OTA WebSocket delivery + Stale TargetMatcher cache."
                ),
                ChangeItem(
                    title = "Nest SDM Quota Guard & Noise Filter",
                    description = "Replaces fuzzy Nest event matching with an exact entity allowlist, stops cold-open pre-warm race conditions, and adds a 10-minute negative failure cooldown."
                )
            )

            45 -> listOf(
                ChangeItem(
                    title = "Native WebRTC WHEP Streaming (<500ms TTFF)",
                    description = "Adds hardware-decoded org.webrtc WHEP playback directly against the Go fleet sidecar gateway for near-instant Reolink and zero-transcode Nest H.264 camera pop-ups with seamless RTSP and MJPEG fallbacks."
                ),
                ChangeItem(
                    title = "Stream Pre-Warming, <2ms RAM Snapshots & 2x2 Shield Quad",
                    description = "Pre-warms RTSP sub-streams and caches fresh JPEGs in RAM on the sidecar, trims ExoPlayer low-latency start buffers to 32ms, fast-fails offline Nest cameras in <350ms, and upgrades Shields to hardware 2x2 quad grids."
                )
            )

            44 -> listOf(
                ChangeItem(
                    title = "Baseline Profiles, Pure Compose Settings & Instant Launch",
                    description = "Adds AOT ART Baseline Profiles for faster startup and lower JIT RAM, migrates Settings and Plus screens to pure Jetpack Compose for smoother TV DPAD navigation, adds kjmquickbars:// deep links for instant Home Assistant launching, and trims configured startup time to ~0.6s."
                ),
                ChangeItem(
                    title = "2 GB TV Memory Optimization & Internal Storage Lock",
                    description = "Enforces internalOnly install location to keep credentials safe from adopted USB storage relocation, tunes Coil image memory caps (8 MB on 2 GB TVs) and OkHttp connection pools, and adds English locale resource filtering."
                )
            )

            43 -> listOf(
                ChangeItem(
                    title = "kjm Quickbars v1.8.7 Rebrand & Remote OTA",
                    description = "Rebrands all user-facing screens, notifications, and Home Assistant entities to kjm Quickbars, adds remote Home Assistant WebSocket OTA update triggering (quickbars.update / ota_update), and filters multi-APK releases to prevent installing companion tools by mistake."
                ),
                ChangeItem(
                    title = "Core Stability & Telemetry Fixes",
                    description = "Fixes NanoHTTPD double URL-decoding during QR setup, isolates notification auto-hide callbacks while raising max duration to 300s, adds total_ram_mb to periodic telemetry heartbeats, and guards Accessibility recovery against sleeping TVs."
                )
            )

            42 -> listOf(
                ChangeItem(
                    title = "v1.8.6 Stability, Instant Reveal & Remote Ergonomics",
                    description = "Fixes spurious WebSocket network-callback drops and dead backoff wakeup, reveals Snapshot-First preloads immediately at target opacity, fast-falls back on RTSP fmtp errors, fixes 4:3/1:1 stream aspect ratio, and extends the OTA APK download timeout."
                ),
                ChangeItem(
                    title = "Non-Destructive PiP Hotkeys & Local Helper Sync",
                    description = "Replaces double-tap BACK with hold-BACK to dismiss corner PiPs without backing out of videos, adds DPAD Left/Right corner cycling in fullscreen, syncs on-TV PiP adjustments back to HA helpers, and hardens ShieldLocator GATT races."
                )
            )

            36 -> listOf(
                ChangeItem(
                    title = "v1.8.0 Speed, Memory & Stability",
                    description = "Fixes ViewRootImpl/Native Heap leaks via compose disposal, removes unused SDK bloat (~40-60% smaller APK), fixes automation-only fast reconnect, eliminates 25s RTSP hangs & audio focus hijacks, and fixes animator_duration_scale=0 countdowns."
                ),
                ChangeItem(
                    title = "Instant Fullscreen, Self-Test & Remote Controls",
                    description = "Zero-reconnect fullscreen zoom, fixed corner cycling, lower RTSP start buffers (150ms), subtitle-safe corner avoidance, fullscreen Pin/Snooze/Mute hotkeys, and on-TV connectivity/codec self-test."
                )
            )

            35 -> listOf(
                ChangeItem(
                    title = "v1.7.0 Stability & Speed",
                    description = "Fixed hourly forced WS reconnects, explicit empty target_ids broadcast leaks, Notification queue deadlocks, and input_button/scene domain calls. Skips >1MB get_states dumps on reconnect and adds zero-copy adaptive MJPEG."
                ),
                ChangeItem(
                    title = "Smooth PiP UX & Fallbacks",
                    description = "Added slide+fade PiP entrance transitions, snapshot-to-live crossfade, automatic RTSP-to-MJPEG fallback after 3 failures, doorbell quick-action pills, remote focus shortcuts, and in-app GitHub Release updates."
                )
            )

            25 -> listOf(
                ChangeItem(
                    title = "kjm Quickbars is now Open-Source!",
                    description = "You can now find the upstream GitHub repository at https://github.com/Trooped/QuickBars. Please leave a star, and feel free to explore the code or contribute to the project!"
                ),
                ChangeItem(
                    title = "Home Assistant 2026.3 Compatibility",
                    description = "Updated light entity controls to handle deprecated features introduced in HA 2026.3. kjm Quickbars now uses kelvin-based values instead of mired-based values for better future-proofing."
                ),
                ChangeItem(
                    title = "Light temperature controls bug fix",
                    description = "Fixed a small bug where the light entities’ temperature and color controls were squished to the side, now it behaves the same as other controls."
                )
            )

            24 -> listOf(
                ChangeItem(
                    title = "Improved Auto-close Timer for kjm Quickbars",
                    description = "Now, the timer restarts whenever you click the DPAD keys (arrows or center_dpad/confirm key), while the QuickBar is open."
                ),
                ChangeItem(
                    title = "Advanced RTSP Streams Configuration",
                    description = "The Camera PiP blueprint now contains advanced configuration for RTSP streams - software decoding, latency and transport protocol. If the RTSP streams aren't working for you, I recommend tinkering with the settings there. Requires a re-import of the blueprint."
                ),
            )

            23 -> listOf(
                ChangeItem(
                    title = "Auto-close Timer for kjm Quickbars",
                    description = "You can now set an auto-close timer per QuickBar inside its settings. Choose between Never (default), 15s, 30s and 60s to automatically close the QuickBar after it’s opened."
                ),
                ChangeItem(
                    title = "Updated camera_proxy Images in Notifications",
                    description = "When using a camera_proxy as the image source for a notification (with an MJPEG camera entity), the banner now always fetches an updated snapshot from the live stream instead of showing a stale image."
                ),
                ChangeItem(
                    title = "RTSP Stream Compatibility",
                    description = "RTSP camera streams have been updated to work reliably across all devices. If RTSP still doesn’t work on your setup, please reach out so I can investigate your device specifically."
                ),
                ChangeItem(
                    title = "Global “Show Toast on Entity Triggers”",
                    description = "New global setting in kjm Quickbars Settings → Advanced Settings: disable all “X triggered” toasts for entities and camera PiP that are activated via Trigger Keys. Error toasts still appear when something goes wrong."
                )
            )

            22 -> listOf(
                ChangeItem(
                    title = "TV Notifications (Overlay)",
                    description = "Rich banner with title, message, and optional icon (MDI). Action Buttons which emit a 'quickbars.action' event with the chosen id for automations when clicked. Images support absolute http/https URLs, local HA URLs, and camera proxy snapshots. Sounds support absolute http/https URLs and local sound files. Control volume 0–200% (values above 100 use software boost). Customize RGB background, opacity, duration, and position (any corner). Supports interrupt (replace current notification) and targeting a specific TV by App ID."
                ),
                ChangeItem(
                    title = "Camera PiP",
                    description = "Open a camera by entity, kjm Quickbars alias, or RTSP URL. Choose size mode: auto, preset (S/M/L), or custom {w,h}, and place it in any corner. Options include mute audio (RTSP only), auto-hide (0–300s, 0 = never), show/hide or customize the title, and show/hide the toast when toggled. You can also target a specific TV with App ID."
                ),
                ChangeItem(
                    title = "QuickBar Toggle",
                    description = "Open/close a QuickBar by alias via event, now with optional App ID to target a specific TV."
                ),
                ChangeItem(
                    title = "Onboarding & UI",
                    description = "New onboarding screen for a smoother first-run experience. Splash screen now uses a dark background to better match the app theme. Added a direct link to the website in the side menu."
                ),
                ChangeItem(
                    title = "Sensor Display",
                    description = "Cleaner formatting: integers show no decimals; non-integers show up to 3 decimals."
                )
            )

            21 -> listOf(
                ChangeItem(
                    title = "Performance & Stability",
                    description = "Camera PiP now uses fewer resources and stutters less. QuickBar opens faster and entities populate sooner. Overlay show/hide was reworked to avoid background crashes (even while video apps are playing). General stability improvements across the app."
                ),
                ChangeItem(
                    title = "QuickBar & Camera PiP",
                    description = "Home Assistant 'quickbars.open' event now toggles the QuickBar when it’s already open (same behavior as Camera PiP). Triggering a second Camera PiP in a different corner now switches to the correct stream."
                ),
                ChangeItem(
                    title = "Home Assistant Integration",
                    description = "Fixed an issue where on some Android 11 devices a QuickBar could not be triggered via the Home Assistant event."
                ),
                ChangeItem(
                    title = "Input Handling",
                    description = "Fixed cases where a long-press to trigger an action would also fire the button’s original action on release in certain apps/devices. Pressing BACK to close a QuickBar no longer sends BACK to the underlying app (e.g., Netflix/Plex). Potentially fixed DPAD_CENTER not working reliably with the accessibility service enabled (seen on older Sony Bravia). Potentially fixed cases where after closing a QuickBar with BACK, some keys (e.g., DPAD_DOWN) didn’t work until pressing BACK again."
                ),
                ChangeItem(
                    title = "Bug Fixes",
                    description = "Various reliability fixes around overlays and focus. Overall smoother behavior when showing Camera PiP and QuickBar simultaneously."
                )
            )


            20 -> listOf(
                ChangeItem(
                    title = "Performance & Stability",
                    description = "QuickBar opens a bit faster. Reworked show/hide logic for QuickBar & Camera PiP to reduce jank and avoid background crashes. Improved cold-start reliability on slower devices. Improved general stability and performance in many other places."
                ),
                ChangeItem(
                    title = "Network & Setup",
                    description = "Smarter URL handling: automatically tries :443 for HTTPS reverse-proxy setups. Better invalid-URL handling. Fixed cases where homeassistant.local (and similar local DNS) connected but showed no entities."
                ),
                ChangeItem(
                    title = "Entity Importer",
                    description = "Hardened loading state to prevent focus glitches and rare crashes while entities are loading. Navigation is smoother during load."
                ),
                ChangeItem(
                    title = "Trigger Keys",
                    description = "More reliable single/double/long handling. Failsafe toggle no longer triggers an action on release. The OK/DPAD-center key can’t be mapped anymore to avoid conflicts on some TVs."
                ),
                ChangeItem(
                    title = "Bug Fixes",
                    description = "Fixed crash when launching an app shortcut if its activity isn’t available. Fixed a case where a long-press QuickBar would close immediately and also trigger the failsafe. Fixed bug where MJPEG streams won't load on some cameras. Fixed bug with focus for Entity's name change / camera alias."
                )
            )

            19 -> listOf(
                ChangeItem(
                    title = "Performance & Stability",
                    description = "QuickBar opens a bit faster. Reworked show/hide logic for QuickBar & Camera PiP to reduce jank and avoid background crashes. Improved cold-start reliability on slower devices. Improved general stability and performance in many other places."
                ),
                ChangeItem(
                    title = "Network & Setup",
                    description = "Smarter URL handling: automatically tries :443 for HTTPS reverse-proxy setups. Better invalid-URL handling. Fixed cases where homeassistant.local (and similar local DNS) connected but showed no entities."
                ),
                ChangeItem(
                    title = "Entity Importer",
                    description = "Hardened loading state to prevent focus glitches and rare crashes while entities are loading. Navigation is smoother during load."
                ),
                ChangeItem(
                    title = "Trigger Keys",
                    description = "More reliable single/double/long handling. Failsafe toggle no longer triggers an action on release. The OK/DPAD-center key can’t be mapped anymore to avoid conflicts on some TVs."
                ),
                ChangeItem(
                    title = "Bug Fixes",
                    description = "Fixed crash when launching an app shortcut if its activity isn’t available. Fixed a case where a long-press QuickBar would close immediately and also trigger the failsafe."
                )
            )

            18 -> listOf(
                ChangeItem(
                    title = "Bug Fixes",
                    description = "Fixed a rare crash where the Accessibility Service could stop when starting the QuickBar or PiP overlay, also - fixed a bug where the \"+\" button inside Climate and Light cards in vertical grid view could appear squished, and fixed an issue where light entities didn’t behave correctly (on/off lights appeared as expandable and lights with extra capabilities lacked their extra options in settings); if lights still aren’t fixed, try deleting and re-importing them, and if the problem persists please contact me."
                )
            )

            // v1.2 (code 16)
            17 -> listOf(
                ChangeItem(
                    title = "Media Player Support",
                    description = "Added support for media_player entities. Expanded cards show controls for play/pause, skip, volume, and power toggle.",
                ),
                ChangeItem(
                    title = "Trigger Key Overhaul",
                    description = "Control locks, covers, climate, and fans directly. A single press on the same key now closes the QuickBar. Long press actions fire instantly (without lifting finger), and a 5-second hold disables Trigger Key remapping as a failsafe.",
                ),
                ChangeItem(
                    title = "UI & Quality of Life",
                    description = "A \"What's New\" dialog now shows after updates (like this one). Light cards display the current color in a small circle. Action buttons (inside an expanded card) have a new click animation. Toasts for Trigger Key actions now use your custom entity name.",
                ),
                ChangeItem(
                    title = "Bug Fixes",
                    description = "Scenes now trigger correctly in grid kjm Quickbars. Fixed crashes when setting entity actions and focus problems when editing entity names/ camera alias. Improved action reliability with Background Connection enabled. Addressed bugs with light brightness values (254 as 100%), and allowing http/https in manual setup."
                )
            )


            // v1.1 (code 15)
            15 -> listOf(
                ChangeItem(
                    title = "Background Connection (Experimental)",
                    description = "Optional persistent WebSocket to Home Assistant for live state updates, faster QuickBar loading, and letting HA automations trigger a QuickBar or open Camera PIP. May be limited by some Android TV OEMs; toggle in Settings.",
                ),
                ChangeItem(
                    title = "Camera PIP",
                    description = "Add MJPEG camera entities as Picture-in-Picture. Choose corner, size (3 presets), auto-hide (15s/30s/1m/5m/never), and title display. Launch from QuickBar, Trigger Key, or HA event; press again to hide. One stream at a time.",
                ),
                ChangeItem(
                    title = "Manual Backup & Restore (Experimental)",
                    description = "Create/restore a single JSON file with kjm Quickbars, Trigger Keys, and saved entities (no HA URL/token). Works across devices. Please report results.",
                ),
                ChangeItem(
                    title = "QuickBar Options",
                    description = "Show current time in the title row. Allow HA automation to trigger a QuickBar (requires Background Connection). Optional auto-close after actions for selected domains."
                ),
                ChangeItem(
                    title = "Automation Entities",
                    description = "New entity type: run an automation’s actions directly, or enable/disable the automation and its triggers (configurable in Entity Settings)."
                ),
                ChangeItem(
                    title = "General Improvements",
                    description = "Smoother light/climate controls. Clearer white focus border on QuickBar. Trigger Keys dialog warns against risky keys. Back press on main screen now shows a confirmation. Menus are more compact with better focus borders."
                ),
                ChangeItem(
                    title = "Bug Fixes",
                    description = "Light controls appear immediately after importing with extra attributes. Fan cards no longer look scrollable. Fixed Android quirk that could show an extra menu when launching an app from the launcher. Long-press on a Trigger Key executes without needing to release. Other minor fixes and performance improvements."
                )
            )

            // Add more versions here

            // Default empty list for unknown versions
            else -> emptyList()
        }
    }
}