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
)

func TestHealthzAndStatusEndpoints(t *testing.T) {
	ctx := context.Background()
	mgr := fleet.NewManager(ctx, fleet.Config{}, nil, nil, slog.Default())
	haClient := ha.NewClient("http://127.0.0.1:8123", "", "tok", slog.Default())
	h := newHTTPMux(mgr, haClient, true, time.Now().Add(-5*time.Second), slog.Default())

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
}
