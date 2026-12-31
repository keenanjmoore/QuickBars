package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"

	"github.com/keenanjmoore/QuickBars/kjm_quickbars_fleetd/internal/adb"
	"github.com/keenanjmoore/QuickBars/kjm_quickbars_fleetd/internal/fleet"
	"github.com/keenanjmoore/QuickBars/kjm_quickbars_fleetd/internal/ha"
	"github.com/keenanjmoore/QuickBars/kjm_quickbars_fleetd/internal/streamwarm"
)

const daemonVersion = "2.0.2"

type options struct {
	ListenAddr    string               `json:"listen_addr"`
	RelayPort     int                  `json:"relay_port"`
	AdvertiseHost string               `json:"advertise_host"`
	GitHubRepo    string               `json:"github_repo"`
	ADBKeyPath    string               `json:"adb_key_path"`
	HABaseURL     string               `json:"ha_base_url"`
	HAWSURL       string               `json:"ha_ws_url"`
	HAToken       string               `json:"ha_token"`
	CacheDir      string               `json:"cache_dir"`
	Devices       []fleet.DeviceConfig `json:"devices,omitempty"`
}

func loadOptions(path string) options {
	opts := options{
		ListenAddr:    ":8788",
		RelayPort:     fleet.DefaultRelayPort,
		AdvertiseHost: "192.168.1.146",
		GitHubRepo:    fleet.DefaultGitHubRepo,
		ADBKeyPath:    "/homeassistant/.storage/androidtv_adbkey",
		HABaseURL:     "http://supervisor/core",
	}

	if b, err := os.ReadFile(path); err == nil {
		_ = json.Unmarshal(b, &opts)
	}

	if v := strings.TrimSpace(os.Getenv("LISTEN_ADDR")); v != "" {
		opts.ListenAddr = v
	}
	if v := strings.TrimSpace(os.Getenv("RELAY_PORT")); v != "" {
		if n, err := strconv.Atoi(v); err == nil && n > 0 {
			opts.RelayPort = n
		}
	}
	if v := strings.TrimSpace(os.Getenv("ADVERTISE_HOST")); v != "" {
		opts.AdvertiseHost = v
	}
	if v := strings.TrimSpace(os.Getenv("GITHUB_REPO")); v != "" {
		opts.GitHubRepo = v
	}
	if v := strings.TrimSpace(os.Getenv("ADB_KEY_PATH")); v != "" {
		opts.ADBKeyPath = v
	}
	if v := strings.TrimSpace(os.Getenv("HA_BASE_URL")); v != "" {
		opts.HABaseURL = v
	}
	if v := strings.TrimSpace(os.Getenv("HA_WS_URL")); v != "" {
		opts.HAWSURL = v
	}
	if v := strings.TrimSpace(os.Getenv("SUPERVISOR_TOKEN")); v != "" {
		opts.HAToken = v
	} else if v := strings.TrimSpace(os.Getenv("HA_TOKEN")); v != "" {
		opts.HAToken = v
	}
	if v := strings.TrimSpace(os.Getenv("CACHE_DIR")); v != "" {
		opts.CacheDir = v
	}
	if opts.CacheDir == "" {
		if st, err := os.Stat("/data"); err == nil && st.IsDir() {
			opts.CacheDir = "/data/cache"
		} else {
			opts.CacheDir = filepath.Join(os.TempDir(), "kjm_quickbars_fleetd")
		}
	}
	return opts
}

