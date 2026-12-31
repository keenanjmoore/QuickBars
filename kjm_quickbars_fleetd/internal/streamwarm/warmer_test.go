package streamwarm

import (
	"bufio"
	"context"
	"encoding/binary"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestValidationAndMappingHelpers(t *testing.T) {
	valid := []string{"front_door", "porch_left", "nest_garage_raw", "a", "cam_01"}
	for _, s := range valid {
		if !IsValidStreamName(s) {
			t.Errorf("expected IsValidStreamName(%q)=true", s)
		}
	}

	invalid := []string{"", "exec:ffmpeg", "../config", "rtsp://127.0.0.1/x", "front_door?video", "FrontDoor", "a.b"}
	for _, s := range invalid {
		if IsValidStreamName(s) {
			t.Errorf("expected IsValidStreamName(%q)=false", s)
		}
	}

	if got := MapWebRTCStream("nest_garage"); got != "nest_garage_raw" {
		t.Fatalf("MapWebRTCStream(nest_garage) = %q, want nest_garage_raw", got)
	}
	if got := MapWebRTCStream("nest_garage_raw"); got != "nest_garage_raw" {
		t.Fatalf("MapWebRTCStream(nest_garage_raw) = %q, want nest_garage_raw", got)
	}
	if got := MapWebRTCStream("front_door"); got != "front_door" {
		t.Fatalf("MapWebRTCStream(front_door) = %q, want front_door", got)
	}
	h265Offer := []byte("v=0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96 98\r\na=rtpmap:96 H265/90000\r\n")
	h264Offer := []byte("v=0\r\nm=video 9 UDP/TLS/RTP/SAVPF 98\r\na=rtpmap:98 H264/90000\r\n")
	if got := MapWebRTCStreamForOffer("porch_zoom_hd", h265Offer); got != "porch_zoom_hd" {
		t.Fatalf("MapWebRTCStreamForOffer(porch_zoom_hd, H265) = %q, want porch_zoom_hd", got)
	}
	if got := MapWebRTCStreamForOffer("porch_zoom_hd", h264Offer); got != "porch_right" {
		t.Fatalf("MapWebRTCStreamForOffer(porch_zoom_hd, H264) = %q, want porch_right", got)
	}
	if got := MapWebRTCStreamForOffer("grill_zoom_hd", h264Offer); got != "grill_corner_right" {
		t.Fatalf("MapWebRTCStreamForOffer(grill_zoom_hd, H264) = %q, want grill_corner_right", got)
	}
	if got := resolveFrameCacheStream("porch_zoom"); got != "porch_left" {
		t.Fatalf("resolveFrameCacheStream(porch_zoom) = %q, want porch_left", got)
	}
	if got := resolveFrameCacheStream("porch_zoom_hd"); got != "porch_left" {
		t.Fatalf("resolveFrameCacheStream(porch_zoom_hd) = %q, want porch_left", got)
	}
	if got := resolveFrameCacheStream("porch_right"); got != "porch_left" {
		t.Fatalf("resolveFrameCacheStream(porch_right) = %q, want porch_left", got)
	}
	if got := resolveFrameCacheStream("grill_zoom_hd"); got != "grill_corner_left" {
		t.Fatalf("resolveFrameCacheStream(grill_zoom_hd) = %q, want grill_corner_left", got)
	}
	if got := resolveFrameCacheStream("grill_corner_right"); got != "grill_corner_left" {
		t.Fatalf("resolveFrameCacheStream(grill_corner_right) = %q, want grill_corner_left", got)
	}

	if got := NestStreamForStateChange("binary_sensor.garage_person_occupancy", "on", "off"); got != "nest_garage_raw" {
		t.Fatalf("unexpected garage binary mapping: %q", got)
	}
	if got := NestStreamForStateChange("binary_sensor.garage_person_occupancy", "off", "on"); got != "" {
		t.Fatalf("expected off transition to ignore, got %q", got)
	}
	freshNew := time.Now().UTC().Format(time.RFC3339)
	freshOld := time.Now().UTC().Add(-10 * time.Minute).Format(time.RFC3339)
	if got := NestStreamForStateChange("event.front_door_front_door_camera_chime", freshNew, freshOld); got != "nest_front_door_raw" {
		t.Fatalf("unexpected front door event mapping: %q", got)
	}
	if got := NestStreamForStateChange("event.backyard_motion", freshNew, freshOld); got != "nest_backyard_raw" {
		t.Fatalf("unexpected backyard event mapping: %q", got)
	}
	if got := NestStreamForStateChange("event.backyard_motion", "2026-10-01T14:33:42.905+00:00", freshOld); got != "" {
		t.Fatalf("expected stale event timestamp to be ignored, got %q", got)
	}
	if got := NestStreamForStateChange("event.backyard_motion", freshNew, freshNew); got != "" {
		t.Fatalf("expected unchanged event timestamp to be ignored, got %q", got)
	}
	if got := NestStreamForStateChangeAt("event.garage_motion", "2026-12-28T14:00:00", "2026-12-28T13:00:00", time.Date(2026, 12, 28, 14, 0, 15, 0, time.UTC)); got != "nest_garage_raw" {
		t.Fatalf("expected naive UTC ISO timestamp within 30s to match, got %q", got)
	}
	if got := NestStreamForStateChange("binary_sensor.grill_corner_left_person_occupancy", "on", "off"); got != "" {
		t.Fatalf("expected Reolink entity not to map to Nest, got %q", got)
	}
	if got := NestStreamForStateChange("binary_sensor.kitchen_fridge_door_motion_zha_motion", "on", "off"); got != "" {
		t.Fatalf("expected ZHA PIR kitchen sensor not to map to Nest, got %q", got)
	}
	if got := NestStreamForStateChange("binary_sensor.driveway_motion_zha_motion_7", "on", "off"); got != "" {
		t.Fatalf("expected ZHA PIR driveway sensor not to map to Nest, got %q", got)
	}
	if got := NestStreamForStateChange("switch.quickbars_nest_backyard_person_fallback", "on", "off"); got != "nest_backyard_raw" {
		t.Fatalf("unexpected switch fallback mapping: %q", got)
	}
	if got := NestStreamForStateChange("switch.quickbars_nest_backyard_person_fallback", "off", "on"); got != "" {
		t.Fatalf("expected switch off transition to ignore, got %q", got)
	}
	if got := NestStreamForStateChange("binary_sensor.quickbars_nest_front_door_chime_fallback", "on", "off"); got != "nest_front_door_raw" {
		t.Fatalf("unexpected front door chime fallback mapping: %q", got)
	}
	if got := NestStreamForStateChange("switch.backyard_light", "on", "off"); got != "" {
		t.Fatalf("expected unrelated switch not to map to Nest, got %q", got)
	}
}

func TestRTSPWarmerHandshakeAndFrameAndWebRTCProxy(t *testing.T) {
	// 1. Mock RTSP TCP server validating SETUP URI has NO '?video' suffix.
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()

	var (
		setupURIs []string
		mu        sync.Mutex
	)
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				r := bufio.NewReader(conn)
				for {
					reqLine, err := r.ReadString('\n')
					if err != nil {
						return
					}
					reqLine = strings.TrimRight(reqLine, "\r\n")
					if reqLine == "" {
						continue
					}
					cseq := "1"
					for {
						hLine, err := r.ReadString('\n')
						if err != nil {
							return
						}
						hLine = strings.TrimRight(hLine, "\r\n")
						if hLine == "" {
							break
						}
						if strings.HasPrefix(strings.ToLower(hLine), "cseq:") {
							cseq = strings.TrimSpace(strings.SplitN(hLine, ":", 2)[1])
						}
					}
					parts := strings.SplitN(reqLine, " ", 3)
					method := parts[0]
					uri := parts[1]
					switch method {
					case "DESCRIBE":
						sdp := "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=Test\r\nt=0 0\r\nm=video 0 RTP/AVP 96\r\na=control:trackID=0\r\n"
						fmt.Fprintf(conn, "RTSP/1.0 200 OK\r\nCSeq: %s\r\nContent-Type: application/sdp\r\nContent-Length: %d\r\n\r\n%s", cseq, len(sdp), sdp)
					case "SETUP":
						mu.Lock()
						setupURIs = append(setupURIs, uri)
						mu.Unlock()
						fmt.Fprintf(conn, "RTSP/1.0 200 OK\r\nCSeq: %s\r\nSession: ABC123;timeout=60\r\nTransport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n\r\n", cseq)
					case "PLAY":
						fmt.Fprintf(conn, "RTSP/1.0 200 OK\r\nCSeq: %s\r\nSession: ABC123\r\n\r\n", cseq)
						// Emit one interleaved RTP packet on channel 0 to mark stream warm.
						payload := []byte{0x80, 0x60, 0x00, 0x01, 0, 0, 0, 1, 0, 0, 0, 1, 0x65}
						var hdr [4]byte
						hdr[0] = '$'
						hdr[1] = 0
						binary.BigEndian.PutUint16(hdr[2:4], uint16(len(payload)))
						_, _ = conn.Write(append(hdr[:], payload...))
					case "OPTIONS":
						fmt.Fprintf(conn, "RTSP/1.0 200 OK\r\nCSeq: %s\r\nSession: ABC123\r\n\r\n", cseq)
					case "TEARDOWN":
						fmt.Fprintf(conn, "RTSP/1.0 200 OK\r\nCSeq: %s\r\n\r\n", cseq)
						return
					}
				}
			}(c)
		}
	}()

	// 2. Mock go2rtc HTTP server for /api/frame.jpeg and /api/webrtc.
	fakeJPEG := []byte{0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0xFF, 0xD9}
	var webrtcSrcs []string
	apiSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/api/frame.jpeg":
			w.Header().Set("Content-Type", "image/jpeg")
			_, _ = w.Write(fakeJPEG)
		case "/api/webrtc":
			src := r.URL.Query().Get("src")
			mu.Lock()
			webrtcSrcs = append(webrtcSrcs, src)
			mu.Unlock()
			if src == "nest_kitchen_raw" {
				w.Header().Set("Content-Type", "text/plain")
				w.WriteHeader(http.StatusBadRequest)
				_, _ = io.WriteString(w, "400 Bad Request")
				return
			}
			w.Header().Set("Content-Type", "application/sdp")
			w.WriteHeader(http.StatusCreated)
			_, _ = io.WriteString(w, "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\n")
		default:
			http.NotFound(w, r)
		}
	}))
	defer apiSrv.Close()

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	w := New(ctx, Config{
		RTSPAddr:          ln.Addr().String(),
		Go2RTCAPIBase:     apiSrv.URL,
		PersistentStreams: []string{"front_door"},
		AnyTVAwake:        func() bool { return true },
		FrameInterval:     100 * time.Millisecond,
		Logger:            slog.Default(),
	})

	// Wait up to 2s for warmer + initial frame cache to turn warm.
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		st := w.SnapshotStats()
		if st.WarmCount == 1 && st.CachedFrames >= 1 {
			break
		}
		time.Sleep(25 * time.Millisecond)
	}
	st := w.SnapshotStats()
	if st.WarmCount != 1 || st.WarmStreams[0] != "front_door" {
		t.Fatalf("expected front_door warm, got %+v", st)
	}
	mu.Lock()
	if len(setupURIs) == 0 || strings.Contains(setupURIs[0], "?video") {
		mu.Unlock()
		t.Fatalf("SETUP URI must omit ?video query, got %+v", setupURIs)
	}
	mu.Unlock()

	// Cached JPEG should be served with hit=true
	jpg, hit, err := w.GetFrame(ctx, "front_door")
	if err != nil || !hit || !IsValidJPEG(jpg) {
		t.Fatalf("expected valid cached JPEG HIT, got len=%d hit=%v err=%v", len(jpg), hit, err)
	}

	// WebRTC proxy maps nest_garage -> nest_garage_raw and passes 201 through
	code, ct, body, err := w.ProxyWebRTC(ctx, "nest_garage", "application/sdp", []byte("v=0\r\n"))
	if err != nil || code != http.StatusCreated || ct != "application/sdp" || !strings.Contains(string(body), "v=0") {
		t.Fatalf("unexpected WebRTC proxy result: code=%d ct=%q err=%v", code, ct, err)
	}

	// Upstream 400 passthrough for nest_kitchen -> nest_kitchen_raw (sets 10m cooldown)
	codeBad, _, _, err := w.ProxyWebRTC(ctx, "nest_kitchen", "application/sdp", []byte("v=0\r\n"))
	if err != nil || codeBad != http.StatusBadRequest {
		t.Fatalf("expected 400 passthrough, got %d err=%v", codeBad, err)
	}

	// Cooldown skips automatic prewarm while active, and explicit Prewarm clears it.
	if started, err := w.PrewarmAuto("nest_kitchen_raw", 30*time.Second); err != nil || started {
		t.Fatalf("expected PrewarmAuto skipped during cooldown, got started=%v err=%v", started, err)
	}
	if _, err := w.Prewarm("nest_kitchen_raw", 30*time.Second); err != nil {
		t.Fatalf("explicit Prewarm should succeed: %v", err)
	}

	// Injection attempt must fail validation
	if _, _, _, err := w.ProxyWebRTC(ctx, "exec:id", "application/sdp", []byte("v=0\r\n")); err == nil {
		t.Fatal("expected invalid stream injection to be rejected")
	}
}

