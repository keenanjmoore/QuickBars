package dev.trooped.tvquickbars.ha.ws.handlers

import dev.trooped.tvquickbars.camera.CameraPipController
import dev.trooped.tvquickbars.camera.CameraRequest
import dev.trooped.tvquickbars.data.CategoryItem
import dev.trooped.tvquickbars.ha.ConnectionState
import dev.trooped.tvquickbars.ha.HomeAssistantClient
import dev.trooped.tvquickbars.ha.HomeAssistantListener
import dev.trooped.tvquickbars.ha.ws.HaClientBridge
import dev.trooped.tvquickbars.persistence.AppPrefs
import dev.trooped.tvquickbars.utils.AppUpdateManager
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

class QuickBarsHandlersTest {

    @Test
    fun close_handler_accepts_custom_slot_and_defaults_to_close_all() {
        val allReq = QuickBarsCloseHandler.buildCloseRequest(JSONObject())
        assertEquals("close_all", allReq.action)

        val customSlotReq = QuickBarsCloseHandler.buildCloseRequest(JSONObject().put("slot", "doorbell_main"))
        assertEquals("close", customSlotReq.action)
        assertEquals("doorbell_main", customSlotReq.slot)
    }

    @Test
    fun config_handler_recognizes_new_v170_events() {
        val h = QuickBarsConfigHandler()
        assertTrue(h.canHandle(JSONObject().put("event_type", "quickbars.diagnostics")))
        assertTrue(h.canHandle(JSONObject().put("event_type", "quickbars.focus")))
        assertTrue(h.canHandle(JSONObject().put("event_type", "quickbars.config")))
        assertTrue(h.canHandle(JSONObject().put("event_type", "quickbars.ping")))
        assertTrue(h.canHandle(JSONObject().put("event_type", "quickbars.update")))
        assertFalse(h.canHandle(JSONObject().put("event_type", "quickbars.open")))
    }

    @Test
    fun config_handler_normalizes_opacity_keys() {
        assertEquals(65.0, QuickBarsConfigHandler.normalizeOpacity(JSONObject().put("default_opacity", 65)), 0.001)
        assertEquals(0.85, QuickBarsConfigHandler.normalizeOpacity(JSONObject().put("opacity", 0.85)), 0.001)
        assertTrue(QuickBarsConfigHandler.normalizeOpacity(JSONObject()).isNaN())
    }

    @Test
    fun subscribe_entities_dispatches_isolated_shallow_snapshot_and_clears_cache() {
        val handler = SubscribeEntitiesHandler()
        val received = mutableListOf<Triple<String, String, JSONObject>>()
        var stateChangedCalls = 0
        val listener = object : HomeAssistantListener {
            override fun onEntitiesFetched(categories: List<CategoryItem>) {}
            override fun onEntityStateChanged(entityId: String, newState: String) { stateChangedCalls++ }
            override fun onEntityStateUpdated(entityId: String, newState: String, attributes: JSONObject) {
                received += Triple(entityId, newState, attributes)
            }
            override fun onCameraRequest(req: CameraRequest) {}
        }
        val bridge = object : HaClientBridge {
            override val listener = listener
            override val knownIds = ConcurrentHashMap.newKeySet<String>()
            override fun getContext() = null
            override fun fireEvent(type: String, data: JSONObject) = true
            override fun send(obj: JSONObject) = true
            override fun nextId() = 1
            override fun updateConnectionState(state: ConnectionState) {}
            override fun getLatestStatesJson(): JSONArray? = null
        }

        val addEvent = JSONObject().put(
            "a",
            JSONObject().put(
                "light.kitchen",
                JSONObject().put("s", "on").put("a", JSONObject().put("brightness", 200))
            )
        )
        handler.handle(addEvent, bridge)
        assertEquals(1, received.size)
        assertEquals(0, stateChangedCalls)
        val firstSnapshot = received[0].third

        val deltaEvent = JSONObject().put(
            "c",
            JSONObject().put(
                "light.kitchen",
                JSONObject().put("+", JSONObject().put("a", JSONObject().put("brightness", 50)))
            )
        )
        handler.handle(deltaEvent, bridge)
        assertEquals(2, received.size)
        val secondSnapshot = received[1].third

        // Mutating/updating delta must NOT mutate earlier snapshot shared with compose/cache
        assertNotSame(firstSnapshot, secondSnapshot)
        assertEquals(200, firstSnapshot.getInt("brightness"))
        assertEquals(50, secondSnapshot.getInt("brightness"))

        handler.clearCache()
        val deltaAfterClear = JSONObject().put(
            "c",
            JSONObject().put(
                "light.kitchen",
                JSONObject().put("+", JSONObject().put("s", "off"))
            )
        )
        handler.handle(deltaAfterClear, bridge)
        assertEquals(3, received.size)
        assertNull(received[2].third.opt("brightness")?.takeIf { it == 50 })
    }