func main() {
	logger := slog.New(slog.NewTextHandler(os.Stdout, &slog.HandlerOptions{Level: slog.LevelInfo}))
	opts := loadOptions("/data/options.json")

	rootCtx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	signer, keyErr := adb.LoadSigner(
		opts.ADBKeyPath,
		"/config/.storage/androidtv_adbkey",
		"/homeassistant/.storage/androidtv_adbkey",
	)
	if keyErr != nil {
		logger.Warn("ADB private key not loaded; direct ADB fallback disabled until mounted",
			"path", opts.ADBKeyPath, "err", keyErr)
	} else {
		logger.Info("ADB RSA signer loaded", "path", opts.ADBKeyPath)
	}

	haClient := ha.NewClient(opts.HABaseURL, opts.HAWSURL, opts.HAToken, logger)
	mgr := fleet.NewManager(rootCtx, fleet.Config{
		GitHubRepo:    opts.GitHubRepo,
		AdvertiseHost: opts.AdvertiseHost,
		RelayPort:     opts.RelayPort,
		CacheDir:      opts.CacheDir,
		Devices:       opts.Devices,
	}, haClient, signer, logger)

	warmer := streamwarm.New(rootCtx, streamwarm.Config{
		RTSPAddr:      streamwarm.DefaultRTSPAddr,
		Go2RTCAPIBase: streamwarm.DefaultGo2RTCAPIBase,
		AnyTVAwake:    mgr.AnyTVAwake,
		Logger:        logger,
	})
	mgr.SetStateObserver(func(entityID, newState, oldState string) {
		if stream := streamwarm.NestStreamForStateChange(entityID, newState, oldState); stream != "" {
			if started, err := warmer.PrewarmAuto(stream, streamwarm.DefaultPrewarmTTL); err == nil && started {
				logger.Info("event-driven Nest RTSP prewarm started", "entity", entityID, "stream", stream)
			}
		}
	})

	haClient.SetHandlers(mgr.OnStateChanged, mgr.OnFleetEvent)

	// Start HA WebSocket subscriber + initial state sync + periodic resync.
	go haClient.RunWS(rootCtx)
	go func() {
		syncCtx, cancel := context.WithTimeout(rootCtx, 10*time.Second)
		if err := mgr.SyncStates(syncCtx); err != nil {
			logger.Warn("initial HA state sync failed (will retry)", "err", err)
		}
		cancel()

		ticker := time.NewTicker(5 * time.Minute)
		defer ticker.Stop()
		for {
			select {
			case <-rootCtx.Done():
				return
			case <-ticker.C:
				c, cancel := context.WithTimeout(rootCtx, 10*time.Second)
				_ = mgr.SyncStates(c)
				cancel()
			}
		}
	}()

	startedAt := time.Now()
	mux := newHTTPMux(mgr, haClient, warmer, signer != nil, startedAt, logger)
	srv := &http.Server{
		Addr:              opts.ListenAddr,
		Handler:           mux,
		ReadHeaderTimeout: 10 * time.Second,
	}

	go func() {
		<-rootCtx.Done()
		shutCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		_ = srv.Shutdown(shutCtx)
	}()

	logger.Info("kjm_quickbars_fleetd starting",
		"version", daemonVersion,
		"listen", opts.ListenAddr,
		"relay_port", opts.RelayPort,
		"advertise_host", opts.AdvertiseHost,
		"ha_url", opts.HABaseURL,
	)
	if err := srv.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
		logger.Error("HTTP server exited with error", "err", err)
		os.Exit(1)
	}
}

