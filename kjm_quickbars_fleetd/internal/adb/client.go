package adb

import (
	"bytes"
	"context"
	"crypto"
	"crypto/rand"
	"crypto/rsa"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/binary"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"math/big"
	"net"
	"os"
	"strings"
	"time"
)

const (
	CmdCNXN uint32 = 0x4E584E43
	CmdAUTH uint32 = 0x48545541
	CmdSTLS uint32 = 0x534C5453
	CmdOPEN uint32 = 0x4E45504F
	CmdOKAY uint32 = 0x59414B4F
	CmdCLSE uint32 = 0x45534C43
	CmdWRTE uint32 = 0x45545257

	AuthToken        uint32 = 1
	AuthSignature    uint32 = 2
	AuthRSAPublicKey uint32 = 3

	adbVersion uint32 = 0x01000001
	adbMaxData uint32 = 256 * 1024
)

// Signer holds the RSA private key and Android-formatted public key bytes.
type Signer struct {
	PrivKey   *rsa.PrivateKey
	PublicKey []byte
}

// LoadSigner loads Home Assistant's androidtv_adbkey PEM and optional .pub file.
func LoadSigner(paths ...string) (*Signer, error) {
	var lastErr error
	for _, p := range paths {
		if strings.TrimSpace(p) == "" {
			continue
		}
		raw, err := os.ReadFile(p)
		if err != nil {
			lastErr = err
			continue
		}
		block, _ := pem.Decode(raw)
		if block == nil {
			lastErr = fmt.Errorf("invalid PEM in %s", p)
			continue
		}
		var priv *rsa.PrivateKey
		if k, err := x509.ParsePKCS8PrivateKey(block.Bytes); err == nil {
			if rk, ok := k.(*rsa.PrivateKey); ok {
				priv = rk
			}
		} else if rk, err := x509.ParsePKCS1PrivateKey(block.Bytes); err == nil {
			priv = rk
		}
		if priv == nil {
			lastErr = fmt.Errorf("unsupported private key in %s", p)
			continue
		}

		var pubBytes []byte
		if rawPub, err := os.ReadFile(p + ".pub"); err == nil && len(rawPub) > 0 {
			pubBytes = bytes.TrimRight(rawPub, "\r\n\x00")
		} else {
			encoded, err := EncodeAndroidPubKey(&priv.PublicKey, "fleetd@homeassistant")
			if err != nil {
				lastErr = err
				continue
			}
			pubBytes = encoded
		}
		return &Signer{PrivKey: priv, PublicKey: pubBytes}, nil
	}
	if lastErr != nil {
		return nil, lastErr
	}
	return nil, errors.New("no adb private key path provided")
}

// SignToken signs Android adbd's 20-byte SHA-1 challenge with PKCS1v15 DigestInfo.
func (s *Signer) SignToken(token []byte) ([]byte, error) {
	return rsa.SignPKCS1v15(rand.Reader, s.PrivKey, crypto.SHA1, token)
}

// EncodeAndroidPubKey serializes a 2048-bit RSA public key in Android RSAPublicKey struct format.
func EncodeAndroidPubKey(pub *rsa.PublicKey, comment string) ([]byte, error) {
	const words = 64 // 2048 / 32
	if pub.N.BitLen() > 2048 {
		return nil, fmt.Errorf("unsupported key size %d", pub.N.BitLen())
	}
	r32 := new(big.Int).Lsh(big.NewInt(1), 32)
	n0inv := new(big.Int).Mod(pub.N, r32)
	n0inv.ModInverse(n0inv, r32)
	n0inv.Sub(r32, n0inv)
	n0inv.Mod(n0inv, r32)

	rr := new(big.Int).Lsh(big.NewInt(1), 2048)
	rr.Mul(rr, rr)
	rr.Mod(rr, pub.N)

	buf := make([]byte, 4+4+words*4+words*4+4)
	binary.LittleEndian.PutUint32(buf[0:4], words)
	binary.LittleEndian.PutUint32(buf[4:8], uint32(n0inv.Uint64()))

	nCopy := new(big.Int).Set(pub.N)
	rrCopy := new(big.Int).Set(rr)
	mask := new(big.Int).Sub(r32, big.NewInt(1))
	for i := 0; i < words; i++ {
		w := new(big.Int).And(nCopy, mask).Uint64()
		binary.LittleEndian.PutUint32(buf[8+i*4:12+i*4], uint32(w))
		nCopy.Rsh(nCopy, 32)

		rw := new(big.Int).And(rrCopy, mask).Uint64()
		binary.LittleEndian.PutUint32(buf[8+words*4+i*4:12+words*4+i*4], uint32(rw))
		rrCopy.Rsh(rrCopy, 32)
	}
	binary.LittleEndian.PutUint32(buf[len(buf)-4:], uint32(pub.E))

	b64 := base64.StdEncoding.EncodeToString(buf)
	if comment != "" {
		return []byte(b64 + " " + comment), nil
	}
	return []byte(b64), nil
}

