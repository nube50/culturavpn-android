package libcore

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net/netip"
	"strings"
	"sync"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/dialer"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/dns"
	"github.com/sagernet/sing-box/dns/transport"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"

	mDNS "github.com/miekg/dns"
)

const DNSTypeFallback = "fallback"

type FallbackDNSOptions struct {
	Upstreams []FallbackUpstream    `json:"upstreams"`
	Strategy  option.DomainStrategy `json:"strategy,omitempty"`
}

type FallbackUpstream struct {
	Server     string `json:"server"`
	ServerPort uint16 `json:"server_port,omitempty"`
	Detour     string `json:"detour,omitempty"`
}

type fallbackUpstreamEntry struct {
	dialer     N.Dialer
	serverAddr M.Socksaddr
	label      string
	detour     string // outbound tag used for dialing; empty = direct
}

type staleCacheEntry struct {
	response *mDNS.Msg
	stored   time.Time
}

const (
	staleCacheMaxAge = 6 * time.Hour
	staleCacheTTL    = 30 // TTL for stale responses (seconds)
	perUpstreamTimeout = 3 * time.Second
)

type FallbackDNSTransport struct {
	dns.TransportAdapter
	strategy   C.DomainStrategy
	upstreams  []fallbackUpstreamEntry
	logger     log.ContextLogger
	staleCache sync.Map // key: "domain|qtype" → *staleCacheEntry
}

var _ adapter.DNSTransport = (*FallbackDNSTransport)(nil)

func RegisterFallback(registry *dns.TransportRegistry) {
	dns.RegisterTransport[FallbackDNSOptions](registry, DNSTypeFallback, NewFallbackTransport)
}

func NewFallbackTransport(ctx context.Context, logger log.ContextLogger, tag string, options FallbackDNSOptions) (adapter.DNSTransport, error) {
	if len(options.Upstreams) == 0 {
		return nil, fmt.Errorf("fallback DNS transport requires at least one upstream")
	}

	var upstreams []fallbackUpstreamEntry
	for _, upstream := range options.Upstreams {
		dialerObj, err := dialer.NewWithOptions(dialer.Options{
			Context:        ctx,
			Options:        option.DialerOptions{Detour: upstream.Detour},
			DirectResolver: true,
		})
		if err != nil {
			return nil, fmt.Errorf("failed to create dialer for %s: %w", upstream.Server, err)
		}

		addr, err := netip.ParseAddr(upstream.Server)
		if err != nil {
			return nil, fmt.Errorf("invalid upstream address %q: %w", upstream.Server, err)
		}

		port := upstream.ServerPort
		if port == 0 {
			port = 53
		}

		serverAddr := M.Socksaddr{Addr: addr, Port: port}
		label := serverAddr.String()

		upstreams = append(upstreams, fallbackUpstreamEntry{
			dialer:     dialerObj,
			serverAddr: serverAddr,
			label:      label,
			detour:     upstream.Detour,
		})
	}

	return &FallbackDNSTransport{
		TransportAdapter: dns.NewTransportAdapter(DNSTypeFallback, tag, nil),
		strategy:         C.DomainStrategy(options.Strategy),
		upstreams:        upstreams,
		logger:           logger,
	}, nil
}

func (t *FallbackDNSTransport) LegacyStrategy() C.DomainStrategy {
	return t.strategy
}

func (t *FallbackDNSTransport) Start(stage adapter.StartStage) error {
	if stage != adapter.StartStateStart {
		return nil
	}
	for _, upstream := range t.upstreams {
		_ = dialer.InitializeDetour(upstream.dialer)
	}
	return nil
}

func (t *FallbackDNSTransport) Close() error {
	return nil
}

func (t *FallbackDNSTransport) Reset() {}

func staleCacheKey(msg *mDNS.Msg) string {
	if len(msg.Question) == 0 {
		return ""
	}
	q := msg.Question[0]
	return strings.ToLower(q.Name) + "|" + fmt.Sprint(q.Qtype)
}

func (t *FallbackDNSTransport) cacheStore(message *mDNS.Msg, response *mDNS.Msg) {
	key := staleCacheKey(message)
	if key == "" {
		return
	}
	// Deep copy to avoid mutation
	t.staleCache.Store(key, &staleCacheEntry{
		response: response.Copy(),
		stored:   time.Now(),
	})
}