func newHTTPMux(mgr *fleet.Manager, haClient *ha.Client, warmer *streamwarm.Warmer, adbKeyLoaded bool, startedAt time.Time, logger *slog.Logger) http.Handler {
	mux := http.NewServeMux()

	mux.HandleFunc("/healthz", func(w http.ResponseWriter, r *http.Request) {
		statuses, cachedAPK := mgr.SnapshotStatus()
		online := 0
		for _, s := range statuses {
			if s.SensorState == "online" {
				online++
			}
		}
		wsConnected := haClient != nil && haClient.IsWSConnected()
		wsErr := ""
		if haClient != nil {
			wsErr = haClient.LastWSError()
		}
		var warmStats streamwarm.Stats
		if warmer != nil {
			warmStats = warmer.SnapshotStats()
		} else {
			warmStats.WarmStreams = []string{}
		}
		writeJSON(w, http.StatusOK, map[string]any{
			"ok":                true,
			"service":           "kjm_quickbars_fleetd",
			"version":           daemonVersion,
			"ha_ws_connected":   wsConnected,
			"ha_ws_error":       wsErr,
			"adb_key_loaded":    adbKeyLoaded,
			"uptime_sec":        int(time.Since(startedAt).Seconds()),
			"online_tvs":        online,
			"total_tvs":         len(statuses),
			"cached_apk":        cachedAPK,
			"warm_streams":      warmStats.WarmStreams,
			"warm_stream_count": warmStats.WarmCount,
			"cached_frames":     warmStats.CachedFrames,
		})
	})

	mux.HandleFunc("/api/v1/status", func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Query().Get("refresh") == "1" {
			_ = mgr.SyncStates(r.Context())
		}
		statuses, cachedAPK := mgr.SnapshotStatus()
		wsConnected := haClient != nil && haClient.IsWSConnected()
		var warmStats streamwarm.Stats
		if warmer != nil {
			warmStats = warmer.SnapshotStats()
		} else {
			warmStats.WarmStreams = []string{}
		}
		writeJSON(w, http.StatusOK, map[string]any{
			"ok":                true,
			"version":           daemonVersion,
			"ha_ws_connected":   wsConnected,
			"adb_key_loaded":    adbKeyLoaded,
			"devices":           statuses,
			"cached_apk":        cachedAPK,
			"warm_streams":      warmStats.WarmStreams,
			"warm_stream_count": warmStats.WarmCount,
			"cached_frames":     warmStats.CachedFrames,
		})
	})

	mux.HandleFunc("/api/v1/locator", func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			Target string `json:"target"`
			Mode   string `json:"mode"`
			MAC    string `json:"mac"`
		}
		if err := decodeBodyOrQuery(r, &body); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "invalid json: " + err.Error()})
			return
		}
		if body.Target == "" {
			body.Target = r.URL.Query().Get("target")
		}
		if body.Mode == "" {
			body.Mode = r.URL.Query().Get("mode")
		}
		if body.MAC == "" {
			body.MAC = r.URL.Query().Get("mac")
		}

		res, err := mgr.Locate(r.Context(), body.Target, body.Mode, body.MAC)
		if err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"ok": allOK(res), "results": res})
	})

	mux.HandleFunc("/api/v1/rebind", func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			Target string `json:"target"`
			Force  bool   `json:"force"`
		}
		if err := decodeBodyOrQuery(r, &body); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "invalid json: " + err.Error()})
			return
		}
		if body.Target == "" {
			body.Target = r.URL.Query().Get("target")
		}
		if r.URL.Query().Get("force") == "true" || r.URL.Query().Get("force") == "1" {
			body.Force = true
		}

		res, err := mgr.Rebind(r.Context(), body.Target, body.Force)
		if err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"ok": allOK(res), "results": res})
	})

	mux.HandleFunc("/api/v1/restore-adb", func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			Target string `json:"target"`
		}
		if err := decodeBodyOrQuery(r, &body); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "invalid json: " + err.Error()})
			return
		}
		if body.Target == "" {
			body.Target = r.URL.Query().Get("target")
		}

		res, err := mgr.RestoreADB(r.Context(), body.Target)
		if err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"ok": allOK(res), "results": res})
	})

	mux.HandleFunc("/api/v1/optimize-ram", func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			Target string `json:"target"`
		}
		if err := decodeBodyOrQuery(r, &body); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "invalid json: " + err.Error()})
			return
		}
		if body.Target == "" {
			body.Target = r.URL.Query().Get("target")
		}
		if body.Target == "" {
			body.Target = "all"
		}
		res, err := mgr.OptimizeRAM(r.Context(), body.Target)
		if err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"ok": allOK(res), "results": res})
	})

	mux.HandleFunc("/api/v1/rollout", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "use POST"})
			return
		}
		var body struct {
			Target          string `json:"target"`
			Tag             string `json:"tag"`
			AllowUIFallback bool   `json:"allow_ui_fallback"`
			Force           bool   `json:"force"`
			Async           bool   `json:"async"`
		}
		if err := decodeBodyOrQuery(r, &body); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "invalid json: " + err.Error()})
			return
		}
		if body.Target == "" {
			body.Target = "all"
		}
		if body.Tag == "" {
			body.Tag = "latest"
		}

		req := fleet.RolloutRequest{
			Target:          body.Target,
			Tag:             body.Tag,
			AllowUIFallback: body.AllowUIFallback,
			Force:           body.Force,
		}
		if body.Async || r.URL.Query().Get("async") == "1" {
			go func() {
				ctx, cancel := context.WithTimeout(context.Background(), 6*time.Minute)
				defer cancel()
				res, err := mgr.Rollout(ctx, req)
				if err != nil {
					logger.Error("async fleet rollout failed", "tag", req.Tag, "target", req.Target, "err", err)
					return
				}
				logger.Info("async fleet rollout finished", "tag", req.Tag, "results", res)
			}()
			writeJSON(w, http.StatusAccepted, map[string]any{
				"ok":      true,
				"queued":  true,
				"target":  req.Target,
				"tag":     req.Tag,
				"message": "rollout started in background",
			})
			return
		}

		ctx, cancel := context.WithTimeout(r.Context(), 5*time.Minute)
		defer cancel()
		res, err := mgr.Rollout(ctx, req)
		if err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"ok": allOK(res), "results": res})
	})

	mux.HandleFunc("/api/v1/frame/", func(w http.ResponseWriter, r *http.Request) {
		if warmer == nil {
			writeJSON(w, http.StatusServiceUnavailable, map[string]any{"ok": false, "error": "stream warmer disabled"})
			return
		}
		stream := strings.TrimPrefix(r.URL.Path, "/api/v1/frame/")
		stream = strings.TrimSpace(strings.TrimSuffix(stream, ".jpg"))
		if !streamwarm.IsValidStreamName(stream) {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "invalid stream name"})
			return
		}
		jpg, hit, err := warmer.GetFrame(r.Context(), stream)
		if err != nil {
			if errors.Is(err, streamwarm.ErrRateLimited) {
				writeJSON(w, http.StatusTooManyRequests, map[string]any{"ok": false, "error": err.Error()})
				return
			}
			writeJSON(w, http.StatusBadGateway, map[string]any{"ok": false, "error": err.Error()})
			return
		}
		if hit {
			w.Header().Set("X-Frame-Cache", "HIT")
		} else {
			w.Header().Set("X-Frame-Cache", "MISS")
		}
		w.Header().Set("Content-Type", "image/jpeg")
		w.Header().Set("Cache-Control", "no-store")
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write(jpg)
	})

	handleWHEP := func(w http.ResponseWriter, r *http.Request, src string) {
		w.Header().Set("Access-Control-Allow-Origin", "*")
		w.Header().Set("Access-Control-Allow-Methods", "POST, OPTIONS")
		w.Header().Set("Access-Control-Allow-Headers", "Content-Type")
		if r.Method == http.MethodOptions {
			w.WriteHeader(http.StatusNoContent)
			return
		}
		if r.Method != http.MethodPost {
			writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "use POST"})
			return
		}
		if warmer == nil {
			writeJSON(w, http.StatusServiceUnavailable, map[string]any{"ok": false, "error": "stream warmer disabled"})
			return
		}
		src = strings.TrimSpace(src)
		if !streamwarm.IsValidStreamName(src) {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "invalid or missing src query param"})
			return
		}
		offer, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 64*1024))
		if err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "invalid request body"})
			return
		}
		statusCode, respCT, respBody, err := warmer.ProxyWebRTC(r.Context(), src, r.Header.Get("Content-Type"), offer)
		if err != nil {
			writeJSON(w, statusCode, map[string]any{"ok": false, "error": err.Error()})
			return
		}
		w.Header().Set("Content-Type", respCT)
		w.WriteHeader(statusCode)
		_, _ = w.Write(respBody)
	}

	mux.HandleFunc("/api/v1/webrtc", func(w http.ResponseWriter, r *http.Request) {
		handleWHEP(w, r, r.URL.Query().Get("src"))
	})

	mux.HandleFunc("/api/v1/whep/", func(w http.ResponseWriter, r *http.Request) {
		src := strings.TrimPrefix(r.URL.Path, "/api/v1/whep/")
		handleWHEP(w, r, src)
	})

	mux.HandleFunc("/api/v1/prewarm", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "use POST"})
			return
		}
		if warmer == nil {
			writeJSON(w, http.StatusServiceUnavailable, map[string]any{"ok": false, "error": "stream warmer disabled"})
			return
		}
		src := strings.TrimSpace(r.URL.Query().Get("src"))
		if !streamwarm.IsValidStreamName(src) {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "invalid src"})
			return
		}
		ttl := streamwarm.DefaultPrewarmTTL
		if rawTTL := strings.TrimSpace(r.URL.Query().Get("ttl_sec")); rawTTL != "" {
			if secs, err := strconv.Atoi(rawTTL); err == nil && secs > 0 && secs <= 600 {
				ttl = time.Duration(secs) * time.Second
			}
		}
		mapped := streamwarm.MapWebRTCStream(src)
		if _, err := warmer.Prewarm(mapped, ttl); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"ok": true, "stream": mapped, "ttl_sec": int(ttl.Seconds())})
	})

	mux.HandleFunc("/apk/latest.apk", func(w http.ResponseWriter, r *http.Request) {
		apk := mgr.GetCachedAPK()
		if apk == nil {
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Content-Type", "application/vnd.android.package-archive")
		w.Header().Set("X-APK-SHA256", apk.SHA256)
		w.Header().Set("Content-Disposition", `attachment; filename="`+apk.AssetName+`"`)
		http.ServeFile(w, r, apk.LocalPath)
	})

	return mux
}

func decodeBodyOrQuery(r *http.Request, dst any) error {
	if r.Body != nil && r.ContentLength != 0 {
		dec := json.NewDecoder(http.MaxBytesReader(nil, r.Body, 64*1024))
		if err := dec.Decode(dst); err != nil && !errors.Is(err, io.EOF) {
			return err
		}
	}
	return nil
}

func allOK(res []fleet.ActionResult) bool {
	for _, r := range res {
		if !r.OK {
			return false
		}
	}
	return len(res) > 0
}

func writeJSON(w http.ResponseWriter, status int, payload any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(payload)
}
