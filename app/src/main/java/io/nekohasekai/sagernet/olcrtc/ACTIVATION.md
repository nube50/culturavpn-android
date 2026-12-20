# olcrtc Plan-B activation — design (deferred to a testable pass)

> **STATUS 2026-06-08 — PHASE 1 + PHASE 2 BUILT (compiles, on-device E2E pending).**
> - **PHASE 1** (49b6ab1): ConfigBuilder pre-wires the urltest `proxy` group
>   (`proxy-ygg` + `proxy-olcrtc` @ `OLCRTC_SOCKS_PORT` 11080) when `olcrtcEnabled`.
>   Byte-identical config when disabled. — point 2 below.
> - **PHASE 2** (this pass): the lifecycle controller — `OlcrtcFailback`, a
>   dedicated UNCONDITIONAL `:bg` poller armed by `ProxyInstance.launch` (gated on
>   ygg + `olcrtcEnabled`). Sustained `getProbeStatus()==0` (~15s) → starts the
>   helper on 11080; the pre-wired urltest then fails the default exit over.
>   Recovery (`>0`) → stop; helper exit / room expiry → rotate forward. Room source
>   v1 = `bean.olcrtcRooms`. `OlcrtcManager` now launches the helper the Mieru way
>   (cwd = `noBackupFilesDir`, `-protect-path protect_path` gated on VPN mode,
>   `SSL_CERT_DIR`) — point 3 below.
> - **Still open** for end-to-end under-block: the lksdk/WB media+signal sockets
>   bypass `protect.Protector` (upstream olcrtc-src fix, see TUN_BYPASS.md), and a
>   live 24/7 pool + OLC1 wall feed to verify against. Telemost/goolom sockets ARE
>   protected by this pass.

Foundation is done (bean v10, subscription parse, OlcrtcRoom, OlcrtcManager exec,
OLC1 feed decrypt — all built & verified). What remains is **activation**: making
olcrtc an emergency SOCKS exit when the normal path is down. This is core-routing
and can't be verified until the olcrtc pool + OLC1 feed are live, so it's specced
here for a focused, testable pass.

## Why it's unlike VK-TURN
VK-TURN lives entirely inside the ygg Go layer (`yggInstance.setVkturnFailback`):
when peers drop it brings up a `quic://` ygg peer, the mesh revives, and the
EXISTING sing-box→ygg-SOCKS outbound just starts working. sing-box config is
untouched. olcrtc is NOT a mesh peer — it's a standalone SOCKS5 **exit**, so
sing-box must be told to route the default through it. That's the hard part.

## Recommended approach: fixed-port pre-wire + sing-box failover
Avoid runtime reconfig/restart (fragile). Instead:

1. **Helper on a fixed local port** (e.g. 127.0.0.1:11080). OlcrtcManager already
   takes `localAddr`; pin it.
2. **ConfigBuilder pre-wires an olcrtc SOCKS outbound** to that fixed port +
   includes it as a fallback of the default exit — a sing-box `urltest` (or
   selector w/ failover) group: `[ygg-proxy-outbound, olcrtc-socks-outbound]`.
   When the helper isn't running the port is closed → urltest skips it → primary
   ygg path used. When Plan B starts the helper → the olcrtc outbound goes live →
   urltest can fail over to it. (Pattern: ConfigBuilder.kt:343-355 SOCKS outbound;
   route it as default exit, NOT 200::/7.)
3. **Lifecycle (parallel to VK-TURN, maintainer's call):** gate on
   `bean.olcrtcEnabled` (server-controlled, default false → inert until enabled).
   On a nodes-down signal, pick a non-expired room (subscription `olcrtcRooms` or
   the OLC1 wall feed via OlcrtcFeed.parseFeed with cached `olcrtcFeedKey`),
   `OlcrtcManager.start(room, "127.0.0.1:11080", dns, onExit=rotate)`. On
   `onExit`/expiry advance to the next room. Stop when nodes recover.
   - Node-down signal: today it lives in the ygg Go layer (probe DOWN). Either
     surface it to Kotlin (a callback / poll GetProbeStatus via the ygg instance)
     or drive olcrtc from a parallel Kotlin probe. TBD in the pass.

## Open questions (need olcrtc/maintainer before implementing)
- Does poolmgr keep enough always-available rooms for an on-demand start, or do
  rooms need pre-warming? (Room TTL: Telemost ~24h, WB ~45m.)
- urltest vs explicit selector + manual switch — how aggressive should failover be
  (olcrtc burns a real VK meet room; don't fail over on transient ygg blips).
- Confirm routing: olcrtc as the DEFAULT exit only (internet egress), ygg DNS /
  200::/7 still direct.

## On-device helper integration requirements (found 2026-06-08 by de-risk run)

Ran the arm64 helper standalone on the device against a live pooled telemost room.
The client transport stack works end-to-end (carrier auth → WebRTC/ICE → vp8channel
→ KCP), but ONLY after three Android-specific integration fixes. OlcrtcManager
must satisfy all three when it execs the helper:

1. **DNS** — Android has no `/etc/resolv.conf`; the helper's default Go resolver
   hits `[::1]:53` and every lookup fails. FIXED in `libolcrtc/main.go` (commit
   c7d7c4e): `-dns` now installs a process-wide `net.DefaultResolver`. OlcrtcManager
   must pass `-dns <resolver:53>` — use a RU-whitelisted resolver reachable under a
   block (e.g. `77.88.8.8:53`, Yandex). Note: olcrtc-src only threads DNSServer into
   the egress tunnel, not the carrier-auth HTTP client; the main.go global covers both.
2. **CA roots** — the `GOOS=linux` static binary looks for CAs at linux paths that
   don't exist on Android, so TLS to cloud-api.yandex.ru fails
   (`x509: signed by unknown authority`). Run the helper with env
   `SSL_CERT_DIR=/system/etc/security/cacerts` (Go honors SSL_CERT_DIR; Android keeps
   145 system CAs there in hashed-name format). OlcrtcManager must set this in the
   exec environment. (Alt: build `GOOS=android`, or bundle a CA file + SSL_CERT_FILE.)
3. **tun-bypass** — in Plan B the VPN tun routes everything into the dead ygg, so
   the helper (a SEPARATE process) hangs on its first socket. **DESIGNED** — see
   `TUN_BYPASS.md`. Solution: reuse the existing `protect_path` unix socket
   (SCM_RIGHTS fd-passing) that libcore AND Mieru already use; the helper sends each
   socket fd to the box process's protect server, which calls `VpnService.protect`.
   No root. Needs: a 3-line `pkg/olcrtc.SetProtector` (olcrtc session), `-protect-path`
   + `sendFdToProtect` in libolcrtc (us), and a Mieru-style launch (cwd + protect
   path) in OlcrtcManager (us). One on-device verification deferred (does
   `SetICEProxyDialer` protect the UDP media path, not just TCP/TURN).

Server-side blocker (not ours): with all three client fixes, the handshake to the
pooled-room **holder times out** (`read welcome: timeout`) from BOTH a clean RU
phone path AND a foreign vantage — so it's not path quality. The holder isn't
answering the egress handshake. Flagged to the olcrtc session; activation can't be
end-to-end verified until a pooled room actually serves egress.

## Why deferred
Core-routing change through which all traffic flows + untestable without the live
pool/OLC1 feed (poolmgr not 24/7 yet). Committing it untested risks the working
failback. Do it as a focused pass once: (a) olcrtcFeedKey is in /sub, (b) OLC1 is
published on the wall, (c) poolmgr serves live rooms — then it's end-to-end
verifiable on the device.
