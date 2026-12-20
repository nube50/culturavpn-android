// Package vkturn provides a VK-TURN obfuscated UDP tunnel for SimbaBox.
//
// It carries an opaque UDP datagram stream from the device to a VPS through VK's
// TURN/DTLS media relay servers, disguised as WebRTC RTP audio (WRAP layer). The
// embedded Yggdrasil node peers a quic:// link THROUGH this tunnel:
//
//	ygg quic://127.0.0.1:<LocalEndpoint> -> vkturn -> VK relay -> VPS vkturn-server -> ygg
//
// Ported from github.com/amurcanov/proxy-turn-vk-android (WDTT, GPL-3.0) with the
// WireGuard config delivery stripped; the tunnel is a transport-neutral byte pipe.
package vkturn

import (
	"context"
	"fmt"
	"log"
	"net"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/google/uuid"
)

// ─── Captcha mode + solver bridge (was in WDTT main.go / stdout) ───

var captchaModeValue atomic.Value

func init() { captchaModeValue.Store("auto") }

func normalizeCaptchaMode(mode string) string {
	switch strings.ToLower(strings.TrimSpace(mode)) {
	case "auto", "rjs", "wv":
		return strings.ToLower(strings.TrimSpace(mode))
	default:
		return "auto"
	}
}

func setCaptchaMode(mode string) string {
	n := normalizeCaptchaMode(mode)
	captchaModeValue.Store(n)
	return n
}

func getCaptchaMode() string {
	mode, _ := captchaModeValue.Load().(string)
	if mode == "" {
		return "auto"
	}
	return mode
}

// CaptchaResultChan delivers a solved-captcha token from an external (WebView)
// solver. Kept for the callback bridge; nil-safe.
var CaptchaResultChan = make(chan string, 1)

func drainCaptchaResult() {
	select {
	case <-CaptchaResultChan:
	default:
	}
}

// CaptchaSolver is implemented on the Kotlin side to handle the VK Smart Captcha
// WebView fallback when the in-Go solver fails. Solve returns the success token,
// or "" / "error:..." on failure. May be nil (Go solver only).
type CaptchaSolver interface {
	Solve(mode, redirectURI, sessionToken string) string
	// OnAddressFlagged is called when VK rejects even a HUMAN-solved captcha,
	// meaning the egress IP/device is flagged by VK anti-bot — re-prompting the
	// captcha is futile. The UI should advise the user to rotate their address
	// (reboot / airplane mode), not show another captcha.
	OnAddressFlagged()
}

var captchaSolver CaptchaSolver

// SetCaptchaSolver installs the optional WebView captcha fallback handler.
func SetCaptchaSolver(s CaptchaSolver) { captchaSolver = s }

// hasCaptchaSolver reports whether a WebView fallback solver is installed, so the
// auth chain can decide to escalate a rejected auto-solve to a human solve.
func hasCaptchaSolver() bool { return captchaSolver != nil }

// ─── Public tunnel API (gomobile surface) ───

// Config holds tunnel parameters. All fields are gomobile-friendly scalars.
type Config struct {
	PeerAddr    string // VPS "host:port" (the public vkturn-server endpoint)
	VKHashes    string // VK call join hashes / links, comma/space separated
	Password    string // connection password → WRAP key (must match server)
	Workers     int    // worker count (clamped to multiple of 9, 9..108)
	DeviceID    string // device identifier (informational)
	CaptchaMode string // "auto" | "rjs" | "wv"
	Fingerprint string // TLS fingerprint: chrome|safari|ios|android|firefox
	ClientIDs   string // optional VK client_id override, comma separated
	TurnHost    string // optional TURN host override (usually empty)
	TurnPort    string // optional TURN port override (usually empty)
	ListenAddr  string // local UDP bind; empty -> 127.0.0.1:0 (ephemeral)
	HashGroup   string // optional VK wall owner_id of the hash directory group
	HashToken   string // optional VK token to read the hash directory wall
}

// Tunnel phases, reported by State().
const (
	phaseDown = iota
	phaseBootstrapping
	phaseCarrying
)

