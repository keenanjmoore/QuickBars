package dev.trooped.tvquickbars.ha.ws.handlers

import android.util.Log
import dev.trooped.tvquickbars.camera.CameraPipController
import dev.trooped.tvquickbars.camera.CameraRequest
import dev.trooped.tvquickbars.camera.PipAction
import dev.trooped.tvquickbars.ha.ws.HaClientBridge
import dev.trooped.tvquickbars.ha.ws.TargetMatcher
import org.json.JSONObject

class QuickBarsOpenHandler : dev.trooped.tvquickbars.ha.ws.WsHandler {
    private val TAG = "QuickBarsOpenHandler"

    override fun canHandle(event: JSONObject): Boolean {
        val eventType = event.optString("event_type")
        return eventType == "quickbars.open"
    }

    override fun handle(event: JSONObject, ctx: HaClientBridge) {
        val context = ctx.getContext() ?: run {
            Log.w(TAG, "Cannot handle event: Context is not available.")
            return
        }

        val eventType = event.optString("event_type")
        val data = event.optJSONObject("data") ?: run {
            Log.w("HAClient", "$eventType event had no data payload")
            return
        }

        if (!TargetMatcher.matches(context, data)) {
            return
        }

        // Action specified in quickbars.open (never deduplicated by parent automation context.id)
        parseActionRequest(data)?.let { actionReq ->
            ctx.listener.onCameraRequest(actionReq)
            return
        }

        val dedupKey = buildEventDedupKey(event)
        if (isDuplicateEventContextId(dedupKey)) {
            Log.d(TAG, "Ignoring duplicate quickbars.open delivery for key=$dedupKey")
            return
        }

        // ── Multi-Camera Group Array ─────────────────────────────────────────
        val camerasArray = data.optJSONArray("cameras")
        if (camerasArray != null && camerasArray.length() > 0) {
            val subReqs = mutableListOf<CameraRequest>()
            for (i in 0 until camerasArray.length()) {
                val item = camerasArray.get(i)
                when (item) {
                    is JSONObject -> subReqs.add(parseCameraRequest(item))
                    is String -> {
                        val trimmed = item.trim()
                        when {
                            trimmed.startsWith("camera.") -> subReqs.add(CameraRequest(cameraEntity = trimmed))
                            trimmed.startsWith("rtsp://", ignoreCase = true) -> subReqs.add(CameraRequest(rtspUrl = trimmed))
                            else -> subReqs.add(CameraRequest(cameraAlias = trimmed))
                        }
                    }
                }
            }
            if (subReqs.isNotEmpty()) {
                val groupReq = parseCameraRequest(data).copy(
                    cameras = subReqs,
                    action = "open"
                )
                CameraPipController.prefetchFastSnapshotsForRequest(groupReq)
                ctx.listener.onCameraRequest(groupReq)
                return
            }
        }

        // ── Single Camera Request ────────────────────────────────────────────
        val rtspFromEvent = if (data.has("rtsp_url") && !data.isNull("rtsp_url")) {
            data.optString("rtsp_url", "").trim()
                .takeIf { it.startsWith("rtsp://", ignoreCase = true) }
        } else null

        val hasCameraPayload = data.has("camera_alias") || data.has("camera_entity") || (rtspFromEvent != null)
        if (hasCameraPayload) {
            val req = parseCameraRequest(data)
            CameraPipController.prefetchFastSnapshotsForRequest(req)
            ctx.listener.onCameraRequest(req)
            return
        }

        // Legacy quickbar alias or legacy camera alias
        val alias = data.optString("alias", "")
        val cameraAliasLegacy = data.optString("camera_alias", "")

        when {
            alias.isNotBlank() -> ctx.listener.onQuickBarAliasTriggered(alias)
            cameraAliasLegacy.isNotBlank() -> ctx.listener.onCameraRequest(CameraRequest(cameraAlias = cameraAliasLegacy))
            else -> Log.w("HAClient", "QuickBar trigger without camera/alias: $data")
        }
    }

    internal fun parseActionRequest(obj: JSONObject): CameraRequest? {
        return when (obj.optString("action", "").lowercase()) {
            "close_all" -> CameraRequest(action = "close_all")
            "close" -> parseCameraRequest(obj).copy(action = "close")
            "extend_only", "extend" -> parseCameraRequest(obj).copy(
                action = "extend_only",
                showToggleToast = false
            )
            else -> null
        }
    }