func TestDynamicNestFrameRefreshAndTimeoutHandling(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()

	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				r := bufio.NewReader(conn)
				for {
					reqLine, err := r.ReadString('\n')
					if err != nil {
						return
					}
					reqLine = strings.TrimRight(reqLine, "\r\n")
					if reqLine == "" {
						continue
					}
					cseq := "1"
					for {
						hLine, err := r.ReadString('\n')
						if err != nil {
							return
						}
						hLine = strings.TrimRight(hLine, "\r\n")
						if hLine == "" {
							break
						}
						if strings.HasPrefix(strings.ToLower(hLine), "cseq:") {
							cseq = strings.TrimSpace(strings.SplitN(hLine, ":", 2)[1])
						}
					}
					method := strings.SplitN(reqLine, " ", 3)[0]
					switch method {
					case "DESCRIBE":
						sdp := "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=Nest\r\nt=0 0\r\nm=video 0 RTP/AVP 96\r\na=control:trackID=0\r\n"
						fmt.Fprintf(conn, "RTSP/1.0 200 OK\r\nCSeq: %s\r\nContent-Type: application/sdp\r\nContent-Length: %d\r\n\r\n%s", cseq, len(sdp), sdp)
					case "SETUP":
						fmt.Fprintf(conn, "RTSP/1.0 200 OK\r\nCSeq: %s\r\nSession: NEST1;timeout=60\r\nTransport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n\r\n", cseq)
					case "PLAY":
						fmt.Fprintf(conn, "RTSP/1.0 200 OK\r\nCSeq: %s\r\nSession: NEST1\r\n\r\n", cseq)
						payload := []byte{0x80, 0x60, 0x00, 0x01, 0, 0, 0, 1, 0, 0, 0, 1, 0x65}
						var hdr [4]byte
						hdr[0] = '$'
						hdr[1] = 0
						binary.BigEndian.PutUint16(hdr[2:4], uint16(len(payload)))
						_, _ = conn.Write(append(hdr[:], payload...))
					case "OPTIONS":
						fmt.Fprintf(conn, "RTSP/1.0 200 OK\r\nCSeq: %s\r\nSession: NEST1\r\n\r\n", cseq)
					case "TEARDOWN":
						fmt.Fprintf(conn, "RTSP/1.0 200 OK\r\nCSeq: %s\r\n\r\n", cseq)
						return
					}
				}
			}(c)
		}
	}()

	fakeJPEG := []byte{0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0xFF, 0xD9}
	var (
		mu         sync.Mutex
		frameCalls int
		delayOnce  = true
	)
	apiSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/api/frame.jpeg":
			mu.Lock()
			frameCalls++
			shouldDelay := delayOnce
			delayOnce = false
			mu.Unlock()
			if shouldDelay {
				// Exceeds old 2500ms timeout to verify DefaultNestFrameTimeout (6500ms).
				time.Sleep(2800 * time.Millisecond)
			}
			w.Header().Set("Content-Type", "image/jpeg")
			_, _ = w.Write(fakeJPEG)
		case "/api/webrtc":
			time.Sleep(2800 * time.Millisecond)
			w.Header().Set("Content-Type", "application/sdp")
			w.WriteHeader(http.StatusCreated)
			_, _ = io.WriteString(w, "v=0\r\no=- 1 1 IN IP4 0.0.0.0\r\n")
		default:
			http.NotFound(w, r)
		}
	}))
	defer apiSrv.Close()

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	w := New(ctx, Config{
		RTSPAddr:          ln.Addr().String(),
		Go2RTCAPIBase:     apiSrv.URL,
		PersistentStreams: []string{},
		AnyTVAwake:        func() bool { return true },
		FrameInterval:     60 * time.Millisecond,
		Logger:            slog.Default(),
	})

	// Cold GetFrame taking 2.8s must succeed for nest_garage -> nest_garage_raw.
	jpg, hit, err := w.GetFrame(ctx, "nest_garage")
	if err != nil || hit || !IsValidJPEG(jpg) {
		t.Fatalf("expected slow cold Nest frame MISS to succeed, got hit=%v err=%v", hit, err)
	}

	// ProxyWebRTC taking 2.8s must succeed and prewarm nest_garage_raw, and refresher must keep polling it.
	code, _, _, err := w.ProxyWebRTC(ctx, "nest_garage", "application/sdp", []byte("v=0\r\n"))
	if err != nil || code != http.StatusCreated {
		t.Fatalf("expected slow Nest WHEP handshake to succeed, got code=%d err=%v", code, err)
	}

	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		mu.Lock()
		calls := frameCalls
		mu.Unlock()
		st := w.SnapshotStats()
		if st.WarmCount == 1 && calls >= 2 {
			return
		}
		time.Sleep(40 * time.Millisecond)
	}
	mu.Lock()
	calls := frameCalls
	mu.Unlock()
	t.Fatalf("expected warm dynamic nest_garage_raw frame refresher calls >= 2, got calls=%d stats=%+v", calls, w.SnapshotStats())
}