    @Test
    fun sanitize_rtsp_userinfo_does_not_double_encode_percent_escapes() {
        val inUrl = "rtsp://admin:N%40n33k123@192.168.5.199:554/h264Preview_01_sub"
        assertEquals(inUrl, CameraPipController.sanitizeRtspUserInfo(inUrl))

        val rawUrl = "rtsp://admin:N@n33k!@192.168.5.199:554/h264Preview_01_sub"
        assertEquals("rtsp://admin:N%40n33k%21@192.168.5.199:554/h264Preview_01_sub", CameraPipController.sanitizeRtspUserInfo(rawUrl))
    }

    @Test
    fun go2rtc_url_strips_query_to_avoid_rtsp_setup_400() {
        val base = "rtsp://192.168.1.146:8554/front_door?video&audio"
        assertEquals("rtsp://192.168.1.146:8554/front_door", CameraPipController.formatGo2RtcUrl(base, muteAudio = true))
        assertEquals("rtsp://192.168.1.146:8554/front_door", CameraPipController.formatGo2RtcUrl(base, muteAudio = false))
    }

    @Test
    fun fast_reconnect_works_without_saved_entities_and_call_service_uses_target_only() {
        assertTrue(HomeAssistantClient.shouldUseFastReconnect(useEntitySubscription = true, hasDiscoveredWatchIds = true))
        assertFalse(HomeAssistantClient.shouldUseFastReconnect(useEntitySubscription = false, hasDiscoveredWatchIds = true))

        val msg = HomeAssistantClient.buildCallServiceMessage(
            commandId = 9,
            domain = "light",
            service = "turn_on",
            entityId = "light.kitchen",
            data = JSONObject().put("entity_id", "light.kitchen").put("brightness", 128)
        )
        assertEquals("light.kitchen", msg.getJSONObject("target").getString("entity_id"))
        val sData = msg.getJSONObject("service_data")
        assertFalse(sData.has("entity_id"))
        assertEquals(128, sData.getInt("brightness"))
    }