// Re-bootstrap / health-watch timing. VK TURN allocations are time-limited and
// the relay can die mid-session; an internal supervisor re-bootstraps a fresh
// session (room/captcha/TURN) on the SAME local address. Detection is byte-based
// (the tunnel can't see ygg peer state, only UDP on its socket): down-bytes
// stalled while up-bytes keep advancing ⇒ the relay is dead.
//
// The stall threshold is deliberately ABOVE ygg's quic MaxIdleTimeout (60s, with
// KeepAlivePeriod 20s — see core/link_quic.go). Why: a healthy but idle hot-standby
// can let the quic link go quiet enough that ygg idle-times-out at ~60s and re-dials
// the SAME endpoint (benign). If our threshold were below 60s we'd misread that
// benign idle as a dead relay. By waiting past 60s, ygg's own re-dial happens first:
// if the relay is alive the re-dial restores traffic (down progresses → no false
// fire); if it's dead the re-dial gets no response (down stays stalled → we fire).
// Budget check: android's 90s flap-grace runs from when the PEER goes down (≈ygg's
// 60s idle timeout, not from relay death), so detect ~70s + re-bootstrap ~30s lands
// the fresh relay well inside the grace.
const (
	vkRelayStallTimeout = 70 * time.Second // carried, then down stalled this long while up advances → dead
	vkBootstrapTimeout  = 90 * time.Second // never carried by this age → bootstrap failed → restart
	vkSessionCheckTick  = 3 * time.Second
	vkReBootstrapPause  = 2 * time.Second // brief settle before re-binding the same addr
)

// Tunnel is a running VK-TURN tunnel. Its local UDP endpoint (LocalEndpoint) is
// STABLE for the tunnel's whole life: an internal supervisor re-bootstraps the
// relay session on the same local address when the VK TURN allocation dies, so an
// Yggdrasil quic:// peer dialed at LocalEndpoint stays valid across relay deaths
// (the quic peer just flaps down→up briefly during a re-bootstrap).
type Tunnel struct {
	cfg     *Config
	wrapKey []byte
	hashes  []string
	numW    int
	peer    *net.UDPAddr
	hp      *hashProvider
	tp      *TurnParams

	localAddr string // stable "127.0.0.1:PORT" — never changes after Start
	cancel    context.CancelFunc
	stats     *Stats
	phase     atomic.Int32 // phaseDown|phaseBootstrapping|phaseCarrying

	wg        sync.WaitGroup // the supervisor goroutine
	closeOnce sync.Once
}

// StartTunnel binds the stable local UDP endpoint and launches the supervisor that
// runs (and self-heals) the relay session behind it. It returns as soon as the
// endpoint is bound — LocalEndpoint() is immediately valid; the quic peer comes up
// once the first relay establishes.
func StartTunnel(cfg *Config) (*Tunnel, error) {
	if cfg == nil {
		return nil, fmt.Errorf("vkturn: nil config")
	}
	if strings.TrimSpace(cfg.PeerAddr) == "" || strings.TrimSpace(cfg.VKHashes) == "" {
		return nil, fmt.Errorf("vkturn: PeerAddr and VKHashes required")
	}
	if strings.TrimSpace(cfg.Password) == "" {
		return nil, fmt.Errorf("vkturn: Password required (WRAP key)")
	}

	setCaptchaMode(cfg.CaptchaMode)
	if cfg.Fingerprint != "" {
		SetActiveFingerprint(cfg.Fingerprint)
	}
	if cfg.ClientIDs != "" {
		SetActiveClientIds(cfg.ClientIDs)
	}

	wrapKey, err := deriveWrapKey(cfg.Password)
	if err != nil {
		return nil, fmt.Errorf("vkturn: derive wrap key: %w", err)
	}

	hashes := ParseHashes(cfg.VKHashes)
	if len(hashes) == 0 {
		return nil, fmt.Errorf("vkturn: no valid VK hashes")
	}

	numW := cfg.Workers
	const maxWorkers = 108
	if numW > maxWorkers {
		numW = maxWorkers
	}
	if numW < workersPerGroup {
		numW = workersPerGroup
	}
	numW = (numW / workersPerGroup) * workersPerGroup

	peer, err := net.ResolveUDPAddr("udp", strings.TrimSpace(cfg.PeerAddr))
	if err != nil {
		return nil, fmt.Errorf("vkturn: resolve peer: %w", err)
	}

	listenAddr := cfg.ListenAddr
	if listenAddr == "" {
		listenAddr = "127.0.0.1:0"
	}
	localConn, err := net.ListenPacket("udp", listenAddr)
	if err != nil {
		return nil, fmt.Errorf("vkturn: listen %s: %w", listenAddr, err)
	}
	if uc, ok := localConn.(*net.UDPConn); ok {
		_ = uc.SetReadBuffer(socketBufSize)
		_ = uc.SetWriteBuffer(socketBufSize)
	}

	// VK API hostnames resolve via Yandex DNS (matches proven WDTT behavior).
	// NOTE: sets net.DefaultResolver process-wide — revisit if it clashes with
	// sing-box DNS in the full app.
	setupGlobalResolver()

	tp := &TurnParams{
		Host:    cfg.TurnHost,
		Port:    cfg.TurnPort,
		Hashes:  hashes,
		WrapKey: wrapKey,
	}

	// Live hash source: seeded with the profile's hashes, refreshable from the
	// VK group-wall hash directory when they go dead (breaks the failback
	// bootstrap deadlock over an unblockable channel — VK itself).
	hp := newHashProvider(hashes, cfg.HashGroup, cfg.HashToken, cfg.Password)
	if hp.configured() {
		log.Printf("vkturn: VK hash directory enabled (live refresh on dead hashes)")
	}

	ctx, cancel := context.WithCancel(context.Background())
	stats := NewStats()

	shutdownCh := make(chan struct{})
	go func() { <-ctx.Done(); close(shutdownCh) }()
	go stats.RunLoop(shutdownCh)

	_, localPort, _ := net.SplitHostPort(localConn.LocalAddr().String())
	if localPort == "" {
		localPort = "0"
	}

	t := &Tunnel{
		cfg:       cfg,
		wrapKey:   wrapKey,
		hashes:    hashes,
		numW:      numW,
		peer:      peer,
		hp:        hp,
		tp:        tp,
		localAddr: net.JoinHostPort("127.0.0.1", localPort),
		cancel:    cancel,
		stats:     stats,
	}

	t.wg.Add(1)
	go t.supervise(ctx, localConn)
	return t, nil
}

