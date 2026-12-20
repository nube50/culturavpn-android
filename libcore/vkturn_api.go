package libcore

// gomobile-facing wrapper around libcore/vkturn. Only the root `libcore` package
// is bound by gomobile, so the public surface lives here and delegates inward.
// Returns libcore-package types and takes scalar params for clean Java/Kotlin
// binding.

import (
	"syscall"

	"libcore/vkturn"
)

// VkturnTunnel is a running VK-TURN obfuscated tunnel. Peer an Yggdrasil
// quic://127.0.0.1:<LocalEndpoint> link to route traffic through it.
type VkturnTunnel struct {
	inner *vkturn.Tunnel
}

// VkturnCaptchaSolver is implemented in Kotlin to handle the VK Smart Captcha
// WebView fallback when the in-Go solver fails. Solve returns the success token
// or "" / "error:..." on failure.
type VkturnCaptchaSolver interface {
	Solve(mode, redirectURI, sessionToken string) string
	// OnAddressFlagged: VK rejected even a human-solved captcha → the egress
	// address is flagged; the UI should tell the user to rotate it (reboot /
	// airplane mode) instead of prompting another captcha.
	OnAddressFlagged()
}

// SetVkturnLastResort tells vkturn whether it is currently the only way online.
// The Plan-B coordinator sets it false whenever an alternative tunnel (olcrtc/
// yandex) or a real overlay peer carries — then vkturn will NOT escalate to a
// HUMAN captcha prompt or a flagged-address notification (it stays down silently;
// the alternative carries). The auto (Go) solver keeps running regardless.
// Defaults to true (unchanged behavior when the coordinator is absent).
func SetVkturnLastResort(v bool) { vkturn.SetLastResort(v) }

// ResetVkturnCaptchaBackoff clears the VK captcha lockout/backoff so the next
// attempt retries immediately, WITHOUT clearing the sticky flagged-egress verdict.
// This is what the network-change callback should call: a fresh IP is worth an
// immediate auto-solver retry, but a flapping network / operator switch must not
// re-arm the futile human captcha (VK flags whole carrier ranges → the new IP is
// usually flagged too). The flagged verdict clears only on a real creds success.
func ResetVkturnCaptchaBackoff() { vkturn.ResetCaptchaBackoff() }

// ResetVkturnCaptchaLockout is the FULL reset (backoff + flagged verdict). Use only
// for an explicit user "forget everything" retry. For the ConnectivityManager
// network-change callback use ResetVkturnCaptchaBackoff instead, or a carrier
// switch re-prompts the human captcha for nothing.
func ResetVkturnCaptchaLockout() { vkturn.ResetCaptchaLockout() }

// SetVkturnCaptchaSolver installs the optional WebView captcha fallback.
func SetVkturnCaptchaSolver(s VkturnCaptchaSolver) {
	if s == nil {
		vkturn.SetCaptchaSolver(nil)
		return
	}
	vkturn.SetCaptchaSolver(captchaSolverAdapter{s})
}

type captchaSolverAdapter struct{ s VkturnCaptchaSolver }

func (a captchaSolverAdapter) Solve(mode, redirectURI, sessionToken string) string {
	return a.s.Solve(mode, redirectURI, sessionToken)
}

func (a captchaSolverAdapter) OnAddressFlagged() { a.s.OnAddressFlagged() }

// StartVkturn obtains VK TURN credentials and starts the tunnel worker pool.
// peerAddr — VPS "host:port"; vkHashes — comma/space separated VK call hashes;
// password — connection password (WRAP key, must match server); workers — clamped
// to a multiple of 9 (9..108). captchaMode: "auto"|"rjs"|"wv". fingerprint:
// chrome|safari|ios|android|firefox. clientIDs/turnHost/turnPort/listenAddr optional.
func StartVkturn(peerAddr, vkHashes, password string, workers int,
	deviceID, captchaMode, fingerprint, clientIDs, listenAddr, hashGroup, hashToken string) (*VkturnTunnel, error) {
	// Protect all vkturn sockets (TURN/UDP, VK API, DNS) from the VPN tun, the
	// same way the Yggdrasil node protects its peer sockets.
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
	t, err := vkturn.StartTunnel(&vkturn.Config{
		PeerAddr:    peerAddr,
		VKHashes:    vkHashes,
		Password:    password,
		Workers:     workers,
		DeviceID:    deviceID,
		CaptchaMode: captchaMode,
		Fingerprint: fingerprint,
		ClientIDs:   clientIDs,
		ListenAddr:  listenAddr,
		HashGroup:   hashGroup,
		HashToken:   hashToken,
	})
	if err != nil {
		return nil, err
	}
	return &VkturnTunnel{inner: t}, nil
}

// LocalEndpoint returns "127.0.0.1:PORT" — dial an Yggdrasil quic:// peer here.
// Stable for the tunnel's lifetime (the internal supervisor re-bootstraps the relay
// on the same address), so the coordinator AddPeers it once.
func (t *VkturnTunnel) LocalEndpoint() string { return t.inner.LocalEndpoint() }

// State reports the tunnel phase for the Plan-B indicator / coordinator:
// "carrying" | "bootstrapping" | "flagged" | "down". Poll it. "flagged" means the
// egress address is VK-flagged (rotate the IP); the coordinator should back off.
func (t *VkturnTunnel) State() string { return t.inner.State() }

// Stop tears the tunnel down and releases TURN allocations.
func (t *VkturnTunnel) Stop() { t.inner.Stop() }

// Stats returns a one-line traffic summary.
func (t *VkturnTunnel) Stats() string { return t.inner.Stats() }
