package ws

import (
	"bufio"
	"bytes"
	"context"
	"encoding/binary"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestWebSocketRoundTripAndExtendedFrame(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		key := r.Header.Get("Sec-WebSocket-Key")
		if key == "" {
			http.Error(w, "missing key", http.StatusBadRequest)
			return
		}
		hj, ok := w.(http.Hijacker)
		if !ok {
			http.Error(w, "no hijack", http.StatusInternalServerError)
			return
		}
		conn, rw, err := hj.Hijack()
		if err != nil {
			return
		}
		defer conn.Close()

		_, _ = rw.WriteString("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + acceptKey(key) + "\r\n\r\n")
		_ = rw.Flush()

		// Read one masked frame from client
		msg := readServerMaskedFrame(t, rw.Reader)
		// Send back ping first, then 126-extended payload echo
		writeServerFrame(rw, 0x9, []byte("hb"))
		echo := append([]byte("ECHO:"), msg...)
		writeServerFrame(rw, 0x1, echo)
		_ = rw.Flush()
		time.Sleep(50 * time.Millisecond)
	}))
	defer srv.Close()

	wsURL := "ws" + strings.TrimPrefix(srv.URL, "http") + "/api/websocket"
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	c, err := Dial(ctx, wsURL, nil)
	if err != nil {
		t.Fatalf("Dial failed: %v", err)
	}
	defer c.Close()

	bigMsg := bytes.Repeat([]byte("A"), 1500)
	if err := c.WriteText(ctx, bigMsg); err != nil {
		t.Fatalf("WriteText failed: %v", err)
	}

	got, err := c.ReadText(ctx)
	if err != nil {
		t.Fatalf("ReadText failed: %v", err)
	}
	want := append([]byte("ECHO:"), bigMsg...)
	if !bytes.Equal(got, want) {
		t.Fatalf("echo len mismatch: got %d want %d", len(got), len(want))
	}
}

func readServerMaskedFrame(t *testing.T, br *bufio.Reader) []byte {
	t.Helper()
	var hdr [2]byte
	if _, err := io.ReadFull(br, hdr[:]); err != nil {
		t.Fatalf("read hdr: %v", err)
	}
	length := int(hdr[1] & 0x7F)
	if length == 126 {
		var ext [2]byte
		_, _ = io.ReadFull(br, ext[:])
		length = int(binary.BigEndian.Uint16(ext[:]))
	}
	var mask [4]byte
	_, _ = io.ReadFull(br, mask[:])
	data := make([]byte, length)
	_, _ = io.ReadFull(br, data)
	for i := range data {
		data[i] ^= mask[i%4]
	}
	return data
}

func writeServerFrame(w *bufio.ReadWriter, opcode byte, payload []byte) {
	var hdr [4]byte
	hdr[0] = 0x80 | opcode
	n := len(payload)
	if n < 126 {
		hdr[1] = byte(n)
		_, _ = w.Write(hdr[:2])
	} else {
		hdr[1] = 126
		binary.BigEndian.PutUint16(hdr[2:4], uint16(n))
		_, _ = w.Write(hdr[:4])
	}
	_, _ = w.Write(payload)
}
