//go:build !windows

package main

import (
	"fmt"

	"golang.org/x/sys/unix"
)

// sendFdToProtect hands a socket fd to the box process's protect server over a
// unix socket (SCM_RIGHTS); the server calls VpnService.protect(fd) so the socket
// bypasses the VPN tun. Byte-identical to libcore's sendFdToProtect, so it talks
// to the same `protect_path` server. The path is relative (resolved against the
// process cwd) when launched the Mieru way, so the helper must run with the same
// working directory as the box process.
func sendFdToProtect(fd int, path string) error {
	socketFd, err := unix.Socket(unix.AF_UNIX, unix.SOCK_STREAM, 0)
	if err != nil {
		return fmt.Errorf("create unix socket: %w", err)
	}
	defer unix.Close(socketFd)

	var timeout unix.Timeval
	timeout.Usec = 100 * 1000
	_ = unix.SetsockoptTimeval(socketFd, unix.SOL_SOCKET, unix.SO_RCVTIMEO, &timeout)
	_ = unix.SetsockoptTimeval(socketFd, unix.SOL_SOCKET, unix.SO_SNDTIMEO, &timeout)

	if err := unix.Connect(socketFd, &unix.SockaddrUnix{Name: path}); err != nil {
		return fmt.Errorf("connect %q: %w", path, err)
	}
	if err := unix.Sendmsg(socketFd, nil, unix.UnixRights(fd), nil, 0); err != nil {
		return fmt.Errorf("send fd: %w", err)
	}
	dummy := []byte{0}
	n, err := unix.Read(socketFd, dummy)
	if err != nil {
		return fmt.Errorf("read ack: %w", err)
	}
	if n != 1 {
		return fmt.Errorf("protect socket closed unexpectedly")
	}
	return nil
}
