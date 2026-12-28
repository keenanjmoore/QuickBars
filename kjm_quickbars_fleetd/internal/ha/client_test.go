package ha

import (
	"bufio"
	"context"
	"crypto/sha1"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestExtractADBCommandResponse(t *testing.T) {
	tests := []struct {
		name string
		body string
		want string
	}{
		{
			name: "wrapped service_response with entity key",
			body: `{"changed_states":[],"service_response":{"media_player.living_room_shield_adb":{"output":"ok\n"}}}`,
			want: "ok",
		},
		{
			name: "flat service_response",
			body: `{"service_response":{"output":"  disabled=0  "}}`,
			want: "disabled=0",
		},
		{
			name: "direct entity key",
			body: `{"media_player.living_room_shield_adb":{"output":"pkg:dev.trooped.tvquickbars"}}`,
			want: "pkg:dev.trooped.tvquickbars",
		},
		{
			name: "ha adb_response key under service_response",
			body: `{"changed_states":[],"service_response":{"media_player.living_room_shield_adb":{"adb_response":"SHA_OK:02dfc5\n"}}}`,
			want: "SHA_OK:02dfc5",
		},
		{
			name: "empty output",
			body: `{"changed_states":[],"service_response":{"media_player.living_room_shield_adb":{}}}`,
			want: "",
		},
	}

	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			got := extractADBCommandResponse([]byte(tc.body), "media_player.living_room_shield_adb")
			if got != tc.want {
				t.Fatalf("got %q, want %q", got, tc.want)
			}
		})
	}
}

func TestClientRESTAndWS(t *testing.T) {
	const testToken = "test-supervisor-token"
	gotStateChange := make(chan string, 1)
	gotFleetEvent := make(chan string, 1)

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/core/websocket" {
			if strings.EqualFold(r.Header.Get("Upgrade"), "websocket") {
				serveFakeHAWS(t, w, r, testToken)
				return
			}
		}
		if r.Header.Get("Authorization") != "Bearer "+testToken {
			http.Error(w, "unauthorized", http.StatusUnauthorized)
			return
		}
		switch r.URL.Path {
		case "/core/api/states":
			_, _ = w.Write([]byte(`[{"entity_id":"sensor.quickbars_living_room_shield","state":"online","attributes":{"app_version":"1.8.8"}}]`))
		case "/core/api/services/androidtv/adb_command":
			_, _ = w.Write([]byte(`{"changed_states":[],"service_response":{"media_player.living_room_shield_adb":{"output":"HELLO_ADB"}}}`))
		default:
			http.NotFound(w, r)
		}
	}))
	defer srv.Close()

	baseURL := srv.URL + "/core"
	wsURL := "ws" + strings.TrimPrefix(srv.URL, "http") + "/core/websocket"
	c := NewClient(baseURL, wsURL, testToken, nil)

	c.SetHandlers(
		func(entityID string, newState, _ *State) {
			gotStateChange <- entityID + "=" + newState.State
		},
		func(eventType string, data map[string]any) {
			gotFleetEvent <- eventType + ":" + data["target"].(string)
		},
	)

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	states, err := c.GetStates(ctx)
	if err != nil || len(states) != 1 || states[0].EntityID != "sensor.quickbars_living_room_shield" {
		t.Fatalf("unexpected GetStates: %v, %+v", err, states)
	}

	out, err := c.AndroidTVADBCommand(ctx, "media_player.living_room_shield_adb", "echo HELLO_ADB")
	if err != nil || out != "HELLO_ADB" {
		t.Fatalf("unexpected ADB output: %q, err=%v", out, err)
	}

	go c.RunWS(ctx)

	select {
	case msg := <-gotStateChange:
		if msg != "media_player.plex_tv=playing" {
			t.Fatalf("unexpected state change: %q", msg)
		}
	case <-ctx.Done():
		t.Fatal("timed out waiting for state_changed event")
	}

	select {
	case msg := <-gotFleetEvent:
		if msg != "quickbars.fleet.rollout:all" {
			t.Fatalf("unexpected fleet event: %q", msg)
		}
	case <-ctx.Done():
		t.Fatal("timed out waiting for fleet event")
	}
}

func serveFakeHAWS(t *testing.T, w http.ResponseWriter, r *http.Request, expectedToken string) {
	t.Helper()
	key := r.Header.Get("Sec-WebSocket-Key")
	h := sha1.Sum([]byte(key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"))
	accept := base64.StdEncoding.EncodeToString(h[:])

	hj, ok := w.(http.Hijacker)
	if !ok {
		t.Fatal("ResponseWriter does not implement Hijacker")
	}
	conn, rw, err := hj.Hijack()
	if err != nil {
		t.Fatalf("hijack: %v", err)
	}
	defer conn.Close()

	_, _ = rw.WriteString("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + accept + "\r\n\r\n")
	_ = rw.Flush()

	writeTextFrame := func(s string) error {
		b := []byte(s)
		hdr := []byte{0x81, byte(len(b))}
		if len(b) >= 126 {
			hdr = []byte{0x81, 126, byte(len(b) >> 8), byte(len(b))}
		}
		if _, err := rw.Write(hdr); err != nil {
			return err
		}
		if _, err := rw.Write(b); err != nil {
			return err
		}
		return rw.Flush()
	}

	readMaskedText := func() (string, error) {
		var hdr [2]byte
		if _, err := io.ReadFull(rw, hdr[:]); err != nil {
			return "", err
		}
		ln := int(hdr[1] & 0x7f)
		if ln == 126 {
			var ext [2]byte
			if _, err := io.ReadFull(rw, ext[:]); err != nil {
				return "", err
			}
			ln = int(binary.BigEndian.Uint16(ext[:]))
		}
		var mask [4]byte
		if _, err := io.ReadFull(rw, mask[:]); err != nil {
			return "", err
		}
		buf := make([]byte, ln)
		if _, err := io.ReadFull(rw, buf); err != nil {
			return "", err
		}
		for i := range buf {
			buf[i] ^= mask[i%4]
		}
		return string(buf), nil
	}

	_ = writeTextFrame(`{"type":"auth_required"}`)
	authRaw, err := readMaskedText()
	if err != nil {
		return
	}
	var auth struct {
		AccessToken string `json:"access_token"`
	}
	_ = json.Unmarshal([]byte(authRaw), &auth)
	if auth.AccessToken != expectedToken {
		_ = writeTextFrame(`{"type":"auth_invalid","message":"bad token"}`)
		return
	}
	_ = writeTextFrame(`{"type":"auth_ok"}`)

	// Consume 5 subscribe frames
	br := bufio.NewReader(rw)
	_ = br
	for i := 0; i < 5; i++ {
		if _, err := readMaskedText(); err != nil {
			return
		}
	}

	_ = writeTextFrame(`{"type":"event","event":{"event_type":"state_changed","data":{"entity_id":"media_player.plex_tv","new_state":{"entity_id":"media_player.plex_tv","state":"playing","attributes":{}}}}}`)
	_ = writeTextFrame(`{"type":"event","event":{"event_type":"quickbars.fleet.rollout","data":{"target":"all","tag":"v1.8.8"}}}`)
	time.Sleep(250 * time.Millisecond)
}