func TestGetFrameSingleflightAndRateLimitCooldown(t *testing.T) {
	fakeJPEG := []byte{0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0xFF, 0xD9}
	var (
		mu        sync.Mutex
		hits      = map[string]int{}
		rateHits  = 0
	)
	apiSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		src := r.URL.Query().Get("src")
		switch r.URL.Path {
		case "/api/frame.jpeg":
			mu.Lock()
			hits[src]++
			mu.Unlock()
			if src == "nest_backyard_raw" {
				time.Sleep(150 * time.Millisecond)
			}
			w.Header().Set("Content-Type", "image/jpeg")
			_, _ = w.Write(fakeJPEG)
		case "/api/webrtc":
			mu.Lock()
			rateHits++
			mu.Unlock()
			w.Header().Set("Content-Type", "text/plain")
			w.WriteHeader(http.StatusTooManyRequests)
			_, _ = io.WriteString(w, "429 RESOURCE_EXHAUSTED")
		default:
			http.NotFound(w, r)
		}
	}))
	defer apiSrv.Close()

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	w := New(ctx, Config{
		Go2RTCAPIBase:     apiSrv.URL,
		PersistentStreams: []string{},
		AnyTVAwake:        func() bool { return true },
		Logger:            slog.Default(),
	})

	// 6 concurrent cold GetFrame callers for the same stream should coalesce into 1 upstream call.
	var wg sync.WaitGroup
	errs := make([]error, 6)
	for i := 0; i < 6; i++ {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			jpg, _, err := w.GetFrame(ctx, "nest_backyard")
			if err == nil && !IsValidJPEG(jpg) {
				err = fmt.Errorf("invalid jpeg")
			}
			errs[idx] = err
		}(i)
	}
	wg.Wait()
	for i, e := range errs {
		if e != nil {
			t.Fatalf("concurrent GetFrame[%d] err=%v", i, e)
		}
	}
	mu.Lock()
	gotCalls := hits["nest_backyard_raw"]
	mu.Unlock()
	if gotCalls != 1 {
		t.Fatalf("expected single-flight GetFrame to call upstream once, got %d", gotCalls)
	}

	// Nest 429 triggers 60s rate-limit cooldown blocking repeated WebRTC and frame calls.
	code, _, _, err := w.ProxyWebRTC(ctx, "nest_driveway", "application/sdp", []byte("v=0\r\n"))
	if err != nil || code != http.StatusTooManyRequests {
		t.Fatalf("expected 429 on first call, got code=%d err=%v", code, err)
	}
	code2, _, _, err := w.ProxyWebRTC(ctx, "nest_driveway", "application/sdp", []byte("v=0\r\n"))
	if err != nil || code2 != http.StatusTooManyRequests {
		t.Fatalf("expected immediate 429 cooldown response, got code=%d err=%v", code2, err)
	}
	mu.Lock()
	gotRateHits := rateHits
	mu.Unlock()
	if gotRateHits != 1 {
		t.Fatalf("expected second WebRTC call during 429 cooldown to short-circuit, got upstream hits=%d", gotRateHits)
	}
	if _, _, err := w.GetFrame(ctx, "nest_driveway"); err == nil {
		t.Fatal("expected GetFrame during active 429 cooldown to fail fast")
	}
}