    @Test
    fun semver_comparison_identifies_v180_newer_than_v170() {
        assertTrue(AppUpdateManager.compareSemVer("v1.8.0", "1.7.0") > 0)
        assertTrue(AppUpdateManager.compareSemVer("v1.8.6", "1.8.5") > 0)
        assertTrue(AppUpdateManager.compareSemVer("v1.8.7", "1.8.6") > 0)
        assertTrue(AppUpdateManager.compareSemVer("v1.8.8", "1.8.7") > 0)
        assertTrue(AppUpdateManager.compareSemVer("v1.9.0", "1.8.8") > 0)
        assertTrue(AppUpdateManager.compareSemVer("v1.9.1", "1.9.0") > 0)
        assertTrue(AppUpdateManager.compareSemVer("v1.9.2", "1.9.1") > 0)
        assertTrue(AppUpdateManager.compareSemVer("v1.9.3", "1.9.2") > 0)
        assertTrue(AppUpdateManager.compareSemVer("v1.9.6", "1.9.5") > 0)
        assertTrue(AppUpdateManager.compareSemVer("v1.9.7", "1.9.6") > 0)
        assertTrue(AppUpdateManager.compareSemVer("v1.9.8", "1.9.7") > 0)
        assertTrue(AppUpdateManager.compareSemVer("v1.9.9", "1.9.8") > 0)
        assertTrue(AppUpdateManager.compareSemVer("v2.0.0", "1.9.9") > 0)
        assertTrue(AppUpdateManager.compareSemVer("v2.0.1", "2.0.0") > 0)
        assertTrue(AppUpdateManager.compareSemVer("v2.0.2", "2.0.1") > 0)
        assertEquals(0, AppUpdateManager.compareSemVer("v1.8.0", "1.8.0"))
        assertEquals("1.8.6", AppUpdateManager.getVersionName(42))
        assertEquals("1.8.7", AppUpdateManager.getVersionName(43))
        assertEquals("1.8.8", AppUpdateManager.getVersionName(44))
        assertEquals("1.9.0", AppUpdateManager.getVersionName(45))
        assertEquals("1.9.1", AppUpdateManager.getVersionName(46))
        assertEquals("1.9.2", AppUpdateManager.getVersionName(47))
        assertEquals("1.9.3", AppUpdateManager.getVersionName(48))
        assertEquals("1.9.5", AppUpdateManager.getVersionName(49))
        assertEquals("1.9.6", AppUpdateManager.getVersionName(50))
        assertEquals("1.9.7", AppUpdateManager.getVersionName(51))
        assertEquals("1.9.8", AppUpdateManager.getVersionName(52))
        assertEquals("1.9.9", AppUpdateManager.getVersionName(53))
        assertEquals("2.0.0", AppUpdateManager.getVersionName(54))
        assertEquals("2.0.1", AppUpdateManager.getVersionName(55))
        assertEquals("2.0.2", AppUpdateManager.getVersionName(56))
    }

    @Test
    fun parse_negotiated_video_codec_and_snapshot_trim_work() {
        val h265Answer = """
            v=0
            o=- 1 1 IN IP4 0.0.0.0
            s=-
            t=0 0
            m=video 9 UDP/TLS/RTP/SAVPF 96 97
            a=rtpmap:96 H265/90000
            a=rtpmap:97 rtx/90000
        """.trimIndent()
        assertEquals("webrtc:h265", dev.trooped.tvquickbars.camera.parseNegotiatedVideoCodecFromSdp(h265Answer))

        val h264Answer = """
            v=0
            m=video 9 UDP/TLS/RTP/SAVPF 102
            a=rtpmap:102 H264/90000
        """.trimIndent()
        assertEquals("webrtc:h264", dev.trooped.tvquickbars.camera.parseNegotiatedVideoCodecFromSdp(h264Answer))
        assertEquals("webrtc:h264", dev.trooped.tvquickbars.camera.parseNegotiatedVideoCodecFromSdp(null))

        assertTrue(dev.trooped.tvquickbars.camera.preferH265ForUrl("http://192.168.1.146:8788/api/v1/webrtc?src=porch_zoom_hd"))
        assertFalse(dev.trooped.tvquickbars.camera.preferH265ForUrl("http://192.168.1.146:8788/api/v1/webrtc?src=front_door"))

        CameraPipController.clearPrefetchedSnapshots()
        CameraPipController.putPrefetchedSnapshot("http://192.168.1.146:8788/api/v1/frame/porch_zoom_hd", byteArrayOf(1, 2, 3))
        assertEquals(1, CameraPipController.prefetchedSnapshotCount())
        assertEquals(1, CameraPipController.clearPrefetchedSnapshots())
        assertEquals(0, CameraPipController.prefetchedSnapshotCount())
    }