type message struct {
	cmd  uint32
	arg0 uint32
	arg1 uint32
	data []byte
}

func pack(cmd, arg0, arg1 uint32, data []byte) []byte {
	var crc uint32
	for _, b := range data {
		crc += uint32(b)
	}
	out := make([]byte, 24+len(data))
	binary.LittleEndian.PutUint32(out[0:4], cmd)
	binary.LittleEndian.PutUint32(out[4:8], arg0)
	binary.LittleEndian.PutUint32(out[8:12], arg1)
	binary.LittleEndian.PutUint32(out[12:16], uint32(len(data)))
	binary.LittleEndian.PutUint32(out[16:20], crc)
	binary.LittleEndian.PutUint32(out[20:24], cmd^0xFFFFFFFF)
	copy(out[24:], data)
	return out
}

func readMsg(r io.Reader) (message, error) {
	var hdr [24]byte
	if _, err := io.ReadFull(r, hdr[:]); err != nil {
		return message{}, err
	}
	cmd := binary.LittleEndian.Uint32(hdr[0:4])
	arg0 := binary.LittleEndian.Uint32(hdr[4:8])
	arg1 := binary.LittleEndian.Uint32(hdr[8:12])
	length := binary.LittleEndian.Uint32(hdr[12:16])
	magic := binary.LittleEndian.Uint32(hdr[20:24])
	if magic != (cmd ^ 0xFFFFFFFF) {
		return message{}, fmt.Errorf("bad magic 0x%x for cmd 0x%x", magic, cmd)
	}
	if length > 2*1024*1024 {
		return message{}, fmt.Errorf("adb payload too large: %d", length)
	}
	data := make([]byte, length)
	if length > 0 {
		if _, err := io.ReadFull(r, data); err != nil {
			return message{}, err
		}
	}
	return message{cmd: cmd, arg0: arg0, arg1: arg1, data: data}, nil
}

// RunShellTCP connects directly to Android ADB TCP :port, authenticates with Signer, and runs a shell command.
func RunShellTCP(ctx context.Context, addr string, signer *Signer, shellCmd string) (string, error) {
	d := net.Dialer{Timeout: 6 * time.Second}
	nc, err := d.DialContext(ctx, "tcp", addr)
	if err != nil {
		return "", err
	}
	defer nc.Close()
	if dl, ok := ctx.Deadline(); ok {
		_ = nc.SetDeadline(dl)
	} else {
		_ = nc.SetDeadline(time.Now().Add(20 * time.Second))
	}

	if _, err := nc.Write(pack(CmdCNXN, adbVersion, adbMaxData, []byte("host::kjm-fleetd\x00"))); err != nil {
		return "", err
	}
	msg, err := readMsg(nc)
	if err != nil {
		return "", err
	}
	if msg.cmd == CmdAUTH {
		if signer == nil {
			return "", errors.New("adb requires auth but no signer loaded")
		}
		if msg.arg0 != AuthToken {
			return "", fmt.Errorf("unexpected auth arg0=%d", msg.arg0)
		}
		sig, err := signer.SignToken(msg.data)
		if err != nil {
			return "", err
		}
		if _, err := nc.Write(pack(CmdAUTH, AuthSignature, 0, sig)); err != nil {
			return "", err
		}
		msg, err = readMsg(nc)
		if err != nil {
			return "", err
		}
		if msg.cmd == CmdAUTH {
			pubPayload := append(append([]byte{}, signer.PublicKey...), 0)
			if _, err := nc.Write(pack(CmdAUTH, AuthRSAPublicKey, 0, pubPayload)); err != nil {
				return "", err
			}
			msg, err = readMsg(nc)
			if err != nil {
				return "", err
			}
		}
	}
	if msg.cmd != CmdCNXN {
		return "", fmt.Errorf("expected CNXN, got 0x%x", msg.cmd)
	}
	return runService(nc, 1, "shell:"+shellCmd)
}

