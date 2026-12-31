package main

import (
	"context"
	"encoding/json"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/keenanjmoore/QuickBars/kjm_quickbars_fleetd/internal/fleet"
	"github.com/keenanjmoore/QuickBars/kjm_quickbars_fleetd/internal/ha"
	"github.com/keenanjmoore/QuickBars/kjm_quickbars_fleetd/internal/streamwarm"
)

func TestHealthzAndStatusEndpoints(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	mgr := fleet.NewManager(ctx, fleet.Config{}, nil, nil, slog.Default())
	haClient := ha.NewClient("http://127.0.0.1:8123", "", "tok", slog.Default())
	warmer := streamwarm.New(ctx, streamwarm.Config{
		PersistentStreams: []string{},
		Logger:            slog.Default(),
	})
	h := newHTTPMux(mgr, haClient, warmer, true, time.Now().Add(-5*time.Second), slog.Default())

	req := httptest.NewRequest(http.MethodGet, "/healthz", nil)
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("healthz HTTP %d", rec.Code)
	}
	var body map[string]any
	if err := json.Unmarshal(rec.Body.Bytes(), &body); err != nil {
		t.Fatal(err)
	}
	if body["service"] != "kjm_quickbars_fleetd" || body["adb_key_loaded"] != true {
		t.Fatalf("unexpected healthz payload: %+v", body)
	}

	reqStatus := httptest.NewRequest(http.MethodGet, "/api/v1/status", nil)
	recStatus := httptest.NewRecorder()
	h.ServeHTTP(recStatus, reqStatus)
	if recStatus.Code != http.StatusOK || !strings.Contains(recStatus.Body.String(), "PAWN0F35") {
		t.Fatalf("unexpected status response: %d %s", recStatus.Code, recStatus.Body.String())
	}

	reqRolloutGet := httptest.NewRequest(http.MethodGet, "/api/v1/rollout", nil)
	recRolloutGet := httptest.NewRecorder()
	h.ServeHTTP(recRolloutGet, reqRolloutGet)
	if recRolloutGet.Code != http.StatusMethodNotAllowed {
		t.Fatalf("expected 405 on GET /api/v1/rollout, got %d", recRolloutGet.Code)
	}

	reqBadJSON := httptest.NewRequest(http.MethodPost, "/api/v1/rollout", strings.NewReader(`{bad-json`))
	recBadJSON := httptest.NewRecorder()
	h.ServeHTTP(recBadJSON, reqBadJSON)
	if recBadJSON.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 on malformed JSON POST /api/v1/rollout, got %d (%s)", recBadJSON.Code, recBadJSON.Body.String())
	}

	reqBadFrame := httptest.NewRequest(http.MethodGet, "/api/v1/frame/exec:id", nil)
	recBadFrame := httptest.NewRecorder()
	h.ServeHTTP(recBadFrame, reqBadFrame)
	if recBadFrame.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 on invalid stream frame path, got %d", recBadFrame.Code)
	}

	reqBadWebrtc := httptest.NewRequest(http.MethodPost, "/api/v1/webrtc?src=exec:id", strings.NewReader("v=0"))
	recBadWebrtc := httptest.NewRecorder()
	h.ServeHTTP(recBadWebrtc, reqBadWebrtc)
	if recBadWebrtc.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 on invalid stream webrtc query, got %d", recBadWebrtc.Code)
	}

	reqBadWhep := httptest.NewRequest(http.MethodPost, "/api/v1/whep/exec:id", strings.NewReader("v=0"))
	recBadWhep := httptest.NewRecorder()
	h.ServeHTTP(recBadWhep, reqBadWhep)
	if recBadWhep.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 on invalid stream whep path, got %d", recBadWhep.Code)
	}

	reqBadOpt := httptest.NewRequest(http.MethodPost, "/api/v1/optimize-ram?target=unknown_tv", nil)
	recBadOpt := httptest.NewRecorder()
	h.ServeHTTP(recBadOpt, reqBadOpt)
	if recBadOpt.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 on unknown optimize-ram target, got %d", recBadOpt.Code)
	}
}
