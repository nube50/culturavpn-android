package vkturn

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"math/rand"
	"net"
	neturl "net/url"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	fhttp "github.com/bogdanfinn/fhttp"
	tlsclient "github.com/bogdanfinn/tls-client"
	"github.com/bogdanfinn/tls-client/profiles"
	"github.com/google/uuid"
)

// ─── VK Credential Sets (2 stable app_id with rotating fallback) ───

type VKCredentials struct {
	ClientID     string
	ClientSecret string
}

var vkCredentialsList = []VKCredentials{
	{ClientID: "6287487", ClientSecret: "MuAxFaKDYDOICzGnEOhp"},
	{ClientID: "8202606", ClientSecret: "lMRsTiMCyPnp5vfoldmn"},
}

// Full list of known credentials to match against when setting active client IDs
var knownVKCredentials = map[string]VKCredentials{
	"6287487": {ClientID: "6287487", ClientSecret: "MuAxFaKDYDOICzGnEOhp"},
	"8202606": {ClientID: "8202606", ClientSecret: "lMRsTiMCyPnp5vfoldmn"},
}

func SetActiveClientIds(ids string) {
	if ids == "" {
		return
	}
	var newCreds []VKCredentials
	for _, id := range strings.Split(ids, ",") {
		id = strings.TrimSpace(id)
		if cred, ok := knownVKCredentials[id]; ok {
			newCreds = append(newCreds, cred)
		}
	}
	if len(newCreds) > 0 {
		vkCredentialsList = newCreds
	}
}

func GetActiveClientIdsString() string {
	var ids []string
	for _, cred := range vkCredentialsList {
		ids = append(ids, cred.ClientID)
	}
	return strings.Join(ids, ", ")
}

const vkCredentialAttemptLimit = 4

// ─── Credential Caching ───

type TurnCredentials struct {
	Username    string
	Password    string
	ServerAddrs []string
	ExpiresAt   time.Time
	Link        string
}

type StreamCredentialsCache struct {
	creds         TurnCredentials
	mutex         sync.RWMutex
	errorCount    atomic.Int32
	lastErrorTime atomic.Int64
}

const (
	credentialLifetime = 10 * time.Minute
	cacheSafetyMargin  = 60 * time.Second
	maxCacheErrors     = 3
	errorWindow        = 10 * time.Second
)

var streamsPerCache = 10

func getCacheID(streamID int) int {
	return streamID / streamsPerCache
}

var credentialsStore = struct {
	mu     sync.RWMutex
	caches map[int]*StreamCredentialsCache
}{
	caches: make(map[int]*StreamCredentialsCache),
}

func getStreamCache(streamID int) *StreamCredentialsCache {
	cacheID := getCacheID(streamID)

	credentialsStore.mu.RLock()
	cache, exists := credentialsStore.caches[cacheID]
	credentialsStore.mu.RUnlock()

	if exists {
		return cache
	}

	credentialsStore.mu.Lock()
	defer credentialsStore.mu.Unlock()

	if cache, exists = credentialsStore.caches[cacheID]; exists {
		return cache
	}

	cache = &StreamCredentialsCache{}
	credentialsStore.caches[cacheID] = cache
	return cache
}

func (c *StreamCredentialsCache) invalidate(streamID int) {
	c.mutex.Lock()
	c.creds = TurnCredentials{}
	c.mutex.Unlock()

	c.errorCount.Store(0)
	c.lastErrorTime.Store(0)

	log.Printf("[STREAM %d] [VK Auth] Credentials cache invalidated", streamID)
}

func cloneStringSlice(in []string) []string {
	out := make([]string, len(in))
	copy(out, in)
	return out
}

func isAuthError(err error) bool {
	if err == nil {
		return false
	}
	errStr := err.Error()
	return strings.Contains(errStr, "401") ||
		strings.Contains(errStr, "Unauthorized") ||
		strings.Contains(errStr, "authentication") ||
		strings.Contains(errStr, "invalid credential") ||
		strings.Contains(errStr, "stale nonce")
}

func handleAuthError(streamID int) bool {
	cache := getStreamCache(streamID)
	cacheID := getCacheID(streamID)

	now := time.Now().Unix()

	if now-cache.lastErrorTime.Load() > int64(errorWindow.Seconds()) {
		cache.errorCount.Store(0)
	}

	count := cache.errorCount.Add(1)
	cache.lastErrorTime.Store(now)

	log.Printf("[STREAM %d] Auth error (cache=%d, count=%d/%d)", streamID, cacheID, count, maxCacheErrors)

	if count >= maxCacheErrors {
		log.Printf("[VK Auth] Multiple auth errors detected (%d), invalidating cache %d", count, cacheID)
		cache.invalidate(streamID)
		return true
	}
	return false
}

// ─── Captcha lockout (escalating backoff) ───

