package libcore

import (
	"context"
	"errors"
	"log"
	"net"
	"net/netip"
	"strconv"
	"strings"
	"sync/atomic"
	"time"

	"github.com/sagernet/gvisor/pkg/tcpip"
	"github.com/sagernet/gvisor/pkg/tcpip/adapters/gonet"
	"github.com/sagernet/gvisor/pkg/tcpip/network/ipv6"
)

// Per-role sentinel exit addresses. sing-box's main/RU SOCKS outbounds target
// these fixed literals via an explicit detour through the local ygg SOCKS5;
// handleSocks5 recognises them and substitutes the role's currently-active
// failover node. They live in the IPv6 documentation range (RFC 3849), so they
// can never collide with a real Yggdrasil exit node (Yggdrasil is 200::/7) and,
// being literal IPs, sing-box never DNS-resolves them. The substitution happens
// before any dial, so these addresses never reach the gVisor stack.
var (
	sentinelMain = net.ParseIP("2001:db8::1")
	sentinelRU   = net.ParseIP("2001:db8::2")
)

var errNoStack = errors.New("yggdrasil: gVisor stack not ready")

// exitNode is one exit node: an overlay IPv6 address and SOCKS5 port.
type exitNode struct {
	ip   net.IP
	port int
}

// nodeGroup is an ordered failover list for one exit role. index 0 is the
// primary. The nodes slice is immutable after registration; only the atomic
// cursors mutate, so handleSocks5 / matchSentinel read it lock-free.
type nodeGroup struct {
	tag       string
	nodes     []exitNode
	sentinel  net.IP
	reachable *atomic.Bool // aliases y.mainReachable / y.ruReachable (drives UI status)

	active      atomic.Int32 // current node index
	failCount   atomic.Int32 // consecutive failures of the active node
	primaryOK   atomic.Int32 // consecutive primary successes while active != 0
	lastReprobe atomic.Int64 // unixnano of the last primary re-probe
}

// current returns the active exitNode, or false if the group is empty.
func (g *nodeGroup) current() (exitNode, bool) {
	if g == nil || len(g.nodes) == 0 {
		return exitNode{}, false
	}
	i := int(g.active.Load())
	if i < 0 || i >= len(g.nodes) {
		i = 0
	}
	return g.nodes[i], true
}

// RegisterNodeGroups parses the two newline node lists ("host:port" or
// "[ipv6]:port" per line, line 0 = primary) and arms the failover groups. Call
// BEFORE box.start() so handleSocks5 knows the sentinels from the first
// connection. An empty list leaves that role's group nil (no remote proxy /
// no sentinel — behaves as before).
func (y *YggdrasilInstance) RegisterNodeGroups(mainNodes, ruNodes string) {
	y.mainGroup = newNodeGroup("main", mainNodes, &y.mainReachable, sentinelMain)
	y.ruGroup = newNodeGroup("ru", ruNodes, &y.ruReachable, sentinelRU)
	y.hasRuNode = y.ruGroup != nil
	if y.mainGroup != nil {
		log.Printf("yggdrasil: registered main exit group: %d node(s)", len(y.mainGroup.nodes))
	}
	if y.ruGroup != nil {
		log.Printf("yggdrasil: registered ru exit group: %d node(s)", len(y.ruGroup.nodes))
	}
}

func newNodeGroup(tag, list string, reachable *atomic.Bool, sentinel net.IP) *nodeGroup {
	nodes := parseNodeList(list)
	if len(nodes) == 0 {
		return nil
	}
	return &nodeGroup{tag: tag, nodes: nodes, reachable: reachable, sentinel: sentinel}
}

// StartNodeProbes launches one probe goroutine per registered role. Call AFTER
// box.start() (peers need their post-VPN retry first), mirroring the old
// StartProbe timing.
func (y *YggdrasilInstance) StartNodeProbes() {
	if y.mainGroup != nil {
		go y.groupProbeLoop(y.mainGroup)
	}
	if y.ruGroup != nil {
		go y.groupProbeLoop(y.ruGroup)
	}
}

// matchSentinel returns the group whose sentinel equals ip, or nil.
func (y *YggdrasilInstance) matchSentinel(ip net.IP) *nodeGroup {
	if y.mainGroup != nil && ip.Equal(sentinelMain) {
		return y.mainGroup
	}
	if y.ruGroup != nil && ip.Equal(sentinelRU) {
		return y.ruGroup
	}
	return nil
}