func TestGetFrameStaleWhileRevalidateFallback(t *testing.T) {
	fakeJPEG := []byte{0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0xFF, 0xD9}
	var (
		mu       sync.Mutex
		failNext = false
	)
	apiSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/api/frame.jpeg" {
			http.NotFound(w, r)
			return
		}
		mu.Lock()
		shouldFail := failNext
		mu.Unlock()
		if shouldFail {
			w.WriteHeader(http.StatusInternalServerError)
			return
		}
		w.Header().Set("Content-Type", "image/jpeg")
		_, _ = w.Write(fakeJPEG)
	}))
	defer apiSrv.Close()

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	w := New(ctx, Config{
		Go2RTCAPIBase:     apiSrv.URL,
		PersistentStreams: []string{},
		AnyTVAwake:        func() bool { return true },
		FrameMaxAge:       40 * time.Millisecond,
		FrameMaxStale:     5 * time.Second,
		Logger:            slog.Default(),
	})

	// (a) Initial MISS -> cached HIT.
	jpg, status, err := w.GetFrameWithStatus(ctx, "grill_corner_left")
	if err != nil || status != "MISS" || !IsValidJPEG(jpg) {
		t.Fatalf("expected initial MISS valid JPEG, got status=%s err=%v", status, err)
	}
	jpg, status, err = w.GetFrameWithStatus(ctx, "grill_corner_left")
	if err != nil || status != "HIT" || !IsValidJPEG(jpg) {
		t.Fatalf("expected cached HIT, got status=%s err=%v", status, err)
	}
	jpg, status, err = w.GetFrameWithStatus(ctx, "grill_zoom_hd")
	if err != nil || status != "HIT" || !IsValidJPEG(jpg) {
		t.Fatalf("expected cached wide-lens HIT for grill_zoom_hd, got status=%s err=%v", status, err)
	}

	// (b) After FrameMaxAge expires and upstream returns HTTP 500, serve STALE fallback.
	time.Sleep(60 * time.Millisecond)
	mu.Lock()
	failNext = true
	mu.Unlock()
	jpg, status, err = w.GetFrameWithStatus(ctx, "grill_corner_left")
	if err != nil || status != "STALE" || !IsValidJPEG(jpg) {
		t.Fatalf("expected STALE fallback on upstream 500, got status=%s err=%v", status, err)
	}

	// (c) Uncached stream on HTTP 500 still returns an error.
	if _, _, err := w.GetFrameWithStatus(ctx, "porch_left"); err == nil {
		t.Fatal("expected error for uncached stream on upstream HTTP 500")
	}
}
