package ha

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/keenanjmoore/QuickBars/kjm_quickbars_fleetd/internal/ws"
)

// State represents a Home Assistant entity state object from REST or WebSocket events.
type State struct {
	EntityID    string         `json:"entity_id"`
	State       string         `json:"state"`
	Attributes  map[string]any `json:"attributes"`
	LastChanged string         `json:"last_changed,omitempty"`
	LastUpdated string         `json:"last_updated,omitempty"`
}

// StateChangeHandler is invoked when a state_changed WebSocket event arrives.
type StateChangeHandler func(entityID string, newState, oldState *State)

// EventHandler is invoked when a subscribed custom fleet WebSocket event arrives.
type EventHandler func(eventType string, data map[string]any)

// Client provides Home Assistant REST API calls and a reconnecting WebSocket subscriber.
type Client struct {
	baseURL    string
	wsURLs     []string
	token      string
	httpClient *http.Client
	logger     *slog.Logger

	wsConnected atomic.Bool
	lastWSErr   atomic.Value // string

	onStateChanged StateChangeHandler
	onEvent        EventHandler
	eventTypes     []string
}

// NewClient creates a Home Assistant REST + WebSocket client.
func NewClient(baseURL, wsURLOverride, token string, logger *slog.Logger) *Client {
	trimmed := strings.TrimRight(strings.TrimSpace(baseURL), "/")
	if trimmed == "" {
		trimmed = "http://supervisor/core"
	}
	if logger == nil {
		logger = slog.Default()
	}

	wsURLs := deriveWSURLs(trimmed, strings.TrimSpace(wsURLOverride))

	return &Client{
		baseURL: trimmed,
		wsURLs:  wsURLs,
		token:   strings.TrimSpace(token),
		httpClient: &http.Client{
			Timeout: 25 * time.Second,
		},
		logger: logger,
		eventTypes: []string{
			"quickbars.fleet.rebind",
			"quickbars.fleet.restore_adb",
			"quickbars.fleet.rollout",
			"quickbars.fleet.locator",
		},
	}
}

// SetHandlers configures callbacks invoked from the WebSocket event loop.
func (c *Client) SetHandlers(onStateChanged StateChangeHandler, onEvent EventHandler) {
	c.onStateChanged = onStateChanged
	c.onEvent = onEvent
}

// IsWSConnected returns whether the Home Assistant WebSocket session is authenticated and live.
func (c *Client) IsWSConnected() bool {
	return c.wsConnected.Load()
}

// LastWSError returns the most recent WebSocket connection/auth error, if any.
func (c *Client) LastWSError() string {
	v := c.lastWSErr.Load()
	if s, ok := v.(string); ok {
		return s
	}
	return ""
}

func (c *Client) setLastWSError(err error) {
	if err == nil {
		c.lastWSErr.Store("")
		return
	}
	c.lastWSErr.Store(err.Error())
}

// GetStates returns all entity states from Home Assistant Core.
func (c *Client) GetStates(ctx context.Context) ([]State, error) {
	body, err := c.doREST(ctx, http.MethodGet, "/api/states", nil)
	if err != nil {
		return nil, err
	}
	var states []State
	if err := json.Unmarshal(body, &states); err != nil {
		return nil, fmt.Errorf("decode states: %w", err)
	}
	return states, nil
}

// GetState fetches a single entity state from Home Assistant Core.
func (c *Client) GetState(ctx context.Context, entityID string) (*State, error) {
	body, err := c.doREST(ctx, http.MethodGet, "/api/states/"+url.PathEscape(entityID), nil)
	if err != nil {
		return nil, err
	}
	var st State
	if err := json.Unmarshal(body, &st); err != nil {
		return nil, fmt.Errorf("decode state %s: %w", entityID, err)
	}
	return &st, nil
}

// CallService invokes a Home Assistant service without waiting for service response data.
func (c *Client) CallService(ctx context.Context, domain, service string, payload any) error {
	path := fmt.Sprintf("/api/services/%s/%s", url.PathEscape(domain), url.PathEscape(service))
	_, err := c.doREST(ctx, http.MethodPost, path, payload)
	return err
}

// CallServiceWithResponse invokes a Home Assistant service with ?return_response and returns the raw JSON body.
func (c *Client) CallServiceWithResponse(ctx context.Context, domain, service string, payload any) (json.RawMessage, error) {
	path := fmt.Sprintf("/api/services/%s/%s?return_response", url.PathEscape(domain), url.PathEscape(service))
	body, err := c.doREST(ctx, http.MethodPost, path, payload)
	if err != nil {
		return nil, err
	}
	return json.RawMessage(body), nil
}

// AndroidTVADBCommand runs androidtv.adb_command against an Android TV media_player and extracts its stdout/output.
func (c *Client) AndroidTVADBCommand(ctx context.Context, entityID, command string) (string, error) {
	raw, err := c.CallServiceWithResponse(ctx, "androidtv", "adb_command", map[string]any{
		"entity_id": entityID,
		"command":   command,
	})
	if err != nil {
		return "", err
	}
	return extractADBCommandResponse(raw, entityID), nil
}

