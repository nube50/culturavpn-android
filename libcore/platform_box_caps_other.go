//go:build !android

package libcore

// Off Android (desktop/server) sing-box owns the TUN, dialer, interface monitor
// and process lookup natively — so the platform wrapper claims none of them.
// sing-box then creates its own native sing-tun TUN instead of calling
// OpenInterface (the VpnService fd path, which has no intfBox off Android).
func (w *boxPlatformInterfaceWrapper) UsePlatformAutoDetectInterfaceControl() bool { return false }
func (w *boxPlatformInterfaceWrapper) UsePlatformInterface() bool                  { return false }
func (w *boxPlatformInterfaceWrapper) UsePlatformDefaultInterfaceMonitor() bool    { return false }
func (w *boxPlatformInterfaceWrapper) UsePlatformConnectionOwnerFinder() bool      { return false }
