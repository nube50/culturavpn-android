package vkturn

import (
	"context"
	"os"
	"strings"
	"testing"
	"time"
)

// TestPoolDeadCount measures, per pool hash, whether getAnonymousToken (full
// solve+join) yields a live join or 9000 "Call not found" (dead). Run via a clean
// proxy so the auto captcha solver isn't IP-locked.
func TestPoolDeadCount(t *testing.T) {
	if os.Getenv("POOLMEASURE") == "" {
		t.Skip("set POOLMEASURE=1")
	}
	vkAuthProxyURL = os.Getenv("VK_PROXY")
	defer func() { vkAuthProxyURL = "" }()
	saved := vkCredentialsList
	defer func() { vkCredentialsList = saved }()
	vkCredentialsList = []VKCredentials{{ClientID: "6287487", ClientSecret: "MuAxFaKDYDOICzGnEOhp"}}
	alive, dead, other := 0, 0, 0
	for i, h := range strings.Split(os.Getenv("HASHES"), ",") {
		h = strings.TrimSpace(h)
		if h == "" {
			continue
		}
		clearCaptchaLockout()
		globalCaptchaLockout.Store(0)
		ctx, cancel := context.WithTimeout(context.Background(), 120*time.Second)
		_, _, addrs, err := GetCreds(ctx, h, i*100)
		cancel()
		cls := ""
		switch {
		case err == nil:
			cls = "ALIVE"
			alive++
		case strings.Contains(err.Error(), "9000") || strings.Contains(strings.ToLower(err.Error()), "call not found"):
			cls = "DEAD(9000)"
			dead++
		default:
			cls = "OTHER: " + err.Error()
			other++
		}
		t.Logf(">>> [%d] %s... %s addrs=%v", i, h[:10], cls, addrs)
		time.Sleep(6 * time.Second)
	}
	t.Logf("=== SUMMARY: alive=%d dead=%d other=%d ===", alive, dead, other)
}

// TestMarkDeadRetiresHashAndRotates verifies the dead-call rotation fix: a hash
// VK reports dead (9000) is removed from the working set (not just skipped by
// index), so it is never re-selected — even when the cached pool had shrunk so
// rotatePoolIndex was a no-op. Pure in-memory, no network.
func TestMarkDeadRetiresHashAndRotates(t *testing.T) {
	hp := &hashProvider{hashes: []string{"deadHASH1", "liveHASH2", "liveHASH3"}}

	// markDead drops the dead one; the rest stay, order preserved.
	hp.markDead("deadHASH1")
	if hp.count() != 2 {
		t.Fatalf("count after markDead = %d, want 2", hp.count())
	}
	for i := 0; i < hp.count(); i++ {
		if hp.get(i) == "deadHASH1" {
			t.Fatalf("dead hash still handed out at slot %d", i)
		}
	}

	// The single-hash case rotatePoolIndex can't escape: retiring the dead hash
	// empties the set, so get() returns "" and the group loop force-refreshes
	// instead of looping on the dead call forever.
	hp1 := &hashProvider{hashes: []string{"onlyDEAD"}}
	if got := rotatePoolIndex(0, hp1); got != 0 {
		t.Fatalf("rotatePoolIndex on size-1 = %d, want 0 (no-op — this is why markDead is needed)", got)
	}
	hp1.markDead("onlyDEAD")
	if hp1.count() != 0 {
		t.Fatalf("count after retiring the only hash = %d, want 0", hp1.count())
	}
	if hp1.get(0) != "" {
		t.Fatalf("get on empty set = %q, want empty (triggers force-refresh)", hp1.get(0))
	}

	// markDead on an absent / empty hash is a no-op (no panic, no removal).
	hp.markDead("notpresent")
	hp.markDead("")
	if hp.count() != 2 {
		t.Fatalf("count after no-op markDead = %d, want 2", hp.count())
	}
}