    @Test
    fun max_slots_unlocks_four_corners_on_tegra_shield_tube_and_caps_non_tegra_2gb() {
        assertTrue(
            CameraPipController.isTegraOrShieldHardware(
                manufacturer = "NVIDIA",
                model = "SHIELD Android TV",
                hardware = "sif",
                board = "tegra"
            )
        )
        assertEquals(
            4,
            CameraPipController.resolveEffectiveMaxSlots(
                configured = 4,
                totalRamMb = 1941L,
                availRamMb = 590L,
                isTegraShield = true
            )
        )
        assertEquals(
            2,
            CameraPipController.resolveEffectiveMaxSlots(
                configured = 4,
                totalRamMb = 1941L,
                availRamMb = 120L,
                isTegraShield = true
            )
        )

        assertFalse(
            CameraPipController.isTegraOrShieldHardware(
                manufacturer = "Google",
                model = "Chromecast",
                hardware = "amlogic",
                board = "sabrina"
            )
        )
        assertEquals(
            2,
            CameraPipController.resolveEffectiveMaxSlots(
                configured = 4,
                totalRamMb = 1936L,
                availRamMb = 950L,
                isTegraShield = false
            )
        )
    }

    @Test
    fun open_handler_extend_only_normalizes_action_and_suppresses_toasts() {
        val handler = QuickBarsOpenHandler()

        val slotOnly = handler.parseActionRequest(
            JSONObject()
                .put("action", "extend_only")
                .put("slot", "top_right")
                .put("auto_hide", 5)
                .put("show_toast", true)
        )!!
        assertEquals("extend_only", slotOnly.action)
        assertEquals("top_right", slotOnly.slot)
        assertEquals(5, slotOnly.autoHideSec)
        assertEquals(false, slotOnly.showToggleToast)

        val extendAlias = handler.parseActionRequest(
            JSONObject()
                .put("action", "extend")
                .put("rtsp_url", "rtsp://192.168.1.146:8554/porch_left")
                .put("camera_entity", "camera.porch_fluent_lens_0")
                .put("auto_hide", 12)
        )!!
        assertEquals("extend_only", extendAlias.action)
        assertEquals("rtsp://192.168.1.146:8554/porch_left", extendAlias.rtspUrl)
        assertEquals("camera.porch_fluent_lens_0", extendAlias.cameraEntity)
        assertEquals(12, extendAlias.autoHideSec)
        assertEquals(false, extendAlias.showToggleToast)

        assertNull(handler.parseActionRequest(JSONObject().put("camera_entity", "camera.porch_fluent_lens_0")))
    }

    @Test
    fun safe_peer_connection_handle_guards_active_access_and_pre_disposal() {
        val disposedItems = mutableListOf<String>()
        val directExecutor = java.util.concurrent.Executor { it.run() }

        val normal = dev.trooped.tvquickbars.camera.SafePeerConnectionHandle<String> { disposedItems += it }
        assertFalse(normal.isDisposed)
        assertTrue(normal.attachOrRelease("pc1", directExecutor))
        assertEquals("pc1_sdp", normal.withActive { "${it}_sdp" })
        normal.releaseAsync(directExecutor)
        assertTrue(normal.isDisposed)
        assertEquals(listOf("pc1"), disposedItems)
        assertNull(normal.withActive { "${it}_after" })
        normal.releaseAsync(directExecutor)
        assertEquals(listOf("pc1"), disposedItems)

        val preDisposed = dev.trooped.tvquickbars.camera.SafePeerConnectionHandle<String> { disposedItems += it }
        preDisposed.releaseAsync(directExecutor)
        assertTrue(preDisposed.isDisposed)
        assertFalse(preDisposed.attachOrRelease("pc2", directExecutor))
        assertEquals(listOf("pc1", "pc2"), disposedItems)
        assertNull(preDisposed.withActive { it })
    }

