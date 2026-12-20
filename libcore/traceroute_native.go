//go:build linux || android

package libcore

import (
	"context"
	"encoding/binary"
	"fmt"
	"net"
	"time"
	"unsafe"

	"golang.org/x/sys/unix"
)

func probeHop4(ctx context.Context, target net.IP, ttl int, protect bool) (string, float64, error) {
	fd, err := unix.Socket(unix.AF_INET, unix.SOCK_DGRAM, unix.IPPROTO_ICMP)
	if err != nil {
		return "", 0, fmt.Errorf("socket: %w", err)
	}
	defer unix.Close(fd)

	if protect {
		_ = sendFdToProtect(fd, "protect_path")
	}

	if err := unix.SetsockoptInt(fd, unix.IPPROTO_IP, unix.IP_TTL, ttl); err != nil {
		return "", 0, fmt.Errorf("set TTL: %w", err)
	}
	if err := unix.SetsockoptInt(fd, unix.IPPROTO_IP, unix.IP_RECVERR, 1); err != nil {
		return "", 0, fmt.Errorf("set IP_RECVERR: %w", err)
	}

	id := uint16(unix.Getpid() & 0xffff)
	seq := uint16(ttl)
	pkt := buildICMPEcho(icmpv4Echo, id, seq)

	dest := &unix.SockaddrInet4{}
	copy(dest.Addr[:], target.To4())

	start := time.Now()
	if err := unix.Sendto(fd, pkt, 0, dest); err != nil {
		return "", 0, fmt.Errorf("sendto: %w", err)
	}

	timeoutMs := int(icmpTimeout.Milliseconds())
	if deadline, ok := ctx.Deadline(); ok {
		remaining := int(time.Until(deadline).Milliseconds())
		if remaining < timeoutMs {
			timeoutMs = remaining
		}
	}
	if ctx.Err() != nil {
		return "", 0, ctx.Err()
	}

	pollFds := []unix.PollFd{{Fd: int32(fd), Events: unix.POLLIN | unix.POLLERR}}
	n, err := unix.Poll(pollFds, timeoutMs)
	if err != nil {
		return "", 0, fmt.Errorf("poll: %w", err)
	}
	if n == 0 {
		return "", 0, nil
	}

	rtt := float64(time.Since(start).Microseconds()) / 1000.0

	if pollFds[0].Revents&unix.POLLERR != 0 {
		hopAddr := readICMPError4(fd)
		if hopAddr != "" {
			return hopAddr, rtt, nil
		}
	}

	if pollFds[0].Revents&unix.POLLIN != 0 {
		buf := make([]byte, 512)
		nn, from, readErr := unix.Recvfrom(fd, buf, 0)
		if readErr == nil && nn > 0 {
			if sa, ok := from.(*unix.SockaddrInet4); ok {
				ip := net.IP(sa.Addr[:]).String()
				return ip, rtt, nil
			}
		}
	}

	return "", 0, nil
}

