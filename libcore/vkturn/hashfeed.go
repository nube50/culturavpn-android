package vkturn

import (
	"bytes"
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net"
	neturl "net/url"
	"strings"
	"sync"
	"time"

	fhttp "github.com/bogdanfinn/fhttp"
	tlsclient "github.com/bogdanfinn/tls-client"
	"github.com/bogdanfinn/tls-client/profiles"
)

// hashProvider holds the current VK call-join hashes and refreshes them from a
// VK group wall (the hash directory).
//
// This breaks the failback bootstrap deadlock without depending on any of our
// own IPs: VK-TURN activates exactly when our nodes are unreachable (often
// because they are blocked), so neither the ygg-only /sub nor a direct clearnet
// feed on our VPS can be reached. The hash directory therefore rides the only
// channel the tunnel already assumes is reachable — VK itself. The pool manager
// publishes the current hashes, encrypted with the connection (WRAP) password,
// to a service group's wall; the client reads that wall over the VK API
// (api.vk.ru, a VK IP) through a protected socket and decrypts them. If VK is
// reachable enough to relay the tunnel, it is reachable enough to read the wall.
type hashProvider struct {
	mu        sync.RWMutex
	hashes    []string
	ownerID   string // VK wall owner_id of the directory group (e.g. "-123456789")
	readToken string // VK access/service token to read the wall
	key       []byte // AES-256 key derived from the connection password
	lastFetch int64  // unix seconds of last fetch attempt (debounce)
	client    tlsclient.HttpClient
}

// hashFeedMinPeriod is the minimum interval between directory fetches. Many
// worker groups fail on a dead hash at once; this collapses the stampede to one.
const hashFeedMinPeriod = 30 * time.Second

// wallBlobPrefix tags the encrypted hash payload on the wall so the client can
// pick the right post and ignore anything else.
const wallBlobPrefix = "VKT1:"

func newHashProvider(initial []string, ownerID, readToken, password string) *hashProvider {
	sum := sha256.Sum256([]byte(password))
	client, _ := tlsclient.NewHttpClient(tlsclient.NewNoopLogger(),
		tlsclient.WithTimeoutSeconds(20),
		tlsclient.WithClientProfile(profiles.Chrome_146),
		// Protect the VK API socket from the Android VPN tun.
		tlsclient.WithDialer(net.Dialer{Timeout: 20 * time.Second, Control: protectControl}),
	)
	return &hashProvider{
		hashes:    append([]string(nil), initial...),
		ownerID:   strings.TrimSpace(ownerID),
		readToken: strings.TrimSpace(readToken),
		key:       sum[:],
		client:    client,
	}
}

// configured reports whether a VK hash directory is set up.
func (h *hashProvider) configured() bool {
	h.mu.RLock()
	defer h.mu.RUnlock()
	return h.ownerID != "" && h.readToken != "" && h.client != nil
}

// get returns the hash at index i (mod len). Empty string if no hashes.
func (h *hashProvider) get(i int) string {
	h.mu.RLock()
	defer h.mu.RUnlock()
	if len(h.hashes) == 0 {
		return ""
	}
	return h.hashes[i%len(h.hashes)]
}

func (h *hashProvider) count() int {
	h.mu.RLock()
	defer h.mu.RUnlock()
	return len(h.hashes)
}