    @Test
    fun open_handler_deduplicates_identical_event_context_ids() {
        assertFalse(QuickBarsOpenHandler.isDuplicateEventContextId(null))
        assertFalse(QuickBarsOpenHandler.isDuplicateEventContextId(""))
        assertFalse(QuickBarsOpenHandler.isDuplicateEventContextId("null"))
        val ctx1 = "01MB6F_UNIT_TEST_CTX_1"
        val ctx2 = "01MB6F_UNIT_TEST_CTX_2"
        assertFalse(QuickBarsOpenHandler.isDuplicateEventContextId(ctx1))
        assertTrue(QuickBarsOpenHandler.isDuplicateEventContextId(ctx1))
        assertFalse(QuickBarsOpenHandler.isDuplicateEventContextId(ctx2))

        val sharedCtx = "01MB6F_SHARED_AUTOMATION_CTX"
        val ev1 = JSONObject()
            .put("context", JSONObject().put("id", sharedCtx))
            .put("time_fired", "2026-12-31T18:07:00.619+00:00")
        val ev1Dup = JSONObject()
            .put("context", JSONObject().put("id", sharedCtx))
            .put("time_fired", "2026-12-31T18:07:00.619+00:00")
        val ev2 = JSONObject()
            .put("context", JSONObject().put("id", sharedCtx))
            .put("time_fired", "2026-12-31T18:07:04.128+00:00")
        val evNoTime = JSONObject()
            .put("context", JSONObject().put("id", "01MB6F_NO_TIME_CTX"))

        val key1 = QuickBarsOpenHandler.buildEventDedupKey(ev1)
        val key1Dup = QuickBarsOpenHandler.buildEventDedupKey(ev1Dup)
        val key2 = QuickBarsOpenHandler.buildEventDedupKey(ev2)
        assertEquals(key1, key1Dup)
        assertFalse(key1 == key2)
        assertEquals("01MB6F_NO_TIME_CTX", QuickBarsOpenHandler.buildEventDedupKey(evNoTime))
        assertFalse(QuickBarsOpenHandler.isDuplicateEventContextId(key1))
        assertTrue(QuickBarsOpenHandler.isDuplicateEventContextId(key1Dup))
        assertFalse(QuickBarsOpenHandler.isDuplicateEventContextId(key2))
    }

    @Test
    fun normalize_sdp_crlf_always_terminates_lines_with_crlf() {
        val raw = "v=0\no=- 1 1 IN IP4 0.0.0.0\n\na=candidate:1 1 udp 1 192.168.1.146 8555 typ host"
        val normalized = dev.trooped.tvquickbars.camera.normalizeSdpCrlf(raw)
        assertTrue(normalized.endsWith("\r\n"))
        assertFalse(normalized.contains("\r\n\r\n"))
        assertEquals("v=0\r\no=- 1 1 IN IP4 0.0.0.0\r\na=candidate:1 1 udp 1 192.168.1.146 8555 typ host\r\n", normalized)
    }

    @Test
    fun target_matcher_identifies_app_id_and_invalidates_cleanly() {
        dev.trooped.tvquickbars.ha.ws.TargetMatcher.invalidateCache()
        assertTrue(
            dev.trooped.tvquickbars.ha.ws.TargetMatcher.matchesWithIdentity(
                JSONObject().put("target_ids", JSONArray().put("3NNZ59AM")),
                "3NNZ59AM",
                setOf("3nnz59am", "dining_shield")
            )
        )
        assertFalse(
            dev.trooped.tvquickbars.ha.ws.TargetMatcher.matchesWithIdentity(
                JSONObject().put("target_ids", JSONArray()),
                "3NNZ59AM",
                setOf("3nnz59am", "dining_shield")
            )
        )
    }