var (
	globalCaptchaLockout atomic.Int64 // unix time until which creds fetches short-circuit
	captchaConsecFails   atomic.Int64 // consecutive captcha failures, drives the backoff
	lastWebViewPromptAt  atomic.Int64 // unix time of the last human WebView captcha prompt
	humanCaptchaRejects  atomic.Int64 // consecutive human (WebView) solves VK still rejected
	addressFlagged       atomic.Bool  // VK rejected a human-solved captcha → egress IP/device flagged
)

// AddressFlagged reports whether the egress address is currently believed flagged
// (VK rejected even a human-solved captcha). Surfaced by the tunnel State() so the
// coordinator can paint the V-letter RED and back off re-starting vkturn. Cleared
// by a successful creds fetch or ResetCaptchaLockout (a network change).
func AddressFlagged() bool { return addressFlagged.Load() }

// addressFlaggedThreshold: how many consecutive HUMAN-solved captchas VK must
// reject before we conclude the egress IP/device is flagged (anti-bot) rather
// than the captcha being the gate. A human solving correctly yet being refused
// is near-conclusive; we require 2 to rule out a one-off session race.
const addressFlaggedThreshold = 2

// lastResortFlag gates the HUMAN captcha escalation. The Plan-B coordinator sets
// it false whenever another tunnel (olcrtc/yandex) or a real overlay peer is
// carrying — then vkturn must NOT nag the user with a WebView captcha or a
// flagged-address prompt; it stays down silently and the alternative carries. The
// auto (Go) solver keeps running regardless. Defaults to true so behavior is
// unchanged when the coordinator is absent (old builds / not wired / crashed).
var lastResortFlag atomic.Bool

func init() { lastResortFlag.Store(true) }

// SetLastResort updates whether VK-TURN is currently the only way online. Only the
// HUMAN prompt (WebView / OnAddressFlagged) is gated on this — the auto solver is not.
// Promotion to last-resort (the primary Plan-B leg just died) clears any slow standby
// probe lockout so the failback retries immediately instead of waiting out the gentle
// standby cadence.
func SetLastResort(v bool) {
	was := lastResortFlag.Swap(v)
	if v && !was {
		globalCaptchaLockout.Store(0)
		captchaConsecFails.Store(0)
		log.Printf("[captcha] promoted to last-resort — standby probe pause cleared, retrying now")
	}
}

func isLastResort() bool { return lastResortFlag.Load() }

// ResetCaptchaBackoff clears the lockout + backoff so the NEXT creds fetch retries
// IMMEDIATELY — but deliberately leaves the sticky flagged verdict alone. This is
// the one to call on a network change / re-bootstrap: a fresh IP is worth an
// immediate auto-solver retry, but a FLAPPING network (or the user switching
// operators to escape a block) must NOT re-arm the futile human captcha. VK flags
// whole carrier ranges, so the new IP is usually flagged too; re-detecting that
// from zero costs the user up to 2 more pointless WebView prompts every transition.
// So addressFlagged + its detection counter survive here and are cleared ONLY by a
// real creds SUCCESS (the egress is provably un-flagged) — see fetchTokenChain.
func ResetCaptchaBackoff() {
	globalCaptchaLockout.Store(0)
	captchaConsecFails.Store(0)
	lastWebViewPromptAt.Store(0)
	// addressFlagged + humanCaptchaRejects intentionally NOT reset (sticky).
	log.Printf("[captcha] lockout + backoff reset (network change / re-bootstrap); flagged verdict kept")
}

// ResetCaptchaLockout is the FULL reset: backoff AND the sticky flagged verdict.
// Use only for an explicit "forget everything" (a deliberate user retry). The
// network-change callback must use ResetCaptchaBackoff instead, or a carrier switch
// re-prompts the human (field report 2026-06-12).
func ResetCaptchaLockout() {
	ResetCaptchaBackoff()
	humanCaptchaRejects.Store(0)
	addressFlagged.Store(false)
	log.Printf("[captcha] flagged verdict cleared (full reset)")
}

// webViewPromptCooldown is the minimum gap between human captcha prompts, so a
// dead-call refresh loop (or repeated auto failures) can't spam the user.
const webViewPromptCooldown = 90 // seconds

const (
	captchaAutoWebViewTimeout     = 10 * time.Second
	captchaManualWebViewTimeout   = 60 * time.Second
	captchaSelectedWebViewTimeout = 120 * time.Second

	// Escalating lockout after a failed captcha: doubles per consecutive
	// failure (60s, 2m, 4m, 8m, capped at 15m) with jitter. Repeated failures
	// usually mean VK anti-bot heat on the client_ids/IP; backing off hard lets
	// them cool instead of hammering VK every minute (which deepens the heat).
	captchaLockoutBase = 60 * time.Second
	captchaLockoutCap  = 15 * time.Minute

	// standbyProbeBase is the cadence when an alternative Plan-B leg (olcrtc) is
	// carrying and vkturn is only a warm hot-standby. It auto-solves at this slow,
	// jittered interval — a periodic probe, NOT a tight retry — so it pre-establishes
	// the moment VK lets it through (flag eases / a fresh call) without hammering VK's
	// anonymous-join/captcha endpoints (a burst there only deepens the anti-abuse flag
	// we're already fighting). Far longer than the aggressive last-resort backoff. A
	// promotion to last-resort (primary died) clears this immediately (see SetLastResort).
	standbyProbeBase = 5 * time.Minute
)

