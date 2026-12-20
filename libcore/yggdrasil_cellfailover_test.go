package libcore

import (
	"net/url"
	"testing"
)

func mustParse(t *testing.T, raw string) *url.URL {
	t.Helper()
	u, err := url.Parse(raw)
	if err != nil {
		t.Fatalf("parse %q: %v", raw, err)
	}
	return u
}

// The promote/demote swap relies on ?priority changes staying within the same
// link identity — the core keys links by the query-stripped URL.
func TestLinkKeyURIStripsQueryOnly(t *testing.T) {
	twin := mustParse(t, "tls://1.2.3.4:443?priority=64&maxbackoff=30s&sni=example.com")
	if got, want := linkKeyURI(twin), "tls://1.2.3.4:443"; got != want {
		t.Errorf("linkKeyURI = %q, want %q", got, want)
	}
	promoted := withPriority(twin, "0")
	if linkKeyURI(promoted) != linkKeyURI(twin) {
		t.Errorf("promotion changed the link identity: %q vs %q",
			linkKeyURI(promoted), linkKeyURI(twin))
	}
}

func TestWithPriorityReplacesAndPreservesOtherParams(t *testing.T) {
	twin := mustParse(t, "wss://peer.example.com:443?maxbackoff=30s&priority=64")
	p := withPriority(twin, "0")
	if got := p.Query().Get("priority"); got != "0" {
		t.Errorf("priority = %q, want 0", got)
	}
	if got := p.Query().Get("maxbackoff"); got != "30s" {
		t.Errorf("maxbackoff lost: %q", got)
	}
	// The original twin URL must stay untouched (it is the rollback value).
	if got := twin.Query().Get("priority"); got != "64" {
		t.Errorf("withPriority mutated its input: priority = %q", got)
	}
}

func TestPrimaryPriorityDefaultsToZero(t *testing.T) {
	if got := primaryPriority(mustParse(t, "tls://peer:443")); got != "0" {
		t.Errorf("default = %q, want 0", got)
	}
	if got := primaryPriority(mustParse(t, "tls://peer:443?priority=10")); got != "10" {
		t.Errorf("explicit = %q, want 10", got)
	}
}
