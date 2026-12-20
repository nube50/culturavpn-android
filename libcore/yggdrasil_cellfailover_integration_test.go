package libcore

import (
	"context"
	"crypto/ed25519"
	"fmt"
	"net/url"
	"testing"
	"time"

	"github.com/yggdrasil-network/yggdrasil-go/src/core"
)

// newTestCore spins up a bare in-process ygg core with a fresh identity.
func newTestCore(t *testing.T) *core.Core {
	t.Helper()
	_, priv, err := ed25519.GenerateKey(nil)
	if err != nil {
		t.Fatalf("generate key: %v", err)
	}
	cert, err := generateTLSCert(priv)
	if err != nil {
		t.Fatalf("generate cert: %v", err)
	}
	c, err := core.New(cert, &yggdrasilLogger{})
	if err != nil {
		t.Fatalf("create core: %v", err)
	}
	return c
}

// waitFor polls cond every 25ms until it holds or the deadline passes.
func waitFor(t *testing.T, d time.Duration, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(d)
	for time.Now().Before(deadline) {
		if cond() {
			return
		}
		time.Sleep(25 * time.Millisecond)
	}
	t.Fatalf("timed out after %v waiting for %s", d, what)
}

// prioCounts tallies the Up links of c by effective (handshake-negotiated)
// priority.
func prioCounts(c *core.Core) map[uint8]int {
	out := map[uint8]int{}
	for _, p := range c.GetPeers() {
		if p.Up {
			out[p.Priority]++
		}
	}
	return out
}

// TestCellFailoverPromoteDemote exercises the positive promote path end-to-end
// on real links: two in-process cores, the client peered twice with the server
// (primary + cellular twin — the net:cell virtual sintf is a no-op off
// Android, so the twin dials like a plain link). With the exit probe at 0 and
// the primary carrying no rx (an idle link IS the drill-#3 zombie signature:
// up, keepalive-trickle only), the monitor must promote the twin — remove +
// re-add with the primary's priority — and the SERVER side must see the new
// priority (proof the fresh handshake propagated it, which is the whole point
// of the swap). Restoring the probe must then slow-demote the twin back to
// standby, again visible on both ends.
func TestCellFailoverPromoteDemote(t *testing.T) {
	if testing.Short() {
		t.Skip("integration test with real links and timers")
	}

	// Shrink the timing knobs so the whole cycle runs in seconds. The promote
	// window stays above the check interval so the "primary rx dead for a
	// full window" accumulation logic still runs multiple ticks.
	restore := []func(){}
	save := func(p *time.Duration, v time.Duration) {
		old := *p
		restore = append(restore, func() { *p = old })
		*p = v
	}
	save(&cellCheckInterval, 100*time.Millisecond)
	save(&cellPromoteWindow, 500*time.Millisecond)
	save(&cellDemoteWindow, 400*time.Millisecond)
	save(&cellDemoteWindowSlow, 1*time.Second)
	save(&cellFlipCooldown, 200*time.Millisecond)
	defer func() {
		for _, f := range restore {
			f()
		}
	}()

	server := newTestCore(t)
	defer server.Stop()
	listenURL, _ := url.Parse("tcp://127.0.0.1:0")
	ln, err := server.Listen(listenURL, "")
	if err != nil {
		t.Fatalf("server listen: %v", err)
	}
	defer ln.Cancel()

	peerURL, err := url.Parse(fmt.Sprintf("tcp://%s", ln.Addr().String()))
	if err != nil {
		t.Fatalf("parse peer url: %v", err)
	}

	// A minimal client instance: just what SetCellularUplink and the monitor
	// touch. No probe is configured, so GetProbeStatus reads 0 ("exit
	// unreachable") until the test stores mainReachable.
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	y := &YggdrasilInstance{
		yggCore:         newTestCore(t),
		ctx:             ctx,
		cancel:          cancel,
		regularPeerURLs: []*url.URL{peerURL},
	}
	defer y.yggCore.Stop()

	if err := y.yggCore.AddPeer(peerURL, ""); err != nil {
		t.Fatalf("add primary: %v", err)
	}
	y.SetCellularUplink(true)
	y.cellMu.Lock()
	twinCount := len(y.cellTwins)
	y.cellMu.Unlock()
	if twinCount != 1 {
		t.Fatalf("armed %d twins, want 1", twinCount)
	}

	// Both links up: the server must see the primary at effective priority 0
	// and the twin at 64 (its ?priority=64 arrived in the twin's handshake).
	waitFor(t, 10*time.Second, "primary (prio 0) + twin (prio 64) up on the server", func() bool {
		pc := prioCounts(server)
		return pc[0] == 1 && pc[64] == 1
	})
	linksUpAt := time.Now()

	go y.monitorCellFailover()

	// Promote: probe is 0 and the links are idle — the primary's rx trickle
	// (keepalives only) stays under the carry epsilon, which is exactly the
	// dead-return-path signature the monitor is built to catch.
	waitFor(t, 15*time.Second, "twin promoted to priority 0 on both ends", func() bool {
		y.cellMu.Lock()
		promoted := y.cellTwins[0].promoted
		y.cellMu.Unlock()
		return promoted && prioCounts(server)[0] == 2
	})
	y.cellMu.Lock()
	if got := y.cellTwins[0].twin.Query().Get("priority"); got != "0" {
		y.cellMu.Unlock()
		t.Fatalf("promoted twin URL priority = %q, want 0", got)
	}
	y.cellMu.Unlock()

	// Demote: the exit probe recovers; the primary has held its connection
	// far longer than the slow-demote window, so the twin must return to
	// standby priority — again negotiated with the server via a fresh
	// handshake.
	y.mainReachable.Store(true)
	waitFor(t, 15*time.Second, "twin demoted back to priority 64 on both ends", func() bool {
		y.cellMu.Lock()
		promoted := y.cellTwins[0].promoted
		y.cellMu.Unlock()
		pc := prioCounts(server)
		return !promoted && pc[0] == 1 && pc[64] == 1
	})

	// Throughout the cycle the primary link must never have been touched: its
	// uptime must span everything since both links came up (a re-dial during
	// the flips would have reset it).
	minUptime := time.Since(linksUpAt) - 200*time.Millisecond
	for _, p := range y.yggCore.GetPeers() {
		if p.SourceInterface == "" && p.Up {
			if p.Uptime < minUptime {
				t.Errorf("primary link uptime %v < %v — was torn down during the flips", p.Uptime, minUptime)
			}
			return
		}
	}
	t.Error("primary link not up at the end of the test")
}

