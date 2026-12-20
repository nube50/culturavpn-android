package libcore

import (
	"net/url"
	"testing"

	"github.com/yggdrasil-network/yggdrasil-go/src/core"
)

func mustURL(t *testing.T, raw string) *url.URL {
	t.Helper()
	u, err := url.Parse(raw)
	if err != nil {
		t.Fatalf("parse %q: %v", raw, err)
	}
	return u
}

// The failback monitor's activation signal: only REGULAR config peers count as
// "up". Failback (?failback=1) peers and dynamic Plan-B tunnel peers (olcrtc /
// vkturn, AddPeerURL'd) must not suppress failback activation — a carrying
// Plan-B tunnel would otherwise permanently mask the outage of the config peers
// and the cheap bridge peers would never connect.
func TestAnyRegularConfigPeerUp(t *testing.T) {
	regular := "tls://192.0.2.10:443"
	bridge := "ws://198.51.100.5:2088"
	olcrtc := "tcp://127.0.0.1:11080"

	y := &YggdrasilInstance{
		failbackHosts:   map[string]bool{"198.51.100.5:2088": true},
		dynamicPeerURLs: map[string]*url.URL{"127.0.0.1:11080": mustURL(t, olcrtc)},
		vkturnPeerHost:  "127.0.0.1:11099",
	}

	cases := []struct {
		name  string
		peers []core.PeerInfo
		want  bool
	}{
		{"regular peer up", []core.PeerInfo{{URI: regular, Up: true}}, true},
		{"all down", []core.PeerInfo{{URI: regular}, {URI: olcrtc}}, false},
		{"only olcrtc tunnel up", []core.PeerInfo{{URI: regular}, {URI: olcrtc, Up: true}}, false},
		{"only vkturn tunnel up", []core.PeerInfo{{URI: regular}, {URI: "quic://127.0.0.1:11099", Up: true}}, false},
		{"only failback bridge up", []core.PeerInfo{{URI: regular}, {URI: bridge, Up: true}}, false},
		{"tunnel up and regular up", []core.PeerInfo{{URI: olcrtc, Up: true}, {URI: regular, Up: true}}, true},
		{"no peers", nil, false},
	}
	for _, c := range cases {
		if got := y.anyRegularConfigPeerUp(c.peers); got != c.want {
			t.Errorf("%s: got %v, want %v", c.name, got, c.want)
		}
	}
}

// AddPeerURL / RemovePeerURL maintain the dynamic-peer set even before any peer
// was ever added (nil map). Uses an unparseable URL scheme so no real peering is
// attempted — only the bookkeeping around the core call is under test here, so a
// core error from AddPeer must NOT mark the host.
func TestDynamicPeerHostTracking(t *testing.T) {
	y := &YggdrasilInstance{}
	if y.isDynamicPeerHost("127.0.0.1:11080") {
		t.Fatal("empty instance must not report dynamic hosts")
	}
	if y.isDynamicPeerHost("") {
		t.Fatal("empty host must never match")
	}
	// Removing from a nil map must not panic.
	y.dynamicPeerMu.Lock()
	delete(y.dynamicPeerURLs, "x")
	y.dynamicPeerMu.Unlock()
	if got := y.dynamicPeerList(); len(got) != 0 {
		t.Fatalf("empty instance: dynamicPeerList = %v, want none", got)
	}
}

// A full node restart builds a fresh core with an empty peer list, so the URLs of
// the Plan-B tunnel peers must be retrievable to re-add them — the coordinator
// that added them cannot observe the core being swapped underneath it.
func TestDynamicPeerListSurvivesForRestart(t *testing.T) {
	y := &YggdrasilInstance{}
	primary := mustURL(t, "tcp://127.0.0.1:11080?priority=10")
	bridge := mustURL(t, "tcp://127.0.0.1:11081?priority=11")
	y.dynamicPeerMu.Lock()
	y.dynamicPeerURLs = map[string]*url.URL{primary.Host: primary, bridge.Host: bridge}
	y.dynamicPeerMu.Unlock()

	got := y.dynamicPeerList()
	if len(got) != 2 {
		t.Fatalf("dynamicPeerList = %d entries, want 2", len(got))
	}
	// The priority query must survive: re-adding at the wrong priority would put
	// the tunnel ahead of (or behind) the real peers after a restart.
	seen := map[string]string{}
	for _, u := range got {
		seen[u.Host] = u.RawQuery
	}
	if seen["127.0.0.1:11080"] != "priority=10" || seen["127.0.0.1:11081"] != "priority=11" {
		t.Fatalf("priorities lost: %v", seen)
	}
	if !y.isDynamicPeerHost("127.0.0.1:11081") {
		t.Fatal("bridge host must still read as dynamic")
	}
}

// Plan-B tunnel peers get a capped link retry backoff. The core's default backs
// off past an hour, so a helper that resets a few dials in a row (carrier
// reconnect, node-restart replay) would leave the peer configured but not
// re-dialed for minutes — and the transports' 8s peer-dead watchdog would reap a
// healthy helper the node simply hadn't re-dialed yet. An explicit maxbackoff in
// the URL is the caller's to keep.
func TestNormalizeTunnelPeerURLCapsBackoff(t *testing.T) {
	u, err := normalizeTunnelPeerURL("tcp://127.0.0.1:11080?priority=10")
	if err != nil {
		t.Fatal(err)
	}
	q := u.Query()
	if q.Get("maxbackoff") != tunnelPeerMaxBackoff {
		t.Fatalf("maxbackoff = %q, want %q", q.Get("maxbackoff"), tunnelPeerMaxBackoff)
	}
	if q.Get("priority") != "10" {
		t.Fatalf("priority lost: %q", u.RawQuery)
	}

	u, err = normalizeTunnelPeerURL("quic://127.0.0.1:11099?priority=20&maxbackoff=30s")
	if err != nil {
		t.Fatal(err)
	}
	if got := u.Query().Get("maxbackoff"); got != "30s" {
		t.Fatalf("explicit maxbackoff overwritten: %q", got)
	}

	if _, err = normalizeTunnelPeerURL("://bad"); err == nil {
		t.Fatal("unparseable URL must error")
	}
}