// setCaptchaLockout arms an escalating, jittered lockout after a captcha
// failure. The duration doubles with each consecutive failure up to the cap.
func setCaptchaLockout() {
	n := captchaConsecFails.Add(1)
	d := captchaLockoutBase << uint(n-1) // 60s, 120s, 240s, ...
	if d <= 0 || d > captchaLockoutCap {
		d = captchaLockoutCap
	}
	// +/-20% jitter so multiple worker groups don't retry in lockstep.
	d += time.Duration(rand.Int63n(int64(d)/5*2)) - d/5
	globalCaptchaLockout.Store(time.Now().Add(d).Unix())
	log.Printf("[captcha] lockout %s (consecutive failures=%d)", d.Round(time.Second), n)
}

// setStandbyLockout arms the slow standby cadence used when an alternative Plan-B
// leg carries (not last resort). Unlike setCaptchaLockout it does NOT escalate — it's
// a deliberate gentle probe, not an anti-bot cool-down — and it does NOT bump
// captchaConsecFails, so a later genuine last-resort failback starts from a clean
// aggressive backoff rather than a standby-inflated one.
func setStandbyLockout() {
	d := standbyProbeBase
	d += time.Duration(rand.Int63n(int64(d)/5*2)) - d/5 // +/-20% jitter
	globalCaptchaLockout.Store(time.Now().Add(d).Unix())
	log.Printf("[captcha] standby probe — next auto attempt in %s (alternative carrying)", d.Round(time.Second))
}

// clearCaptchaLockout resets the backoff after a successful creds fetch.
func clearCaptchaLockout() {
	captchaConsecFails.Store(0)
	humanCaptchaRejects.Store(0)
	addressFlagged.Store(false)
}

// ─── Random delay ───

func vkDelayRandom(minMs, maxMs int) {
	ms := minMs + rand.Intn(maxMs-minMs+1)
	time.Sleep(time.Duration(ms) * time.Millisecond)
}

// ─── Cached credential fetcher ───

func getVkCredsCached(ctx context.Context, link string, streamID int) (string, string, []string, error) {
	cache := getStreamCache(streamID)
	cacheID := getCacheID(streamID)

	cache.mutex.RLock()
	if cache.creds.Link == link && time.Now().Before(cache.creds.ExpiresAt) && len(cache.creds.ServerAddrs) > 0 {
		expires := time.Until(cache.creds.ExpiresAt)
		u, p := cache.creds.Username, cache.creds.Password
		addr := cache.creds.ServerAddrs[streamID%len(cache.creds.ServerAddrs)]
		addrs := cloneStringSlice(cache.creds.ServerAddrs)
		cache.mutex.RUnlock()
		log.Printf("[STREAM %d] [VK Auth] Using cached credentials (cache=%d, expires in %v, selected=%s, urls=%d)", streamID, cacheID, expires.Truncate(time.Second), addr, len(addrs))
		return u, p, addrs, nil
	}
	cache.mutex.RUnlock()

	cache.mutex.Lock()
	defer cache.mutex.Unlock()

	// Double-check inside lock
	if cache.creds.Link == link && time.Now().Before(cache.creds.ExpiresAt) && len(cache.creds.ServerAddrs) > 0 {
		return cache.creds.Username, cache.creds.Password, cloneStringSlice(cache.creds.ServerAddrs), nil
	}

	user, pass, addrs, err := fetchVkCredsSerialized(ctx, link, streamID)
	if err != nil {
		return "", "", nil, err
	}

	cache.creds = TurnCredentials{
		Username:    user,
		Password:    pass,
		ServerAddrs: addrs,
		ExpiresAt:   time.Now().Add(credentialLifetime - cacheSafetyMargin),
		Link:        link,
	}
	return user, pass, cloneStringSlice(addrs), nil
}

// ─── Serialized (throttled) fetcher ───

var (
	vkRequestMu           sync.Mutex
	globalLastVkFetchTime time.Time
)

func fetchVkCredsSerialized(ctx context.Context, link string, streamID int) (string, string, []string, error) {
	vkRequestMu.Lock()
	defer vkRequestMu.Unlock()

	// Throttle: 3-6 seconds between requests
	minInterval := 3*time.Second + time.Duration(rand.Intn(3000))*time.Millisecond
	elapsed := time.Since(globalLastVkFetchTime)

	if !globalLastVkFetchTime.IsZero() && elapsed < minInterval {
		wait := minInterval - elapsed
		log.Printf("[STREAM %d] [VK Auth] Throttling: waiting %v to prevent rate limit...", streamID, wait.Truncate(time.Millisecond))
		select {
		case <-ctx.Done():
			return "", "", nil, ctx.Err()
		case <-time.After(wait):
		}
	}

	defer func() {
		globalLastVkFetchTime = time.Now()
	}()

	return fetchVkCreds(ctx, link, streamID)
}