// FireEvent emits an event onto the Home Assistant Core event bus.
func (c *Client) FireEvent(ctx context.Context, eventType string, data any) error {
	path := "/api/events/" + url.PathEscape(eventType)
	_, err := c.doREST(ctx, http.MethodPost, path, data)
	return err
}

// RunWS runs the reconnecting Home Assistant WebSocket event subscriber until ctx is canceled.
func (c *Client) RunWS(ctx context.Context) {
	if c.token == "" {
		c.setLastWSError(errors.New("SUPERVISOR_TOKEN / HA token is empty"))
		c.logger.Warn("Home Assistant token missing; WebSocket subscriber disabled")
		<-ctx.Done()
		return
	}

	backoff := 2 * time.Second
	for {
		if ctx.Err() != nil {
			return
		}

		err := c.runOneWSSession(ctx)
		c.wsConnected.Store(false)
		if ctx.Err() != nil {
			return
		}
		if err != nil {
			c.setLastWSError(err)
			c.logger.Warn("HA WebSocket disconnected, reconnecting", "err", err, "backoff", backoff)
		}

		timer := time.NewTimer(backoff)
		select {
		case <-ctx.Done():
			timer.Stop()
			return
		case <-timer.C:
		}

		backoff *= 2
		if backoff > 30*time.Second {
			backoff = 30 * time.Second
		}
	}
}

func (c *Client) runOneWSSession(ctx context.Context) error {
	var conn *ws.Conn
	var dialErr error

	for _, wsURL := range c.wsURLs {
		dialCtx, cancel := context.WithTimeout(ctx, 10*time.Second)
		conn, dialErr = ws.Dial(dialCtx, wsURL, nil)
		cancel()
		if dialErr == nil {
			c.logger.Debug("dialed HA WebSocket", "url", wsURL)
			break
		}
	}
	if conn == nil {
		return fmt.Errorf("dial ws %v: %w", c.wsURLs, dialErr)
	}
	defer conn.Close()

	// Step 1: Expect auth_required
	authReqRaw, err := conn.ReadText(ctx)
	if err != nil {
		return fmt.Errorf("read auth_required: %w", err)
	}
	var msgType struct {
		Type    string `json:"type"`
		Message string `json:"message"`
	}
	if err := json.Unmarshal(authReqRaw, &msgType); err != nil {
		return fmt.Errorf("parse auth_required: %w", err)
	}
	if msgType.Type != "auth_required" {
		return fmt.Errorf("unexpected initial WS frame type %q", msgType.Type)
	}

	// Step 2: Authenticate
	var writeMu sync.Mutex
	sendJSON := func(v any) error {
		payload, err := json.Marshal(v)
		if err != nil {
			return err
		}
		writeMu.Lock()
		defer writeMu.Unlock()
		writeCtx, cancel := context.WithTimeout(ctx, 10*time.Second)
		defer cancel()
		return conn.WriteText(writeCtx, payload)
	}

	if err := sendJSON(map[string]any{
		"type":         "auth",
		"access_token": c.token,
	}); err != nil {
		return fmt.Errorf("send auth: %w", err)
	}

	// Step 3: Expect auth_ok
	authRespRaw, err := conn.ReadText(ctx)
	if err != nil {
		return fmt.Errorf("read auth response: %w", err)
	}
	msgType = struct {
		Type    string `json:"type"`
		Message string `json:"message"`
	}{}
	if err := json.Unmarshal(authRespRaw, &msgType); err != nil {
		return fmt.Errorf("parse auth response: %w", err)
	}
	if msgType.Type != "auth_ok" {
		return fmt.Errorf("ws auth failed (%s): %s", msgType.Type, msgType.Message)
	}

	c.wsConnected.Store(true)
	c.setLastWSError(nil)
	c.logger.Info("HA WebSocket authenticated")

	// Step 4: Subscribe to state_changed + fleet events
	nextID := 1
	if err := sendJSON(map[string]any{
		"id":         nextID,
		"type":       "subscribe_events",
		"event_type": "state_changed",
	}); err != nil {
		return fmt.Errorf("subscribe state_changed: %w", err)
	}
	for _, et := range c.eventTypes {
		nextID++
		if err := sendJSON(map[string]any{
			"id":         nextID,
			"type":       "subscribe_events",
			"event_type": et,
		}); err != nil {
			return fmt.Errorf("subscribe %s: %w", et, err)
		}
	}

	// Step 5: Keepalive ping loop
	pingCtx, cancelPing := context.WithCancel(ctx)
	defer cancelPing()
	go func() {
		ticker := time.NewTicker(30 * time.Second)
		defer ticker.Stop()
		pingID := 100
		for {
			select {
			case <-pingCtx.Done():
				return
			case <-ticker.C:
				pingID++
				if err := sendJSON(map[string]any{
					"id":   pingID,
					"type": "ping",
				}); err != nil {
					_ = conn.Close()
					return
				}
			}
		}
	}()

	// Step 6: Read loop
	for {
		raw, err := conn.ReadText(ctx)
		if err != nil {
			return err
		}
		c.handleWSFrame(raw)
	}
}

