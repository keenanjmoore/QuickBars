package adb

import (
	"context"
	"crypto/rand"
	"crypto/rsa"
	"net"
	"strings"
	"testing"
	"time"
)

func TestEncodePubKeyAndTCPHandshake(t *testing.T) {
	priv, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatalf("keygen: %v", err)
	}
	pub, err := EncodeAndroidPubKey(&priv.PublicKey, "test@fleetd")
	if err != nil {
		t.Fatalf("EncodeAndroidPubKey: %v", err)
	}
	if !strings.HasSuffix(string(pub), " test@fleetd") {
		t.Fatalf("unexpected pub format: %q", string(pub))
	}

	signer := &Signer{PrivKey: priv, PublicKey: pub}

	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen: %v", err)
	}
	defer ln.Close()

	go func() {
		conn, err := ln.Accept()
		if err != nil {
			return
		}
		defer conn.Close()

		// 1. Read CNXN
		m, err := readMsg(conn)
		if err != nil || m.cmd != CmdCNXN {
			return
		}
		// 2. Challenge AUTH_TOKEN (20 bytes)
		token := []byte("01234567890123456789")
		_, _ = conn.Write(pack(CmdAUTH, AuthToken, 0, token))

		// 3. Read AUTH_SIGNATURE
		sigMsg, err := readMsg(conn)
		if err != nil || sigMsg.cmd != CmdAUTH || sigMsg.arg0 != AuthSignature || len(sigMsg.data) != 256 {
			return
		}
		_, _ = conn.Write(pack(CmdCNXN, adbVersion, adbMaxData, []byte("device::fake\x00")))

		// 4. Read OPEN shell:echo hi
		openMsg, err := readMsg(conn)
		if err != nil || openMsg.cmd != CmdOPEN {
			return
		}
		localID := openMsg.arg0
		_, _ = conn.Write(pack(CmdOKAY, 99, localID, nil))
		_, _ = conn.Write(pack(CmdWRTE, 99, localID, []byte("hello_fleetd\n")))
		_, _ = readMsg(conn) // OKAY
		_, _ = conn.Write(pack(CmdCLSE, 99, localID, nil))
	}()

	ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
	defer cancel()
	out, err := RunShellTCP(ctx, ln.Addr().String(), signer, "echo hi")
	if err != nil {
		t.Fatalf("RunShellTCP failed: %v", err)
	}
	if strings.TrimSpace(out) != "hello_fleetd" {
		t.Fatalf("unexpected shell out: %q", out)
	}
}