// supervise runs relay sessions back-to-back on the stable local address. The
// first session uses the socket StartTunnel already bound; after a relay dies the
// supervisor re-binds the SAME address and bootstraps a fresh session, so
// LocalEndpoint never changes (the ygg quic peer just flaps down→up).
func (t *Tunnel) supervise(ctx context.Context, conn net.PacketConn) {
	defer t.wg.Done()
	// The local UDP socket is the Yggdrasil quic peer's entry point. It is bound
	// ONCE (in StartTunnel) and kept on the SAME port for the tunnel's whole life,
	// so LocalEndpoint() always names a port that is actually listening. Only the
	// dispatcher + worker pool are torn down and rebuilt per relay re-bootstrap;
	// the socket is NOT closed between sessions (closing it and re-binding raced an
	// ephemeral port → advertised port ≠ bound port → ygg dialled a black hole →
	// up=0 → "rarely works"). Closed exactly once here, when the tunnel stops.
	defer func() { _ = conn.Close() }()
	for {
		if ctx.Err() != nil {
			return
		}

		carried := t.runSession(ctx, conn) // keeps conn open across teardown
		t.phase.Store(phaseDown)

		if ctx.Err() != nil {
			return
		}
		// The relay session ended while the tunnel is still wanted (the coordinator
		// hasn't Stop()'d). Re-bootstrap on the same address. NB: we deliberately do
		// NOT reset the captcha lockout here — if the bootstrap is failing because the
		// egress is flagged, the escalating lockout must persist so we don't hammer VK.
		// The lockout is cleared on a real network change (android calls
		// ResetVkturnCaptchaLockout from its ConnectivityManager callback — a fresh IP
		// is the one time a retry is worth it) or on a successful creds fetch.
		log.Printf("vkturn: relay session ended (carried=%v) — re-bootstrapping on stable endpoint %s", carried, t.localAddr)
		select {
		case <-time.After(vkReBootstrapPause):
		case <-ctx.Done():
			return
		}
	}
}

