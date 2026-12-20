//go:build android

package libcore

// On Android the proxy core defers interface handling to VpnService (TUN fd via
// OpenInterface, socket-protect, interface monitor, process owner lookup).
func (w *boxPlatformInterfaceWrapper) UsePlatformAutoDetectInterfaceControl() bool { return true }
func (w *boxPlatformInterfaceWrapper) UsePlatformInterface() bool                  { return true }
func (w *boxPlatformInterfaceWrapper) UsePlatformDefaultInterfaceMonitor() bool    { return true }
func (w *boxPlatformInterfaceWrapper) UsePlatformConnectionOwnerFinder() bool      { return true }
