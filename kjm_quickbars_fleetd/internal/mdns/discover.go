package mdns

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"net"
	"strings"
	"time"
)

const (
	adbTLSService = "_adb-tls-connect._tcp.local."
	mdnsMulticast = "224.0.0.251:5353"
)

// DiscoverADBTLS queries local multicast DNS for Android Wireless Debugging
// (`_adb-tls-connect._tcp.local.`) matching targetIP and returns the active TLS port.
func DiscoverADBTLS(ctx context.Context, targetIP string) (int, error) {
	if net.ParseIP(targetIP) == nil {
		return 0, errors.New("invalid target IP")
	}

	udpConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4zero, Port: 0})
	if err != nil {
		return 0, err
	}
	defer udpConn.Close()

	dst, err := net.ResolveUDPAddr("udp4", mdnsMulticast)
	if err != nil {
		return 0, err
	}
	query := EncodePTRQuery(adbTLSService)
	_, _ = udpConn.WriteToUDP(query, dst)

	deadline := time.Now().Add(2500 * time.Millisecond)
	if ctxDl, ok := ctx.Deadline(); ok && ctxDl.Before(deadline) {
		deadline = ctxDl
	}
	_ = udpConn.SetReadDeadline(deadline)

	buf := make([]byte, 4096)
	hostPorts := make(map[string]int)
	hostIPs := make(map[string][]string)

	for {
		select {
		case <-ctx.Done():
			return 0, ctx.Err()
		default:
		}
		n, _, err := udpConn.ReadFromUDP(buf)
		if err != nil {
			break
		}
		srv, ips := ParseResponse(buf[:n])
		for host, port := range srv {
			hostPorts[host] = port
		}
		for host, list := range ips {
			hostIPs[host] = append(hostIPs[host], list...)
		}
		if port, ok := matchTarget(hostPorts, hostIPs, targetIP); ok {
			return port, nil
		}
	}

	if port, ok := matchTarget(hostPorts, hostIPs, targetIP); ok {
		return port, nil
	}
	return 0, errors.New("adb tls mdns service not found")
}

func matchTarget(hostPorts map[string]int, hostIPs map[string][]string, targetIP string) (int, bool) {
	for host, port := range hostPorts {
		if port <= 0 {
			continue
		}
		for _, ip := range hostIPs[host] {
			if ip == targetIP {
				return port, true
			}
		}
	}
	return 0, false
}

// EncodePTRQuery builds a standard mDNS PTR query packet with unicast-response bit set.
func EncodePTRQuery(name string) []byte {
	var b bytes.Buffer
	// ID=0, Flags=0, QDCOUNT=1
	b.Write([]byte{0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0})
	for _, lbl := range strings.Split(strings.TrimSuffix(name, "."), ".") {
		if lbl == "" {
			continue
		}
		b.WriteByte(byte(len(lbl)))
		b.WriteString(lbl)
	}
	b.WriteByte(0)
	// QTYPE = PTR (12), QCLASS = IN (1) | QU bit (0x8000) -> 0x8001
	var tail [4]byte
	binary.BigEndian.PutUint16(tail[0:2], 12)
	binary.BigEndian.PutUint16(tail[2:4], 0x8001)
	b.Write(tail[:])
	return b.Bytes()
}

// ParseResponse extracts SRV target->port and A host->IPv4 mappings from an mDNS response.
func ParseResponse(pkt []byte) (srvPorts map[string]int, hostIPs map[string][]string) {
	srvPorts = make(map[string]int)
	hostIPs = make(map[string][]string)
	if len(pkt) < 12 {
		return
	}
	qd := int(binary.BigEndian.Uint16(pkt[4:6]))
	an := int(binary.BigEndian.Uint16(pkt[6:8]))
	ns := int(binary.BigEndian.Uint16(pkt[8:10]))
	ar := int(binary.BigEndian.Uint16(pkt[10:12]))

	off := 12
	for i := 0; i < qd; i++ {
		_, next, ok := readName(pkt, off)
		if !ok || next+4 > len(pkt) {
			return
		}
		off = next + 4
	}

	totalRR := an + ns + ar
	for i := 0; i < totalRR; i++ {
		rrName, next, ok := readName(pkt, off)
		if !ok || next+10 > len(pkt) {
			return
		}
		typ := binary.BigEndian.Uint16(pkt[next : next+2])
		rdlen := int(binary.BigEndian.Uint16(pkt[next+8 : next+10]))
		rdataOff := next + 10
		if rdataOff+rdlen > len(pkt) {
			return
		}
		switch typ {
		case 33: // SRV
			if rdlen >= 6 {
				port := int(binary.BigEndian.Uint16(pkt[rdataOff+4 : rdataOff+6]))
				if target, _, ok := readName(pkt, rdataOff+6); ok {
					srvPorts[strings.ToLower(target)] = port
				}
			}
		case 1: // A
			if rdlen == 4 {
				ip := net.IPv4(pkt[rdataOff], pkt[rdataOff+1], pkt[rdataOff+2], pkt[rdataOff+3]).String()
				key := strings.ToLower(rrName)
				hostIPs[key] = append(hostIPs[key], ip)
			}
		}
		off = rdataOff + rdlen
	}
	return
}

func readName(pkt []byte, off int) (string, int, bool) {
	var parts []string
	jumped := false
	endOff := off
	seen := 0
	for {
		if off >= len(pkt) || seen > 64 {
			return "", 0, false
		}
		seen++
		l := pkt[off]
		if l == 0 {
			if !jumped {
				endOff = off + 1
			}
			return strings.Join(parts, "."), endOff, true
		}
		if l&0xC0 == 0xC0 {
			if off+1 >= len(pkt) {
				return "", 0, false
			}
			ptr := int(binary.BigEndian.Uint16(pkt[off:off+2]) & 0x3FFF)
			if !jumped {
				endOff = off + 2
				jumped = true
			}
			off = ptr
			continue
		}
		off++
		if off+int(l) > len(pkt) {
			return "", 0, false
		}
		parts = append(parts, string(pkt[off:off+int(l)]))
		off += int(l)
	}
}