func (t *FallbackDNSTransport) cacheLoad(message *mDNS.Msg) *mDNS.Msg {
	key := staleCacheKey(message)
	if key == "" {
		return nil
	}
	val, ok := t.staleCache.Load(key)
	if !ok {
		return nil
	}
	entry := val.(*staleCacheEntry)
	if time.Since(entry.stored) > staleCacheMaxAge {
		t.staleCache.Delete(key)
		return nil
	}
	resp := entry.response.Copy()
	resp.Id = message.Id
	// Override TTL to a short value so the client re-queries soon
	for _, rr := range resp.Answer {
		rr.Header().Ttl = staleCacheTTL
	}
	for _, rr := range resp.Extra {
		rr.Header().Ttl = staleCacheTTL
	}
	return resp
}

// isTransportError returns true for errors indicating the transport/detour
// itself is broken (not just the DNS server). Used to skip other upstreams
// sharing the same dead detour.
func isTransportError(err error) bool {
	if err == nil {
		return false
	}
	s := err.Error()
	return strings.Contains(s, "socks5: request rejected") ||
		strings.Contains(s, "i/o timeout") ||
		strings.Contains(s, "connection refused") ||
		strings.Contains(s, "network is unreachable") ||
		strings.Contains(s, "no route to host")
}

func (t *FallbackDNSTransport) Exchange(ctx context.Context, message *mDNS.Msg) (*mDNS.Msg, error) {
	var lastErr error
	var lastNXDOMAIN *mDNS.Msg
	deadDetours := make(map[string]bool)
	for i, upstream := range t.upstreams {
		// Stop if parent context is cancelled (e.g. sing-box shutting down)
		if ctx.Err() != nil {
			lastErr = ctx.Err()
			break
		}
		// Skip upstreams whose detour is known-dead from a previous failure
		if upstream.detour != "" && deadDetours[upstream.detour] {
			t.logger.DebugContext(ctx, "DNS fallback: ", upstream.label, " skipped (detour ", upstream.detour, " is dead)")
			continue
		}
		// Independent timeout per upstream — not derived from parent ctx.
		// Prevents one slow upstream from starving the rest via parent deadline.
		upstreamCtx, cancel := context.WithTimeout(context.Background(), perUpstreamTimeout)
		response, err := t.exchangeOne(upstreamCtx, upstream, message)
		cancel()
		if err != nil {
			t.logger.DebugContext(ctx, "DNS fallback: ", upstream.label, " failed: ", err)
			lastErr = err
			if upstream.detour != "" && isTransportError(err) {
				deadDetours[upstream.detour] = true
			}
			continue
		}
		// Treat NXDOMAIN as "try next" — the domain may exist in alternative
		// DNS systems (e.g. ALFIS) that only specific servers know about.
		if response.Rcode == mDNS.RcodeNameError {
			t.logger.DebugContext(ctx, "DNS fallback: ", upstream.label, " returned NXDOMAIN, trying next")
			lastNXDOMAIN = response
			continue
		}
		if i > 0 {
			t.logger.InfoContext(ctx, "DNS fallback: resolved via ", upstream.label, " (upstream #", i+1, ")")
		}
		t.cacheStore(message, response)
		return response, nil
	}
	// All upstreams exhausted — return last NXDOMAIN if any
	if lastNXDOMAIN != nil {
		return lastNXDOMAIN, nil
	}
	// Try stale cache before giving up
	if stale := t.cacheLoad(message); stale != nil {
		t.logger.WarnContext(ctx, "DNS fallback: all upstreams failed, serving stale cache")
		return stale, nil
	}
	return nil, fmt.Errorf("all %d DNS upstreams failed, last error: %w", len(t.upstreams), lastErr)
}

func (t *FallbackDNSTransport) exchangeOne(ctx context.Context, upstream fallbackUpstreamEntry, message *mDNS.Msg) (*mDNS.Msg, error) {
	response, err := t.exchangeTCP(ctx, upstream, message)
	if err != nil && isEOFError(err) {
		// Retry once on EOF — connection was established but dropped
		t.logger.DebugContext(ctx, "DNS fallback: ", upstream.label, " EOF, retrying")
		response, err = t.exchangeTCP(ctx, upstream, message)
	}
	return response, err
}

func isEOFError(err error) bool {
	return err != nil && (err == io.EOF || err.Error() == "EOF" ||
		errors.Is(err, io.EOF) || errors.Is(err, io.ErrUnexpectedEOF))
}

func (t *FallbackDNSTransport) exchangeTCP(ctx context.Context, upstream fallbackUpstreamEntry, message *mDNS.Msg) (*mDNS.Msg, error) {
	conn, err := upstream.dialer.DialContext(ctx, N.NetworkTCP, upstream.serverAddr)
	if err != nil {
		return nil, err
	}
	defer conn.Close()

	err = transport.WriteMessage(conn, 0, message)
	if err != nil {
		return nil, err
	}

	return transport.ReadMessage(conn)
}