type wsEventEnvelope struct {
	Type  string `json:"type"`
	Event *struct {
		EventType string          `json:"event_type"`
		Data      json.RawMessage `json:"data"`
	} `json:"event"`
}

type stateChangedData struct {
	EntityID string `json:"entity_id"`
	NewState *State `json:"new_state"`
	OldState *State `json:"old_state"`
}

func (c *Client) handleWSFrame(raw []byte) {
	var env wsEventEnvelope
	if err := json.Unmarshal(raw, &env); err != nil || env.Type != "event" || env.Event == nil {
		return
	}

	if env.Event.EventType == "state_changed" {
		if c.onStateChanged == nil {
			return
		}
		var sc stateChangedData
		if err := json.Unmarshal(env.Event.Data, &sc); err != nil {
			return
		}
		c.onStateChanged(sc.EntityID, sc.NewState, sc.OldState)
		return
	}

	if c.onEvent != nil {
		var data map[string]any
		_ = json.Unmarshal(env.Event.Data, &data)
		if data == nil {
			data = map[string]any{}
		}
		c.onEvent(env.Event.EventType, data)
	}
}

func (c *Client) doREST(ctx context.Context, method, path string, payload any) ([]byte, error) {
	var bodyReader io.Reader
	if payload != nil {
		b, err := json.Marshal(payload)
		if err != nil {
			return nil, fmt.Errorf("marshal body: %w", err)
		}
		bodyReader = bytes.NewReader(b)
	}

	req, err := http.NewRequestWithContext(ctx, method, c.baseURL+path, bodyReader)
	if err != nil {
		return nil, err
	}
	if c.token != "" {
		req.Header.Set("Authorization", "Bearer "+c.token)
	}
	if payload != nil {
		req.Header.Set("Content-Type", "application/json")
	}

	resp, err := c.httpClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()

	respBytes, err := io.ReadAll(io.LimitReader(resp.Body, 4<<20))
	if err != nil {
		return nil, fmt.Errorf("read response %s: %w", path, err)
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		snippet := strings.TrimSpace(string(respBytes))
		if len(snippet) > 256 {
			snippet = snippet[:256]
		}
		return nil, fmt.Errorf("ha %s %s -> HTTP %d: %s", method, path, resp.StatusCode, snippet)
	}
	return respBytes, nil
}

func deriveWSURLs(baseURL, override string) []string {
	if override != "" {
		return []string{override}
	}
	u, err := url.Parse(baseURL)
	if err != nil {
		return []string{"ws://supervisor/core/websocket", "ws://supervisor/core/api/websocket"}
	}
	scheme := "ws"
	if strings.EqualFold(u.Scheme, "https") {
		scheme = "wss"
	}
	host := u.Host
	trimmedPath := strings.TrimRight(u.Path, "/")
	if strings.EqualFold(u.Hostname(), "supervisor") && trimmedPath == "/core" {
		return []string{
			fmt.Sprintf("%s://%s/core/websocket", scheme, host),
			fmt.Sprintf("%s://%s/core/api/websocket", scheme, host),
		}
	}
	return []string{fmt.Sprintf("%s://%s%s/api/websocket", scheme, host, trimmedPath)}
}

// extractADBCommandResponse handles all Home Assistant ?return_response shapes for androidtv.adb_command.
func extractADBCommandResponse(raw []byte, entityID string) string {
	var top map[string]any
	if err := json.Unmarshal(raw, &top); err != nil {
		return strings.TrimSpace(string(raw))
	}

	if sr, ok := top["service_response"].(map[string]any); ok {
		if out := extractOutputFromMap(sr, entityID); out != "" {
			return out
		}
	}
	if respMap, ok := top["response"].(map[string]any); ok {
		if out := extractOutputFromMap(respMap, entityID); out != "" {
			return out
		}
	}
	if out := extractOutputFromMap(top, entityID); out != "" {
		return out
	}
	return ""
}

func extractOutputKey(m map[string]any) string {
	for _, key := range []string{"adb_response", "output", "result"} {
		if out, ok := m[key].(string); ok {
			if trimmed := strings.TrimSpace(out); trimmed != "" {
				return trimmed
			}
		}
	}
	return ""
}

func extractOutputFromMap(m map[string]any, entityID string) string {
	if m == nil {
		return ""
	}
	if entityMap, ok := m[entityID].(map[string]any); ok {
		if out := extractOutputKey(entityMap); out != "" {
			return out
		}
	}
	if out := extractOutputKey(m); out != "" {
		return out
	}
	// If entity_id key differed or single-key response, inspect child maps.
	for _, v := range m {
		if child, ok := v.(map[string]any); ok {
			if out := extractOutputKey(child); out != "" {
				return out
			}
		}
	}
	return ""
}
