//go:build !linux && !android

package libcore

import "libcore/vkturn"

// installProtectHooks is a no-op on platforms without a VPN tunnel to bypass
// (desktop daemon manages routing itself, so peer sockets need no protection).
func installProtectHooks() {}

// clearProtectHooks clears the cross-platform vkturn hook. The yggdrasil-go
// core.External* hooks are never set off Android/Linux, so nothing else to do.
func clearProtectHooks() {
	vkturn.ProtectControl = nil
}
