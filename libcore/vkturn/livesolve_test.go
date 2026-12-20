package vkturn

import (
	"context"
	"os"
	"testing"
	"time"
)

func TestLiveSolve(t *testing.T) {
	if os.Getenv("LIVE") == "" {
		t.Skip("set LIVE=1 to run live VK solve")
	}
	hash := os.Getenv("HASH")
	if hash == "" {
		t.Fatal("set HASH=<live call hash>")
	}
	vkAuthProxyURL = os.Getenv("VK_PROXY") // optional clean-vantage egress
	defer func() { vkAuthProxyURL = "" }()
	t.Logf("egress proxy=%q", vkAuthProxyURL)
	ctx, cancel := context.WithTimeout(context.Background(), 100*time.Second)
	defer cancel()
	u, p, addrs, err := GetCreds(ctx, hash, 0)
	t.Logf("RESULT err=%v user=%q passLen=%d addrs=%v", err, u, len(p), addrs)
	if err != nil {
		t.Fatalf("SOLVE FAILED: %v", err)
	}
	t.Logf("SOLVE SUCCESS — captcha solved + getAnonymousToken OK from clean vantage")
}
