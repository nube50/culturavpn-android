package vkturn

import "syscall"

// ProtectControl, when non-nil, is installed as the Control function on every
// outbound socket vkturn opens (TURN/UDP relays, VK API HTTPS, DNS). On Android
// it must protect the fd from the VpnService tun (bind to the underlying
// physical network) so vkturn can reach VK while the VPN is up — otherwise the
// sockets get captured by the tun and routed into the not-yet-up Yggdrasil node,
// deadlocking the tunnel. nil on desktop (direct sockets).
var ProtectControl func(network, address string, c syscall.RawConn) error

// protectControl is the nil-safe wrapper used internally.
func protectControl(network, address string, c syscall.RawConn) error {
	if ProtectControl != nil {
		return ProtectControl(network, address, c)
	}
	return nil
}