    @Test
    fun fleetd_endpoint_derivation_and_webrtc_request_parsing_work() {
        assertEquals(
            null to "http://192.168.1.146:8788/api/v1/frame/front_door",
            CameraPipController.deriveFleetdEndpoints("rtsp://192.168.1.146:8554/front_door")
        )
        assertEquals(
            null to "http://192.168.1.146:8788/api/v1/frame/porch_left",
            CameraPipController.deriveFleetdEndpoints("rtsp://192.168.1.146:8554/porch_zoom_hd")
        )
        assertEquals(
            "http://192.168.1.146:8788/api/v1/webrtc?src=grill_zoom_hd" to "http://192.168.1.146:8788/api/v1/frame/grill_corner_left",
            CameraPipController.deriveFleetdEndpoints("rtsp://192.168.1.146:8554/grill_zoom_hd", preferWebRtc = true)
        )
        assertEquals(
            "http://192.168.1.146:8788/api/v1/webrtc?src=nest_garage" to "http://192.168.1.146:8788/api/v1/frame/nest_garage",
            CameraPipController.deriveFleetdEndpoints("rtsp://192.168.1.146:8554/nest_garage")
        )
        assertEquals(
            null to null,
            CameraPipController.deriveFleetdEndpoints("rtsp://192.168.1.146:8554/quad_mosaic")
        )
        assertEquals(
            null to null,
            CameraPipController.deriveFleetdEndpoints("rtsp://192.168.5.199:554/h264Preview_01_sub")
        )
        assertEquals(
            null to "http://192.168.1.146:8788/api/v1/frame/front_door",
            CameraPipController.deriveFleetdEndpoints("rtsp://192.168.1.146:8554/front_door", preferWebRtc = false)
        )
        assertTrue(CameraPipController.shouldPreferWebRtcByDefault("rtsp://192.168.1.146:8554/nest_backyard"))
        assertFalse(CameraPipController.shouldPreferWebRtcByDefault("rtsp://192.168.1.146:8554/porch_zoom_hd"))
        assertEquals("porch_left", CameraPipController.resolveWideSnapshotStream("porch_zoom_hd"))
        assertEquals("grill_corner_left", CameraPipController.resolveWideSnapshotStream("grill_zoom_hd"))

        val parsed = QuickBarsOpenHandler().parseCameraRequest(
            JSONObject()
                .put("rtsp_url", "rtsp://192.168.1.146:8554/nest_garage")
                .put("webrtc_url", "http://192.168.1.146:8788/api/v1/webrtc?src=nest_garage")
                .put("prefer_webrtc", false)
        )
        assertEquals("http://192.168.1.146:8788/api/v1/webrtc?src=nest_garage", parsed.webrtcUrl)
        assertEquals(false, parsed.preferWebRtc)
    }

    @Test
    fun nest_stream_helpers_identify_go2rtc_nest_paths_and_fast_frame_urls() {
        assertTrue(CameraPipController.isGo2RtcNestStream("rtsp://192.168.1.146:8554/nest_garage"))
        assertTrue(CameraPipController.isGo2RtcNestStream("rtsp://192.168.1.146:8554/nest_front_door"))
        assertFalse(CameraPipController.isGo2RtcNestStream("rtsp://192.168.1.146:8554/front_door"))
        assertFalse(CameraPipController.isGo2RtcNestStream(null))

        assertTrue(dev.trooped.tvquickbars.camera.isNestFastSnapshotUrl("http://192.168.1.146:8788/api/v1/frame/nest_garage"))
        assertFalse(dev.trooped.tvquickbars.camera.isNestFastSnapshotUrl("http://192.168.1.146:8788/api/v1/frame/front_door"))
        assertFalse(dev.trooped.tvquickbars.camera.isNestFastSnapshotUrl(null))
    }