// ─── Main credential fetcher (rotates through stable credential sets) ───

func fetchVkCreds(ctx context.Context, link string, streamID int) (string, string, []string, error) {
	if time.Now().Unix() < globalCaptchaLockout.Load() {
		return "", "", nil, fmt.Errorf("CAPTCHA_WAIT_REQUIRED: global lockout active")
	}

	var lastErr error
	jar := tlsclient.NewCookieJar()
	webviewTried := false // prompt the human at most once per fetch

	for attempt := 0; attempt < vkCredentialAttemptLimit; attempt++ {
		creds := vkCredentialsList[attempt%len(vkCredentialsList)]
		log.Printf("[STREAM %d] [VK Auth] Trying credentials: client_id=%s (attempt %d/%d)", streamID, creds.ClientID, attempt+1, vkCredentialAttemptLimit)

		user, pass, addrs, err := getTokenChain(ctx, link, streamID, creds, jar, false)

		// Auto solve rejected by VK: if a WebView fallback is installed, retry once
		// with a human/WebView solve (a fresh chain yields a fresh challenge). The
		// user is prompted only here — i.e. only when the automatic solver failed.
		if errors.Is(err, errCaptchaTokenRejected) {
			now := time.Now().Unix()
			coolOK := now-lastWebViewPromptAt.Load() >= webViewPromptCooldown
			if !webviewTried && hasCaptchaSolver() && coolOK {
				webviewTried = true
				lastWebViewPromptAt.Store(now)
				log.Printf("[STREAM %d] [VK Auth] auto captcha rejected — escalating to WebView", streamID)
				user, pass, addrs, err = getTokenChain(ctx, link, streamID, creds, jar, true)
			} else {
				// No solver, already prompted this fetch, or within the prompt
				// cooldown — back off instead of spamming the user.
				setCaptchaLockout()
				return "", "", nil, fmt.Errorf("FATAL_CAPTCHA: captcha rejected (no WebView fallback)")
			}
		}

		if err == nil {
			log.Printf("[STREAM %d] [VK Auth] Success with client_id=%s", streamID, creds.ClientID)
			clearCaptchaLockout()
			return user, pass, addrs, nil
		}

		lastErr = err
		log.Printf("[STREAM %d] [VK Auth] Failed with client_id=%s: %v", streamID, creds.ClientID, err)

		if strings.Contains(err.Error(), "CAPTCHA_WAIT_REQUIRED") || strings.Contains(err.Error(), "FATAL_CAPTCHA") {
			return "", "", nil, err
		}

		if strings.Contains(err.Error(), "error_code:29") || strings.Contains(err.Error(), "error_code: 29") || strings.Contains(err.Error(), "Rate limit") {
			log.Printf("[STREAM %d] [VK Auth] Rate limit detected, trying next credentials...", streamID)
		}

		if attempt%len(vkCredentialsList) == len(vkCredentialsList)-1 && attempt+1 < vkCredentialAttemptLimit {
			wait := time.Duration(900+rand.Intn(900)) * time.Millisecond
			log.Printf("[STREAM %d] [VK Auth] Both VK credentials failed, retrying stable pair after %v...", streamID, wait)
			select {
			case <-ctx.Done():
				return "", "", nil, ctx.Err()
			case <-time.After(wait):
			}
		}
	}

	return "", "", nil, fmt.Errorf("all VK credentials failed: %w", lastErr)
}

// ─── Token chain: anon_token → getCallPreview → getAnonymousToken → OK session → joinConversation → TURN creds ───

// vkAuthProxyURL, when non-empty, routes the VK-TURN auth/captcha HTTP client
// through the given proxy (e.g. socks5h://[addr]:port). Empty = direct. Used for
// clean-vantage validation; not wired to the public API.
var vkAuthProxyURL string

// errCaptchaTokenRejected signals that the auto (Go) captcha solve produced a
// token VK rejected at getAnonymousToken (code:10 after submit). It is NOT a
// dead hash and NOT yet a hard lockout — the caller may escalate to a human
// WebView solve before giving up.
var errCaptchaTokenRejected = errors.New("captcha token rejected by VK")

