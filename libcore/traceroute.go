package libcore

import (
	"context"
	"encoding/json"
	"fmt"
	"net"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

type traceHop struct {
	Hop  int     `json:"hop"`
	Addr string  `json:"addr"`
	Sent int     `json:"sent"`
	Recv int     `json:"recv"`
	Loss float64 `json:"loss"`
	Min  float64 `json:"min_ms"`
	Avg  float64 `json:"avg_ms"`
	Max  float64 `json:"max_ms"`
	Last float64 `json:"last_ms"`
}

type traceResult struct {
	Running bool       `json:"running"`
	Error   string     `json:"error"`
	Host    string     `json:"host"`
	IP      string     `json:"ip"`
	Hops    []traceHop `json:"hops"`
}

var (
	traceState  atomic.Value
	traceCancel context.CancelFunc
	traceMu     sync.Mutex
)

func StartTrace(host string, maxHops int32, count int32, dnsServer string, yggSocksPort int64) error {
	traceMu.Lock()
	defer traceMu.Unlock()

	if r, ok := traceState.Load().(*traceResult); ok && r.Running {
		return fmt.Errorf("trace already running")
	}

	targetIP, err := resolveHost(host, dnsServer)
	if err != nil {
		return err
	}

	ctx, cancel := context.WithCancel(context.Background())
	traceCancel = cancel

	result := &traceResult{
		Running: true,
		Host:    host,
		IP:      targetIP.String(),
		Hops:    make([]traceHop, maxHops),
	}
	for i := int32(0); i < maxHops; i++ {
		result.Hops[i].Hop = int(i + 1)
	}
	traceState.Store(result)

	isIPv6 := targetIP.To4() == nil
	// Protect sockets from VPN for real network traceroute.
	// Don't protect Yggdrasil addresses (200::/7) — they route through TUN.
	protect := !isYggdrasilAddr(targetIP)

	go runTrace(ctx, targetIP, isIPv6, int(maxHops), int(count), protect, int(yggSocksPort))
	return nil
}

func resolveHost(host string, dnsServer string) (net.IP, error) {
	// If host is already an IP, use it directly
	if ip := net.ParseIP(host); ip != nil {
		return ip, nil
	}

	var ips []net.IP
	var err error

	if dnsServer != "" {
		// Ensure dnsServer has host:port format
		addr := normalizeDNSAddr(dnsServer)
		resolver := &net.Resolver{
			PreferGo: true,
			Dial: func(ctx context.Context, network, _ string) (net.Conn, error) {
				d := net.Dialer{Timeout: 5 * time.Second}
				return d.DialContext(ctx, "udp", addr)
			},
		}
		ipAddrs, lookupErr := resolver.LookupIPAddr(context.Background(), host)
		if lookupErr != nil {
			return nil, fmt.Errorf("resolve %s via %s: %w", host, dnsServer, lookupErr)
		}
		for _, a := range ipAddrs {
			ips = append(ips, a.IP)
		}
	} else {
		ips, err = net.LookupIP(host)
		if err != nil {
			return nil, fmt.Errorf("resolve %s: %w", host, err)
		}
	}

	// Filter out fakeip addresses (198.18.0.0/15 IPv4, fc00::/18 IPv6)
	// that may come from TUN DNS interception
	var filtered []net.IP
	for _, ip := range ips {
		if !isFakeIP(ip) {
			filtered = append(filtered, ip)
		}
	}
	if len(filtered) == 0 {
		return nil, fmt.Errorf("resolve %s: only fakeip addresses returned", host)
	}

	// Prefer IPv4
	for _, ip := range filtered {
		if ip4 := ip.To4(); ip4 != nil {
			return ip4, nil
		}
	}
	for _, ip := range filtered {
		if ip.To16() != nil {
			return ip, nil
		}
	}
	return nil, fmt.Errorf("no IP address found for %s", host)
}

func normalizeDNSAddr(s string) string {
	s = strings.TrimSpace(s)
	// Already has port (e.g. "8.8.8.8:53" or "[::1]:53")
	if _, _, err := net.SplitHostPort(s); err == nil {
		return s
	}
	// IPv6 without port
	if ip := net.ParseIP(s); ip != nil && ip.To4() == nil {
		return "[" + s + "]:53"
	}
	// IPv4 or hostname without port
	return s + ":53"
}

func isYggdrasilAddr(ip net.IP) bool {
	ip16 := ip.To16()
	if ip16 == nil || ip.To4() != nil {
		return false
	}
	// Yggdrasil uses 0200::/7
	return ip16[0]&0xfe == 0x02
}

func GetTraceResult() string {
	r, ok := traceState.Load().(*traceResult)
	if !ok {
		return "{}"
	}
	data, _ := json.Marshal(r)
	return string(data)
}

func StopTrace() {
	traceMu.Lock()
	defer traceMu.Unlock()
	if traceCancel != nil {
		traceCancel()
		traceCancel = nil
	}
}

func IsTraceRunning() bool {
	r, ok := traceState.Load().(*traceResult)
	return ok && r.Running
}

// ICMP Echo Request type constants
const (
	icmpv4Echo  = 8
	icmpv6Echo  = 128
	icmpTimeout = 3 * time.Second
)

func runTrace(ctx context.Context, target net.IP, isIPv6 bool, maxHops int, count int, protect bool, yggSocksPort int) {
	// For Yggdrasil addresses, use TCP ping through the SOCKS5 proxy
	// (ICMP can't traverse the SOCKS5/TUN path — TUN responds locally)
	if isYggdrasilAddr(target) && yggSocksPort > 0 {
		runYggTrace(ctx, target, count, yggSocksPort)
		return
	}

	defer func() {
		if r, ok := traceState.Load().(*traceResult); ok {
			updated := *r
			updated.Running = false
			trimmed := trimHops(updated.Hops, target.String())
			updated.Hops = trimmed
			traceState.Store(&updated)
		}
	}()

	type hopStats struct {
		addr    string
		sent    int
		recv    int
		rttSum  float64
		rttMin  float64
		rttMax  float64
		rttLast float64
	}
	stats := make([]hopStats, maxHops)

	for round := 0; round < count; round++ {
		if ctx.Err() != nil {
			return
		}

		for ttl := 1; ttl <= maxHops; ttl++ {
			if ctx.Err() != nil {
				return
			}

			idx := ttl - 1
			hopAddr, rtt, err := probeHop(ctx, target, isIPv6, ttl, protect)

			stats[idx].sent++
			if err == nil && hopAddr != "" {
				stats[idx].recv++
				stats[idx].rttLast = rtt
				stats[idx].rttSum += rtt
				if stats[idx].recv == 1 {
					stats[idx].rttMin = rtt
					stats[idx].rttMax = rtt
				} else {
					if rtt < stats[idx].rttMin {
						stats[idx].rttMin = rtt
					}
					if rtt > stats[idx].rttMax {
						stats[idx].rttMax = rtt
					}
				}

				if stats[idx].addr == "" {
					stats[idx].addr = hopAddr
				}
			}

			// Update state atomically
			r, _ := traceState.Load().(*traceResult)
			updated := *r
			hops := make([]traceHop, maxHops)
			copy(hops, updated.Hops)

			s := &stats[idx]
			hops[idx] = traceHop{
				Hop:  ttl,
				Addr: s.addr,
				Sent: s.sent,
				Recv: s.recv,
				Last: s.rttLast,
			}
			if s.recv > 0 {
				hops[idx].Loss = float64(s.sent-s.recv) / float64(s.sent) * 100
				hops[idx].Min = s.rttMin
				hops[idx].Avg = s.rttSum / float64(s.recv)
				hops[idx].Max = s.rttMax
			} else {
				hops[idx].Loss = 100
			}

			updated.Hops = hops
			traceState.Store(&updated)

			// Destination reached — stop this round
			if hopAddr == target.String() {
				break
			}

			// Detect routing loop: same non-target address for 5+ hops
			if ttl >= 5 {
				loopAddr := stats[idx].addr
				if loopAddr != "" {
					allSame := true
					for t := ttl - 4; t <= ttl; t++ {
						if stats[t-1].addr != loopAddr {
							allSame = false
							break
						}
					}
					if allSame {
						break
					}
				}
			}
		}
	}
}

// runYggTrace does TCP-based ping through Yggdrasil overlay for 200::/7 addresses.
// Connects directly to the Yggdrasil SOCKS5 proxy on localhost (bypassing TUN,
// which would do a local TCP handshake with ~0ms RTT). The SOCKS5 CONNECT
// measures real RTT through gVisor → Yggdrasil overlay → remote node.
func runYggTrace(ctx context.Context, target net.IP, count int, socksPort int) {
	defer func() {
		if r, ok := traceState.Load().(*traceResult); ok {
			updated := *r
			updated.Running = false
			if len(updated.Hops) > 0 {
				updated.Hops = updated.Hops[:1]
			}
			traceState.Store(&updated)
		}
	}()

	targetStr := target.String()
	socksAddr := fmt.Sprintf("127.0.0.1:%d", socksPort)
	destAddr := fmt.Sprintf("[%s]:80", targetStr)

	var sent, recv int
	var rttSum, rttMin, rttMax, rttLast float64

	for round := 0; round < count; round++ {
		if ctx.Err() != nil {
			return
		}

		sent++

		// Connect to SOCKS5 proxy on localhost, then CONNECT to target.
		// Time the full SOCKS5 handshake + TCP connect through Yggdrasil.
		rtt, ok := socksConnect(ctx, socksAddr, destAddr)
		if ok {
			recv++
			rttLast = rtt
			rttSum += rtt
			if recv == 1 {
				rttMin = rtt
				rttMax = rtt
			} else {
				if rtt < rttMin {
					rttMin = rtt
				}
				if rtt > rttMax {
					rttMax = rtt
				}
			}
		}

		// Update state
		r, _ := traceState.Load().(*traceResult)
		updated := *r
		hop := traceHop{
			Hop:  1,
			Addr: targetStr,
			Sent: sent,
			Recv: recv,
			Last: rttLast,
		}
		if recv > 0 {
			hop.Loss = float64(sent-recv) / float64(sent) * 100
			hop.Min = rttMin
			hop.Avg = rttSum / float64(recv)
			hop.Max = rttMax
		} else {
			hop.Loss = 100
		}
		updated.Hops = []traceHop{hop}
		traceState.Store(&updated)

		// Brief pause between rounds
		if round < count-1 {
			select {
			case <-ctx.Done():
				return
			case <-time.After(200 * time.Millisecond):
			}
		}
	}
}

// socksConnect measures RTT through SOCKS5 proxy to the target.
// Returns RTT in ms and whether the target responded (including connection refused).
func socksConnect(ctx context.Context, socksAddr, destAddr string) (float64, bool) {
	d := net.Dialer{Timeout: 3 * time.Second}
	conn, err := d.DialContext(ctx, "tcp", socksAddr)
	if err != nil {
		return 0, false
	}
	defer conn.Close()

	// Set deadline for the entire SOCKS5 exchange
	conn.SetDeadline(time.Now().Add(10 * time.Second))

	// SOCKS5 auth: no auth
	_, err = conn.Write([]byte{0x05, 0x01, 0x00})
	if err != nil {
		return 0, false
	}
	buf := make([]byte, 2)
	if _, err = conn.Read(buf); err != nil || buf[0] != 0x05 || buf[1] != 0x00 {
		return 0, false
	}

	// Parse target address for SOCKS5 CONNECT
	host, port, err := net.SplitHostPort(destAddr)
	if err != nil {
		return 0, false
	}
	// Strip brackets from IPv6
	host = strings.TrimPrefix(host, "[")
	host = strings.TrimSuffix(host, "]")

	ip := net.ParseIP(host)
	if ip == nil {
		return 0, false
	}

	portNum := 80
	fmt.Sscanf(port, "%d", &portNum)

	// Build SOCKS5 CONNECT request
	var req []byte
	if ip4 := ip.To4(); ip4 != nil {
		req = make([]byte, 10)
		req[0] = 0x05 // version
		req[1] = 0x01 // CONNECT
		req[2] = 0x00 // reserved
		req[3] = 0x01 // IPv4
		copy(req[4:8], ip4)
		req[8] = byte(portNum >> 8)
		req[9] = byte(portNum)
	} else {
		ip16 := ip.To16()
		req = make([]byte, 22)
		req[0] = 0x05 // version
		req[1] = 0x01 // CONNECT
		req[2] = 0x00 // reserved
		req[3] = 0x04 // IPv6
		copy(req[4:20], ip16)
		req[20] = byte(portNum >> 8)
		req[21] = byte(portNum)
	}

	// Time starts at CONNECT request — this measures the actual
	// TCP connect through gVisor → Yggdrasil overlay → remote node.
	start := time.Now()
	_, err = conn.Write(req)
	if err != nil {
		return 0, false
	}

	// Read SOCKS5 response (at least 10 bytes for IPv4)
	resp := make([]byte, 22)
	n, err := conn.Read(resp)
	rtt := float64(time.Since(start).Microseconds()) / 1000.0

	if err != nil || n < 4 {
		return 0, false
	}

	// 0x00 = success, 0x05 = connection refused — both mean node responded
	reply := resp[1]
	if reply == 0x00 || reply == 0x05 {
		return rtt, true
	}

	return rtt, false
}

func isConnectionRefused(err error) bool {
	if err == nil {
		return false
	}
	s := err.Error()
	return strings.Contains(s, "refused") || strings.Contains(s, "reset")
}

func trimHops(hops []traceHop, targetIP string) []traceHop {
	lastUsed := 0
	for i, h := range hops {
		if h.Sent > 0 {
			lastUsed = i
		}
		if h.Addr == targetIP {
			return hops[:i+1]
		}
	}
	if lastUsed > 0 {
		return hops[:lastUsed+1]
	}
	return hops
}

func probeHop(ctx context.Context, target net.IP, isIPv6 bool, ttl int, protect bool) (addr string, rttMs float64, err error) {
	if isIPv6 {
		return probeHop6(ctx, target, ttl, protect)
	}
	return probeHop4(ctx, target, ttl, protect)
}

func buildICMPEcho(typ byte, id, seq uint16) []byte {
	pkt := make([]byte, 8)
	pkt[0] = typ // Type
	pkt[1] = 0   // Code
	// Checksum at [2:4] — filled below
	pkt[4] = byte(id >> 8)
	pkt[5] = byte(id)
	pkt[6] = byte(seq >> 8)
	pkt[7] = byte(seq)

	csum := icmpChecksum(pkt)
	pkt[2] = byte(csum >> 8)
	pkt[3] = byte(csum)
	return pkt
}

func icmpChecksum(data []byte) uint16 {
	var sum uint32
	length := len(data)
	for i := 0; i < length-1; i += 2 {
		sum += uint32(data[i])<<8 | uint32(data[i+1])
	}
	if length%2 == 1 {
		sum += uint32(data[length-1]) << 8
	}
	sum = (sum >> 16) + (sum & 0xffff)
	sum += sum >> 16
	return ^uint16(sum)
}
