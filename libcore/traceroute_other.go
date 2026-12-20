//go:build !linux && !android

package libcore

import (
	"context"
	"errors"
	"net"
)

// ICMP errqueue traceroute is Linux-only; the ygg-SOCKS trace path in
// traceroute.go stays portable. Desktop diagnostics fall back to "unsupported".
func probeHop4(ctx context.Context, target net.IP, ttl int, protect bool) (string, float64, error) {
	return "", 0, errors.New("icmp traceroute: unsupported on this platform")
}

func probeHop6(ctx context.Context, target net.IP, ttl int, protect bool) (string, float64, error) {
	return "", 0, errors.New("icmp traceroute: unsupported on this platform")
}