func getTokenChain(ctx context.Context, link string, streamID int, creds VKCredentials, jar tlsclient.CookieJar, forceWebView bool) (string, string, []string, error) {
	profile := getRandomProfile()

	opts := []tlsclient.HttpClientOption{
		tlsclient.WithTimeoutSeconds(20),
		tlsclient.WithClientProfile(profiles.Chrome_146),
		tlsclient.WithCookieJar(jar),
		// Protect the VK API sockets from the Android VPN tun.
		tlsclient.WithDialer(net.Dialer{Timeout: 20 * time.Second, Control: protectControl}),
	}
	// Optional egress override (off by default; used to route VK-TURN auth
	// through a chosen exit, e.g. for clean-vantage validation).
	if vkAuthProxyURL != "" {
		opts = append(opts, tlsclient.WithProxyUrl(vkAuthProxyURL))
	}
	client, err := tlsclient.NewHttpClient(tlsclient.NewNoopLogger(), opts...)
	if err != nil {
		return "", "", nil, fmt.Errorf("failed to initialize tls_client: %w", err)
	}

	name := generateName()
	escapedName := neturl.QueryEscape(name)

	log.Printf("[STREAM %d] [VK Auth] Identity - Name: %s | UA: %s", streamID, name, profile.UserAgent)

	doRequest := func(data string, url string) (resp map[string]interface{}, err error) {
		parsedURL, err := neturl.Parse(url)
		if err != nil {
			return nil, fmt.Errorf("parse request URL: %w", err)
		}
		domain := parsedURL.Hostname()

		req, err := fhttp.NewRequestWithContext(ctx, "POST", url, bytes.NewBuffer([]byte(data)))
		if err != nil {
			return nil, err
		}

		req.Host = domain
		applyBrowserProfileFhttp(req, profile)
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		req.Header.Set("Accept", "*/*")
		req.Header.Set("Origin", "https://vk.ru")
		req.Header.Set("Referer", "https://vk.ru/")
		req.Header.Set("Sec-Fetch-Site", "same-site")
		req.Header.Set("Sec-Fetch-Mode", "cors")
		req.Header.Set("Sec-Fetch-Dest", "empty")
		req.Header.Set("Priority", "u=1, i")

		httpResp, err := client.Do(req)
		if err != nil {
			return nil, err
		}
		defer func() {
			if closeErr := httpResp.Body.Close(); closeErr != nil {
				log.Printf("close response body: %s", closeErr)
			}
		}()

		body, err := io.ReadAll(httpResp.Body)
		if err != nil {
			return nil, err
		}

		err = json.Unmarshal(body, &resp)
		if err != nil {
			return nil, err
		}
		return resp, nil
	}

	// Step 1: get_anonym_token
	data := fmt.Sprintf("client_id=%s&token_type=messages&client_secret=%s&version=1&app_id=%s", creds.ClientID, creds.ClientSecret, creds.ClientID)
	resp, err := doRequest(data, "https://login.vk.ru/?act=get_anonym_token")
	if err != nil {
		return "", "", nil, err
	}
	dataMap, ok := resp["data"].(map[string]interface{})
	if !ok {
		return "", "", nil, fmt.Errorf("unexpected anon token response: %v", resp)
	}
	token1, ok := dataMap["access_token"].(string)
	if !ok {
		return "", "", nil, fmt.Errorf("missing access_token in response: %v", resp)
	}

	vkDelayRandom(100, 150)

	// Step 2: getCallPreview (mimics real VK client behavior)
	data = fmt.Sprintf("vk_join_link=https://vk.com/call/join/%s&fields=photo_200&access_token=%s", link, token1)
	_, err = doRequest(data, "https://api.vk.ru/method/calls.getCallPreview?v=5.275&client_id="+creds.ClientID)
	if err != nil {
		log.Printf("[STREAM %d] [VK Auth] Warning: getCallPreview failed: %v", streamID, err)
	}

	vkDelayRandom(200, 400)

	// Step 3: getAnonymousToken (with captcha handling)
	data = fmt.Sprintf("vk_join_link=https://vk.com/call/join/%s&name=%s&access_token=%s", link, escapedName, token1)
	urlAddr := fmt.Sprintf("https://api.vk.ru/method/calls.getAnonymousToken?v=5.275&client_id=%s", creds.ClientID)

	var token2 string
	var savedProfile *SavedProfile
	savedProfile, _ = LoadProfileFromDisk()

	// Tracks whether we've already submitted a solved captcha this chain. VK
	// returns the same error_code:10 for a dead call AND for a rejected captcha
	// answer; the only way to tell them apart is whether we got it before or
	// after submitting a captcha token.
	captchaSubmitted := false

	for attempt := 0; ; attempt++ {
		resp, err = doRequest(data, urlAddr)
		if err != nil {
			return "", "", nil, err
		}

		if errObj, hasErr := resp["error"].(map[string]interface{}); hasErr {
			captchaErr := parseVkCaptchaError(errObj)
			if captchaErr != nil && captchaErr.RedirectURI != "" && captchaErr.SessionToken != "" {
				if attempt >= 3 {
					log.Printf("[STREAM %d] [Captcha] Max attempts reached", streamID)
					setCaptchaLockout()
					return "", "", nil, fmt.Errorf("CAPTCHA_WAIT_REQUIRED")
				}

				successToken, solveErr := solveCaptchaBySelectedMode(ctx, streamID, attempt+1, captchaErr, client, profile, savedProfile, forceWebView)
				if solveErr != nil {
					log.Printf("[STREAM %d] [Captcha] Solve failed: %v", streamID, solveErr)
					setCaptchaLockout()
					return "", "", nil, fmt.Errorf("CAPTCHA_WAIT_REQUIRED")
				}

				captchaAttempt := captchaErr.CaptchaAttempt
				if captchaAttempt == "0" || captchaAttempt == "" {
					captchaAttempt = "1"
				}

				data = fmt.Sprintf("vk_join_link=https://vk.com/call/join/%s&name=%s&captcha_key=&captcha_sid=%s&is_sound_captcha=0&success_token=%s&captcha_ts=%s&captcha_attempt=%s&access_token=%s",
					link, escapedName, captchaErr.CaptchaSid, neturl.QueryEscape(successToken), captchaErr.CaptchaTs, captchaAttempt, token1)
				captchaSubmitted = true
				continue
			}
			if captchaSubmitted {
				// Distinguish the two post-submit failures (confirmed on device):
				//   error_code:9000 "Call not found" = the captcha was ACCEPTED but
				//     the VK call itself is dead → dead hash → refresh to a live one
				//     (NOT a captcha problem, NOT a lockout).
				//   error_code:10 = the captcha answer was rejected (stale auto
				//     solver) → escalate to a human/WebView solve, else lock out.
				errStr := fmt.Sprintf("%v", errObj)
				if strings.Contains(errStr, "9000") ||
					strings.Contains(strings.ToLower(errStr), "call not found") {
					log.Printf("[STREAM %d] [Captcha] token accepted but call is dead (9000); refreshing hash", streamID)
					return "", "", nil, fmt.Errorf("dead call (error_code:9000): %v", errObj)
				}
				if !forceWebView && hasCaptchaSolver() {
					if !isLastResort() || addressFlagged.Load() {
						// Don't escalate to the human WebView when either:
						//  - an alternative Plan-B tunnel (olcrtc/yandex) carries
						//    (not last resort), or
						//  - the egress is already known-flagged: VK rejects ANY
						//    answer while the IP/device is flagged, so a human solve
						//    is futile (we proved this with addressFlaggedThreshold
						//    human rejections). Solving harder never beats a flagged IP.
						// Back off quietly; the auto solver + lockout backoff self-heal
						// once the transient flag eases or the egress IP rotates (a
						// network change clears addressFlagged via ResetCaptchaLockout).
						reason := "not last resort"
						if addressFlagged.Load() {
							reason = "egress flagged — human solve futile"
						}
						log.Printf("[STREAM %d] [Captcha] auto solve rejected; %s — staying down silently", streamID, reason)
						if !isLastResort() {
							// Primary (olcrtc) carries — vkturn is a warm standby. Probe
							// slowly so we don't hammer VK while another leg is online; a
							// promotion to last-resort clears this pause for instant failover.
							setStandbyLockout()
						} else {
							// Last resort but the egress is flagged — keep the aggressive
							// escalating backoff (the user is offline; still no human nag,
							// but retry harder than a gentle standby).
							setCaptchaLockout()
						}
						return "", "", nil, fmt.Errorf("CAPTCHA_DEFERRED: %s", reason)
					}
					// Auto (Go) solve was rejected, but a WebView solver is
					// installed — let the caller escalate to a human/WebView solve
					// (a fresh chain yields a fresh captcha challenge). Don't lock
					// out yet; that happens only if the WebView solve also fails.
					log.Printf("[STREAM %d] [Captcha] auto solve rejected; escalating to WebView", streamID)
					return "", "", nil, errCaptchaTokenRejected
				}
				if forceWebView {
					// A HUMAN solved the captcha in the WebView and VK STILL
					// rejected the token. The gate is no longer the captcha — it's
					// the egress IP / device reputation (VK anti-bot). Another
					// captcha won't help. After a couple of consecutive human
					// rejections, tell the UI to advise an address rotation.
					n := humanCaptchaRejects.Add(1)
					log.Printf("[STREAM %d] [Captcha] human WebView solve rejected by VK (%d/%d) — egress likely flagged", streamID, n, addressFlaggedThreshold)
					if n >= addressFlaggedThreshold {
						humanCaptchaRejects.Store(0)
						addressFlagged.Store(true)
						// Only surface the "rotate your IP" prompt when vkturn is the
						// last way online; if an alternative carries, flag silently
						// (the coordinator still reads VK_ADDRESS_FLAGGED via State()).
						if isLastResort() {
							if s := captchaSolver; s != nil {
								s.OnAddressFlagged()
							}
						}
						setCaptchaLockout()
						return "", "", nil, fmt.Errorf("VK_ADDRESS_FLAGGED: VK rejected a human-solved captcha; egress address likely flagged")
					}
					setCaptchaLockout()
					return "", "", nil, fmt.Errorf("FATAL_CAPTCHA: captcha answer rejected after a human solve")
				}
				log.Printf("[STREAM %d] [Captcha] VK rejected the answer after submit (no WebView fallback); arming lockout: %v", streamID, errObj)
				setCaptchaLockout()
				return "", "", nil, fmt.Errorf("FATAL_CAPTCHA: captcha answer rejected after submit")
			}
			return "", "", nil, fmt.Errorf("VK API error: %v", errObj)
		}

		respMap, okLoop := resp["response"].(map[string]interface{})
		if !okLoop {
			return "", "", nil, fmt.Errorf("unexpected getAnonymousToken response: %v", resp)
		}
		token2, okLoop = respMap["token"].(string)
		if !okLoop {
			return "", "", nil, fmt.Errorf("missing token in response: %v", resp)
		}
		break
	}

	vkDelayRandom(100, 150)

	// Step 4: OK.ru anonymLogin
	sessionData := fmt.Sprintf(`{"version":2,"device_id":"%s","client_version":1.1,"client_type":"SDK_JS"}`, uuid.New())
	data = fmt.Sprintf("session_data=%s&method=auth.anonymLogin&format=JSON&application_key=CGMMEJLGDIHBABABA", neturl.QueryEscape(sessionData))
	resp, err = doRequest(data, "https://calls.okcdn.ru/fb.do")
	if err != nil {
		return "", "", nil, err
	}
	token3, ok := resp["session_key"].(string)
	if !ok {
		return "", "", nil, fmt.Errorf("missing session_key in response: %v", resp)
	}

	vkDelayRandom(100, 150)

	// Step 5: joinConversationByLink → TURN creds
	data = fmt.Sprintf("joinLink=%s&isVideo=false&protocolVersion=5&capabilities=2F7F&anonymToken=%s&method=vchat.joinConversationByLink&format=JSON&application_key=CGMMEJLGDIHBABABA&session_key=%s", link, token2, token3)
	resp, err = doRequest(data, "https://calls.okcdn.ru/fb.do")
	if err != nil {
		return "", "", nil, err
	}

	tsRaw, ok := resp["turn_server"].(map[string]interface{})
	if !ok {
		return "", "", nil, fmt.Errorf("missing turn_server in response: %v", resp)
	}
	user, ok := tsRaw["username"].(string)
	if !ok {
		return "", "", nil, fmt.Errorf("missing username in turn_server")
	}
	pass, ok := tsRaw["credential"].(string)
	if !ok {
		return "", "", nil, fmt.Errorf("missing credential in turn_server")
	}
	urlsRaw, ok := tsRaw["urls"].([]interface{})
	if !ok || len(urlsRaw) == 0 {
		return "", "", nil, fmt.Errorf("missing or empty urls in turn_server")
	}

	log.Printf("[STREAM %d] [VK Auth] TURN urls (%d total):", streamID, len(urlsRaw))
	for i, u := range urlsRaw {
		log.Printf("[STREAM %d] [VK Auth]   [%d] %v", streamID, i, u)
	}

	var addresses []string
	for _, u := range urlsRaw {
		urlStr, ok := u.(string)
		if !ok {
			continue
		}
		clean := strings.Split(urlStr, "?")[0]
		address := strings.TrimPrefix(strings.TrimPrefix(clean, "turn:"), "turns:")
		addresses = append(addresses, address)
	}

	if len(addresses) == 0 {
		return "", "", nil, fmt.Errorf("no valid TURN addresses found")
	}

	return user, pass, addresses, nil
}

