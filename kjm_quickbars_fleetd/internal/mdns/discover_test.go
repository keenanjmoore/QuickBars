package mdns

import (
	"bytes"
	"encoding/binary"
	"testing"
)

func TestEncodeAndParseMDNSResponse(t *testing.T) {
	q := EncodePTRQuery("_adb-tls-connect._tcp.local.")
	if len(q) < 20 {
		t.Fatalf("expected valid query, got %d bytes", len(q))
	}

	// Build minimal SRV + A response packet
	var pkt bytes.Buffer
	pkt.Write([]byte{0, 0, 0x84, 0x00, 0, 0, 0, 1, 0, 0, 0, 1}) // QR=1 AA=1 AN=1 AR=1
	writeName(&pkt, "adb-sabrina._adb-tls-connect._tcp.local")
	writeU16(&pkt, 33) // SRV
	writeU16(&pkt, 1)
	writeU32(&pkt, 120)
	var rdata bytes.Buffer
	writeU16(&rdata, 0)
	writeU16(&rdata, 0)
	writeU16(&rdata, 41234)
	writeName(&rdata, "sabrina.local")
	writeU16(&pkt, uint16(rdata.Len()))
	pkt.Write(rdata.Bytes())

	writeName(&pkt, "sabrina.local")
	writeU16(&pkt, 1) // A
	writeU16(&pkt, 1)
	writeU32(&pkt, 120)
	writeU16(&pkt, 4)
	pkt.Write([]byte{192, 168, 1, 104})

	srv, ips := ParseResponse(pkt.Bytes())
	port, ok := matchTarget(srv, ips, "192.168.1.104")
	if !ok || port != 41234 {
		t.Fatalf("expected port 41234, got %d (ok=%v, srv=%v, ips=%v)", port, ok, srv, ips)
	}
}

func writeName(b *bytes.Buffer, n string) {
	for _, s := range bytes.Split([]byte(n), []byte(".")) {
		b.WriteByte(byte(len(s)))
		b.Write(s)
	}
	b.WriteByte(0)
}

func writeU16(b *bytes.Buffer, v uint16) {
	var tmp [2]byte
	binary.BigEndian.PutUint16(tmp[:], v)
	b.Write(tmp[:])
}

func writeU32(b *bytes.Buffer, v uint32) {
	var tmp [4]byte
	binary.BigEndian.PutUint32(tmp[:], v)
	b.Write(tmp[:])
}