// markDead removes a hash VK reported dead (error_code:9000 "Call not found") from
// the working set so it is never handed out again. Shared across worker groups —
// one group's 9000 retires that call for ALL of them, so nobody re-pins to it.
// If this empties the set, the group loop's empty-set path forces a wall refresh
// (refreshNow). Without this, rotatePoolIndex walked the same dead hash back around
// every cycle (and was a no-op outright when the cached pool had shrunk to 1),
// hammering one dead call forever while the live directory sat unread.
func (h *hashProvider) markDead(hash string) {
	if hash == "" {
		return
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	out := h.hashes[:0:0]
	removed := false
	for _, x := range h.hashes {
		if x == hash {
			removed = true
			continue
		}
		out = append(out, x)
	}
	if removed {
		h.hashes = out
		short := hash
		if len(short) > 8 {
			short = short[:8]
		}
		log.Printf("[hashfeed] retired dead hash %s...; %d live in working set", short, len(out))
	}
}

// refresh reads the latest wall post from the VK hash directory, decrypts it
// and swaps in the fresh hashes. Debounced and safe for concurrent callers.
// Returns true only if the hash set actually changed. The read token is never
// logged.
func (h *hashProvider) refresh(ctx context.Context) bool { return h.doRefresh(ctx, false) }

// refreshNow is refresh with the debounce bypassed. Use it when the working set
// has no live call left to try (every cached hash is dead): the 30s debounce is a
// stampede guard for the steady state, but when there is nothing joinable it just
// strands the failback — pulling the live directory immediately is the only way
// forward and there is no stampede to guard (the set is empty).
func (h *hashProvider) refreshNow(ctx context.Context) bool { return h.doRefresh(ctx, true) }

func (h *hashProvider) doRefresh(ctx context.Context, force bool) bool {
	if !h.configured() {
		return false
	}
	h.mu.Lock()
	now := time.Now().Unix()
	if !force && h.lastFetch > 0 && now-h.lastFetch < int64(hashFeedMinPeriod.Seconds()) {
		h.mu.Unlock()
		return false
	}
	h.lastFetch = now
	ownerID, token := h.ownerID, h.readToken
	h.mu.Unlock()

	text, err := h.fetchWallText(ctx, ownerID, token)
	if err != nil {
		log.Printf("[hashfeed] wall read failed: %v", err)
		return false
	}
	plain, err := h.decrypt(text)
	if err != nil {
		log.Printf("[hashfeed] decrypt failed: %v", err)
		return false
	}
	fresh := ParseHashes(plain)
	if len(fresh) == 0 {
		log.Printf("[hashfeed] directory yielded no hashes")
		return false
	}

	h.mu.Lock()
	changed := !sameHashes(h.hashes, fresh)
	h.hashes = fresh
	h.mu.Unlock()
	log.Printf("[hashfeed] fetched %d fresh hashes (changed=%v)", len(fresh), changed)
	return changed
}

// fetchWallText calls wall.get on the directory group and returns the text of
// the most recent post that carries the encrypted hash payload.
func (h *hashProvider) fetchWallText(ctx context.Context, ownerID, token string) (string, error) {
	data := fmt.Sprintf("owner_id=%s&count=5&extended=0&v=5.199&access_token=%s",
		neturl.QueryEscape(ownerID), neturl.QueryEscape(token))
	req, err := fhttp.NewRequestWithContext(ctx, "POST",
		"https://api.vk.ru/method/wall.get", bytes.NewBufferString(data))
	if err != nil {
		return "", err
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	req.Header.Set("Accept", "*/*")
	req.Header.Set("Origin", "https://vk.ru")
	req.Header.Set("Referer", "https://vk.ru/")

	resp, err := h.client.Do(req)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(io.LimitReader(resp.Body, 256*1024))
	if err != nil {
		return "", err
	}

	var parsed struct {
		Response struct {
			Items []struct {
				Text string `json:"text"`
			} `json:"items"`
		} `json:"response"`
		Error *struct {
			Code int    `json:"error_code"`
			Msg  string `json:"error_msg"`
		} `json:"error"`
	}
	if err := json.Unmarshal(body, &parsed); err != nil {
		return "", fmt.Errorf("parse wall.get response: %w", err)
	}
	if parsed.Error != nil {
		return "", fmt.Errorf("vk wall.get error %d: %s", parsed.Error.Code, parsed.Error.Msg)
	}
	for _, it := range parsed.Response.Items {
		t := strings.TrimSpace(it.Text)
		if idx := strings.Index(t, wallBlobPrefix); idx >= 0 {
			return strings.TrimSpace(t[idx+len(wallBlobPrefix):]), nil
		}
	}
	return "", fmt.Errorf("no hash payload found on wall")
}

// decrypt reverses the pool manager's encryption: base64( nonce || AES-256-GCM
// ciphertext ), key = SHA-256(password). Returns the plaintext hash CSV.
func (h *hashProvider) decrypt(b64 string) (string, error) {
	raw, err := base64.StdEncoding.DecodeString(strings.TrimSpace(b64))
	if err != nil {
		return "", fmt.Errorf("base64: %w", err)
	}
	block, err := aes.NewCipher(h.key)
	if err != nil {
		return "", err
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return "", err
	}
	ns := gcm.NonceSize()
	if len(raw) < ns {
		return "", fmt.Errorf("ciphertext too short")
	}
	nonce, ct := raw[:ns], raw[ns:]
	plain, err := gcm.Open(nil, nonce, ct, nil)
	if err != nil {
		return "", fmt.Errorf("gcm open: %w", err)
	}
	return string(plain), nil
}

func sameHashes(a, b []string) bool {
	if len(a) != len(b) {
		return false
	}
	for i := range a {
		if a[i] != b[i] {
			return false
		}
	}
	return true
}

// isDeadHashError reports whether a creds error means the VK call (hash) is gone
// — VK answers calls.getAnonymousToken with error_code:9000 "Call not found" once
// the call is finished/expired. When this fires we refresh hashes from the VK
// directory and retry instead of letting the worker group die.
//
// NOTE (confirmed on device 2026-06-07): error_code:10 is NOT a dead call — it is
// a rejected captcha answer (the automated solver's token failing). 9000 is the
// real dead-call signal. They were previously conflated.
func isDeadHashError(err error) bool {
	if err == nil {
		return false
	}
	s := strings.ToLower(err.Error())
	return strings.Contains(s, "error_code:9000") ||
		strings.Contains(s, "error_code: 9000") ||
		strings.Contains(s, "call not found") ||
		strings.Contains(s, "dead call")
}