// solveCaptchaBySelectedMode produces a captcha success_token. The contract the
// user asked for: let the automatic (Go) solver try first, and ONLY if it fails
// fall back to the user solving the captcha by hand in a WebView. The offscreen
// "auto WebView" detour was removed — it can't solve sliders and just burned
// ~20s timing out before the user was ever asked; the Go solver already handles
// both checkbox and slider headlessly, so user-solve is the right fallback.
func solveCaptchaBySelectedMode(
	ctx context.Context,
	streamID int,
	attempt int,
	captchaErr *VkCaptchaError,
	client tlsclient.HttpClient,
	profile Profile,
	savedProfile *SavedProfile,
	forceWebView bool,
) (string, error) {
	if forceWebView {
		// Escalation pass: the auto solver already failed/was-rejected this fetch
		// (caller checked the prompt cooldown), so go straight to the user.
		log.Printf("[STREAM %d] [captcha] forced user solve (attempt %d)", streamID, attempt)
		return requestWebViewCaptcha(streamID, captchaErr, "manual", captchaManualWebViewTimeout)
	}
	if getCaptchaMode() == "wv" {
		// User explicitly chose to always solve captchas themselves.
		log.Printf("[STREAM %d] [captcha] WV: user-solve mode from settings (attempt %d)", streamID, attempt)
		return requestWebViewCaptcha(streamID, captchaErr, "selected", captchaSelectedWebViewTimeout)
	}

	// Default (AUTO) and RJS ("prefer Go") both: automatic solver first.
	log.Printf("[STREAM %d] [captcha] AUTO: solving with Go v2 (attempt %d)", streamID, attempt)
	token, solveErr := solveVkCaptchaV2Attempts(ctx, captchaErr, client, profile, savedProfile, 2)
	if solveErr == nil {
		log.Printf("[STREAM %d] [captcha] AUTO: Go v2 solved the captcha", streamID)
		return token, nil
	}
	if ctx.Err() != nil {
		return "", solveErr
	}
	log.Printf("[STREAM %d] [captcha] AUTO: Go v2 failed (%v) -- falling back to user captcha", streamID, solveErr)

	// User fallback after the solver failed.
	if utok, ok := tryUserCaptcha(streamID, captchaErr); ok {
		log.Printf("[STREAM %d] [captcha] AUTO: user solved the captcha", streamID)
		return utok, nil
	}
	return "", fmt.Errorf("Go v2 captcha failed and user fallback unavailable: %w", solveErr)
}

