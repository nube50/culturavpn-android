# olcrtc helper — tun-bypass design

How the olcrtc helper (a SEPARATE process) gets its sockets out the underlying
network instead of into the dead ygg tun, when SimbaBox is in Plan B / under a
block. This is requirement (3) from ACTIVATION.md — the one thing between "works
VPN-off" and "works under a block". Grounded in the existing codebase; no root,
no new privileges.

## Problem

In Plan B the sing-box VpnService tun is UP and routes the whole app's traffic
(by uid) into yggdrasil — which is down (that's *why* we're in Plan B). The olcrtc
helper runs as the app uid, so every socket it opens (Telemost carrier auth,
WebRTC/ICE, TURN) is captured by the tun and dies. Confirmed on-device: VPN-on,
the helper hangs on its first socket; VPN-off, it connects fine.

vkturn doesn't have this problem because it runs *inside* libcore and protects its
sockets in-process (`vkturn.ProtectControl` → `intfBox.AutoDetectInterfaceControl`
→ `VpnService.protect(fd)`). The olcrtc helper is a **separate process** and cannot
call `VpnService.protect()` (that's a JNI call on the VpnService instance, which
lives in the app's :bg process).

## Mechanisms considered

| Mechanism | Verdict |
|---|---|
| `VpnService.protect(fd)` in-process | ✗ helper is a separate process, no VpnService handle |
| `ConnectivityManager.bindProcessToNetwork` | ✗ binds the *calling* process; helper is pure Go, no Android API; parent can't bind the child |
| `VpnService.Builder.addDisallowedApplication(self)` | ✗ excludes the whole app uid (would un-route the UI / sing-box control too); can't isolate just the helper (same uid) |
| Bind outbound sockets to underlying source IP | ✗ Android VPN routing is **uid-based**, not src-IP-based; src-IP bind alone doesn't escape the tun (would also need SO_BINDTODEVICE → root) |
| **`protect_path` unix socket + SCM_RIGHTS fd-passing** | ✅ established in-codebase; used by libcore AND by Mieru (a separate native proxy). No root. Exact fit. |

## Chosen mechanism: the `protect_path` unix socket

libcore already runs a protect server and there's precedent for an external
process using it:

- **Server** (`libcore/box.go:344` `goServeProtect`): when the tunnel is up, the
  box process runs `protect_server.ServeProtect("protect_path", false, 0, fn)`
  where `fn` calls `intfBox.AutoDetectInterfaceControl(fd)` → `VpnService.protect`.
  It's a UNIX SOCK_STREAM server: send it a socket fd over SCM_RIGHTS and it
  protects that fd.
- **Client** (`libcore/protect_socket_native.go` `sendFdToProtect`): connect to
  the socket, `unix.Sendmsg(fd, nil, unix.UnixRights(fd), …)`, read 1 ack byte.
- **Precedent for a separate process**: `BoxInstance.kt:143` launches **Mieru**
  (a standalone native proxy, another process) with `MIERU_PROTECT_PATH=protect_path`
  — Mieru protects its own sockets through this exact socket. olcrtc does the same.

Why it works for the helper:
- `protect_path` is a **relative** unix path (`unix.SockaddrUnix{Name:"protect_path"}`,
  no leading `/` or `\0`) → resolved against the **process working directory**. The
  box server and all clients (libcore, Mieru) share the same cwd (the app's
  native/working dir), so the name resolves to one socket file. The helper must be
  launched with the **same cwd** (it already is, if launched the Mieru way).
- In Plan B the tun (hence the box process + protect server) is UP, so the socket
  exists exactly when the helper needs it.

## Design — three parts

### Part A — olcrtc-src: expose the protector via the public API (small; olcrtc session)

`internal/protect.Protector` is already wired into BOTH paths the helper uses:
- carrier-auth HTTP client (`protect.NewHTTPClient` → `NewDialer` → `controlFunc` →
  `Protector`), and
- WebRTC/ICE (`goolom/lifecycle.go:80` `settingEngine.SetICEProxyDialer(protect.NewProxyDialer())`,
  whose `Dial` uses the protected `NewDialer`).

But `internal/protect` isn't importable from our separate `libolcrtc` module, and
`pkg/olcrtc.ClientConfig` has no protector hook. `mobile/mobile.go` already has
`SetProtector(SocketProtector)` — just **lift the same setter into `pkg/olcrtc`**:

```go
// pkg/olcrtc/olcrtc.go
// SetProtector installs a per-socket protector (called with the fd before connect).
// Used on Android to bypass the VPN tun. Must be called before StartClient.
func SetProtector(p func(fd int) bool) { protect.Protector = p } // p==nil clears
```

~3 lines. No behavior change for existing consumers. (Alt: add `ProtectPath string`
to `ClientConfig` and let olcrtc-src own the fd-send — but keeping the Android
SCM_RIGHTS specifics in our consumer keeps olcrtc-src platform-agnostic.)

### Part B — libolcrtc: send fds to the protect socket (our module)

Add a `-protect-path` flag and our own `sendFdToProtect` (the SCM_RIGHTS dance,
copied from `libcore/protect_socket_native.go` — ~25 lines, `golang.org/x/sys/unix`),
then wire it before `StartClient`:

```go
protectPath := flag.String("protect-path", "", "unix socket to protect fds (Android)")
...
if *protectPath != "" {
    olcrtc.SetProtector(func(fd int) bool { return sendFdToProtect(fd, *protectPath) == nil })
}
```

`sendFdToProtect`: AF_UNIX/SOCK_STREAM, 100ms snd/rcv timeout, `unix.Connect`
to `SockaddrUnix{Name: path}`, `unix.Sendmsg(nil, unix.UnixRights(fd), …)`, read
1 ack byte. Identical semantics to libcore's, so it interoperates with the same
server.

### Part C — OlcrtcManager: launch the helper the Mieru way

Mirror `BoxInstance.kt`'s Mieru launch so cwd + protect path line up:
- **Working directory** = the same dir the box process uses (where the
  `protect_path` socket lives). Launch via the project's process pool
  (`GuardedProcessPool` / `processes.start`) which sets this, rather than a raw
  `Runtime.exec` from `nativeLibraryDir`. (Current OlcrtcManager raw-exec's the
  binary — switch it to the guarded path, or set the working dir explicitly.)
- **Args/env** the helper needs (all three ACTIVATION.md requirements):
  - `-protect-path protect_path`  (this design)
  - `-dns 77.88.8.8:53`           (no resolv.conf — already in main.go)
  - env `SSL_CERT_DIR=/system/etc/security/cacerts` (CA roots)
  - `-carrier/-room/-key/-transport/-local` (already)

## Open verification (do once a holder answers, on-device, VPN-on)

`SetICEProxyDialer` routes pion ICE through `ProxyDialer.Dial` → protected
`NewDialer().Dial(network, addr)`. For **TCP/TURN** candidates the fd is clearly
protected. For **UDP host/srflx** candidates, confirm pion actually routes socket
creation through this dialer (pion's proxy-dialer path can differ from direct UDP
gathering). If UDP host candidates bypass the protector, they'd still hit the tun
and the media path would fail under VPN-on even though auth + signaling succeed.

If that gap exists, the olcrtc-src fix is to also protect the UDP gatherer — e.g.
`SettingEngine.SetNet()` / a protected `UDPMux` built on protected sockets, instead
of (or in addition to) `SetICEProxyDialer`. Flag to the olcrtc session; cheap to
test once the holder handshake works (VPN-on run → check whether ICE reaches
`connected` and the SOCKS exit proxies).

## UPDATE 2026-06-08 — proven VPN-off; lksdk gap for VPN-on

VPN-off, on-device, against a live **WB** pooled room: handshake completes, SOCKS
exit proxies real traffic (200 OK ~0.4s, exit = holder RU MTS IP). The plumbing
(`-protect-path` → `sendFdToProtect` → `olcrtc.SetProtector`) is committed (3403f9d).

But the now-default **WB carrier uses the LiveKit engine (lksdk)**, and
`internal/engine/livekit/livekit.go` calls `lksdk.ConnectToRoomWithToken` with NO
protected dialer / SettingEngine. So lksdk's signal WebSocket AND its WebRTC media
sockets bypass `protect.Protector` entirely — the `protect_path` mechanism here
can't reach them. Under VPN-on the WB path's DNS + signal + media all hit the tun.
This is a SUPERSET of the goolom UDP gap (that was telemost-only). Flagged to the
olcrtc session (`2026-06-08-android-to-olcrtc-WB-socks-PROVEN-but-lksdk-unprotected.md`):
they must inject a protected net/dialer into lksdk (or we go process-level). The
protect_path design below stands for olcrtc's own + goolom sockets; lksdk needs
its own protection wired upstream before VPN-on WB works.

## Net
- Reuse the proven `protect_path` SCM_RIGHTS mechanism (libcore + Mieru) — no root,
  no new surface.
- Needs: a 3-line `pkg/olcrtc.SetProtector` (olcrtc session) + `-protect-path` and
  `sendFdToProtect` in libolcrtc (us) + Mieru-style launch in OlcrtcManager (us).
- One on-device verification (UDP ICE protection) deferred until a pooled room
  actually serves egress.
