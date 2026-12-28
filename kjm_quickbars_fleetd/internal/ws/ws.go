package ws

import (
	"bufio"
	"context"
	"crypto/rand"
	"crypto/sha1"
	"crypto/tls"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"
)

const wsGUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

// Conn is a zero-dependency RFC 6455 WebSocket client connection.
type Conn struct {
	netConn net.Conn
	br      *bufio.Reader
	mu      sync.Mutex
	closed  bool
}

// Dial opens a WebSocket connection to ws:// or wss:// URLs.
func Dial(ctx context.Context, rawURL string, headers http.Header) (*Conn, error) {
	u, err := url.Parse(rawURL)
	if err != nil {
		return nil, err
	}
	host := u.Host
	if !strings.Contains(host, ":") {
		if u.Scheme == "wss" {
			host += ":443"
		} else {
			host += ":80"
		}
	}

	dialer := &net.Dialer{Timeout: 10 * time.Second}
	var nc net.Conn
	switch u.Scheme {
	case "ws":
		nc, err = dialer.DialContext(ctx, "tcp", host)
	case "wss":
		nc, err = tls.DialWithDialer(dialer, "tcp", host, &tls.Config{ServerName: u.Hostname()})
	default:
		return nil, fmt.Errorf("unsupported websocket scheme %q", u.Scheme)
	}
	if err != nil {
		return nil, err
	}

	keyBytes := make([]byte, 16)
	if _, err := rand.Read(keyBytes); err != nil {
		_ = nc.Close()
		return nil, err
	}
	wsKey := base64.StdEncoding.EncodeToString(keyBytes)

	path := u.RequestURI()
	var req strings.Builder
	req.WriteString(fmt.Sprintf("GET %s HTTP/1.1\r\n", path))
	req.WriteString(fmt.Sprintf("Host: %s\r\n", u.Host))
	req.WriteString("Upgrade: websocket\r\n")
	req.WriteString("Connection: Upgrade\r\n")
	req.WriteString(fmt.Sprintf("Sec-WebSocket-Key: %s\r\n", wsKey))
	req.WriteString("Sec-WebSocket-Version: 13\r\n")
	for k, vals := range headers {
		for _, v := range vals {
			req.WriteString(fmt.Sprintf("%s: %s\r\n", k, v))
		}
	}
	req.WriteString("\r\n")

	if _, err := nc.Write([]byte(req.String())); err != nil {
		_ = nc.Close()
		return nil, err
	}

	br := bufio.NewReaderSize(nc, 64*1024)
	resp, err := http.ReadResponse(br, &http.Request{Method: http.MethodGet})
	if err != nil {
		_ = nc.Close()
		return nil, err
	}
	if resp.StatusCode != http.StatusSwitchingProtocols {
		_ = nc.Close()
		return nil, fmt.Errorf("websocket handshake status %d", resp.StatusCode)
	}
	expected := acceptKey(wsKey)
	if resp.Header.Get("Sec-WebSocket-Accept") != expected {
		_ = nc.Close()
		return nil, errors.New("websocket handshake bad Sec-WebSocket-Accept")
	}

	return &Conn{netConn: nc, br: br}, nil
}

func acceptKey(wsKey string) string {
	h := sha1.Sum([]byte(wsKey + wsGUID))
	return base64.StdEncoding.EncodeToString(h[:])
}

// WriteText sends a single masked text frame.
func (c *Conn) WriteText(ctx context.Context, payload []byte) error {
	return c.writeFrame(ctx, 0x1, payload)
}

func (c *Conn) writeFrame(ctx context.Context, opcode byte, payload []byte) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.closed {
		return errors.New("websocket closed")
	}
	if dl, ok := ctx.Deadline(); ok {
		_ = c.netConn.SetWriteDeadline(dl)
	} else {
		_ = c.netConn.SetWriteDeadline(time.Now().Add(15 * time.Second))
	}

	var hdr [14]byte
	hdr[0] = 0x80 | (opcode & 0x0F)
	n := len(payload)
	idx := 2
	switch {
	case n < 126:
		hdr[1] = 0x80 | byte(n)
	case n <= 65535:
		hdr[1] = 0x80 | 126
		binary.BigEndian.PutUint16(hdr[2:4], uint16(n))
		idx = 4
	default:
		hdr[1] = 0x80 | 127
		binary.BigEndian.PutUint64(hdr[2:10], uint64(n))
		idx = 10
	}

	var mask [4]byte
	if _, err := rand.Read(mask[:]); err != nil {
		return err
	}
	copy(hdr[idx:idx+4], mask[:])
	idx += 4

	if _, err := c.netConn.Write(hdr[:idx]); err != nil {
		return err
	}
	if n > 0 {
		masked := make([]byte, n)
		for i := 0; i < n; i++ {
			masked[i] = payload[i] ^ mask[i%4]
		}
		if _, err := c.netConn.Write(masked); err != nil {
			return err
		}
	}
	return nil
}

// ReadText reads the next complete text message, answering pings transparently.
func (c *Conn) ReadText(ctx context.Context) ([]byte, error) {
	var assembled []byte
	for {
		if dl, ok := ctx.Deadline(); ok {
			_ = c.netConn.SetReadDeadline(dl)
		} else {
			_ = c.netConn.SetReadDeadline(time.Time{})
		}
		var hdr [2]byte
		if _, err := io.ReadFull(c.br, hdr[:]); err != nil {
			return nil, err
		}
		fin := (hdr[0] & 0x80) != 0
		opcode := hdr[0] & 0x0F
		masked := (hdr[1] & 0x80) != 0
		length := uint64(hdr[1] & 0x7F)

		switch length {
		case 126:
			var ext [2]byte
			if _, err := io.ReadFull(c.br, ext[:]); err != nil {
				return nil, err
			}
			length = uint64(binary.BigEndian.Uint16(ext[:]))
		case 127:
			var ext [8]byte
			if _, err := io.ReadFull(c.br, ext[:]); err != nil {
				return nil, err
			}
			length = binary.BigEndian.Uint64(ext[:])
		}
		if length > 32*1024*1024 {
			return nil, fmt.Errorf("websocket frame too large: %d", length)
		}

		var mask [4]byte
		if masked {
			if _, err := io.ReadFull(c.br, mask[:]); err != nil {
				return nil, err
			}
		}
		payload := make([]byte, int(length))
		if length > 0 {
			if _, err := io.ReadFull(c.br, payload); err != nil {
				return nil, err
			}
			if masked {
				for i := range payload {
					payload[i] ^= mask[i%4]
				}
			}
		}

		switch opcode {
		case 0x8: // close
			_ = c.writeFrame(context.Background(), 0x8, nil)
			return nil, io.EOF
		case 0x9: // ping -> pong
			_ = c.writeFrame(context.Background(), 0xA, payload)
			continue
		case 0xA: // pong
			continue
		case 0x0, 0x1, 0x2:
			if len(assembled) == 0 {
				assembled = payload
			} else {
				assembled = append(assembled, payload...)
			}
			if fin {
				return assembled, nil
			}
		}
	}
}

// Close closes the underlying socket cleanly.
func (c *Conn) Close() error {
	c.mu.Lock()
	if c.closed {
		c.mu.Unlock()
		return nil
	}
	c.closed = true
	c.mu.Unlock()
	_ = c.netConn.SetWriteDeadline(time.Now().Add(time.Second))
	return c.netConn.Close()
}