// groupProbeLoop probes the active node of one role and drives the failover
// state machine: advance after advanceStrikes consecutive failures; when off
// the primary, re-probe index 0 every reprobeInterval and revert after
// primaryConfirm successes in a row. Mesh recovery (maybeRecover) stays in play
// and is orthogonal — it heals the overlay, this picks a live exit.
func (y *YggdrasilInstance) groupProbeLoop(g *nodeGroup) {
	for {
		select {
		case <-y.ctx.Done():
			return
		case <-time.After(y.probeInterval()):
		}

		active := int(g.active.Load())
		ep := g.nodes[active]

		if err := y.probeEndpoint(ep); err != nil {
			if g.reachable.Swap(false) {
				log.Printf("yggdrasil probe [%s]: node #%d [%s]:%d went down: %v", g.tag, active, ep.ip, ep.port, err)
			}
			n := g.failCount.Add(1)
			if n >= advanceStrikes && len(g.nodes) > 1 {
				next := (active + 1) % len(g.nodes)
				g.active.Store(int32(next))
				g.failCount.Store(0)
				g.primaryOK.Store(0)
				log.Printf("yggdrasil probe [%s]: %d strikes, switching to node #%d [%s]:%d",
					g.tag, n, next, g.nodes[next].ip, g.nodes[next].port)
			}
			y.maybeRecover()
			continue
		}

		g.failCount.Store(0)
		if !g.reachable.Swap(true) {
			log.Printf("yggdrasil probe [%s]: node #%d [%s]:%d reachable", g.tag, active, ep.ip, ep.port)
		}

		// Prefer the primary: when running on a fallback node, periodically
		// re-probe index 0 and revert to it once it answers consistently.
		if active != 0 {
			now := time.Now().UnixNano()
			if now-g.lastReprobe.Load() >= int64(reprobeInterval) {
				g.lastReprobe.Store(now)
				primary := g.nodes[0]
				if y.probeEndpoint(primary) == nil {
					ok := g.primaryOK.Add(1)
					log.Printf("yggdrasil probe [%s]: primary [%s]:%d back (%d/%d)",
						g.tag, primary.ip, primary.port, ok, primaryConfirm)
					if ok >= primaryConfirm {
						g.active.Store(0)
						g.failCount.Store(0)
						g.primaryOK.Store(0)
						log.Printf("yggdrasil probe [%s]: reverting to primary node #0", g.tag)
					}
				} else {
					g.primaryOK.Store(0)
				}
			}
		}

		allUp := y.mainReachable.Load() && (!y.hasRuNode || y.ruReachable.Load())
		if allUp {
			y.resetRecoveryTimer()
		}
	}
}

// probeEndpoint runs one TCP probe to ep through the current gVisor stack
// (re-grabbed under lock each call, since bridge/node restart swaps it).
func (y *YggdrasilInstance) probeEndpoint(ep exitNode) error {
	y.access.Lock()
	currentStack := y.gStack
	y.access.Unlock()
	if currentStack == nil {
		return errNoStack
	}

	addr, ok := netip.AddrFromSlice(ep.ip.To16())
	if !ok {
		return errNoStack
	}
	addrBytes := addr.As16()
	fullAddr := tcpip.FullAddress{
		NIC:  yggNICID,
		Addr: tcpip.AddrFromSlice(addrBytes[:]),
		Port: uint16(ep.port),
	}

	dialCtx, dialCancel := context.WithTimeout(y.ctx, probeTimeout)
	defer dialCancel()
	conn, err := gonet.DialContextTCP(dialCtx, currentStack, fullAddr, ipv6.ProtocolNumber)
	if err != nil {
		return err
	}
	conn.Close()
	return nil
}

// parseNodeList parses a newline list of endpoints, skipping blank/comment/
// non-IP lines.
func parseNodeList(list string) []exitNode {
	var out []exitNode
	for _, line := range strings.Split(list, "\n") {
		if ep, ok := parseEndpoint(line, 1080); ok {
			out = append(out, ep)
		}
	}
	return out
}

// parseEndpoint mirrors YggdrasilBean.parseEndpoint (Kotlin/Java side): accepts
// "host:port", "[ipv6]:port", or a bare host. For the bare form the LAST colon
// separates the port when its suffix is all digits, which preserves the colons
// inside an unbracketed IPv6 literal. Host must be an IP (exit nodes are ygg
// overlay addresses); non-IP lines are dropped.
func parseEndpoint(line string, defaultPort int) (exitNode, bool) {
	s := strings.TrimSpace(line)
	if s == "" || strings.HasPrefix(s, "#") {
		return exitNode{}, false
	}
	host := ""
	port := defaultPort
	if strings.HasPrefix(s, "[") {
		closeIdx := strings.Index(s, "]")
		if closeIdx < 1 {
			return exitNode{}, false
		}
		host = s[1:closeIdx]
		rest := s[closeIdx+1:]
		if strings.HasPrefix(rest, ":") {
			if p, err := strconv.Atoi(strings.TrimSpace(rest[1:])); err == nil {
				port = p
			}
		}
	} else {
		i := strings.LastIndex(s, ":")
		if i > 0 && i < len(s)-1 && isAllDigits(s[i+1:]) {
			host = s[:i]
			port, _ = strconv.Atoi(s[i+1:])
		} else {
			host = s
		}
	}
	ip := net.ParseIP(host)
	if ip == nil {
		return exitNode{}, false
	}
	return exitNode{ip: ip.To16(), port: port}, true
}

func isAllDigits(s string) bool {
	if s == "" {
		return false
	}
	for _, c := range s {
		if c < '0' || c > '9' {
			return false
		}
	}
	return true
}