// tryUserCaptcha prompts the human to solve the captcha in a full-screen WebView,
// respecting the prompt cooldown so a retry/rotation loop can't spam the user.
// Returns ("", false) when no solver is installed (e.g. headless), when we're
// inside the cooldown window, or when the user solve fails/times out — in every
// such case the caller gives up this attempt (and the group rotates / locks out).
func tryUserCaptcha(streamID int, captchaErr *VkCaptchaError) (string, bool) {
	if !hasCaptchaSolver() {
		return "", false
	}
	now := time.Now().Unix()
	if now-lastWebViewPromptAt.Load() < webViewPromptCooldown {
		log.Printf("[STREAM %d] [captcha] user fallback skipped (within %ds prompt cooldown)", streamID, webViewPromptCooldown)
		return "", false
	}
	lastWebViewPromptAt.Store(now)
	token, err := requestWebViewCaptcha(streamID, captchaErr, "manual", captchaManualWebViewTimeout)
	if err != nil {
		log.Printf("[STREAM %d] [captcha] user fallback failed: %v", streamID, err)
		return "", false
	}
	return token, true
}

// requestWebViewCaptcha delegates the VK Smart Captcha WebView fallback to the
// Kotlin-side CaptchaSolver (installed via SetCaptchaSolver). If no solver is
// installed it returns an error and the caller falls back to the Go solver chain.
func requestWebViewCaptcha(streamID int, captchaErr *VkCaptchaError, mode string, timeout time.Duration) (string, error) {
	if captchaErr == nil || captchaErr.RedirectURI == "" || captchaErr.SessionToken == "" {
		return "", fmt.Errorf("webview captcha data is incomplete")
	}
	solver := captchaSolver
	if solver == nil {
		return "", fmt.Errorf("webview captcha unavailable: no solver installed")
	}
	mode = strings.ToLower(strings.TrimSpace(mode))
	if mode != "manual" && mode != "selected" {
		mode = "auto"
	}

	result := strings.TrimSpace(solver.Solve(mode, captchaErr.RedirectURI, captchaErr.SessionToken))
	if result == "" {
		return "", fmt.Errorf("webview captcha returned empty result")
	}
	lowerResult := strings.ToLower(result)
	if lowerResult == "error:timeout" {
		return "", fmt.Errorf("webview captcha timed out")
	}
	if strings.HasPrefix(lowerResult, "error:") {
		return "", fmt.Errorf("webview captcha failed: %s", result)
	}
	log.Printf("[STREAM %d] [captcha] WBV: %s solve succeeded", streamID, mode)
	return result, nil
}