    @Test
    fun parse_fade_end_opacity_handles_percent_fraction_boolean_and_blank() {
        assertEquals(0.20f, QuickBarsOpenHandler.parseFadeEndOpacity(JSONObject().put("fade_to_opacity", 20))!!, 0.001f)
        assertEquals(0.20f, QuickBarsOpenHandler.parseFadeEndOpacity(JSONObject().put("fade_to_opacity", 0.20))!!, 0.001f)
        assertEquals(0.20f, QuickBarsOpenHandler.parseFadeEndOpacity(JSONObject().put("fade_opacity", true))!!, 0.001f)
        assertNull(QuickBarsOpenHandler.parseFadeEndOpacity(JSONObject().put("fade_to_opacity", "")))
        assertNull(QuickBarsOpenHandler.parseFadeEndOpacity(JSONObject().put("fade_to_opacity", "none")))
        assertNull(QuickBarsOpenHandler.parseFadeEndOpacity(JSONObject()))

        assertEquals(1.00f, CameraPipController.computeFadeAlpha(1.0f, 0.20f, 0L, 25_000L), 0.001f)
        assertEquals(0.60f, CameraPipController.computeFadeAlpha(1.0f, 0.20f, 12_500L, 25_000L), 0.001f)
        assertEquals(0.20f, CameraPipController.computeFadeAlpha(1.0f, 0.20f, 25_000L, 25_000L), 0.001f)

        assertEquals(0.72f, CameraPipController.computeInitialAlpha(1.0f, 0.20f, isPinned = false, autoHideTimeout = 25), 0.001f)
        assertEquals(0.65f, CameraPipController.computeInitialAlpha(0.65f, 0.20f, isPinned = false, autoHideTimeout = 25), 0.001f)
        assertEquals(0.15f, CameraPipController.computeInitialAlpha(0.15f, null, isPinned = false, autoHideTimeout = 25), 0.001f)
        assertEquals(0.65f, CameraPipController.computeInitialAlpha(0.65f, null, isPinned = false, autoHideTimeout = 25), 0.001f)
        assertEquals(1.00f, CameraPipController.computeInitialAlpha(1.0f, 0.20f, isPinned = true, autoHideTimeout = 25), 0.001f)
        assertEquals("1.8.5", AppUpdateManager.getVersionName(41))
        assertEquals("1.8.6", AppUpdateManager.getVersionName(42))
    }

    @Test
    fun hevc_fallback_mappings_and_group_codec_aggregation_work() {
        assertEquals(
            "rtsp://192.168.1.146:8554/porch_left",
            CameraPipController.mapRtspToWarmH264Fallback("rtsp://192.168.1.146:8554/porch_zoom_hd")
        )
        assertEquals(
            "rtsp://192.168.1.146:8554/grill_corner_left",
            CameraPipController.mapRtspToWarmH264Fallback("rtsp://192.168.1.146:8554/grill_zoom")
        )
        assertEquals(
            "rtsp://192.168.1.146:8554/front_door",
            CameraPipController.mapRtspToWarmH264Fallback("rtsp://192.168.1.146:8554/front_door")
        )
        assertEquals(
            "http://192.168.1.146:8788/api/v1/webrtc?src=porch_zoom",
            dev.trooped.tvquickbars.camera.mapWebRtcUrlToH264Retry("http://192.168.1.146:8788/api/v1/webrtc?src=porch_zoom_hd")
        )
        assertNull(
            dev.trooped.tvquickbars.camera.mapWebRtcUrlToH264Retry("http://192.168.1.146:8788/api/v1/webrtc?src=front_door")
        )
        assertEquals(
            "webrtc:h265+h264",
            CameraPipController.aggregateGroupCodecs(listOf("webrtc:h264", "webrtc:h265", "webrtc:h264"))
        )
        assertEquals(
            "webrtc:h265",
            CameraPipController.aggregateGroupCodecs(listOf("webrtc:h265"))
        )
        assertEquals(
            "rtsp:h265+h264",
            CameraPipController.aggregateGroupCodecs(listOf("rtsp:h264", "rtsp:h265"))
        )
        assertEquals(
            "rtsp:h265+rtsp:h264+webrtc:h264",
            CameraPipController.aggregateGroupCodecs(listOf("webrtc:h264", "rtsp:h264", "rtsp:h265"))
        )
        assertEquals("rtsp:h265", dev.trooped.tvquickbars.camera.formatRtspActiveCodec("video/hevc", "hvc1.1.6.L150"))
        assertEquals("rtsp:h264", dev.trooped.tvquickbars.camera.formatRtspActiveCodec("video/avc", "avc1.640033"))
        assertEquals("rtsp:h265", dev.trooped.tvquickbars.camera.formatRtspActiveCodec(null, "hev1.1.6.L150"))
    }