func probeHop6(ctx context.Context, target net.IP, ttl int, protect bool) (string, float64, error) {
	fd, err := unix.Socket(unix.AF_INET6, unix.SOCK_DGRAM, unix.IPPROTO_ICMPV6)
	if err != nil {
		return "", 0, fmt.Errorf("socket6: %w", err)
	}
	defer unix.Close(fd)

	if protect {
		_ = sendFdToProtect(fd, "protect_path")
	}

	if err := unix.SetsockoptInt(fd, unix.IPPROTO_IPV6, unix.IPV6_UNICAST_HOPS, ttl); err != nil {
		return "", 0, fmt.Errorf("set hops: %w", err)
	}
	if err := unix.SetsockoptInt(fd, unix.IPPROTO_IPV6, unix.IPV6_RECVERR, 1); err != nil {
		return "", 0, fmt.Errorf("set IPV6_RECVERR: %w", err)
	}

	id := uint16(unix.Getpid() & 0xffff)
	seq := uint16(ttl)
	pkt := buildICMPEcho(icmpv6Echo, id, seq)

	dest := &unix.SockaddrInet6{}
	copy(dest.Addr[:], target.To16())

	start := time.Now()
	if err := unix.Sendto(fd, pkt, 0, dest); err != nil {
		return "", 0, fmt.Errorf("sendto6: %w", err)
	}

	timeoutMs := int(icmpTimeout.Milliseconds())
	if ctx.Err() != nil {
		return "", 0, ctx.Err()
	}

	pollFds := []unix.PollFd{{Fd: int32(fd), Events: unix.POLLIN | unix.POLLERR}}
	n, err := unix.Poll(pollFds, timeoutMs)
	if err != nil {
		return "", 0, fmt.Errorf("poll6: %w", err)
	}
	if n == 0 {
		return "", 0, nil
	}

	rtt := float64(time.Since(start).Microseconds()) / 1000.0

	if pollFds[0].Revents&unix.POLLERR != 0 {
		hopAddr := readICMPError6(fd)
		if hopAddr != "" {
			return hopAddr, rtt, nil
		}
	}

	if pollFds[0].Revents&unix.POLLIN != 0 {
		buf := make([]byte, 512)
		nn, from, readErr := unix.Recvfrom(fd, buf, 0)
		if readErr == nil && nn > 0 {
			if sa, ok := from.(*unix.SockaddrInet6); ok {
				ip := net.IP(sa.Addr[:]).String()
				return ip, rtt, nil
			}
		}
	}

	return "", 0, nil
}

func readICMPError4(fd int) string {
	buf := make([]byte, 512)
	oob := make([]byte, 512)

	_, oobn, _, _, err := unix.Recvmsg(fd, buf, oob, unix.MSG_ERRQUEUE)
	if err != nil {
		return ""
	}

	cmsgs, err := unix.ParseSocketControlMessage(oob[:oobn])
	if err != nil {
		return ""
	}

	for _, cmsg := range cmsgs {
		if cmsg.Header.Level == unix.IPPROTO_IP && cmsg.Header.Type == unix.IP_RECVERR {
			return parseExtendedErr4(cmsg.Data)
		}
	}
	return ""
}

func readICMPError6(fd int) string {
	buf := make([]byte, 512)
	oob := make([]byte, 512)

	_, oobn, _, _, err := unix.Recvmsg(fd, buf, oob, unix.MSG_ERRQUEUE)
	if err != nil {
		return ""
	}

	cmsgs, err := unix.ParseSocketControlMessage(oob[:oobn])
	if err != nil {
		return ""
	}

	for _, cmsg := range cmsgs {
		if cmsg.Header.Level == unix.IPPROTO_IPV6 && cmsg.Header.Type == unix.IPV6_RECVERR {
			return parseExtendedErr6(cmsg.Data)
		}
	}
	return ""
}

// sock_extended_err layout (linux):
// struct sock_extended_err {
//     __u32 ee_errno;    // 0
//     __u8  ee_origin;   // 4
//     __u8  ee_type;     // 5
//     __u8  ee_code;     // 6
//     __u8  ee_pad;      // 7
//     __u32 ee_info;     // 8
//     __u32 ee_data;     // 12
// };                     // 16 bytes
// followed by struct sockaddr_in or sockaddr_in6

const sizeofSockExtendedErr = 16

func parseExtendedErr4(data []byte) string {
	if len(data) < sizeofSockExtendedErr+int(unsafe.Sizeof(unix.RawSockaddrInet4{})) {
		return ""
	}
	saData := data[sizeofSockExtendedErr:]
	family := binary.LittleEndian.Uint16(saData[0:2])
	if family == unix.AF_INET {
		ip := net.IPv4(saData[4], saData[5], saData[6], saData[7])
		return ip.String()
	}
	return ""
}

func parseExtendedErr6(data []byte) string {
	if len(data) < sizeofSockExtendedErr+int(unsafe.Sizeof(unix.RawSockaddrInet6{})) {
		return ""
	}
	saData := data[sizeofSockExtendedErr:]
	family := binary.LittleEndian.Uint16(saData[0:2])
	if family == unix.AF_INET6 {
		ip := net.IP(saData[8:24])
		return ip.String()
	}
	return ""
}
