package vkturn

import (
	"context"
	"log"
	"math/rand"
	"net"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const (
	workersPerGroup  = 9
	defaultCycleSecs = 36000
	// credRetryDelay is the backoff between creds-acquisition attempts when a
	// group can't get TURN creds (dead hash, transient VK error). Keeps the
	// failback group alive and retrying instead of dying.
	credRetryDelay = 12 * time.Second
)

// rotatePoolIndex advances to the next pool slot, wrapping around. With more than
// one call in the pool this moves the group off a failing call onto the next; a
// single-call pool stays put (nothing else to try).
func rotatePoolIndex(i int, hp *hashProvider) int {
	n := hp.count()
	if n <= 1 {
		return i
	}
	return (i + 1) % n
}

// isCaptchaWaitError reports whether a creds failure was a captcha the client
// couldn't pass (auto solver + user fallback exhausted, or a live global lockout)
// — as opposed to a dead call (handled by isDeadHashError) or a transient
// VK/network error. Such a call is worth rotating away from.
func isCaptchaWaitError(err error) bool {
	if err == nil {
		return false
	}
	s := err.Error()
	return strings.Contains(s, "CAPTCHA_WAIT_REQUIRED") || strings.Contains(s, "FATAL_CAPTCHA")
}

// WorkerGroup runs workersPerGroup workers sharing one set of TURN creds. There
// is no rotation; it runs until the workers die.
func WorkerGroup(
	ctx context.Context,
	groupID int,
	hashIndex int,
	tp *TurnParams,
	hp *hashProvider,
	peer *net.UDPAddr,
	d *Dispatcher,
	localPort string,
	getConfig bool,
	configCh chan<- string,
	workerIDs []int,
	pauseFlag *int32,
	deviceID, password string,
	stats *Stats,
	waitReady <-chan struct{},
	signalReady chan<- struct{},
) {
	// Cascading start: wait for our turn.
	if waitReady != nil {
		log.Printf("[group #%d] waiting for the previous group's signal...", groupID)
		select {
		case <-waitReady:
		case <-ctx.Done():
			return
		}
	}

	var configSent int32
	if !getConfig {
		configSent = 1
	}

	// Doze-mode pause.
	for atomic.LoadInt32(pauseFlag) != 0 {
		if ctx.Err() != nil {
			return
		}
		time.Sleep(1 * time.Second)
	}

	credStreamID := groupID * 100

	// Acquire creds with retry. A dead hash (call expired/finished -> VK
	// error_code:10) triggers a VK hash-directory refresh; we then retry with a
	// fresh hash instead of killing the group (which would leave the failback
	// tunnel permanently down -- the original 4 AM failure mode).
	var hash string
	var creds *Credentials
	credAttempt := 0
	// curIndex is the live pool slot this group is currently trying. It starts at
	// the group's assigned hashIndex but ROTATES on failure: a single group must
	// not stay pinned to one call. If one call is dead (9000) or serves a captcha
	// the solver can't pass, staying put strands the whole failback while other
	// joinable pool calls sit unused. Rotating walks the group across the pool
	// until it finds a call it can join. (Measured 2026-06-07: the pool held 5
	// live calls while the client hammered one bad slot 64× and never connected.)
	curIndex := hashIndex
	// Proactive wall refresh before the first attempt. On (re)start the pool comes
	// from the cached profile, which under a block is usually stale (its calls have
	// since died). Pulling the live wall directory now skips the otherwise-mandatory
	// "fail on a dead cached hash → then refresh" cycle on every restart. Debounced
	// + safe when not configured (no-op).
	hp.refresh(ctx)
	for {
		if ctx.Err() != nil {
			return
		}
		hash = hp.get(curIndex)
		if hash == "" {
			// No live call left in the working set (all retired as dead, or the
			// cached profile was empty). Force a directory pull bypassing the
			// debounce — there is nothing joinable to wait on.
			if !hp.refreshNow(ctx) {
				select {
				case <-time.After(credRetryDelay):
				case <-ctx.Done():
					return
				}
			}
			continue
		}
		shortHash := hash
		if len(shortHash) > 8 {
			shortHash = shortHash[:8]
		}
		log.Printf("[group #%d] requesting creds (slot %d, hash: %s...)", groupID, curIndex, shortHash)

		user, pass, turnURLs, err := GetCreds(ctx, hash, credStreamID)
		if err == nil {
			creds = &Credentials{User: user, Pass: pass, TurnURLs: turnURLs, CacheStreamID: credStreamID}
			break
		}

		credAttempt++
		log.Printf("[group #%d] creds error (attempt %d): %v", groupID, credAttempt, err)
		getStreamCache(credStreamID).invalidate(credStreamID)

		if isDeadHashError(err) {
			// This call is dead (9000 "Call not found"). RETIRE it from the working
			// set so neither this group nor any other re-pins to it, then pull a
			// fresh directory and rotate to the next slot. Dropping the hash (not
			// just advancing the index) is what stops the dead-call loop: rotation
			// alone re-selected the same dead hash every lap, and was a no-op when
			// the cached pool had shrunk to 1. No backoff — a dead call carries no
			// anti-bot heat. If the set is now empty, the top-of-loop empty path
			// force-refreshes the directory.
			hp.markDead(hash)
			hp.refresh(ctx)
			curIndex = rotatePoolIndex(curIndex, hp)
			log.Printf("[group #%d] dead hash retired -- rotating to pool slot %d, retrying", groupID, curIndex)
			continue
		}

		if isCaptchaWaitError(err) {
			// Couldn't pass the captcha for this call (auto solver + user fallback
			// exhausted, or inside the global lockout). Refresh the wall too: a
			// stale cached call also fails here (code:10 "Internal server error",
			// not 9000), so refreshing pulls live calls instead of leaving us to
			// rotate through dead ones until we happen to hit a 9000. Then rotate so
			// that when the lockout clears we attempt a DIFFERENT call.
			hp.refresh(ctx)
			curIndex = rotatePoolIndex(curIndex, hp)
			log.Printf("[group #%d] captcha failure -- rotating to pool slot %d", groupID, curIndex)
		}
		select {
		case <-time.After(credRetryDelay):
		case <-ctx.Done():
			return
		}
	}

	log.Printf("[group #%d] creds OK, TURN: %v, %d workers", groupID, creds.TurnURLs, len(workerIDs))

	var configRequestInFlight int32
	var wg sync.WaitGroup
	var credsMu sync.RWMutex
	var refreshMu sync.Mutex
	var lastCredRefresh atomic.Int64

	refreshCreds := func(reason string) bool {
		refreshMu.Lock()
		defer refreshMu.Unlock()

		now := time.Now().Unix()
		last := lastCredRefresh.Load()
		if last > 0 && now-last < 15 {
			log.Printf("[TURN] creds were refreshed %d s ago, waiting for the next retry (%s)", now-last, reason)
			return true
		}

		getStreamCache(credStreamID).invalidate(credStreamID)
		u, p, urls, refreshErr := GetCreds(ctx, hash, credStreamID)
		if refreshErr != nil {
			log.Printf("[TURN] failed to refresh creds after %s: %v", reason, refreshErr)
			return false
		}

		credsMu.Lock()
		creds = &Credentials{User: u, Pass: p, TurnURLs: urls, CacheStreamID: credStreamID}
		credsMu.Unlock()
		lastCredRefresh.Store(time.Now().Unix())
		log.Printf("[TURN] creds refreshed after %s, TURN urls=%d", reason, len(urls))
		return true
	}

	// Signal the next group that we started successfully (creds obtained + 2s lead).
	if signalReady != nil {
		go func() {
			time.Sleep(2000 * time.Millisecond)
			close(signalReady)
			log.Printf("[group #%d] started successfully, handing off to the next group...", groupID)
		}()
	}

	for i, wid := range workerIDs {
		wg.Add(1)

		// Stagger: 500ms between workers.
		workerDelay := time.Duration(i) * 500 * time.Millisecond

		go func(wid int, delay time.Duration) {
			defer wg.Done()

			if delay > 0 {
				select {
				case <-time.After(delay):
				case <-ctx.Done():
					return
				}
			}

			shouldGetConfig := getConfig
			attempt := 0

			for {
				if ctx.Err() != nil {
					return
				}

				getConf := false
				if shouldGetConfig && atomic.LoadInt32(&configSent) == 0 {
					getConf = atomic.CompareAndSwapInt32(&configRequestInFlight, 0, 1)
				}
				var cc chan<- string
				if getConf {
					cc = configCh
				}

				credsMu.RLock()
				credsSnapshot := *creds
				credsSnapshot.TurnURLs = cloneStringSlice(creds.TurnURLs)
				credsMu.RUnlock()

				configDelivered, sessErr := RunSession(ctx, tp, peer, d, localPort,
					getConf, cc, wid, &credsSnapshot, deviceID, password, stats)

				if getConf {
					if configDelivered {
						atomic.StoreInt32(&configSent, 1)
					} else {
						atomic.StoreInt32(&configRequestInFlight, 0)
					}
				}

				if sessErr != nil {
					if ctx.Err() != nil {
						return
					}
					errStr := sessErr.Error()
					errStrLower := strings.ToLower(errStr)

					turnAllocAttrMissing := strings.Contains(errStrLower, "turn allocate") &&
						strings.Contains(errStrLower, "attribute not found")
					turnCredRefreshNeeded := turnAllocAttrMissing ||
						strings.Contains(errStrLower, "turn allocate auth") ||
						strings.Contains(errStrLower, "invalid credential") ||
						strings.Contains(errStrLower, "stale nonce") ||
						strings.Contains(errStrLower, "allocation mismatch") ||
						strings.Contains(errStrLower, "error 508") ||
						strings.Contains(errStrLower, "turn quota") ||
						strings.Contains(errStrLower, "quota")

					if strings.Contains(errStrLower, "rate limit") ||
						strings.Contains(errStrLower, "flood control") ||
						strings.Contains(errStrLower, "ip mismatch") ||
						strings.Contains(errStrLower, "error 29") {
						errStr += " (VK-side error)"
					}

					if strings.Contains(errStr, "FATAL_AUTH") {
						log.Printf("[worker #%d] fatal error: %s", wid, errStr)
						return
					}

					attempt++
					if turnAllocAttrMissing {
						log.Printf("[worker #%d] [TURN] Allocate returned an incomplete response, refreshing TURN creds and retrying (attempt %d): %s", wid, attempt, errStr)
						refreshCreds("TURN Allocate attribute-not-found")
					} else if turnCredRefreshNeeded {
						log.Printf("[worker #%d] [TURN] allocation/creds error, refreshing TURN creds and retrying (attempt %d): %s", wid, attempt, errStr)
						refreshCreds("TURN allocation error")
					} else {
						log.Printf("[worker #%d] error (attempt %d): %s", wid, attempt, errStr)
					}

					// On a STUN error (credentials invalid) the worker can't
					// reconnect. Terminate.
					isStunDeath := strings.Contains(errStrLower, "error 29") ||
						strings.Contains(errStrLower, "cannot create socket")

					if isStunDeath {
						log.Printf("[worker #%d] unrecoverable TURN/STUN error, terminating: %s", wid, errStr)
						return
					}
				}

				if ctx.Err() != nil {
					return
				}

				retryDelay := time.Duration(5+rand.Intn(11)) * time.Second
				select {
				case <-time.After(retryDelay):
				case <-ctx.Done():
					return
				}
			}
		}(wid, workerDelay)
	}

	wg.Wait()
	log.Printf("[group #%d] all workers of the group have finished", groupID)
}

// ParseHashes parses a string of hashes.
func ParseHashes(raw string) []string {
	var result []string
	seen := make(map[string]struct{})
	for _, h := range strings.FieldsFunc(raw, func(r rune) bool {
		return r == ',' || r == ';' || r == '\n' || r == '\r' || r == '\t' || r == ' '
	}) {
		h = normalizeVKJoinHash(h)
		if h != "" {
			if _, exists := seen[h]; exists {
				continue
			}
			seen[h] = struct{}{}
			result = append(result, h)
		}
	}
	return result
}

func normalizeVKJoinHash(input string) string {
	s := strings.Trim(strings.TrimSpace(input), "<>\"'")
	if s == "" {
		return ""
	}

	lower := strings.ToLower(s)
	if idx := strings.Index(lower, "/call/join/"); idx >= 0 {
		s = s[idx+len("/call/join/"):]
	} else if strings.HasPrefix(lower, "http://") || strings.HasPrefix(lower, "https://") {
		return ""
	}

	if idx := strings.IndexAny(s, "?#/"); idx != -1 {
		s = s[:idx]
	}
	return strings.Trim(strings.TrimSpace(s), "/")
}

// TurnParams is the TURN configuration.
type TurnParams struct {
	Host    string
	Port    string
	Hashes  []string
	WrapKey []byte // Password-derived WRAP key (32 bytes), nil = disabled
}

// Credentials holds TURN credentials.
type Credentials struct {
	User          string
	Pass          string
	TurnURLs      []string
	CacheStreamID int
}