    @Test
    fun hevc_ice_tcp_preference_and_extend_fade_continuity_work() {
        val answerWithTcpAndUdp = """
            v=0
            m=video 9 UDP/TLS/RTP/SAVPF 96
            a=candidate:1 1 udp 2113929215 192.168.1.146 8555 typ host
            a=candidate:2 1 tcp 1518280447 192.168.1.146 8555 typ host tcptype passive
        """.trimIndent()
        val answerUdpOnly = """
            v=0
            m=video 9 UDP/TLS/RTP/SAVPF 96
            a=candidate:1 1 udp 2113929215 192.168.1.146 8555 typ host
        """.trimIndent()

        val (tcpAnswer, tcpMode) = dev.trooped.tvquickbars.camera.preferTcpCandidatesIfAvailable(answerWithTcpAndUdp)
        assertEquals("tcp", tcpMode)
        assertTrue(tcpAnswer.contains(" tcp "))
        assertFalse(tcpAnswer.contains(" udp 2113929215"))

        val (udpFallbackAnswer, udpFallbackMode) = dev.trooped.tvquickbars.camera.preferTcpCandidatesIfAvailable(answerUdpOnly)
        assertEquals("udp", udpFallbackMode)
        assertTrue(udpFallbackAnswer.contains(" udp "))

        assertEquals(0.45f, CameraPipController.computeEffectiveFadeStartAlpha(0.90f, 0.20f, 0.45f, preserveCurrentAlpha = true), 0.001f)
        assertEquals(0.20f, CameraPipController.computeEffectiveFadeStartAlpha(0.90f, 0.20f, 0.05f, preserveCurrentAlpha = true), 0.001f)
        assertEquals(0.90f, CameraPipController.computeEffectiveFadeStartAlpha(0.90f, 0.20f, 0.45f, preserveCurrentAlpha = false), 0.001f)
        assertEquals("2.0.4", AppUpdateManager.getVersionName(58))
        assertEquals("2.0.5", AppUpdateManager.getVersionName(59))
    }

    @Test
    fun pip_size_normalization_and_dimensions_cover_all_presets() {
        assertEquals("small", AppPrefs.normalizePipSize("Small"))
        assertEquals("medium", AppPrefs.normalizePipSize("MEDIUM"))
        assertEquals("large", AppPrefs.normalizePipSize("lg"))
        assertEquals("xl", AppPrefs.normalizePipSize("Extra Large"))
        assertEquals("xl", AppPrefs.normalizePipSize("x-large"))
        assertEquals("fullscreen", AppPrefs.normalizePipSize("Full Screen"))
        assertNull(AppPrefs.normalizePipSize("invalid_size"))

        assertEquals(200 to 112, CameraPipController.baseDimensionsForSizeKey("small"))
        assertEquals(280 to 158, CameraPipController.baseDimensionsForSizeKey("medium"))
        assertEquals(360 to 202, CameraPipController.baseDimensionsForSizeKey("large"))
        assertEquals(480 to 270, CameraPipController.baseDimensionsForSizeKey("xl"))

        assertEquals("xl", QuickBarsConfigHandler.normalizeSizeConfig(JSONObject().put("default_size", "Extra Large")))
        assertEquals("large", QuickBarsConfigHandler.normalizeSizeConfig(JSONObject().put("pip_size", "large")))
        assertEquals("fullscreen", QuickBarsConfigHandler.normalizeSizeConfig(JSONObject().put("size", "fullscreen")))
        assertNull(QuickBarsConfigHandler.normalizeSizeConfig(JSONObject()))
    }
}