    internal fun parseCameraRequest(obj: JSONObject): CameraRequest {
        val rtspFromEvent = if (obj.has("rtsp_url") && !obj.isNull("rtsp_url")) {
            obj.optString("rtsp_url", "").trim()
                .takeIf { it.startsWith("rtsp://", ignoreCase = true) }
        } else null

        val sizePx = obj.optJSONObject("size_px")

        val parsedActions = mutableListOf<PipAction>()
        obj.optJSONArray("actions")?.let { arr ->
            for (i in 0 until arr.length()) {
                val aObj = arr.optJSONObject(i) ?: continue
                val id = aObj.optString("id", "").trim()
                val label = aObj.optString("label", "").trim()
                if (id.isNotEmpty() && label.isNotEmpty()) {
                    parsedActions += PipAction(id = id, label = label)
                }
            }
        }

        return CameraRequest(
            cameraAlias = obj.optString("camera_alias", null)?.takeIf { it.isNotBlank() && !it.equals("null", true) },
            cameraEntity = obj.optString("camera_entity", null)?.takeIf { it.isNotBlank() && !it.equals("null", true) },
            position = (obj.optString("position", null)?.takeIf { it.isNotBlank() && !it.equals("null", true) }
                ?: obj.optString("corner", null)?.takeIf { it.isNotBlank() && !it.equals("null", true) }),
            size = obj.optString("size", null)?.takeIf { it.isNotBlank() && !it.equals("null", true) },
            sizePxW = sizePx?.optInt("w"),
            sizePxH = sizePx?.optInt("h"),
            autoHideSec = if (obj.has("auto_hide") && !obj.isNull("auto_hide")) obj.optInt("auto_hide") else null,
            showTitle = if (obj.has("show_title") && !obj.isNull("show_title")) obj.optBoolean("show_title") else null,
            rtspUrl = rtspFromEvent,
            customTitle = obj.optString("camera_title", null)?.takeIf { it.isNotBlank() && !it.equals("null", true) }
                ?: obj.optString("title", null)?.takeIf { it.isNotBlank() && !it.equals("null", true) },
            muteAudio = if (obj.has("mute_audio") && !obj.isNull("mute_audio")) obj.optBoolean("mute_audio") else null,
            showToggleToast = if (obj.has("show_toast") && !obj.isNull("show_toast")) obj.optBoolean("show_toast") else null,
            rtspTransport = obj.optString("rtsp_transport", null)?.takeIf { it.isNotBlank() && !it.equals("null", true) },
            rtspLatency = obj.optString("rtsp_latency", null)?.takeIf { it.isNotBlank() && !it.equals("null", true) },
            useSoftwareDecoder = if (obj.has("software_decoder") && !obj.isNull("software_decoder")) obj.optBoolean("software_decoder") else null,
            action = obj.optString("action", null)?.takeIf { it.isNotBlank() && !it.equals("null", true) },
            slot = obj.optString("slot", null)?.takeIf { it.isNotBlank() && !it.equals("null", true) },
            layout = obj.optString("layout", null)?.takeIf { it.isNotBlank() && !it.equals("null", true) },
            allowMultiple = if (obj.has("allow_multiple") && !obj.isNull("allow_multiple")) obj.optBoolean("allow_multiple") else true,
            onRetrigger = obj.optString("on_retrigger", null)?.takeIf { it.isNotBlank() && !it.equals("null", true) },
            aspectRatio = obj.optString("aspect_ratio", null)?.takeIf { it.isNotBlank() && !it.equals("null", true) },
            autoCloseOnSleep = if (obj.has("auto_close_on_sleep") && !obj.isNull("auto_close_on_sleep")) obj.optBoolean("auto_close_on_sleep") else null,
            priority = obj.optString("priority", null)?.takeIf { it.isNotBlank() && !it.equals("null", true) },
            borderColor = obj.optString("border_color", null)?.takeIf { it.isNotBlank() && !it.equals("null", true) },
            borderWidthDp = if (obj.has("border_width_dp") && !obj.isNull("border_width_dp")) obj.optInt("border_width_dp") else null,
            cornerRadiusDp = if (obj.has("corner_radius_dp") && !obj.isNull("corner_radius_dp")) obj.optInt("corner_radius_dp") else null,
            opacity = run {
                val explicit = if (obj.has("opacity") && !obj.isNull("opacity")) {
                    val raw = obj.optDouble("opacity", Double.NaN)
                    if (raw.isNaN()) null else (if (raw > 1.0) raw / 100.0 else raw).coerceIn(0.15, 1.0).toFloat()
                } else null
                if (explicit == null && obj.optBoolean("fade_opacity", false)) 1.0f else explicit
            },
            fadeEndOpacity = parseFadeEndOpacity(obj),
            marginDp = if (obj.has("margin_dp") && !obj.isNull("margin_dp")) obj.optInt("margin_dp") else null,
            showLiveBadge = if (obj.has("show_live_badge") && !obj.isNull("show_live_badge")) obj.optBoolean("show_live_badge") else null,
            showTimestamp = if (obj.has("show_timestamp") && !obj.isNull("show_timestamp")) obj.optBoolean("show_timestamp") else null,
            showCountdownBar = if (obj.has("show_countdown_bar") && !obj.isNull("show_countdown_bar")) obj.optBoolean("show_countdown_bar") else null,
            snapshotEntity = obj.optString("snapshot_entity", null)?.takeIf { it.isNotBlank() && !it.equals("null", true) },
            speakText = obj.optString("speak_text", null)?.takeIf { it.isNotBlank() && !it.equals("null", true) },
            cid = obj.optString("cid", null)?.takeIf { it.isNotBlank() && !it.equals("null", true) },
            actions = parsedActions,
            subtitleSafe = if (obj.has("subtitle_safe") && !obj.isNull("subtitle_safe")) obj.optBoolean("subtitle_safe") else null,
            force = obj.optBoolean("force", false),
            webrtcUrl = obj.optString("webrtc_url", null)?.takeIf { it.isNotBlank() && !it.equals("null", true) },
            preferWebRtc = if (obj.has("prefer_webrtc") && !obj.isNull("prefer_webrtc")) obj.optBoolean("prefer_webrtc") else null
        )
    }