// RunShellTLSAndRestore5555 connects over Android 11+ Wireless Debugging TLS, runs shellCmd, and optionally switches adbd to TCP :5555.
func RunShellTLSAndRestore5555(ctx context.Context, addr string, signer *Signer, shellCmd string, restore5555 bool) (string, error) {
	if signer == nil {
		return "", errors.New("TLS adb requires RSA signer")
	}
	cert, err := buildEphemeralTLSCert(signer.PrivKey)
	if err != nil {
		return "", err
	}

	d := net.Dialer{Timeout: 8 * time.Second}
	rawConn, err := d.DialContext(ctx, "tcp", addr)
	if err != nil {
		return "", err
	}
	if dl, ok := ctx.Deadline(); ok {
		_ = rawConn.SetDeadline(dl)
	} else {
		_ = rawConn.SetDeadline(time.Now().Add(20 * time.Second))
	}

	if _, err := rawConn.Write(pack(CmdCNXN, adbVersion, adbMaxData, []byte("host::\x00"))); err != nil {
		_ = rawConn.Close()
		return "", err
	}
	msg, err := readMsg(rawConn)
	if err != nil {
		_ = rawConn.Close()
		return "", err
	}
	if msg.cmd != CmdSTLS {
		_ = rawConn.Close()
		return "", fmt.Errorf("expected STLS, got 0x%x", msg.cmd)
	}
	if _, err := rawConn.Write(pack(CmdSTLS, 0x01000000, 0, nil)); err != nil {
		_ = rawConn.Close()
		return "", err
	}

	tlsConn := tls.Client(rawConn, &tls.Config{
		Certificates:       []tls.Certificate{cert},
		InsecureSkipVerify: true,
	})
	defer tlsConn.Close()
	if err := tlsConn.HandshakeContext(ctx); err != nil {
		return "", err
	}

	cnxn, err := readMsg(tlsConn)
	if err != nil {
		return "", err
	}
	if cnxn.cmd != CmdCNXN {
		return "", fmt.Errorf("expected CNXN after TLS, got 0x%x", cnxn.cmd)
	}

	out, err := runService(tlsConn, 1, "shell:"+shellCmd)
	if err != nil {
		return out, err
	}
	if restore5555 {
		_, _ = runService(tlsConn, 2, "tcpip:5555")
	}
	return out, nil
}

func runService(rw io.ReadWriter, localID uint32, service string) (string, error) {
	dest := append([]byte(service), 0)
	if _, err := rw.Write(pack(CmdOPEN, localID, 0, dest)); err != nil {
		return "", err
	}

	var remoteID uint32
	var output bytes.Buffer
	for {
		msg, err := readMsg(rw)
		if err != nil {
			if errors.Is(err, io.EOF) && remoteID != 0 {
				return output.String(), nil
			}
			return output.String(), err
		}
		if msg.arg1 != localID {
			continue
		}
		switch msg.cmd {
		case CmdOKAY:
			if remoteID == 0 {
				remoteID = msg.arg0
			}
		case CmdWRTE:
			output.Write(msg.data)
			if remoteID != 0 {
				_, _ = rw.Write(pack(CmdOKAY, localID, remoteID, nil))
			}
		case CmdCLSE:
			if remoteID != 0 {
				_, _ = rw.Write(pack(CmdCLSE, localID, remoteID, nil))
			}
			return output.String(), nil
		}
	}
}

func buildEphemeralTLSCert(priv *rsa.PrivateKey) (tls.Certificate, error) {
	now := time.Now().UTC()
	tmpl := &x509.Certificate{
		SerialNumber: big.NewInt(1),
		Subject:      pkix.Name{CommonName: "HomeAssistantADB"},
		NotBefore:    now.Add(-24 * time.Hour),
		NotAfter:     now.Add(10 * 365 * 24 * time.Hour),
		KeyUsage:     x509.KeyUsageDigitalSignature | x509.KeyUsageKeyEncipherment,
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &priv.PublicKey, priv)
	if err != nil {
		return tls.Certificate{}, err
	}
	return tls.Certificate{
		Certificate: [][]byte{der},
		PrivateKey:  priv,
	}, nil
}