func isWebViewCaptchaTimeout(err error) bool {
	return err != nil && strings.Contains(strings.ToLower(err.Error()), "timed out")
}

// ─── GetCreds returns TURN credentials for a given stream ───

func GetCreds(ctx context.Context, link string, streamID int) (string, string, []string, error) {
	return getVkCredsCached(ctx, link, streamID)
}

// ─── DNS dialer setup ───

func setupGlobalResolver() {
	dialer := &net.Dialer{
		Timeout:   3 * time.Second,
		KeepAlive: 30 * time.Second,
		Control:   protectControl, // bypass VPN tun for DNS too
	}
	yandexDNSServers := []string{"77.88.8.8:53", "77.88.8.1:53"}

	net.DefaultResolver = &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, network, address string) (net.Conn, error) {
			var lastErr error
			for _, dns := range yandexDNSServers {
				conn, err := dialer.DialContext(ctx, "udp", dns)
				if err == nil {
					return conn, nil
				}
				lastErr = err
				conn, err = dialer.DialContext(ctx, "tcp", dns)
				if err == nil {
					return conn, nil
				}
				lastErr = err
			}

			address = strings.TrimSpace(address)
			if address != "" && !isYandexDNSAddress(address) {
				conn, err := dialer.DialContext(ctx, network, address)
				if err == nil {
					return conn, nil
				}
				lastErr = err
			}
			return nil, lastErr
		},
	}
}

func isYandexDNSAddress(address string) bool {
	host, _, err := net.SplitHostPort(address)
	if err != nil {
		host = address
	}
	host = strings.Trim(host, "[]")
	return host == "77.88.8.8" || host == "77.88.8.1"
}