// TestCellFailoverPromoteAbandon exercises the outcome guard: a promote that
// does NOT bring the exit back (probe stays 0 — dead cellular data, or the
// exit node itself is down) must be undone after cellAbandonWindow and promote
// must stay paused for cellAbandonBackoff, then become eligible again. Without
// the guard this exact regime deadlocks: the regular demote waits for
// probe != 0, which the dead promoted path itself prevents.
func TestCellFailoverPromoteAbandon(t *testing.T) {
	if testing.Short() {
		t.Skip("integration test with real links and timers")
	}

	restore := []func(){}
	save := func(p *time.Duration, v time.Duration) {
		old := *p
		restore = append(restore, func() { *p = old })
		*p = v
	}
	save(&cellCheckInterval, 100*time.Millisecond)
	save(&cellPromoteWindow, 500*time.Millisecond)
	save(&cellDemoteWindow, 400*time.Millisecond)
	save(&cellDemoteWindowSlow, 1*time.Second)
	save(&cellFlipCooldown, 200*time.Millisecond)
	save(&cellAbandonWindow, 700*time.Millisecond)
	save(&cellAbandonBackoff, 2*time.Second)
	defer func() {
		for _, f := range restore {
			f()
		}
	}()

	server := newTestCore(t)
	defer server.Stop()
	listenURL, _ := url.Parse("tcp://127.0.0.1:0")
	ln, err := server.Listen(listenURL, "")
	if err != nil {
		t.Fatalf("server listen: %v", err)
	}
	defer ln.Cancel()

	peerURL, err := url.Parse(fmt.Sprintf("tcp://%s", ln.Addr().String()))
	if err != nil {
		t.Fatalf("parse peer url: %v", err)
	}

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	y := &YggdrasilInstance{
		yggCore:         newTestCore(t),
		ctx:             ctx,
		cancel:          cancel,
		regularPeerURLs: []*url.URL{peerURL},
	}
	defer y.yggCore.Stop()

	if err := y.yggCore.AddPeer(peerURL, ""); err != nil {
		t.Fatalf("add primary: %v", err)
	}
	y.SetCellularUplink(true)

	waitFor(t, 10*time.Second, "primary (prio 0) + twin (prio 64) up on the server", func() bool {
		pc := prioCounts(server)
		return pc[0] == 1 && pc[64] == 1
	})

	go y.monitorCellFailover()

	promoted := func() bool {
		y.cellMu.Lock()
		defer y.cellMu.Unlock()
		return y.cellTwins[0].promoted
	}

	// Probe is 0 and stays 0: promote fires as usual…
	waitFor(t, 15*time.Second, "twin promoted to priority 0 on both ends", func() bool {
		return promoted() && prioCounts(server)[0] == 2
	})

	// …but with the exit still unreachable it must be abandoned: back to
	// standby on both ends even though probe never left 0.
	waitFor(t, 15*time.Second, "abandoned promote demoted back to priority 64 on both ends", func() bool {
		pc := prioCounts(server)
		return !promoted() && pc[0] == 1 && pc[64] == 1
	})
	abandonedAt := time.Now()

	// During the backoff every promote condition holds (probe 0, primary idle,
	// twin up), so any flip back to promoted is the backoff failing.
	for time.Since(abandonedAt) < cellAbandonBackoff/2 {
		if promoted() {
			t.Fatal("twin re-promoted during the abandon backoff")
		}
		time.Sleep(50 * time.Millisecond)
	}

	// After the backoff the twin is eligible again — the pause is a pause,
	// not a permanent off switch.
	waitFor(t, 15*time.Second, "twin re-promoted after the abandon backoff", func() bool {
		return promoted() && prioCounts(server)[0] == 2
	})
}