    internal companion object {
        private val FADE_KEYS = listOf("fade_to_opacity", "fade_end_opacity")
        private val recentContextIds = LinkedHashSet<String>()

        /**
         * Builds a per-event deduplication key combining `context.id` and `time_fired` so
         * duplicate WebSocket deliveries of the same event are suppressed while sequential
         * events emitted by the same automation run remain distinct.
         */
        internal fun buildEventDedupKey(event: JSONObject): String? {
            val ctxId = event.optJSONObject("context")
                ?.optString("id", "")
                ?.trim()
                ?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
                ?: return null
            val timeFired = event.optString("time_fired", "")
                .trim()
                .takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
            return if (timeFired != null) "$ctxId|$timeFired" else ctxId
        }

        /**
         * Tracks recently dispatched Home Assistant event deduplication keys (bounded at 64 entries)
         * so duplicate WebSocket deliveries of the same event do not double-trigger `OPEN_PIP`.
         */
        internal fun isDuplicateEventContextId(ctxId: String?): Boolean {
            val clean = ctxId?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) } ?: return false
            synchronized(recentContextIds) {
                if (!recentContextIds.add(clean)) {
                    return true
                }
                if (recentContextIds.size > 64) {
                    val it = recentContextIds.iterator()
                    if (it.hasNext()) {
                        it.next()
                        it.remove()
                    }
                }
                return false
            }
        }

        /**
         * Parses target end-of-display fade opacity (`0.15..1.0`) from `fade_to_opacity` /
         * `fade_end_opacity` (accepting 0..1 floats or 15..100 percentages), or defaults to `0.20f`
         * when boolean `fade_opacity: true` is sent.
         */
        internal fun parseFadeEndOpacity(obj: JSONObject): Float? {
            for (key in FADE_KEYS) {
                if (!obj.has(key) || obj.isNull(key)) continue
                val str = obj.optString(key, "").trim()
                if (str.isEmpty() || str.equals("null", true) || str.equals("none", true)) continue
                val num = str.toDoubleOrNull() ?: obj.optDouble(key, Double.NaN)
                if (!num.isNaN() && num > 0.0) {
                    val norm = if (num > 1.0) num / 100.0 else num
                    return norm.coerceIn(0.15, 1.0).toFloat()
                }
            }
            return if (obj.optBoolean("fade_opacity", false)) 0.20f else null
        }
    }
}
