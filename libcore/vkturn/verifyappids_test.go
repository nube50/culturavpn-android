package vkturn

import (
	"context"
	"os"
	"testing"
	"time"
)

func TestVerifyNewAppIds(t *testing.T) {
	if os.Getenv("VERIFY_APPIDS") == "" {
		t.Skip("set VERIFY_APPIDS=1")
	}
	hash := os.Getenv("HASH")
	if hash == "" {
		t.Fatal("set HASH=<live call hash>")
	}
	vkAuthProxyURL = os.Getenv("VK_PROXY") // clean-vantage egress
	defer func() { vkAuthProxyURL = "" }()
	t.Logf("egress proxy=%q", vkAuthProxyURL)
	candidates := []struct{ name string; c VKCredentials }{
		{"CONTROL-6287487", VKCredentials{ClientID: "6287487", ClientSecret: "MuAxFaKDYDOICzGnEOhp"}},
		{"VKMe-6146827", VKCredentials{ClientID: "6146827", ClientSecret: "qVxWRF1CwHERuIDRzyuc"}},
		{"VKAndroid-2274003", VKCredentials{ClientID: "2274003", ClientSecret: "hHbZxrka2uZ6jB1inYsH"}},
		{"VKiPhone-3140623", VKCredentials{ClientID: "3140623", ClientSecret: "VeWdmVclDCtn6ihuP1nt"}},
	}
	saved := vkCredentialsList
	defer func() { vkCredentialsList = saved }()
	for i, cand := range candidates {
		vkCredentialsList = []VKCredentials{cand.c}
		clearCaptchaLockout()
		globalCaptchaLockout.Store(0) // reset the lockout timestamp gate between candidates
		ctx, cancel := context.WithTimeout(context.Background(), 110*time.Second)
		u, _, addrs, err := GetCreds(ctx, hash, i*100)
		cancel()
		if err != nil {
			t.Logf(">>> %s (%s) FAIL: %v", cand.name, cand.c.ClientID, err)
		} else {
			t.Logf(">>> %s (%s) PASS user=%s addrs=%v", cand.name, cand.c.ClientID, u, addrs)
		}
		time.Sleep(8 * time.Second)
	}
}
