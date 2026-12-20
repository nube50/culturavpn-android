package libcore

import (
	"github.com/sagernet/sing-box/option"
	tun "github.com/sagernet/sing-tun"
	E "github.com/sagernet/sing/common/exceptions"
)

// OpenInterface (Android VpnService FD path) is unavailable on Windows; the
// desktop daemon uses sing-box's native TUN instead. Stub keeps the interface
// satisfied.
func (w *boxPlatformInterfaceWrapper) OpenInterface(options *tun.Options, platformOptions option.TunPlatformOptions) (tun.Tun, error) {
	return nil, E.New("OpenInterface: unsupported on windows")
}