// runSession brings up the dispatcher + worker pool on conn and blocks until the
// relay session is dead (down-traffic stalled while up-traffic flows, or it never
// carried within the bootstrap window) or the tunnel is stopped. It tears the
// session (workers + dispatcher) down and CLOSES conn before returning. Reports
// whether the session ever carried traffic.
func (t *Tunnel) runSession(ctx context.Context, conn net.PacketConn) bool {
	sessCtx, sessCancel := context.WithCancel(ctx)

	disp := NewDispatcher(sessCtx, conn, t.stats)

	_, localPort, _ := net.SplitHostPort(conn.LocalAddr().String())
	if localPort == "" {
		localPort = "0"
	}

	// Fresh per-session client tag so the server counts a distinct client per
	// reconnect (the uuid suffix guarantees uniqueness across reconnects).
	clientTag := t.cfg.DeviceID
	if clientTag == "" {
		clientTag = "sb"
	}
	clientTag += "-" + uuid.New().String()[:8]

	var workers sync.WaitGroup
	numGroups := t.numW / workersPerGroup
	var pauseFlag int32 // always 0 (no doze pause from libcore yet)
	workerIDCounter := 1
	var prevWaitReady <-chan struct{}

	for g := 0; g < numGroups; g++ {
		var myWaitReady <-chan struct{}
		var mySignalReady chan<- struct{}
		if g > 0 {
			myWaitReady = prevWaitReady
		}
		if g < numGroups-1 {
			ch := make(chan struct{})
			mySignalReady = ch
			prevWaitReady = ch
		}

		ids := make([]int, workersPerGroup)
		for i := range ids {
			ids[i] = workerIDCounter
			workerIDCounter++
		}
		gID := g + 1

		workers.Add(1)
		go func(groupID, startHashIndex int, workerIds []int, waitR <-chan struct{}, sigR chan<- struct{}) {
			defer workers.Done()
			// getConfig=false, configCh=nil → no WireGuard config request; pure pipe.
			WorkerGroup(sessCtx, groupID, startHashIndex, t.tp, t.hp, t.peer, disp, localPort,
				false, nil, workerIds, &pauseFlag, clientTag, t.cfg.Password, t.stats, waitR, sigR)
		}(gID, g, ids, myWaitReady, mySignalReady)
	}

	t.phase.Store(phaseBootstrapping)

	// Health watch. down-bytes advancing ⇒ the relay is carrying. Once it has
	// carried, down-bytes stalling for vkRelayStallTimeout while up-bytes keep
	// advancing (ygg keepalives) ⇒ the relay died. If it never carries within
	// vkBootstrapTimeout, the bootstrap itself failed (captcha/flagged/no relay).
	ticker := time.NewTicker(vkSessionCheckTick)
	start := time.Now()
	lastUp := atomic.LoadInt64(&t.stats.TotalBytesUp)
	lastDown := atomic.LoadInt64(&t.stats.TotalBytesDown)
	lastDownProgress := start
	carried := false

	for sessCtx.Err() == nil {
		select {
		case <-sessCtx.Done():
			continue
		case <-ticker.C:
		}

		up := atomic.LoadInt64(&t.stats.TotalBytesUp)
		down := atomic.LoadInt64(&t.stats.TotalBytesDown)
		upAdvanced := up > lastUp
		lastUp = up

		if down > lastDown {
			lastDown = down
			lastDownProgress = time.Now()
			if !carried {
				carried = true
				t.phase.Store(phaseCarrying)
				log.Printf("vkturn: relay carrying (endpoint %s)", t.localAddr)
			}
		}

		if carried {
			if upAdvanced && time.Since(lastDownProgress) >= vkRelayStallTimeout {
				log.Printf("vkturn: relay stalled (%s no down-traffic while up active) — session dead", vkRelayStallTimeout)
				break
			}
		} else if time.Since(start) >= vkBootstrapTimeout {
			log.Printf("vkturn: relay never carried within %s — bootstrap failed", vkBootstrapTimeout)
			break
		}
	}
	ticker.Stop()

	// Teardown KEEPS the shared socket open (the supervisor owns its lifetime — it
	// is the tunnel's stable endpoint, reused across re-bootstraps). Cancel workers,
	// wait for them, then Shutdown the dispatcher — which wakes its readLoop via a
	// read deadline instead of a socket close (see Dispatcher.Shutdown).
	sessCancel()
	workers.Wait()
	disp.Shutdown()
	return carried
}

// LocalEndpoint returns "127.0.0.1:PORT" — the UDP address an Yggdrasil
// quic:// peer should dial to enter the tunnel. Stable for the tunnel's lifetime.
func (t *Tunnel) LocalEndpoint() string { return t.localAddr }

// State reports the tunnel's current phase for the Plan-B indicator / coordinator:
// "carrying" | "bootstrapping" | "flagged" | "down". "flagged" (VK rejected even a
// human-solved captcha → egress IP/device flagged) overrides the phase so the
// coordinator can paint the V-letter RED and back off re-starting vkturn. Polled.
func (t *Tunnel) State() string {
	if AddressFlagged() {
		return "flagged"
	}
	switch t.phase.Load() {
	case phaseCarrying:
		return "carrying"
	case phaseBootstrapping:
		return "bootstrapping"
	default:
		return "down"
	}
}

// Stop tears the tunnel down and releases all TURN allocations. The supervisor
// closes the live socket and tears down the dispatcher on ctx cancel; we wait for
// it so a config switch doesn't race a half-lived tunnel.
func (t *Tunnel) Stop() {
	t.closeOnce.Do(func() {
		t.cancel()
		t.wg.Wait()
	})
}

// Stats returns a one-line human-readable traffic summary.
func (t *Tunnel) Stats() string {
	active := atomic.LoadInt32(&t.stats.ActiveConnections)
	up := atomic.LoadInt64(&t.stats.TotalBytesUp)
	down := atomic.LoadInt64(&t.stats.TotalBytesDown)
	return fmt.Sprintf("workers=%d up=%dKB down=%dKB", active, up/1024, down/1024)
}
