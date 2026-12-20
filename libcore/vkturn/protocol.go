package vkturn

import (
	"fmt"
	"net"
	"strings"
	"time"
)

// RequestConfig requests the WireGuard config over the DTLS connection.
func RequestConfig(conn net.Conn, localPort, deviceID, password string) (string, error) {
	payload := fmt.Sprintf("GETCONF:%s|%s|%s", localPort, deviceID, password)
	if _, err := conn.Write([]byte(payload)); err != nil {
		return "", fmt.Errorf("send GETCONF: %w", err)
	}

	b := make([]byte, 4096)
	if err := conn.SetReadDeadline(time.Now().Add(15 * time.Second)); err != nil {
		return "", fmt.Errorf("set deadline: %w", err)
	}
	n, err := conn.Read(b)
	_ = conn.SetReadDeadline(time.Time{})
	if err != nil {
		return "", fmt.Errorf("read config response: %w", err)
	}

	resp := string(b[:n])
	if resp == "NOCONF" {
		return "", nil
	}

	if strings.HasPrefix(resp, "DENIED:") {
		reason := strings.TrimPrefix(resp, "DENIED:")
		switch reason {
		case "wrong_password":
			return "", fmt.Errorf("FATAL_AUTH: wrong connection password")
		case "expired":
			return "", fmt.Errorf("FATAL_AUTH: password expired")
		case "device_mismatch":
			return "", fmt.Errorf("FATAL_AUTH: password bound to another device")
		default:
			return "", fmt.Errorf("FATAL_AUTH: access denied (%s)", reason)
		}
	}

	return resp, nil
}
