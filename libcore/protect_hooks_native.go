//go:build linux || android

package libcore

import (
	"fmt"
	"log"
	"strings"
	"syscall"

	"github.com/yggdrasil-network/yggdrasil-go/src/core"
	"golang.org/x/sys/unix"

	"libcore/vkturn"
)

// installProtectHooks installs yggdrasil-go's socket-protect and
// bind-to-network hooks so peer/VK-TURN sockets bypass the VPN tunnel via
// VpnService.protect(fd). Android/Linux only; see protect_hooks_other.go for the
// no-op used on platforms without a VPN tun to bypass.
func installProtectHooks() {
	// Install socket protection hook so yggdrasil-go's peer connections
	// bypass the VPN tunnel via VpnService.protect(fd).
	core.ExternalDialerControl = func(network, address string, c syscall.RawConn) error {
		if intfBox == nil {
			log.Printf("yggdrasil: protect peer socket to %s: intfBox nil, skipping", address)
			return nil
		}
		var protectErr error
		c.Control(func(fd uintptr) {
			protectErr = intfBox.AutoDetectInterfaceControl(int32(fd))
		})
		if protectErr != nil {
			log.Printf("yggdrasil: protect peer socket to %s FAILED: %v", address, protectErr)
		} else {
			log.Printf("yggdrasil: protect peer socket to %s OK", address)
		}
		// Reactive MTU black-hole mitigation: while the clamp is armed (see
		// monitorMSS), force the current ladder MSS on new peer sockets so they
		// only send segments that survive a reduced path MTU. Set before
		// connect(), so it lands in the SYN's advertised MSS. TCP only.
		if clamp := mssClamp.Load(); clamp > 0 && strings.HasPrefix(network, "tcp") {
			c.Control(func(fd uintptr) {
				if err := unix.SetsockoptInt(int(fd), unix.IPPROTO_TCP, unix.TCP_MAXSEG, int(clamp)); err != nil {
					log.Printf("yggdrasil: MSS clamp to %s FAILED: %v", address, err)
				}
			})
		}
		return nil
	}

	// Same protection for VK-TURN failback tunnel sockets (TURN/UDP, VK API,
	// DNS) — they must bypass the VPN tun just like ygg peer sockets.
	vkturn.ProtectControl = func(network, address string, c syscall.RawConn) error {
		if intfBox == nil {
			return nil
		}
		var protectErr error
		c.Control(func(fd uintptr) {
			protectErr = intfBox.AutoDetectInterfaceControl(int32(fd))
		})
		return protectErr
	}

	// Bind-by-tag hook for peers pinned to a non-default uplink: a peer added
	// with the virtual sintf "net:<tag>" gets its socket bound to the network
	// the platform resolves for <tag> (currently "cell" → the held cellular
	// Network). Runs after the protect() in tcpContext, so the pin sticks.
	core.ExternalBindSocketToNetworkTag = func(tag string, c syscall.RawConn) error {
		if intfBox == nil {
			return fmt.Errorf("bind to network %q: intfBox nil", tag)
		}
		var bindErr error
		c.Control(func(fd uintptr) {
			bindErr = intfBox.BindSocketToNetworkByTag(tag, int32(fd))
		})
		if bindErr != nil {
			log.Printf("yggdrasil: bind peer socket to network %q FAILED: %v", tag, bindErr)
			return bindErr
		}
		log.Printf("yggdrasil: bind peer socket to network %q OK", tag)
		return nil
	}

	// Install network binding hook for multicast UDP sockets.
	// VpnService.protect() doesn't work for multicast — the kernel ignores
	// fwmark for ff02:: delivery. Network.bindSocket() directly attaches
	// the socket to the physical network interface.
	core.ExternalBindSocketToNetwork = func(c syscall.RawConn) error {
		if intfBox == nil {
			return nil
		}
		var bindErr error
		c.Control(func(fd uintptr) {
			bindErr = intfBox.BindSocketToNetwork(int32(fd))
		})
		if bindErr != nil {
			log.Printf("yggdrasil: bind socket to physical network FAILED: %v", bindErr)
		} else {
			log.Printf("yggdrasil: bind socket to physical network OK")
		}
		return nil
	}
}

// clearProtectHooks clears the hooks so they don't reference a stale intfBox.
func clearProtectHooks() {
	core.ExternalDialerControl = nil
	core.ExternalBindSocketToNetworkTag = nil
	vkturn.ProtectControl = nil
}
