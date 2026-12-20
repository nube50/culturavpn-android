package libcore

import (
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/hex"
	"encoding/json"
	"encoding/pem"
	"fmt"
	"io"
	"log"
	"math/big"
	mrand "math/rand"
	"net"
	"net/netip"
	"net/url"
	"os"
	"regexp"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	golog "github.com/gologme/log"
	"github.com/sagernet/gvisor/pkg/buffer"
	"github.com/sagernet/gvisor/pkg/tcpip"
	"github.com/sagernet/gvisor/pkg/tcpip/adapters/gonet"
	"github.com/sagernet/gvisor/pkg/tcpip/header"
	"github.com/sagernet/gvisor/pkg/tcpip/link/channel"
	"github.com/sagernet/gvisor/pkg/tcpip/network/ipv6"
	"github.com/sagernet/gvisor/pkg/tcpip/stack"
	gTCP "github.com/sagernet/gvisor/pkg/tcpip/transport/tcp"

	"github.com/yggdrasil-network/yggdrasil-go/src/address"
	"github.com/yggdrasil-network/yggdrasil-go/src/core"
	"github.com/yggdrasil-network/yggdrasil-go/src/ipv6rwc"
	"github.com/yggdrasil-network/yggdrasil-go/src/multicast"

	"libcore/vkturn"
)

// buildTimestamp is set at build time via -ldflags "-X libcore.buildTimestamp=..."
var buildTimestamp = "dev"

// socks5DialTimeout is the maximum time to wait for a TCP connection
// through the Yggdrasil network before giving up.
const socks5DialTimeout = 15 * time.Second

// probeTimeout is the maximum time for a single TCP probe attempt.
const probeTimeout = 5 * time.Second

// probeIntervalFast is the probe interval before the first successful connection.
const probeIntervalFast = 1 * time.Second

// probeIntervalSlow is the probe interval after the first successful connection.
const probeIntervalSlow = 10 * time.Second

// peerCheckDelay is how long to wait after startup before logging peer status.
const peerCheckDelay = 5 * time.Second

// recoveryThreshold is how long probes must be down (with peers UP) before
// triggering an auto-recovery by forcing peer reconnection.
const recoveryThreshold = 15 * time.Second

// recoveryCooldown is the minimum interval between auto-recovery attempts.
// Set to 15s so bridge restarts happen faster when probes are stuck.
// RetryPeersNow (attempt 1) gets 15s, then bridge restarts every 15s.
const recoveryCooldown = 15 * time.Second

// recoveryStabilityWindow is how long probes must stay up after a recovery
// attempt before we fully reset the escalation counter. If probes go down
// again within this window, the counter stays elevated so we escalate to
// bridge restart instead of retrying peers indefinitely.
const recoveryStabilityWindow = 2 * time.Minute

// nodeRestartThreshold is the number of consecutive failed bridge restarts
// before escalating to a full Yggdrasil node restart (core.Stop + core.New).
// This rebuilds the spanning tree from scratch, fixing routing table corruption
// that bridge restart alone cannot resolve.
const nodeRestartThreshold = 10

// Exit-node failover tuning. A role's active endpoint is advanced to the next
// node after advanceStrikes consecutive probe failures; once we are off the
// primary we re-probe index 0 every reprobeInterval and revert to it after it
// answers primaryConfirm times in a row (anti-flap).
const (
	advanceStrikes  = 2
	primaryConfirm  = 2
	reprobeInterval = 60 * time.Second
)

// GenerateYggdrasilKeyPair generates a new ed25519 key pair and returns
// the private key as a 128-character hex string.
// Exposed to Java/Kotlin via gomobile.
func GenerateYggdrasilKeyPair() (string, error) {
	_, priv, err := ed25519.GenerateKey(nil)
	if err != nil {
		return "", fmt.Errorf("generate key: %w", err)
	}
	return hex.EncodeToString(priv), nil
}

// ResolvePeerHosts parses Yggdrasil peer URIs and returns their host
// addresses (IP or hostname:port) as a JSON array. Used by the Kotlin
// side to configure VPN route exclusions.
func ResolvePeerHosts(peersJson string) string {
	var peers []string
	if peersJson == "" || peersJson == "[]" {
		return "[]"
	}
	if err := json.Unmarshal([]byte(peersJson), &peers); err != nil {
		return "[]"
	}
	var hosts []string
	for _, peer := range peers {
		if peer == "" {
			continue
		}
		u, err := url.Parse(peer)
		if err != nil {
			continue
		}
		host := u.Hostname()
		if host != "" {
			if ip := net.ParseIP(host); ip != nil {
				hosts = append(hosts, ip.String())
			} else {
				ips, err := net.LookupHost(host)
				if err == nil {
					hosts = append(hosts, ips...)
				}
			}
		}
	}
	result, _ := json.Marshal(hosts)
	return string(result)
}

// yggdrasilLogger adapts to yggdrasil-go's Logger interface.
type yggdrasilLogger struct{}

func (l *yggdrasilLogger) Printf(format string, args ...interface{}) {
	log.Printf("[ygg] "+format, args...)
}
func (l *yggdrasilLogger) Println(args ...interface{}) {
	log.Println(append([]interface{}{"[ygg]"}, args...)...)
}
func (l *yggdrasilLogger) Infof(format string, args ...interface{}) {
	log.Printf("[ygg] "+format, args...)
}
func (l *yggdrasilLogger) Infoln(args ...interface{}) {
	log.Println(append([]interface{}{"[ygg]"}, args...)...)
}
func (l *yggdrasilLogger) Warnf(format string, args ...interface{}) {
	log.Printf("[ygg] WARN: "+format, args...)
}
func (l *yggdrasilLogger) Warnln(args ...interface{}) {
	log.Println(append([]interface{}{"[ygg] WARN:"}, args...)...)
}
func (l *yggdrasilLogger) Errorf(format string, args ...interface{}) {
	log.Printf("[ygg] ERROR: "+format, args...)
}
func (l *yggdrasilLogger) Errorln(args ...interface{}) {
	log.Println(append([]interface{}{"[ygg] ERROR:"}, args...)...)
}
func (l *yggdrasilLogger) Debugf(format string, args ...interface{}) {
	log.Printf("[ygg] DEBUG: "+format, args...)
}
func (l *yggdrasilLogger) Debugln(args ...interface{}) {
	log.Println(append([]interface{}{"[ygg] DEBUG:"}, args...)...)
}
func (l *yggdrasilLogger) Traceln(args ...interface{}) {
	log.Println(append([]interface{}{"[ygg] TRACE:"}, args...)...)
}

// generateTLSCert creates a self-signed TLS certificate from an ed25519 key.
func generateTLSCert(privateKey ed25519.PrivateKey) (*tls.Certificate, error) {
	publicKey := privateKey.Public().(ed25519.PublicKey)
	certTemplate := &x509.Certificate{
		SerialNumber: big.NewInt(1),
		Subject:      pkix.Name{CommonName: hex.EncodeToString(publicKey)},
		NotBefore:    time.Now(),
		NotAfter:     time.Date(9999, time.December, 31, 23, 59, 59, 0, time.UTC),
		KeyUsage:     x509.KeyUsageKeyEncipherment | x509.KeyUsageDigitalSignature,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
	}
	certDER, err := x509.CreateCertificate(rand.Reader, certTemplate, certTemplate, publicKey, privateKey)
	if err != nil {
		return nil, err
	}
	certPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: certDER})
	keyDER, err := x509.MarshalPKCS8PrivateKey(privateKey)
	if err != nil {
		return nil, err
	}
	keyPEM := pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: keyDER})
	tlsCert, err := tls.X509KeyPair(certPEM, keyPEM)
	if err != nil {
		return nil, err
	}
	return &tlsCert, nil
}

// YggdrasilInstance wraps a Yggdrasil node and a local SOCKS5 proxy.
// Exposed to Java/Kotlin via gomobile.
type YggdrasilInstance struct {
	access           sync.Mutex
	yggCore          *core.Core
	rwc              *ipv6rwc.ReadWriteCloser
	gStack           *stack.Stack
	chanEP           *channel.Endpoint
	ctx              context.Context
	cancel           context.CancelFunc
	listener         net.Listener
	socksPort        int
	address          string
	started          bool
	mainReachable    atomic.Bool
	ruReachable      atomic.Bool
	hasRuNode        bool
	mcast            *multicast.Multicast
	multicastEnabled bool
	lastMcastRestart time.Time    // debounce: don't restart more often than 10s
	bridgeGen        atomic.Int64 // incremented on bridge restart to stop old yggToStack
	nodeGen          atomic.Int64 // incremented on full node restart to stop old monitor/failback goroutines
	activeSocksConns atomic.Int64 // number of active SOCKS5 handler goroutines

	// Exit-node failover groups: each role (main, RU) is an ordered list of
	// endpoints (index 0 = primary). sing-box targets a fixed per-role sentinel
	// address; handleSocks5 substitutes the role's currently-active node, so a
	// failover never rebuilds the sing-box config (no VPN reload). Registered
	// before box start; nil when that role has no remote proxy. The slice of
	// nodes is immutable after registration — only the atomic cursors mutate.
	mainGroup *nodeGroup
	ruGroup   *nodeGroup

	// Auto-recovery state: when probes are down but peers are UP,
	// force peer reconnection to rebuild the spanning tree.
	// Escalation: retry 1 = RetryPeersNow, retry 2+ = full bridge restart.
	recoveryMu      sync.Mutex
	probeDownSince  time.Time // zero = probes are OK
	lastRecoveryAt  time.Time // zero = never recovered
	recoveryAttempt int       // 0 = no recovery yet, 1 = retried peers, 2+ = bridge restart

	// Failback peers: only connected when all regular peers are DOWN.
	// Used for metered/expensive peers that should be a last resort.
	failbackPeerURLs []*url.URL      // parsed URLs (failback param stripped)
	failbackHosts    map[string]bool // "host:port" set for matching GetPeers()
	failbackActive   bool            // true when failback peers are currently connected

	// Dynamic Plan-B tunnel peers (olcrtc/vkturn) AddPeerURL'd by the Kotlin
	// coordinator. Excluded from the failback "any regular peer up" check: a
	// managed tunnel carrying traffic must not mask the outage of the real
	// (config) peers, or the config failback bridges would never activate
	// under a block. Keyed by "host:port"; the URL is kept so a full node
	// restart can re-add them (the coordinator has no way to notice the core
	// was replaced under it).
	dynamicPeerMu   sync.Mutex
	dynamicPeerURLs map[string]*url.URL

	// Stored construction params for full node restart.
	privateKey      ed25519.PrivateKey
	regularPeerURLs []*url.URL // non-failback peer URLs for re-adding after restart

	// VK-TURN tunnel as a last-resort failback: activated only when ALL ygg
	// peers (regular AND failback) are down, deactivated when any recovers.
	vkturnMu       sync.Mutex
	vkturnCfg      *vkturn.Config
	vkturnTunnel   *vkturn.Tunnel
	vkturnActive   bool
	vkturnPeerURL  *url.URL // exact URL added (for RemovePeer)
	vkturnPeerHost string   // host:port, to exclude from "any peer up" check

	// Cellular backup uplink: duplicate ("twin") links to the regular WAN
	// peers, pinned to the cellular network via the "net:cell" virtual sintf
	// and deprioritized via ?priority — ironwood routes same-key traffic over
	// the lowest-priority live link only, so a twin idles as a hot standby and
	// takes over within seconds when the wifi-side link dies (e.g. the home
	// ISP uplink goes down while wifi stays up). Driven by the Kotlin cellular
	// NetworkCallback through SetCellularUplink.
	cellMu       sync.Mutex
	cellTwins    []*cellTwin // armed twins (RemovePeer + node-restart replay + failover promote)
	cellUplinkOn bool

	// LAN peer listener: an optional inbound ygg peering socket so hotspot/LAN
	// clients (e.g. a laptop tethered to the phone's WiFi) can peer with this
	// node by adding tls://<host>:<port> to their own Peers. Off until
	// StartLanPeerListener is called; closed on Close or StopLanPeerListener.
	lanMu       sync.Mutex
	lanListener *core.Listener
}

const yggNICID = 1

// NewYggdrasil creates and starts a Yggdrasil node with a local SOCKS5 proxy.
//
// privateKeyHex: 128-char hex string (64-byte ed25519 private key), or empty to generate a new key.
// peersJson: JSON array of peer URIs, e.g. ["tcp://1.2.3.4:12345","tls://example.com:443"].
// socksPort: the local port for the SOCKS5 proxy to listen on.
// enableMulticast: if true, enable multicast peer discovery on local network interfaces.
func NewYggdrasil(privateKeyHex string, peersJson string, socksPort int64, enableMulticast bool) (*YggdrasilInstance, error) {
	var privateKey ed25519.PrivateKey

	if privateKeyHex == "" {
		_, priv, err := ed25519.GenerateKey(nil)
		if err != nil {
			return nil, fmt.Errorf("generate key: %w", err)
		}
		privateKey = priv
	} else {
		keyBytes, err := hex.DecodeString(privateKeyHex)
		if err != nil {
			return nil, fmt.Errorf("decode private key hex: %w", err)
		}
		if len(keyBytes) != ed25519.PrivateKeySize {
			return nil, fmt.Errorf("invalid private key length: got %d, want %d", len(keyBytes), ed25519.PrivateKeySize)
		}
		privateKey = ed25519.PrivateKey(keyBytes)
	}

	var peers []string
	if peersJson != "" && peersJson != "[]" {
		if err := json.Unmarshal([]byte(peersJson), &peers); err != nil {
			return nil, fmt.Errorf("parse peers JSON: %w", err)
		}
	}

	ctx, cancel := context.WithCancel(context.Background())

	// Generate TLS certificate for yggdrasil-go v0.5.12 API
	cert, err := generateTLSCert(privateKey)
	if err != nil {
		cancel()
		return nil, fmt.Errorf("generate TLS cert: %w", err)
	}

	// Socket-protect / bind-to-network hooks (Android/Linux only; no-op
	// elsewhere). Split into protect_hooks_{linux,other}.go for portability.
	installProtectHooks()

	// Create Yggdrasil core
	yggCore, err := core.New(cert, &yggdrasilLogger{})
	if err != nil {
		cancel()
		return nil, fmt.Errorf("create yggdrasil core: %w", err)
	}

	// Add peers with their original URLs — socket protection is handled
	// by the ExternalDialerControl hook above.
	// Peers with ?failback=1 are stored separately and only connected
	// when all regular peers are DOWN (for metered/expensive links).
	var failbackPeerURLs []*url.URL
	var regularPeerURLs []*url.URL
	failbackHosts := make(map[string]bool)
	for _, peer := range peers {
		if peer == "" {
			continue
		}
		u, err := url.Parse(peer)
		if err != nil {
			log.Printf("yggdrasil: invalid peer URL %s: %v", peer, err)
			continue
		}
		isFailback := u.Query().Get("failback") == "1"
		// Strip failback param — Yggdrasil core doesn't know about it
		q := u.Query()
		q.Del("failback")
		// Cap the re-dial backoff (core default grows past an hour): after a
		// multi-minute WAN outage the link would otherwise keep waiting long
		// after the path is back — during which either the VPN stays down or,
		// with a cellular standby armed, all traffic keeps burning mobile
		// data. 30s bounds recovery at negligible dial noise.
		if !isFailback && q.Get("maxbackoff") == "" {
			q.Set("maxbackoff", cellTwinMaxBackoff)
		}
		u.RawQuery = q.Encode()

		if isFailback {
			failbackPeerURLs = append(failbackPeerURLs, u)
			failbackHosts[u.Host] = true
			log.Printf("yggdrasil: failback peer %s (connects only when others are down)", u.String())
		} else {
			regularPeerURLs = append(regularPeerURLs, u)
			if err := yggCore.AddPeer(u, ""); err != nil {
				log.Printf("yggdrasil: failed to add peer %s: %v", peer, err)
			} else {
				log.Printf("yggdrasil: added peer %s", peer)
			}
		}
	}

	// Get our Yggdrasil address
	yggAddr := yggCore.Address()
	address := yggAddr.String()

	// Create ipv6rwc for packet-level access
	rwc := ipv6rwc.NewReadWriteCloser(yggCore)

	// Create gVisor network stack for TCP over Yggdrasil.
	// Buffer 4096 packets to reduce drops during traffic bursts or
	// temporary Yggdrasil routing recalculations.
	chanEP := channel.New(4096, 65535, "")
	gStack := stack.New(stack.Options{
		NetworkProtocols:   []stack.NetworkProtocolFactory{ipv6.NewProtocol},
		TransportProtocols: []stack.TransportProtocolFactory{gTCP.NewProtocol},
	})

	if tcpipErr := gStack.CreateNIC(yggNICID, chanEP); tcpipErr != nil {
		yggCore.Stop()
		cancel()
		return nil, fmt.Errorf("create NIC: %v", tcpipErr)
	}

	// Add Yggdrasil address to the NIC
	addr, _ := netip.AddrFromSlice(yggAddr)
	addrBytes := addr.As16()
	protoAddr := tcpip.ProtocolAddress{
		Protocol:          ipv6.ProtocolNumber,
		AddressWithPrefix: tcpip.AddrFromSlice(addrBytes[:]).WithPrefix(),
	}
	if tcpipErr := gStack.AddProtocolAddress(yggNICID, protoAddr, stack.AddressProperties{}); tcpipErr != nil {
		gStack.Close()
		yggCore.Stop()
		cancel()
		return nil, fmt.Errorf("add address: %v", tcpipErr)
	}

	// Route all IPv6 through this NIC (Yggdrasil addresses are in 200::/7)
	gStack.SetRouteTable([]tcpip.Route{{
		Destination: header.IPv6EmptySubnet,
		NIC:         yggNICID,
	}})

	// Start SOCKS5 proxy
	listenAddr := fmt.Sprintf("127.0.0.1:%d", socksPort)
	listener, err := net.Listen("tcp", listenAddr)
	if err != nil {
		gStack.Close()
		yggCore.Stop()
		cancel()
		return nil, fmt.Errorf("listen SOCKS5 on %s: %w", listenAddr, err)
	}

	inst := &YggdrasilInstance{
		yggCore:          yggCore,
		rwc:              rwc,
		gStack:           gStack,
		chanEP:           chanEP,
		ctx:              ctx,
		cancel:           cancel,
		listener:         listener,
		socksPort:        int(socksPort),
		address:          address,
		started:          true,
		failbackPeerURLs: failbackPeerURLs,
		failbackHosts:    failbackHosts,
		privateKey:       privateKey,
		regularPeerURLs:  regularPeerURLs,
	}

	// Bridge: Yggdrasil <-> gVisor stack
	go inst.yggToStack(inst.rwc, inst.chanEP, inst.bridgeGen.Load())
	go inst.stackToYgg(inst.rwc, inst.chanEP)
	go inst.serveSocks5()

	// Monitor peer status after a delay
	go inst.monitorPeers()

	// Watch for an MTU black-hole and clamp peer TCP MSS reactively.
	go inst.monitorMSS()

	// Promote/demote the cellular standby twins when the wifi-side primary
	// stops carrying the return path (see monitorCellFailover).
	go inst.monitorCellFailover()

	// Manage failback peers (connect when all regular peers are down)
	if len(failbackPeerURLs) > 0 {
		go inst.manageFailback()
	}

	// Start multicast after a short settle delay (see multicastStartDelay).
	inst.multicastEnabled = enableMulticast
	if enableMulticast {
		go inst.startMulticastDelayed()
	}

	log.Printf("yggdrasil: started, address=%s, socks5=%s, build=%s", address, listenAddr, buildTimestamp)
	return inst, nil
}

// multicastStartDelay is how long to wait after startup before enabling
// multicast peer discovery. Only a short network-settle guard (multicast
// sockets bind via Network.bindSocket while the VPN may still be coming up),
// matching the settle delay in RestartMulticast. It used to be 15s "so WAN
// peers stabilize the tree first", but a LAN neighbour joining early is just
// one cheap re-parent, while a useless LAN peer masking a dead exit is now
// handled by the probe-gated failback path and the Plan-B recovery retest —
// and 15s delayed LAN rescue on every cold start and node restart.
const multicastStartDelay = 2 * time.Second

// startMulticastDelayed waits for multicastStartDelay then starts multicast.
func (y *YggdrasilInstance) startMulticastDelayed() {
	select {
	case <-time.After(multicastStartDelay):
	case <-y.ctx.Done():
		return
	}

	mcastLogger := golog.New(os.Stderr, "[ygg] ", golog.Flags())
	mcastLogger.EnableLevel("info")
	mcastLogger.EnableLevel("warn")
	mcastLogger.EnableLevel("error")

	mcast, err := multicast.New(y.yggCore, mcastLogger, multicast.MulticastInterface{
		Regex:  regexp.MustCompile(".*"),
		Beacon: true,
		Listen: true,
	})
	if err != nil {
		log.Printf("yggdrasil: failed to start multicast: %v", err)
		return
	}

	y.access.Lock()
	y.mcast = mcast
	y.access.Unlock()
	log.Println("yggdrasil: multicast enabled (delayed start)")
}

// RestartMulticast stops and restarts multicast peer discovery.
// Called from Kotlin on Android network changes to re-bind the
// multicast listener to the new network interface.
// Debounced: no-op if called within 10 seconds of last restart.
func (y *YggdrasilInstance) RestartMulticast() {
	if !y.multicastEnabled {
		return
	}

	y.access.Lock()
	if time.Since(y.lastMcastRestart) < 10*time.Second {
		y.access.Unlock()
		log.Println("yggdrasil: multicast restart debounced (< 10s)")
		return
	}
	y.lastMcastRestart = time.Now()
	oldMcast := y.mcast
	y.mcast = nil
	y.access.Unlock()

	if oldMcast != nil {
		oldMcast.Stop()
		log.Println("yggdrasil: multicast stopped for restart")
	}

	// Small delay to let the new network settle
	select {
	case <-time.After(2 * time.Second):
	case <-y.ctx.Done():
		return
	}

	mcastLogger := golog.New(os.Stderr, "[ygg] ", golog.Flags())
	mcastLogger.EnableLevel("info")
	mcastLogger.EnableLevel("warn")
	mcastLogger.EnableLevel("error")

	mcast, err := multicast.New(y.yggCore, mcastLogger, multicast.MulticastInterface{
		Regex:  regexp.MustCompile(".*"),
		Beacon: true,
		Listen: true,
	})
	if err != nil {
		log.Printf("yggdrasil: failed to restart multicast: %v", err)
		return
	}

	y.access.Lock()
	y.mcast = mcast
	y.access.Unlock()
	log.Println("yggdrasil: multicast restarted after network change")
}

// failbackCheckInterval is how often we check if failback peers should
// be activated or deactivated. Kept short (2s) so the probe-gated activation
// path below reacts well before Plan B engages (~15s of probe==0).
const failbackCheckInterval = 2 * time.Second

// failbackProbeActivate is how long the end-to-end exit probe must read 0
// (no exit reachable at all) before we activate failback peers, EVEN IF some
// regular ygg peer socket still reads UP. The link-level "all regular peers
// DOWN" signal lags a real outage badly — ygg holds a peer status=UP until its
// TCP socket times out (10s–60s on a black-hole), so by the time it trips, Plan
// B has already spun up its scarce carrier-room tunnels. probeStatus==0 flips on
// the first failed exit probe, so gating on it gets the cheap config bridges up
// first. A few seconds of confirm filters single-probe blips; an over-eager
// bridge lift is cheap and self-retires (see the deactivate path) — a stray idle
// peer costs far less than downtime.
const failbackProbeActivate = 4 * time.Second

// failbackStartupGrace is how long to wait after node start before the failback
// monitor begins judging the mesh — long enough for a normal initial connect,
// short enough that a cold start into a dead net still beats Plan B (~15s).
const failbackStartupGrace = 6 * time.Second

// failbackDeactivateDelay is how long a regular peer must be UP before
// we deactivate failback peers. Prevents flapping.
const failbackDeactivateDelay = 30 * time.Second

// manageFailback monitors regular peer status and connects/disconnects
// failback peers as needed. Failback peers are only connected when ALL
// regular peers are DOWN, and disconnected when any regular peer recovers.
func (y *YggdrasilInstance) manageFailback() {
	myGen := y.nodeGen.Load()

	// Wait for the initial peer connections to establish before judging the
	// mesh down — a fresh node has every peer "down" for the first few seconds.
	// Kept just above the typical connect (~5s) but well under Plan B's ~15s
	// engage, so a cold start into a dead network still brings the cheap bridges
	// up before Plan B burns carrier rooms. A slightly-slow-but-fine startup may
	// lift a bridge that self-retires — cheap, and far better than downtime.
	select {
	case <-time.After(failbackStartupGrace):
	case <-y.ctx.Done():
		return
	}

	var regularUpSince time.Time // when a regular peer first came UP (for deactivate delay)
	var probeDownSince time.Time // when the exit probe first read 0 (for the fast activate path)
	var probeEverUp bool         // has the exit ever been reachable this node lifetime

	ticker := time.NewTicker(failbackCheckInterval)
	defer ticker.Stop()

	for {
		select {
		case <-y.ctx.Done():
			return
		case <-ticker.C:
		}

		// Exit if node was restarted (new goroutine will be launched)
		if y.nodeGen.Load() != myGen {
			return
		}

		regularUp := y.anyRegularConfigPeerUp(y.yggCore.GetPeers())

		// Fast activate path: no exit reachable end-to-end (probeStatus==0) for
		// failbackProbeActivate. Beats the slow link-level "all peers DOWN" trip,
		// so the cheap bridges come up before Plan B burns carrier rooms.
		if y.GetProbeStatus() == 0 {
			if probeDownSince.IsZero() {
				probeDownSince = time.Now()
			}
		} else {
			probeDownSince = time.Time{}
			probeEverUp = true
		}
		// Cold start into a dead net (exit never reachable): skip the confirm so
		// the bridges still beat Plan B's ~12-15s engage. Once the exit has been
		// up at least once, require the confirm to ride out transient blips.
		probeConfirmed := !probeDownSince.IsZero() &&
			(!probeEverUp || time.Since(probeDownSince) >= failbackProbeActivate)

		if (!regularUp || probeConfirmed) && !y.failbackActive {
			// All regular peers DOWN, or a sustained exit outage → activate failback
			if regularUp {
				log.Println("yggdrasil: exit unreachable (probe==0), activating failback peers early")
			} else {
				log.Println("yggdrasil: all regular peers DOWN, activating failback peers")
			}
			for _, u := range y.failbackPeerURLs {
				if err := y.yggCore.AddPeer(u, ""); err != nil {
					log.Printf("yggdrasil: failed to add failback peer %s: %v", u.String(), err)
				} else {
					log.Printf("yggdrasil: activated failback peer %s", u.String())
				}
			}
			y.failbackActive = true
			regularUpSince = time.Time{} // reset
		} else if regularUp && y.failbackActive {
			// Regular peer recovered — start deactivation timer
			if regularUpSince.IsZero() {
				regularUpSince = time.Now()
				log.Println("yggdrasil: regular peer UP, will deactivate failback in ", failbackDeactivateDelay)
			}
			if time.Since(regularUpSince) >= failbackDeactivateDelay {
				log.Println("yggdrasil: deactivating failback peers (regular peer stable)")
				for _, u := range y.failbackPeerURLs {
					if err := y.yggCore.RemovePeer(u, ""); err != nil {
						log.Printf("yggdrasil: failed to remove failback peer %s: %v", u.String(), err)
					} else {
						log.Printf("yggdrasil: deactivated failback peer %s", u.String())
					}
				}
				y.failbackActive = false
				regularUpSince = time.Time{}
			}
		} else if !regularUp && y.failbackActive {
			// Failback active, regular still down — reset deactivation timer
			regularUpSince = time.Time{}
		} else {
			// Regular peer UP, failback not active — normal state
			regularUpSince = time.Time{}
		}
	}
}

// anyRegularConfigPeerUp reports whether any REGULAR config peer is Up: failback
// (?failback=1) peers and dynamic Plan-B tunnel peers (AddPeerURL'd olcrtc/vkturn,
// plus the in-Go vkturn tunnel peer) don't count. This is the failback monitor's
// activation signal — Plan-B tunnels ride carrier rooms that are scarce and
// TTL-bound, so a carrying tunnel must not suppress the cheap config bridges.
func (y *YggdrasilInstance) anyRegularConfigPeerUp(peers []core.PeerInfo) bool {
	for _, p := range peers {
		if !p.Up || y.failbackHosts[p.URI] {
			continue
		}
		// Check by host:port — more robust than full URI match
		u, err := url.Parse(p.URI)
		if err != nil {
			return true
		}
		if y.failbackHosts[u.Host] || y.isDynamicPeerHost(u.Host) {
			continue
		}
		return true
	}
	return false
}

// isDynamicPeerHost reports whether host (host:port) is a Plan-B tunnel peer:
// AddPeerURL'd by the coordinator, or the in-Go vkturn tunnel peer.
func (y *YggdrasilInstance) isDynamicPeerHost(host string) bool {
	if host == "" {
		return false
	}
	if host == y.vkturnPeerHost {
		return true
	}
	y.dynamicPeerMu.Lock()
	defer y.dynamicPeerMu.Unlock()
	return y.dynamicPeerURLs[host] != nil
}

// tunnelPeerMaxBackoff caps the ygg link retry backoff for Plan-B tunnel peers.
// The core's default grows the retry gap exponentially up to >1h, and a tunnel
// helper that resets a few dials in a row (mid-carrier-reconnect, or right after
// a full node restart replays the peers) pushes the gap to minutes — so the peer
// sits configured-but-never-redialed exactly when Plan B is the only path. 5s is
// the minimum the core accepts, and it keeps the re-dial cadence safely under
// the transports' 8s peer-dead watchdog so a healthy helper is never reaped just
// because the node was still backing off.
const tunnelPeerMaxBackoff = "5s"

// normalizeTunnelPeerURL parses a Plan-B tunnel peer URL and caps its link retry
// backoff unless the caller pinned one explicitly. The query is not part of the
// core's link identity, so RemovePeer with the original URL still matches.
func normalizeTunnelPeerURL(peerURL string) (*url.URL, error) {
	u, err := url.Parse(peerURL)
	if err != nil {
		return nil, err
	}
	if q := u.Query(); q.Get("maxbackoff") == "" {
		q.Set("maxbackoff", tunnelPeerMaxBackoff)
		u.RawQuery = q.Encode()
	}
	return u, nil
}

// cellSintf is the virtual source-interface tag that makes the core bind a
// peer socket to the cellular network (see ExternalBindSocketToNetworkTag in
// protect_hooks_native.go and virtualNetTag in the yggdrasil-go fork).
const cellSintf = "net:cell"

// cellTwinPriority deprioritizes the cellular twin links so they carry no
// traffic while the wifi-side link to the same peer is alive. Failover is
// bounded by ironwood's 3s peerTimeout on the dying link.
const cellTwinPriority = "64"

// cellTwinMaxBackoff caps the twin's re-dial backoff: the core's default grows
// past an hour, and a standby stuck in a long backoff is unavailable exactly
// when the wifi uplink dies. 30s keeps radio wakeups rare while cellular
// itself is broken.
const cellTwinMaxBackoff = "30s"

// cellTwin tracks one armed cellular standby twin: the exact URL added to the
// core (its ?priority reflects the current promote state, see the return-path
// failover below), the regular peer it twins, and whether the twin is
// currently promoted to the primary's priority.
type cellTwin struct {
	twin     *url.URL
	orig     *url.URL
	promoted bool
}

// cellTwinURL builds the cellular twin of a regular peer URL. tcp/tls/ws/wss —
// they all dial through linkTCP.dialerFor, which honors the source-interface
// pin; quic/socks don't, and an unpinned twin would just duplicate the wifi
// link. For tcp/tls a hostname is pre-resolved to an IP literal while DNS
// still works: during a wifi-side outage the resolver (which rides the
// default network) is exactly what's broken, and the twin must be able to
// re-dial without it. IPv4 is preferred — it works on v4-only and (via
// 464xlat) v6-only cellular alike; for tls the original hostname is kept as
// SNI. ws/wss keep their hostname untouched — the wss certificate check and
// the HTTP Host header route through it — so their re-dials still need DNS
// (an already-connected twin doesn't re-resolve; accepted gap). Returns nil
// when the peer can't be twinned.
func cellTwinURL(orig *url.URL) *url.URL {
	scheme := strings.ToLower(orig.Scheme)
	switch scheme {
	case "tcp", "tls", "ws", "wss":
	default:
		return nil
	}
	u := *orig
	q := u.Query()
	q.Set("priority", cellTwinPriority)
	if q.Get("maxbackoff") == "" {
		q.Set("maxbackoff", cellTwinMaxBackoff)
	}
	if scheme == "tcp" || scheme == "tls" {
		if host := u.Hostname(); host != "" && net.ParseIP(host) == nil {
			if ip := resolvePreferV4(host); ip != nil {
				if scheme == "tls" && q.Get("sni") == "" {
					q.Set("sni", host)
				}
				u.Host = net.JoinHostPort(ip.String(), u.Port())
			}
		}
	}
	u.RawQuery = q.Encode()
	return &u
}

// resolvePreferV4 resolves host, preferring an IPv4 address (usable on any
// cellular flavor, see cellTwinURL). Nil when resolution fails.
func resolvePreferV4(host string) net.IP {
	ips, err := net.LookupIP(host)
	if err != nil || len(ips) == 0 {
		return nil
	}
	for _, ip := range ips {
		if v4 := ip.To4(); v4 != nil {
			return v4
		}
	}
	return ips[0]
}

// SetCellularUplink adds (available=true) or removes (available=false) the
// cellular standby twins of the regular WAN peers. Called by the Kotlin side
// from its cellular NetworkCallback while the "cellular backup uplink"
// profile option is enabled; idempotent. On a cellular network change
// (lost→available) the twins are rebuilt, re-resolving hostnames.
// Gomobile-exposed.
func (y *YggdrasilInstance) SetCellularUplink(available bool) {
	y.cellMu.Lock()
	defer y.cellMu.Unlock()
	if available == y.cellUplinkOn {
		return
	}
	if !available {
		for _, t := range y.cellTwins {
			if err := y.yggCore.RemovePeer(t.twin, cellSintf); err != nil {
				log.Printf("yggdrasil: cellular uplink: remove twin %s: %v", t.twin.String(), err)
			}
		}
		log.Printf("yggdrasil: cellular uplink lost — removed %d standby twin peer(s)", len(y.cellTwins))
		y.cellTwins = nil
		y.cellUplinkOn = false
		return
	}
	var twins []*cellTwin
	for _, orig := range y.regularPeerURLs {
		if orig.Scheme == "" {
			continue // comment/garbage line from the peer list — not a peer
		}
		t := cellTwinURL(orig)
		if t == nil {
			log.Printf("yggdrasil: cellular uplink: peer %s not twinned (transport doesn't support network pinning)", orig.String())
			continue
		}
		if err := y.yggCore.AddPeer(t, cellSintf); err != nil {
			log.Printf("yggdrasil: cellular uplink: add twin %s: %v", t.String(), err)
			continue
		}
		log.Printf("yggdrasil: cellular uplink: added standby twin %s", t.String())
		twins = append(twins, &cellTwin{twin: t, orig: orig})
	}
	y.cellTwins = twins
	y.cellUplinkOn = true
	log.Printf("yggdrasil: cellular uplink available — %d standby twin peer(s) armed", len(twins))
}

// ── Cellular return-path failover ────────────────────────────────────────────
//
// A standby twin at ?priority=64 only fixes the direction WE send: link
// priority travels in the peer handshake and both sides apply it, so as long
// as the dead wifi link keeps re-dialing often enough to look alive, the
// REMOTE side keeps routing phone-bound traffic onto the "better" priority-0
// wifi link — egress leaves over cellular, the replies never come back (the
// drill signature: twin tx grows, twin rx stays keepalive-flat, exit never
// recovers). The fix is to PROMOTE the twin to the primary's priority while
// the primary demonstrably carries nothing and the exit is unreachable:
// remove + re-add the twin with the new ?priority (only a fresh handshake
// propagates it), after which the links tie on priority and the cost
// tiebreak on both ends picks the live cellular path (a freshly-blipped wifi
// link starts with a doubled-lag penalty). The twin is demoted back to
// standby once the primary demonstrably works again, so mobile-data spend is
// bounded by the outage.
//
// A promote is also judged by its OUTCOME: probe==0 says "exit unreachable",
// not "wifi path bad" — the trigger fires just as readily when the exit node
// itself blips, or when the cellular data path is dead (a link can be Up on a
// SIM that carries nothing to the exit). In those cases the promote can't
// restore the exit, probe stays 0, and the probe-gated demote below would
// never fire — the twin would sit promoted on a dead uplink until a network
// change, wedging routing (a node restart replays it promoted, so even that
// doesn't clear it). Hence the abandon guard: still probe==0 a full
// cellAbandonWindow after the flip → demote back and pause promotes for
// cellAbandonBackoff.
// The failover timing knobs are vars (not consts) only so the integration
// test can shrink them; production never mutates them.
var (
	// cellCheckInterval is how often the failover monitor samples the links.
	cellCheckInterval = mssDetectInterval
	// cellPromoteWindow is how long the exit must be unreachable AND the
	// twin's primary rx-dead before promoting. Long enough for plain
	// same-priority failover (ironwood's ~3s read deadline killing the wifi
	// link) to win first when it can.
	cellPromoteWindow = 9 * time.Second
	// cellDemoteWindow (fast path) is how long the primary must hold ONE
	// established connection — GetPeers Uptime resets on every re-dial, so
	// 5s UP-blips can't fake it — while also having carried bytes recently.
	cellDemoteWindow = 12 * time.Second
	// cellDemoteWindowSlow demotes on connection hold alone (no rx-carry
	// proof). Needed because while both links tie on priority the traffic may
	// simply stay on the (cheaper-by-lag) twin, leaving a healthy primary
	// idle forever. If this demotes onto a zombie link the probe drops and
	// the promote path re-fires — a bounded, slow self-correcting flap.
	cellDemoteWindowSlow = 60 * time.Second
	// cellFlipCooldown is the minimum time between flips of one twin, so a
	// marginal link can't make promote/demote oscillate quickly.
	cellFlipCooldown = 20 * time.Second
	// cellAbandonWindow judges a promote by its outcome: if the exit is STILL
	// continuously unreachable this long after the flip, the promote did not
	// help — the cellular path itself doesn't reach the exit — and keeping the
	// twin promoted only wedges routing on a dead uplink (the demote branch
	// alone can never fire then, because it waits for probe != 0, which the
	// dead promoted path is itself preventing). Long enough for the swap
	// handshake, the tree re-parent and several probe rounds (1s cadence while
	// the exit is down).
	cellAbandonWindow = 20 * time.Second
	// cellAbandonBackoff keeps promote off for a twin after an abandoned
	// attempt. A SIM with no working data fails identically every time;
	// retrying each cooldown would divert a possibly-working wifi path into
	// the dead cellular over and over. A cellular network drop/re-arm clears
	// the state and the backoff with it.
	cellAbandonBackoff = 10 * time.Minute
)

const (
	// cellSwapRetries × cellSwapInterval bounds the re-add retry: RemovePeer
	// only cancels the link, its table entry dies when the link goroutine
	// exits, so an immediate AddPeer races it (ErrLinkAlreadyConfigured).
	cellSwapRetries  = 40
	cellSwapInterval = 50 * time.Millisecond
)

// linkKeyURI is the identity the core's link table (and GetPeers().URI) uses
// for a peer: the URL with the query stripped. A ?priority change therefore
// stays within the same link identity.
func linkKeyURI(u *url.URL) string {
	c := *u
	c.RawQuery = ""
	return c.String()
}

// withPriority returns a copy of u with ?priority=prio.
func withPriority(u *url.URL, prio string) *url.URL {
	c := *u
	q := c.Query()
	q.Set("priority", prio)
	c.RawQuery = q.Encode()
	return &c
}

// primaryPriority is the ?priority the twin's primary peer runs at (peers
// default to 0) — the value a promoted twin must match, not beat: on a tie
// the cost tiebreak lets a recovered primary retake traffic by itself.
func primaryPriority(orig *url.URL) string {
	if p := orig.Query().Get("priority"); p != "" {
		return p
	}
	return "0"
}

// swapTwinPriorityLocked re-adds t's twin link with ?priority=prio — the only
// way to change a link's effective priority, which is fixed at handshake time.
// The brief teardown re-dials over cellular (the side that works mid-outage).
// Caller holds cellMu.
func (y *YggdrasilInstance) swapTwinPriorityLocked(t *cellTwin, prio string) bool {
	next := withPriority(t.twin, prio)
	if err := y.yggCore.RemovePeer(t.twin, cellSintf); err != nil {
		log.Printf("yggdrasil: cellular failover: remove twin %s: %v", t.twin.String(), err)
	}
	for i := 0; i < cellSwapRetries; i++ {
		err := y.yggCore.AddPeer(next, cellSintf)
		if err == nil {
			t.twin = next
			return true
		}
		if err != core.ErrLinkAlreadyConfigured {
			// The old entry is gone but the new one was refused — put the
			// old twin back rather than losing the standby entirely.
			log.Printf("yggdrasil: cellular failover: re-add twin %s: %v", next.String(), err)
			if err := y.yggCore.AddPeer(t.twin, cellSintf); err != nil {
				log.Printf("yggdrasil: cellular failover: restore twin %s: %v", t.twin.String(), err)
			}
			return false
		}
		time.Sleep(cellSwapInterval)
	}
	// Still ErrLinkAlreadyConfigured: the old link never left the table, so
	// the twin is intact at its previous priority — consistent, just retried
	// on a later tick.
	log.Printf("yggdrasil: cellular failover: twin %s held by the old link, will retry", next.String())
	return false
}

// monitorCellFailover drives the promote/demote loop. Runs for the lifetime
// of the instance (idles cheaply while no twins are armed) and, like
// monitorMSS, spans node restarts.
func (y *YggdrasilInstance) monitorCellFailover() {
	ticker := time.NewTicker(cellCheckInterval)
	defer ticker.Stop()

	// Per-twin view of its PRIMARY link (same peer over the default network),
	// keyed by the twin's link URI. Carry is judged on rx GROWTH between two
	// samples of one connection — a link that is merely Up may be a re-dial
	// blip or a zombie (the Plan-B carry-watchdog lesson), but bytes coming
	// back can't lie. A reconnect resets the peer's rx counter (rx < last);
	// that re-bases rxValid without counting as carry, so handshake bytes on
	// a blip never refresh lastCarryAt.
	type primaryState struct {
		lastRx         uint64
		rxValid        bool
		lastCarryAt    time.Time
		lastFlipAt     time.Time
		noPromoteUntil time.Time // set on an abandoned promote (cellAbandonBackoff)
	}
	states := map[string]*primaryState{}
	var probeZeroSince time.Time

	for {
		select {
		case <-y.ctx.Done():
			return
		case <-ticker.C:
		}
		now := time.Now()

		probe := y.GetProbeStatus()
		if probe == 0 {
			if probeZeroSince.IsZero() {
				probeZeroSince = now
			}
		} else {
			probeZeroSince = time.Time{}
		}

		y.cellMu.Lock()
		if !y.cellUplinkOn || len(y.cellTwins) == 0 {
			if len(states) > 0 {
				states = map[string]*primaryState{}
			}
			y.cellMu.Unlock()
			continue
		}

		type linkView struct {
			up     bool
			rx     uint64
			uptime time.Duration
		}
		type linkID struct{ uri, sintf string }
		byID := map[linkID]linkView{}
		for _, p := range y.yggCore.GetPeers() {
			byID[linkID{p.URI, p.SourceInterface}] = linkView{p.Up, p.RXBytes, p.Uptime}
		}

		seen := map[string]bool{}
		for _, t := range y.cellTwins {
			key := linkKeyURI(t.twin)
			seen[key] = true
			st, ok := states[key]
			if !ok {
				// Grace: treat the primary as carrying at arm time so a
				// fresh twin can't promote before a full window of evidence.
				st = &primaryState{lastCarryAt: now}
				states[key] = st
			}
			prim, primOK := byID[linkID{linkKeyURI(t.orig), ""}]
			twin, twinOK := byID[linkID{key, cellSintf}]

			if primOK && prim.up {
				if st.rxValid && prim.rx > st.lastRx+mssRxTickEpsilon {
					st.lastCarryAt = now
				}
				st.lastRx = prim.rx
				st.rxValid = true
			} else {
				st.rxValid = false
			}

			cooldownOver := st.lastFlipAt.IsZero() || now.Sub(st.lastFlipAt) >= cellFlipCooldown
			if !t.promoted {
				exitDeadLong := !probeZeroSince.IsZero() && now.Sub(probeZeroSince) >= cellPromoteWindow
				primaryDeadLong := now.Sub(st.lastCarryAt) >= cellPromoteWindow
				backoffOver := st.noPromoteUntil.IsZero() || now.After(st.noPromoteUntil)
				if exitDeadLong && primaryDeadLong && twinOK && twin.up && cooldownOver && backoffOver {
					log.Printf("yggdrasil: cellular failover: primary for %s carries nothing and exit is unreachable → promoting twin to priority %s",
						linkKeyURI(t.orig), primaryPriority(t.orig))
					if y.swapTwinPriorityLocked(t, primaryPriority(t.orig)) {
						t.promoted = true
						st.lastFlipAt = now
					}
				}
			} else if !probeZeroSince.IsZero() && now.Sub(probeZeroSince) >= cellAbandonWindow &&
				now.Sub(st.lastFlipAt) >= cellAbandonWindow {
				// Outcome check: promoted for a full window, exit still
				// continuously unreachable → the cellular path isn't carrying
				// to the exit. Undo the promote (the standby twin keeps its
				// link) and hold off re-promoting, else this loop would pin
				// routing to a dead uplink forever — probe can't recover
				// through it, and the regular demote below needs probe != 0.
				// lastFlipAt may be zero after a node-restart replay of an
				// already-promoted twin; now.Sub(zero) is huge, so the check
				// still fires once probe-zero accumulates a full window.
				log.Printf("yggdrasil: cellular failover: exit still unreachable %v after promoting twin for %s → demoting twin to standby, promote paused for %v",
					cellAbandonWindow, linkKeyURI(t.orig), cellAbandonBackoff)
				if y.swapTwinPriorityLocked(t, cellTwinPriority) {
					t.promoted = false
					st.lastFlipAt = now
					st.noPromoteUntil = now.Add(cellAbandonBackoff)
				}
			} else if probe != 0 && cooldownOver && primOK && prim.up {
				carriedRecently := now.Sub(st.lastCarryAt) <= cellDemoteWindow
				demoteFast := prim.uptime >= cellDemoteWindow && carriedRecently
				demoteSlow := prim.uptime >= cellDemoteWindowSlow
				if demoteFast || demoteSlow {
					log.Printf("yggdrasil: cellular failover: primary for %s holds again → demoting twin to standby", linkKeyURI(t.orig))
					if y.swapTwinPriorityLocked(t, cellTwinPriority) {
						t.promoted = false
						st.lastFlipAt = now
					}
				}
			}
		}
		for k := range states {
			if !seen[k] {
				delete(states, k)
			}
		}
		y.cellMu.Unlock()
	}
}

// dynamicPeerList snapshots the dynamic peer URLs for re-adding after a node
// restart.
func (y *YggdrasilInstance) dynamicPeerList() []*url.URL {
	y.dynamicPeerMu.Lock()
	defer y.dynamicPeerMu.Unlock()
	out := make([]*url.URL, 0, len(y.dynamicPeerURLs))
	for _, u := range y.dynamicPeerURLs {
		out = append(out, u)
	}
	return out
}

// VK-TURN failback timing.
const (
	vkturnActivateDelay   = 8 * time.Second  // all peers down this long → start tunnel
	vkturnDeactivateDelay = 25 * time.Second // a real peer up this long → stop tunnel
	vkturnCheckInterval   = 2 * time.Second
	vkturnStartupGrace    = 3 * time.Second // settle time after node start before arming failback
)

// SetVkturnFailback configures the VK-TURN tunnel as a last-resort failback and
// launches its monitor. The tunnel is started only when ALL ygg peers (regular
// and failback) are down, and stopped once any peer recovers. Call once after
// NewYggdrasil. No-op if any required field is empty.
func (y *YggdrasilInstance) SetVkturnFailback(peer, hashes, password string, workers int, hashGroup, hashToken string) {
	if peer == "" || hashes == "" || password == "" {
		return
	}
	y.vkturnCfg = &vkturn.Config{
		PeerAddr:    peer,
		VKHashes:    hashes,
		Password:    password,
		Workers:     workers,
		DeviceID:    "sb-ygg",
		CaptchaMode: "auto",
		Fingerprint: "chrome",
		HashGroup:   hashGroup,
		HashToken:   hashToken,
	}
	go y.manageVkturnFailback()
	log.Println("yggdrasil: VK-TURN failback configured (activates when all peers down)")
}

// IsVkturnActive reports whether the VK-TURN failback tunnel is currently active
// (exposed to the UI to show the "Plan B" failback indicator).
func (y *YggdrasilInstance) IsVkturnActive() bool {
	y.vkturnMu.Lock()
	defer y.vkturnMu.Unlock()
	return y.vkturnActive
}

// AddPeerURL peers the ygg core with peerURL (e.g.
// "tcp://127.0.0.1:11099?priority=20"). Used by the olcrtc Plan-B failback, which
// runs an external helper that bridges into ygg via a carrier room: the helper
// exposes a local tcp peer endpoint and ygg peers through it (symmetric with how
// VK-TURN peers its quic tunnel). Gomobile-exposed for the Kotlin OlcrtcFailback.
func (y *YggdrasilInstance) AddPeerURL(peerURL string) error {
	u, err := normalizeTunnelPeerURL(peerURL)
	if err != nil {
		return err
	}
	if err := y.yggCore.AddPeer(u, ""); err != nil {
		return err
	}
	// Mark as a dynamic (Plan-B tunnel) peer so the failback monitor doesn't
	// read it as a regular config peer being up.
	y.dynamicPeerMu.Lock()
	if y.dynamicPeerURLs == nil {
		y.dynamicPeerURLs = make(map[string]*url.URL)
	}
	y.dynamicPeerURLs[u.Host] = u
	y.dynamicPeerMu.Unlock()
	return nil
}

// RemovePeerURL removes a peer previously added with AddPeerURL.
func (y *YggdrasilInstance) RemovePeerURL(peerURL string) error {
	u, err := url.Parse(peerURL)
	if err != nil {
		return err
	}
	// Unmark first: the peer is being retired even if RemovePeer errors.
	y.dynamicPeerMu.Lock()
	delete(y.dynamicPeerURLs, u.Host)
	y.dynamicPeerMu.Unlock()
	return y.yggCore.RemovePeer(u, "")
}

// AnyRealPeerUpExcept reports whether any ygg peer is up, excluding the VK-TURN
// tunnel peer AND any host in extraHosts (a comma-separated list of host:port,
// e.g. the olcrtc tunnel peer + the coordinator-driven vkturn tunnel peer). The
// Plan-B coordinator uses it for recovery: while a Plan-B tunnel is the only thing
// up, the overlay becomes reachable THROUGH it, so the exit probe passes — but no
// REAL peer is up, so the tunnels must NOT tear themselves down (that would
// oscillate). The coordinator drives BOTH olcrtc and vkturn as external peers, so
// it must exclude both their hosts. A comma-separated string keeps this
// gomobile-friendly (no slice marshalling). Gomobile-exposed.
func (y *YggdrasilInstance) AnyRealPeerUpExcept(extraHosts string) bool {
	host := y.vkturnPeerHost
	for _, p := range y.yggCore.GetPeers() {
		if !p.Up {
			continue
		}
		if u, err := url.Parse(p.URI); err == nil {
			if host != "" && u.Host == host {
				continue
			}
			if hostInList(u.Host, extraHosts) {
				continue
			}
		}
		return true
	}
	return false
}

// hostInList reports whether host (host:port) matches any non-empty entry in the
// comma-separated list. Entries are trimmed; empty entries are ignored.
func hostInList(host, list string) bool {
	if host == "" || list == "" {
		return false
	}
	for _, h := range strings.Split(list, ",") {
		if h = strings.TrimSpace(h); h != "" && h == host {
			return true
		}
	}
	return false
}

// UpPeersExcept returns a comma-separated list of "host(uri)" for every ygg peer that
// is currently Up and NOT in extraHosts (nor the internal vkturnPeerHost) — i.e. exactly
// the peers that make AnyRealPeerUpExcept return true. Diagnostic for the Plan-B
// coordinator's recovery decision (which peer is being read as "real recovery").
// Gomobile-exposed.
func (y *YggdrasilInstance) UpPeersExcept(extraHosts string) string {
	host := y.vkturnPeerHost
	var out []string
	for _, p := range y.yggCore.GetPeers() {
		if !p.Up {
			continue
		}
		h := ""
		if u, err := url.Parse(p.URI); err == nil {
			h = u.Host
		}
		if host != "" && h == host {
			continue
		}
		if hostInList(h, extraHosts) {
			continue
		}
		out = append(out, h+"("+p.URI+")")
	}
	return strings.Join(out, ",")
}

// IsPeerUp reports whether the ygg peer at host (host:port) is currently Up. Used by
// the olcrtc Plan-B transport to detect a "zombie" helper: the helper process can
// linger (accept then EOF) after its WB carrier room dies, leaving the ygg peer
// permanently down while the process stays alive — so process-liveness alone is not a
// valid carrying signal; the transport must rotate when the actual peer is down.
// Gomobile-exposed.
func (y *YggdrasilInstance) IsPeerUp(host string) bool {
	if host == "" {
		return false
	}
	for _, p := range y.yggCore.GetPeers() {
		if !p.Up {
			continue
		}
		if u, err := url.Parse(p.URI); err == nil && u.Host == host {
			return true
		}
	}
	return false
}

// PeerRxBytes returns the cumulative received-byte count of the up ygg peer at host
// (host:port), or -1 when that peer is down or absent. The olcrtc Plan-B transport
// uses THIS, not IsPeerUp, to decide whether a helper is really carrying: a zombie
// helper (dead WB room) still accepts the node's re-dial and holds it briefly, so the
// ygg link reads Up with rx=0 (only the handshake tx) for a few seconds before it
// resets — long enough that, with the capped 5s link backoff re-dialing constantly,
// an Up-only check keeps resetting the dead-peer watchdog and the zombie is never
// reaped. A real link accrues rx within ~1s (the remote answers), so gating on rx>0
// distinguishes carry from a link that merely completed a TCP accept. Gomobile-exposed.
func (y *YggdrasilInstance) PeerRxBytes(host string) int64 {
	if host == "" {
		return -1
	}
	for _, p := range y.yggCore.GetPeers() {
		if !p.Up {
			continue
		}
		if u, err := url.Parse(p.URI); err == nil && u.Host == host {
			return int64(p.RXBytes)
		}
	}
	return -1
}

// anyRealPeerUp reports whether any ygg peer except the VK-TURN tunnel peer is up.
func (y *YggdrasilInstance) anyRealPeerUp() bool {
	host := y.vkturnPeerHost
	for _, p := range y.yggCore.GetPeers() {
		if !p.Up {
			continue
		}
		if host != "" {
			if u, err := url.Parse(p.URI); err == nil && u.Host == host {
				continue // the vkturn tunnel peer itself doesn't count
			}
		}
		return true
	}
	return false
}

// manageVkturnFailback escalates to / retracts from the VK-TURN tunnel.
func (y *YggdrasilInstance) manageVkturnFailback() {
	myGen := y.nodeGen.Load()

	// Brief settle so the ygg core is initialized before we poll peers. The
	// activate delay (counting from first observed-down) absorbs normal peer
	// connect time, so a long startup grace isn't needed.
	select {
	case <-time.After(vkturnStartupGrace):
	case <-y.ctx.Done():
		return
	}

	var downSince, upSince time.Time
	ticker := time.NewTicker(vkturnCheckInterval)
	defer ticker.Stop()

	for {
		select {
		case <-y.ctx.Done():
			return
		case <-ticker.C:
		}
		if y.nodeGen.Load() != myGen {
			return
		}

		up := y.anyRealPeerUp()

		if !y.vkturnActive {
			if up {
				downSince = time.Time{}
				continue
			}
			if downSince.IsZero() {
				downSince = time.Now()
				continue
			}
			if time.Since(downSince) >= vkturnActivateDelay {
				y.activateVkturn()
				downSince = time.Time{}
			}
		} else {
			// The tunnel self-heals a dead relay internally now (stable endpoint),
			// so the monitor only retracts the tunnel when a REAL peer recovers.
			if !up {
				upSince = time.Time{}
				continue
			}
			if upSince.IsZero() {
				upSince = time.Now()
				log.Printf("yggdrasil: real peer UP, will stop VK-TURN in %s", vkturnDeactivateDelay)
				continue
			}
			if time.Since(upSince) >= vkturnDeactivateDelay {
				y.deactivateVkturn()
				upSince = time.Time{}
			}
		}
	}
}

// activateVkturn starts the failback tunnel and peers a quic:// link through it.
// Returns true if the tunnel became active. (Legacy in-process path; the unified
// Kotlin coordinator drives Start/Stop directly and does not use this.)
func (y *YggdrasilInstance) activateVkturn() bool {
	y.vkturnMu.Lock()
	defer y.vkturnMu.Unlock()
	if y.vkturnActive || y.vkturnCfg == nil {
		return false
	}
	log.Println("yggdrasil: all peers DOWN — activating VK-TURN tunnel failback")
	t, err := vkturn.StartTunnel(y.vkturnCfg)
	if err != nil {
		log.Printf("yggdrasil: VK-TURN start failed: %v", err)
		return false
	}
	u, err := normalizeTunnelPeerURL("quic://" + t.LocalEndpoint() + "?priority=20")
	if err != nil {
		log.Printf("yggdrasil: VK-TURN peer URL parse: %v", err)
		t.Stop()
		return false
	}
	if err := y.yggCore.AddPeer(u, ""); err != nil {
		log.Printf("yggdrasil: add VK-TURN peer failed: %v", err)
		t.Stop()
		return false
	}
	y.vkturnTunnel = t
	y.vkturnPeerURL = u
	y.vkturnPeerHost = u.Host
	y.vkturnActive = true
	log.Printf("yggdrasil: VK-TURN failback ACTIVE, peer %s", u.String())
	return true
}

func (y *YggdrasilInstance) deactivateVkturn() {
	y.vkturnMu.Lock()
	defer y.vkturnMu.Unlock()
	if !y.vkturnActive {
		return
	}
	log.Println("yggdrasil: peers recovered — deactivating VK-TURN tunnel")
	if y.vkturnPeerURL != nil {
		if err := y.yggCore.RemovePeer(y.vkturnPeerURL, ""); err != nil {
			log.Printf("yggdrasil: remove VK-TURN peer failed: %v", err)
		}
	}
	if y.vkturnTunnel != nil {
		y.vkturnTunnel.Stop()
		y.vkturnTunnel = nil
	}
	y.vkturnActive = false
	y.vkturnPeerURL = nil
	y.vkturnPeerHost = ""
}

// monitorPeers periodically logs the status of Yggdrasil peers
// to help diagnose connectivity issues.
func (y *YggdrasilInstance) monitorPeers() {
	myGen := y.nodeGen.Load()

	// Check peers shortly after startup
	select {
	case <-time.After(peerCheckDelay):
	case <-y.ctx.Done():
		return
	}
	y.logPeerStatus()

	// Then check every 30 seconds
	ticker := time.NewTicker(30 * time.Second)
	defer ticker.Stop()
	for {
		// Exit if node was restarted (new goroutine will be launched)
		if y.nodeGen.Load() != myGen {
			return
		}
		select {
		case <-ticker.C:
			y.logPeerStatus()
		case <-y.ctx.Done():
			return
		}
	}
}

// ── MTU black-hole mitigation via reactive TCP MSS clamping ──────────────────
//
// An L2/tunnel MTU black-hole (small packets pass, full-size ones are silently
// dropped) makes a peer link freeze: rx stops growing while the link reads Up
// and we keep pushing bytes out. No rotation or reconnect helps — a fresh socket
// rides the same broken path. The detector (monitorMSS) catches this as "rx
// frozen while tx still active" on any real carrier, which holds even when the
// exit probe is small enough to still slip through the hole (so probe stays
// "up"); the older total-outage regime (probe==0, everything frozen) is kept as
// an OR. The fix is to clamp the advertised TCP MSS so peers only ever send
// segments small enough to survive the reduced path MTU. We do it REACTIVELY
// (only once a black-hole is detected) so the
// unusual MSS is not a permanent DPI fingerprint, and we tie its lifetime to the
// network: cleared on a network change (presumption of innocence) or after a TTL,
// then re-armed by the detector if the hole is still there. The clamp itself is
// applied in ExternalDialerControl (protect_hooks_native.go) to every new peer
// TCP socket while mssClamp is non-zero.
var (
	// mssClamp is the MSS (bytes) to force on new peer TCP sockets, or 0 = off.
	mssClamp atomic.Int32
	// mssClampSetAt is the UnixNano when the current rung was engaged (TTL + the
	// per-rung step window are both measured from it).
	mssClampSetAt atomic.Int64
	// mssDetectorOff disables the whole detector (profile knob mssClamp,
	// default on — the zero value keeps it enabled). Escape hatch for a
	// network/carrier where the detector misfires; like the clamp itself it is
	// global, keyed to the physical network rather than a core generation.
	mssDetectorOff atomic.Bool
)

// SetMSSDetector enables or disables the reactive MSS-clamp detector (the
// profile's mssClamp knob, also settable from the subscription). Disabling
// lifts an active clamp and re-dials unclamped immediately — "off" must not
// leave connections pinned to a reduced MSS until the TTL.
func (y *YggdrasilInstance) SetMSSDetector(enabled bool) {
	if mssDetectorOff.Swap(!enabled) == !enabled {
		return
	}
	if enabled {
		log.Println("yggdrasil: MSS black-hole detector enabled")
		return
	}
	log.Println("yggdrasil: MSS black-hole detector disabled")
	if mssClamp.Swap(0) > 0 {
		mssClampSetAt.Store(0)
		if y.yggCore != nil {
			log.Println("yggdrasil: active MSS clamp lifted → re-dialing unclamped")
			y.yggCore.RetryPeersNow()
		}
	}
}

const (
	// mssDetectInterval is how often the black-hole detector samples peers. Kept
	// short so the clamp can arm before ygg's own link timeout (~6s) tears a
	// hard-black-holed sole carrier down — once it's DOWN the up-and-frozen arm
	// signal is gone.
	mssDetectInterval = 3 * time.Second
	// mssFreezeWindow is how long a carrier's rx must stay put before we first
	// call it a black-hole (guards against a false arm). A couple of ticks.
	mssFreezeWindow = 6 * time.Second
	// mssStepWindow is the shorter per-rung wait: we already know there's a hole,
	// so if the current rung's MSS doesn't unstick rx within this window we step
	// down to the next one.
	mssStepWindow = 6 * time.Second
	// mssClampTTL is how long a clamp lasts (across all rungs) before we drop it
	// and re-dial unclamped; the detector re-arms if the hole is still there.
	mssClampTTL = 30 * time.Minute
	// mssRecentCarryWindow bounds the "fast drop" arm path: we only try the MSS
	// ladder when a carrier was working within this window, so a cold start into
	// a permanently-dead net doesn't endlessly walk the ladder.
	mssRecentCarryWindow = 25 * time.Second
	// mssRxTickEpsilon is the per-tick rx growth (bytes) above which a carrier
	// counts as actually receiving. Below it (e.g. only ygg keepalive trickle)
	// the carrier's rx is treated as frozen.
	mssRxTickEpsilon = 256
	// mssTxTickFloor is the per-tick tx growth (bytes) above which a carrier
	// counts as actively sending. This separates a real black-hole (we keep
	// pushing bytes out, nothing comes back) from an idle link (both flat).
	mssTxTickFloor = 256
)

// mssLadder is the sequence of TCP MSS values the clamp steps DOWN through while
// a black-hole persists. The values mirror the MSS of ubiquitous real-world
// access types (≈1440-MTU WireGuard/PPPoE, 1400 VPN, 1340, 1280 IPv6 tunnels)
// and bottom out below the IPv6 minimum-MTU MSS (1280-40-20=1220), so the floor
// is guaranteed to traverse any conformant path. Stepping progressively smaller
// MSS on a stuck path is exactly what an OS PLPMTUD black-hole recovery does
// (RFC 4821) and what a real host behind a small-MTU link looks like, so neither
// the values nor the step-down pattern stand out. A small per-episode jitter is
// subtracted uniformly across the ladder so the fleet doesn't cluster on one MSS
// while any single session still presents one stable value (like a real MTU).
var mssLadder = []int32{1400, 1360, 1300, 1240, 1200}

// ClearMssClamp lifts the MSS clamp — called from Kotlin on a network change,
// just before it retries peers (which re-dials them unclamped). Safe to call
// when no clamp is set.
func (y *YggdrasilInstance) ClearMssClamp() {
	if mssClamp.Swap(0) > 0 {
		mssClampSetAt.Store(0)
		log.Println("yggdrasil: network changed → MSS clamp cleared")
	}
}

// monitorMSS watches for an MTU black-hole and arms/steps/disarms the reactive
// MSS clamp. Runs for the lifetime of the instance (survives node restarts — the
// clamp is a global keyed to the physical network, not to a core generation).
func (y *YggdrasilInstance) monitorMSS() {
	ticker := time.NewTicker(mssDetectInterval)
	defer ticker.Stop()

	// Per-carrier traffic state, updated every tick. rxFrozenSince marks when rx
	// stopped growing meaningfully; lastTxActiveAt marks when we last pushed real
	// bytes out. A carrier "stalled" (the black-hole fingerprint) = rx frozen for
	// the window while tx was active within it: we keep sending, nothing comes
	// back — true whether or not the small exit probe still slips through.
	type carrierState struct {
		lastRx, lastTx uint64
		rxFrozenSince  time.Time // zero = rx moving
		lastTxActiveAt time.Time // zero = never actively sent
		present        bool
	}
	states := map[string]*carrierState{}
	rung := -1         // index into mssLadder; -1 = not clamped
	jitter := int32(0) // per-episode, held constant across the ladder

	// sample refreshes per-carrier rx/tx deltas from the current peer list.
	sample := func(now time.Time) {
		for _, st := range states {
			st.present = false
		}
		for _, p := range y.yggCore.GetPeers() {
			if !p.Up || (p.RXBytes == 0 && p.TXBytes == 0) {
				continue
			}
			host := ""
			if u, err := url.Parse(p.URI); err == nil {
				host = u.Host
			}
			// Plan-B tunnel peers have their own carry watchdog; a black-hole is
			// a property of the physical path, judged on the real peers.
			if y.isDynamicPeerHost(host) {
				continue
			}
			st, ok := states[p.URI]
			if !ok {
				st = &carrierState{lastRx: p.RXBytes, lastTx: p.TXBytes}
				states[p.URI] = st
			} else {
				if p.RXBytes > st.lastRx+mssRxTickEpsilon {
					st.rxFrozenSince = time.Time{} // receiving → not frozen
				} else if st.rxFrozenSince.IsZero() {
					st.rxFrozenSince = now
				}
				if p.TXBytes > st.lastTx+mssTxTickFloor {
					st.lastTxActiveAt = now
				}
				st.lastRx = p.RXBytes
				st.lastTx = p.TXBytes
			}
			st.present = true
		}
		for uri, st := range states {
			if !st.present {
				delete(states, uri)
			}
		}
	}

	// holeSuspected decides, from the current per-carrier state, whether an MTU
	// black-hole is in effect. window is how long rx must have been frozen.
	//   - clean MSS hole: ANY carrier stalled (rx frozen + tx active) — catches
	//     the case where small exit probes still pass, so probe stays "up".
	//   - total outage:   probe==0 AND every carrier's rx frozen (the incident
	//     regime, where nothing — not even the probe — gets through).
	holeSuspected := func(now time.Time, window time.Duration) bool {
		anyCarrier := false
		allRxFrozen := true
		anyStall := false
		for _, st := range states {
			anyCarrier = true
			rxFrozen := !st.rxFrozenSince.IsZero() && now.Sub(st.rxFrozenSince) >= window
			if !rxFrozen {
				allRxFrozen = false
			}
			txRecent := !st.lastTxActiveAt.IsZero() && now.Sub(st.lastTxActiveAt) <= window
			if rxFrozen && txRecent {
				anyStall = true
			}
		}
		if !anyCarrier {
			return false
		}
		return anyStall || (y.GetProbeStatus() == 0 && allRxFrozen)
	}

	// anyCarrying reports whether any real (non-tunnel) peer is Up AND has
	// received bytes — i.e. a link that actually established and carries. A peer
	// that is merely Up with rx==0 (its handshake bytes are being black-holed at
	// the current clamp rung) does NOT count.
	anyCarrying := func() bool {
		for _, p := range y.yggCore.GetPeers() {
			if !p.Up || p.RXBytes == 0 {
				continue
			}
			host := ""
			if u, err := url.Parse(p.URI); err == nil {
				host = u.Host
			}
			if y.isDynamicPeerHost(host) {
				continue
			}
			return true
		}
		return false
	}

	// engage applies mssLadder[rung]-jitter and forces a fresh dial so the new
	// MSS lands in every peer's SYN; the fresh traffic state avoids re-stepping
	// off pre-clamp history.
	engage := func(now time.Time) {
		mssClamp.Store(mssLadder[rung] - jitter)
		mssClampSetAt.Store(now.UnixNano())
		states = map[string]*carrierState{}
	}

	var lastCarryingAt time.Time // last tick a real carrier had rx>0
	var probeZeroSince time.Time // when the exit probe first read 0 (zero = up)

	for {
		select {
		case <-y.ctx.Done():
			return
		case <-ticker.C:
		}
		if mssDetectorOff.Load() {
			// Disabled: drop all detector state so a later re-enable starts
			// from fresh observations instead of stale freeze timestamps.
			if rung >= 0 || len(states) > 0 {
				rung = -1
				states = map[string]*carrierState{}
			}
			lastCarryingAt, probeZeroSince = time.Time{}, time.Time{}
			continue
		}
		now := time.Now()
		sample(now)

		if anyCarrying() {
			lastCarryingAt = now
		}
		if y.GetProbeStatus() == 0 {
			if probeZeroSince.IsZero() {
				probeZeroSince = now
			}
		} else {
			probeZeroSince = time.Time{}
		}

		// External clear (network change via ClearMssClamp) → reset the ladder.
		if rung >= 0 && mssClamp.Load() == 0 {
			rung = -1
			states = map[string]*carrierState{}
		}

		if rung < 0 {
			// Arm at the top rung on either signature:
			//   - stall: an established carrier is up but rx-frozen while tx is
			//     active (or probe==0 with everything frozen), OR
			//   - fast drop: the exit went unreachable and NO carrier is left,
			//     shortly after one was carrying. A hard black-hole kills the sole
			//     carrier's link (and its re-dial handshake) faster than the
			//     up-and-frozen signature can form, so we'd otherwise never arm.
			//     Trying the MSS ladder here is a cheap, self-clearing recovery
			//     tactic; if it's an ordinary outage (no MTU hole) the peer
			//     re-establishes at the top rung and the ladder simply stops.
			armStall := holeSuspected(now, mssFreezeWindow)
			armDrop := !probeZeroSince.IsZero() && now.Sub(probeZeroSince) >= mssFreezeWindow &&
				!anyCarrying() && !lastCarryingAt.IsZero() &&
				now.Sub(lastCarryingAt) <= mssRecentCarryWindow
			if armStall || armDrop {
				rung = 0
				jitter = int32(mrand.Intn(8))
				engage(now)
				why := "rx frozen while tx active"
				if !armStall {
					why = "exit unreachable, carrier dropped under load"
				}
				log.Printf("yggdrasil: MTU black-hole suspected (%s) → MSS clamp %d, re-dialing", why, mssClamp.Load())
				y.yggCore.RetryPeersNow()
			}
			continue
		}

		// Clamped. TTL across all rungs: drop and re-dial unclamped; the detector
		// re-arms from the top if the hole is still there.
		if setAt := mssClampSetAt.Load(); setAt > 0 &&
			now.UnixNano()-setAt > mssClampTTL.Nanoseconds() {
			mssClamp.Store(0)
			mssClampSetAt.Store(0)
			rung = -1
			states = map[string]*carrierState{}
			log.Println("yggdrasil: MSS clamp expired (TTL) → re-dialing unclamped")
			y.yggCore.RetryPeersNow()
			continue
		}

		// Step DOWN a rung (mimics OS PLPMTUD black-hole recovery), holding at the
		// floor, when — after this rung has been in effect for the step window —
		// either:
		//   - an established carrier is still stalled (rx frozen, holeSuspected), OR
		//   - NO carrier is carrying at all: the re-dial at this rung can't even
		//     complete its handshake (its large packets are being dropped), so the
		//     rung is still too big. Without this, a sole carrier whose handshake
		//     is black-holed goes DOWN, the detector loses its only signal, and the
		//     ladder would stall above the rung that would let the link back up.
		sinceRung := now.UnixNano() - mssClampSetAt.Load()
		windowElapsed := sinceRung >= mssStepWindow.Nanoseconds()
		stalled := holeSuspected(now, mssStepWindow)
		stuck := windowElapsed && !anyCarrying()
		if (stalled || stuck) && rung < len(mssLadder)-1 {
			rung++
			engage(now)
			log.Printf("yggdrasil: MSS clamp still black-holed → stepping down to %d, re-dialing", mssClamp.Load())
			y.yggCore.RetryPeersNow()
		}
	}
}

// logPeerStatus logs the current state of all peers and gVisor TCP stats.
func (y *YggdrasilInstance) logPeerStatus() {
	// Log gVisor TCP stats to diagnose stack exhaustion.
	// NOTE: do NOT lock y.access here — this method is called from Close()
	// which already holds y.access, and Go mutexes are not reentrant.
	s := y.gStack
	if s != nil {
		tcpStats := s.Stats().TCP
		log.Printf("yggdrasil: gvisor tcp: established=%d connected=%d failedAttempts=%d | socks goroutines=%d",
			tcpStats.CurrentEstablished.Value(),
			tcpStats.CurrentConnected.Value(),
			tcpStats.FailedConnectionAttempts.Value(),
			y.activeSocksConns.Load())
	}

	// Log Yggdrasil routing state
	selfInfo := y.yggCore.GetSelf()
	paths := y.yggCore.GetPaths()
	sessions := y.yggCore.GetSessions()
	tree := y.yggCore.GetTree()
	log.Printf("yggdrasil: routing: entries=%d paths=%d sessions=%d tree=%d",
		selfInfo.RoutingEntries, len(paths), len(sessions), len(tree))

	peers := y.yggCore.GetPeers()
	if len(peers) == 0 {
		log.Println("yggdrasil: no peers configured")
		return
	}

	// Find top traffic peer for quick summary
	var topPeerURI string
	var topRX uint64
	var totalRX, totalTX uint64
	for _, p := range peers {
		if p.Up {
			totalRX += p.RXBytes
			totalTX += p.TXBytes
			if p.RXBytes > topRX {
				topRX = p.RXBytes
				topPeerURI = p.URI
			}
		}
	}
	if totalRX > 0 && topRX > 0 {
		pct := topRX * 100 / totalRX
		log.Printf("yggdrasil: traffic: top peer %s carries %d%% of rx (%d/%d bytes)",
			topPeerURI, pct, topRX, totalRX)
	}

	for _, p := range peers {
		status := "DOWN"
		if p.Up {
			status = "UP"
		}
		errStr := ""
		if p.LastError != nil {
			errStr = fmt.Sprintf(", lastError=%v (at %s)", p.LastError, p.LastErrorTime.Format("15:04:05"))
		}
		log.Printf("yggdrasil: peer %s status=%s, uptime=%s, rx=%d tx=%d, latency=%s%s",
			p.URI, status, p.Uptime.Round(time.Second), p.RXBytes, p.TXBytes, p.Latency, errStr)
	}
}

// yggToStack reads IPv6 packets from Yggdrasil and injects them into gVisor.
// Takes explicit rwc/chanEP so bridge restart can launch new goroutines
// with new components while old goroutines drain on old ones.
// The gen parameter is the bridge generation at launch time; if bridgeGen
// has been incremented (by a bridge restart), this goroutine exits so the
// new one becomes the sole reader.
func (y *YggdrasilInstance) yggToStack(rwc *ipv6rwc.ReadWriteCloser, chanEP *channel.Endpoint, gen int64) {
	buf := make([]byte, 65535)
	for {
		n, err := rwc.Read(buf)
		if err != nil {
			select {
			case <-y.ctx.Done():
				return
			default:
				log.Printf("yggdrasil: rwc read error: %v", err)
				return
			}
		}
		// Check if bridge was restarted while we were blocked in Read.
		// If so, a new goroutine is the active reader — exit.
		if y.bridgeGen.Load() != gen {
			return
		}
		if n < 40 {
			continue
		}
		pkt := stack.NewPacketBuffer(stack.PacketBufferOptions{
			Payload: buffer.MakeWithData(buf[:n]),
		})
		chanEP.InjectInbound(header.IPv6ProtocolNumber, pkt)
		pkt.DecRef()
	}
}

// stackToYgg reads IPv6 packets from gVisor and writes them to Yggdrasil.
// Takes explicit rwc/chanEP so bridge restart can launch new goroutines
// with new components while old goroutines drain on old ones.
func (y *YggdrasilInstance) stackToYgg(rwc *ipv6rwc.ReadWriteCloser, chanEP *channel.Endpoint) {
	for {
		pkt := chanEP.ReadContext(y.ctx)
		if pkt == nil {
			return
		}
		pktData := pkt.ToView().AsSlice()
		if _, err := rwc.Write(pktData); err != nil {
			select {
			case <-y.ctx.Done():
				pkt.DecRef()
				return
			default:
				log.Printf("yggdrasil: rwc write error: %v", err)
			}
		}
		pkt.DecRef()
	}
}

// RetryPeers forces reconnection to all peers. Call this after VPN
// is fully initialized with route exclusions, so that peer connections
// bypass the VPN tunnel.
func (y *YggdrasilInstance) RetryPeers() {
	log.Println("yggdrasil: retrying peer connections (post-VPN init)")
	y.yggCore.RetryPeersNow()
}

// probeInterval returns the current probe interval: fast (1s) if any
// configured node is unreachable, slow (10s) if all are reachable.
func (y *YggdrasilInstance) probeInterval() time.Duration {
	allUp := y.mainReachable.Load() && (!y.hasRuNode || y.ruReachable.Load())
	if allUp {
		return probeIntervalSlow
	}
	return probeIntervalFast
}

// maybeRecover checks if auto-recovery should be triggered.
// Called from probeLoop on each probe failure. Escalation strategy:
//   - Attempt 1: RetryPeersNow() — force peer reconnection
//   - Attempt 2+: restartBridge()/restartNode() — recreate gVisor stack + ipv6rwc
//     ONLY when there are no live ygg sessions (a genuine local fault). With
//     sessions live, the exit is unreachable end-to-end (exit-side) and a local
//     restart would only tear down the working mesh — so we hold and re-dial.
//
// If ANY probe is down but peers are UP for longer than recoveryThreshold,
// triggers the next escalation level.
func (y *YggdrasilInstance) maybeRecover() {
	// Check if any peer is actually UP
	hasPeerUp := false
	for _, p := range y.yggCore.GetPeers() {
		if p.Up {
			hasPeerUp = true
			break
		}
	}
	if !hasPeerUp {
		return // Peers are genuinely down, recovery won't help
	}

	now := time.Now()
	y.recoveryMu.Lock()
	defer y.recoveryMu.Unlock()

	// Track when probes first went down
	if y.probeDownSince.IsZero() {
		y.probeDownSince = now
		return
	}

	// Check if enough time has passed
	downDuration := now.Sub(y.probeDownSince)
	if downDuration < recoveryThreshold {
		return
	}

	// Check cooldown
	if !y.lastRecoveryAt.IsZero() && now.Sub(y.lastRecoveryAt) < recoveryCooldown {
		return
	}

	y.lastRecoveryAt = now
	y.probeDownSince = now // Reset for next cycle
	y.recoveryAttempt++

	// Log gVisor stats at recovery time for diagnostics
	y.access.Lock()
	s := y.gStack
	y.access.Unlock()
	tcpEstab, tcpConn, tcpFailed := uint64(0), uint64(0), uint64(0)
	if s != nil {
		tcpEstab = s.Stats().TCP.CurrentEstablished.Value()
		tcpConn = s.Stats().TCP.CurrentConnected.Value()
		tcpFailed = s.Stats().TCP.FailedConnectionAttempts.Value()
	}

	if y.recoveryAttempt == 1 {
		// First attempt: just retry peers
		log.Printf("yggdrasil: auto-recovery [attempt %d]: probes down for %s with peers UP, retrying peers (tcp: estab=%d conn=%d failed=%d socks=%d)",
			y.recoveryAttempt, downDuration.Round(time.Second), tcpEstab, tcpConn, tcpFailed, y.activeSocksConns.Load())
		y.yggCore.RetryPeersNow()
		return
	}

	// Beyond the first cheap peer re-dial, the heavier escalations (bridge/node
	// restart) only fix a LOCAL fault: a corrupted routing table or a wedged
	// gVisor stack that can't form sessions. If we still have live ygg sessions,
	// the local stack is healthy and the exit is unreachable end-to-end — an
	// exit-side / path-beyond-peer problem that a local restart cannot fix and
	// would only make worse, by tearing down the working mesh and forcing a
	// re-convergence storm (observed 2026-08-12: bridge restarts ×4 → full node
	// restart → paths=0 while sessions had been healthy). So hold: keep re-dialing
	// peers cheaply and let exit-node failover pick a reachable exit.
	sessions := len(y.yggCore.GetSessions())
	if sessions > 0 {
		log.Printf("yggdrasil: auto-recovery [attempt %d]: exit unreachable but %d ygg session(s) live — local mesh OK, holding (no restart), retrying peers (tcp: estab=%d conn=%d failed=%d socks=%d)",
			y.recoveryAttempt, sessions, tcpEstab, tcpConn, tcpFailed, y.activeSocksConns.Load())
		y.yggCore.RetryPeersNow()
		return
	}

	// sessions == 0: the local mesh genuinely can't form any session — a real
	// local fault where a restart is warranted.
	if y.recoveryAttempt >= nodeRestartThreshold && y.recoveryAttempt%nodeRestartThreshold == 0 {
		// Maximum escalation: full node restart (core.Stop + core.New)
		log.Printf("yggdrasil: auto-recovery [attempt %d]: no sessions, bridge restarts not helping, FULL NODE RESTART (tcp: estab=%d conn=%d failed=%d socks=%d)",
			y.recoveryAttempt, tcpEstab, tcpConn, tcpFailed, y.activeSocksConns.Load())
		y.restartNodeLocked()
	} else {
		// Escalation: full bridge restart (recreate ipv6rwc + gVisor stack)
		log.Printf("yggdrasil: auto-recovery [attempt %d]: no sessions, RetryPeersNow didn't help, restarting bridge (tcp: estab=%d conn=%d failed=%d socks=%d)",
			y.recoveryAttempt, tcpEstab, tcpConn, tcpFailed, y.activeSocksConns.Load())
		y.restartBridgeLocked()
	}
}

// resetRecoveryTimer clears the probe-down timer when probes recover.
// The attempt counter is only fully reset if probes have been stable
// for recoveryStabilityWindow since the last recovery action. This
// prevents rapid down/up cycles from resetting the escalation counter,
// ensuring we escalate to bridge restart when RetryPeersNow only gives
// temporary relief.
func (y *YggdrasilInstance) resetRecoveryTimer() {
	y.recoveryMu.Lock()
	y.probeDownSince = time.Time{}
	if y.recoveryAttempt > 0 && !y.lastRecoveryAt.IsZero() &&
		time.Since(y.lastRecoveryAt) < recoveryStabilityWindow {
		// Probes recovered too quickly after last recovery — keep the
		// elevated attempt counter so next failure escalates.
		y.recoveryMu.Unlock()
		return
	}
	y.recoveryAttempt = 0
	y.recoveryMu.Unlock()
}

// restartBridgeLocked recreates the gVisor stack + bridge goroutines while
// keeping the Yggdrasil core, ipv6rwc, and SOCKS5 listener alive.
// The same rwc is reused — we MUST NOT close it because ipv6rwc.Close()
// shuts down the entire Yggdrasil core (core.Close + core.Stop).
// MUST be called with recoveryMu held.
func (y *YggdrasilInstance) restartBridgeLocked() {
	oldStack := y.gStack

	// 1. Increment bridge generation so old yggToStack goroutine exits
	//    after its next rwc.Read() returns.
	gen := y.bridgeGen.Add(1)

	// 2. Create new gVisor stack
	newChanEP := channel.New(4096, 65535, "")
	newStack := stack.New(stack.Options{
		NetworkProtocols:   []stack.NetworkProtocolFactory{ipv6.NewProtocol},
		TransportProtocols: []stack.TransportProtocolFactory{gTCP.NewProtocol},
	})

	if tcpipErr := newStack.CreateNIC(yggNICID, newChanEP); tcpipErr != nil {
		log.Printf("yggdrasil: bridge restart: create NIC failed: %v", tcpipErr)
		newStack.Close()
		return
	}

	// Add our Yggdrasil address to the new NIC
	yggAddr := y.yggCore.Address()
	addr, _ := netip.AddrFromSlice(yggAddr)
	addrBytes := addr.As16()
	protoAddr := tcpip.ProtocolAddress{
		Protocol:          ipv6.ProtocolNumber,
		AddressWithPrefix: tcpip.AddrFromSlice(addrBytes[:]).WithPrefix(),
	}
	if tcpipErr := newStack.AddProtocolAddress(yggNICID, protoAddr, stack.AddressProperties{}); tcpipErr != nil {
		log.Printf("yggdrasil: bridge restart: add address failed: %v", tcpipErr)
		newStack.Close()
		return
	}

	newStack.SetRouteTable([]tcpip.Route{{
		Destination: header.IPv6EmptySubnet,
		NIC:         yggNICID,
	}})

	// 3. Swap in new stack (under access lock). Keep same rwc.
	y.access.Lock()
	y.gStack = newStack
	y.chanEP = newChanEP
	y.access.Unlock()

	// 4. Close old stack — old stackToYgg exits (ReadContext returns nil)
	if oldStack != nil {
		oldStack.Close()
	}

	// 5. Also retry peers to rebuild the routing tree
	y.yggCore.RetryPeersNow()

	// 6. Start new bridge goroutines with SAME rwc + new stack
	go y.yggToStack(y.rwc, newChanEP, gen)
	go y.stackToYgg(y.rwc, newChanEP)

	log.Println("yggdrasil: bridge restarted successfully")
}

// restartNodeLocked performs a full Yggdrasil node restart: stops the old core,
// creates a new one with the same private key, re-adds all peers, and rebuilds
// the gVisor stack + bridge. This fixes routing table corruption that persists
// across bridge restarts.
// MUST be called with recoveryMu held.
func (y *YggdrasilInstance) restartNodeLocked() {
	// 1. Stop multicast
	y.access.Lock()
	if y.mcast != nil {
		y.mcast.Stop()
		y.mcast = nil
	}
	oldStack := y.gStack
	oldRWC := y.rwc
	oldCore := y.yggCore
	y.access.Unlock()

	// 2. Increment bridge gen to stop old bridge goroutines
	y.bridgeGen.Add(1)

	// 3. Close old gVisor stack
	if oldStack != nil {
		oldStack.Close()
	}

	// 4. Close old rwc + core (ipv6rwc.Close → core.Close → core.Stop)
	if oldRWC != nil {
		oldRWC.Close()
	} else if oldCore != nil {
		oldCore.Stop()
	}

	// 5. Create new core with same private key
	cert, err := generateTLSCert(y.privateKey)
	if err != nil {
		log.Printf("yggdrasil: node restart FAILED (TLS cert): %v", err)
		return
	}

	newCore, err := core.New(cert, &yggdrasilLogger{})
	if err != nil {
		log.Printf("yggdrasil: node restart FAILED (new core): %v", err)
		return
	}

	// 6. Re-add regular peers
	for _, u := range y.regularPeerURLs {
		if err := newCore.AddPeer(u, ""); err != nil {
			log.Printf("yggdrasil: node restart: failed to re-add peer %s: %v", u.String(), err)
		}
	}

	// 6b. Re-add the Plan-B tunnel peers. The new core starts with an empty peer
	// list, and the Kotlin coordinator has no way to notice the core was replaced
	// under it — it would keep believing its tunnels are peered while ygg no longer
	// knows them, so Plan B would burn carrier rooms carrying nothing. This restart
	// path runs exactly during a sustained outage, i.e. whenever Plan B matters.
	dyn := y.dynamicPeerList()
	for _, u := range dyn {
		if err := newCore.AddPeer(u, ""); err != nil {
			log.Printf("yggdrasil: node restart: failed to re-add tunnel peer %s: %v", u.String(), err)
		}
	}
	// The legacy in-process VK-TURN peer (bypassed when the coordinator owns
	// vkturn) is dynamic too.
	y.vkturnMu.Lock()
	vkURL := y.vkturnPeerURL
	vkActive := y.vkturnActive
	y.vkturnMu.Unlock()
	if vkActive && vkURL != nil {
		if err := newCore.AddPeer(vkURL, ""); err != nil {
			log.Printf("yggdrasil: node restart: failed to re-add VK-TURN peer: %v", err)
		}
	}
	readded := len(dyn)
	if vkActive && vkURL != nil {
		readded++
	}
	if readded > 0 {
		log.Printf("yggdrasil: node restart: re-added %d tunnel peer(s)", readded)
	}

	// 6c. Re-add the cellular standby twins — same reasoning as 6b: the new
	// core starts with an empty peer list, and the Kotlin side only re-issues
	// SetCellularUplink on a network callback, not on a node restart.
	y.cellMu.Lock()
	cellTwins := append([]*cellTwin(nil), y.cellTwins...)
	y.cellMu.Unlock()
	for _, t := range cellTwins {
		if err := newCore.AddPeer(t.twin, cellSintf); err != nil {
			log.Printf("yggdrasil: node restart: failed to re-add cellular twin %s: %v", t.twin.String(), err)
		}
	}
	if len(cellTwins) > 0 {
		log.Printf("yggdrasil: node restart: re-added %d cellular twin peer(s)", len(cellTwins))
	}

	// 7. Create new rwc + gVisor stack
	newRWC := ipv6rwc.NewReadWriteCloser(newCore)

	newChanEP := channel.New(4096, 65535, "")
	newStack := stack.New(stack.Options{
		NetworkProtocols:   []stack.NetworkProtocolFactory{ipv6.NewProtocol},
		TransportProtocols: []stack.TransportProtocolFactory{gTCP.NewProtocol},
	})

	if tcpipErr := newStack.CreateNIC(yggNICID, newChanEP); tcpipErr != nil {
		log.Printf("yggdrasil: node restart FAILED (create NIC): %v", tcpipErr)
		newCore.Stop()
		newStack.Close()
		return
	}

	yggAddr := newCore.Address()
	addr, _ := netip.AddrFromSlice(yggAddr)
	addrBytes := addr.As16()
	protoAddr := tcpip.ProtocolAddress{
		Protocol:          ipv6.ProtocolNumber,
		AddressWithPrefix: tcpip.AddrFromSlice(addrBytes[:]).WithPrefix(),
	}
	if tcpipErr := newStack.AddProtocolAddress(yggNICID, protoAddr, stack.AddressProperties{}); tcpipErr != nil {
		log.Printf("yggdrasil: node restart FAILED (add address): %v", tcpipErr)
		newCore.Stop()
		newStack.Close()
		return
	}

	newStack.SetRouteTable([]tcpip.Route{{
		Destination: header.IPv6EmptySubnet,
		NIC:         yggNICID,
	}})

	// 8. Increment nodeGen to stop old monitor/failback goroutines
	y.nodeGen.Add(1)

	// 9. Swap in new components
	gen := y.bridgeGen.Add(1)
	y.access.Lock()
	y.yggCore = newCore
	y.rwc = newRWC
	y.gStack = newStack
	y.chanEP = newChanEP
	y.access.Unlock()

	// 10. Start bridge goroutines
	go y.yggToStack(newRWC, newChanEP, gen)
	go y.stackToYgg(newRWC, newChanEP)

	// 11. Restart monitor and failback goroutines
	go y.monitorPeers()
	if y.multicastEnabled {
		go y.startMulticastDelayed()
	}
	if len(y.failbackPeerURLs) > 0 {
		y.failbackActive = false
		go y.manageFailback()
	}

	log.Printf("yggdrasil: FULL NODE RESTART completed, address=%s", y.address)
}

// GetAddress returns the Yggdrasil IPv6 address of this node.
func (y *YggdrasilInstance) GetAddress() string {
	return y.address
}

// GetSocksPort returns the SOCKS5 proxy port.
func (y *YggdrasilInstance) GetSocksPort() int {
	return y.socksPort
}

// GetActivePeerCount returns the number of peers that are currently UP.
func (y *YggdrasilInstance) GetActivePeerCount() int {
	count := 0
	for _, p := range y.yggCore.GetPeers() {
		if p.Up {
			count++
		}
	}
	return count
}

// GetProbeStatus returns a bitmask of reachable proxy nodes:
//
//	0 = none reachable
//	1 = main node only
//	2 = RU node only
//	3 = both reachable
//
// If no RU node is configured, returns 0 or 3 (all-or-nothing).
func (y *YggdrasilInstance) GetProbeStatus() int {
	status := 0
	if y.mainReachable.Load() {
		status |= 1
	}
	if y.hasRuNode {
		if y.ruReachable.Load() {
			status |= 2
		}
	} else {
		// No RU node — treat as reachable so status is 0 or 3
		if y.mainReachable.Load() {
			status |= 2
		}
	}
	return status
}

// GetPeersJSON returns information about all configured peers as a JSON array.
// Each element contains URI, connection status, direction, uptime, traffic counters,
// latency, and last error. Used by the Android UI to display peer details.
func (y *YggdrasilInstance) GetPeersJSON() string {
	type peerData struct {
		URI       string   `json:"uri"`
		Sintf     string   `json:"sintf"` // "net:cell" for cellular twins, iface name for multicast peers
		Up        bool     `json:"up"`
		Inbound   bool     `json:"inbound"`
		UptimeMs  int64    `json:"uptime_ms"`
		RXBytes   uint64   `json:"rx_bytes"`
		TXBytes   uint64   `json:"tx_bytes"`
		RXRate    uint64   `json:"rx_rate"` // bytes/s, link-level (includes transit)
		TXRate    uint64   `json:"tx_rate"`
		LatencyMs int64    `json:"latency_ms"`
		Priority  uint8    `json:"priority"`
		LastError string   `json:"last_error"`
		Key       string   `json:"key"`
		Address   string   `json:"address"`
		Coords    []uint64 `json:"coords"`
	}
	peers := y.yggCore.GetPeers()
	result := make([]peerData, 0, len(peers))
	for _, p := range peers {
		errStr := ""
		if p.LastError != nil {
			errStr = p.LastError.Error()
		}
		// The peer's own overlay address, derived from its key (empty until the
		// link has completed a handshake and the key is known).
		peerAddr := ""
		if len(p.Key) == ed25519.PublicKeySize {
			if a := address.AddrForKey(p.Key); a != nil {
				peerAddr = net.IP(a[:]).String()
			}
		}
		result = append(result, peerData{
			URI:       p.URI,
			Sintf:     p.SourceInterface,
			Up:        p.Up,
			Inbound:   p.Inbound,
			UptimeMs:  p.Uptime.Milliseconds(),
			RXBytes:   p.RXBytes,
			TXBytes:   p.TXBytes,
			RXRate:    p.RXRate,
			TXRate:    p.TXRate,
			LatencyMs: p.Latency.Milliseconds(),
			Priority:  p.Priority,
			LastError: errStr,
			Key:       hex.EncodeToString(p.Key),
			Address:   peerAddr,
			Coords:    p.Coords,
		})
	}
	data, _ := json.Marshal(result)
	return string(data)
}

// GetRoutingJSON returns Yggdrasil routing topology as JSON.
// Includes: self info, spanning tree, paths, sessions, and peer coords.
// Used by the Android UI to render a network graph.
func (y *YggdrasilInstance) GetRoutingJSON() string {
	type selfData struct {
		Key            string   `json:"key"`
		Address        string   `json:"address"`
		RoutingEntries uint64   `json:"routing_entries"`
		Coords         []uint64 `json:"coords"`
	}
	type treeNode struct {
		Key      string `json:"key"`
		Parent   string `json:"parent"`
		Sequence uint64 `json:"sequence"`
	}
	type pathEntry struct {
		Key      string   `json:"key"`
		Path     []uint64 `json:"path"`
		Sequence uint64   `json:"sequence"`
	}
	type sessionEntry struct {
		Key     string `json:"key"`
		Address string `json:"address"`
		Subnet  string `json:"subnet"`
		RXBytes uint64 `json:"rx_bytes"`
		TXBytes uint64 `json:"tx_bytes"`
		Uptime  int64  `json:"uptime_ms"`
	}
	type peerCoords struct {
		Key    string   `json:"key"`
		URI    string   `json:"uri"`
		Coords []uint64 `json:"coords"`
		Root   string   `json:"root"`
		Port   uint64   `json:"port"`
		Up     bool     `json:"up"`
	}
	type probeInfo struct {
		Address string `json:"address"`
		Port    int    `json:"port"`
		Tag     string `json:"tag"` // "main" or "ru"
		Up      bool   `json:"up"`
	}
	type routingData struct {
		Self     selfData       `json:"self"`
		Tree     []treeNode     `json:"tree"`
		Paths    []pathEntry    `json:"paths"`
		Sessions []sessionEntry `json:"sessions"`
		Peers    []peerCoords   `json:"peers"`
		Probes   []probeInfo    `json:"probes"`
	}

	selfInfo := y.yggCore.GetSelf()
	peers := y.yggCore.GetPeers()
	tree := y.yggCore.GetTree()
	paths := y.yggCore.GetPaths()
	sessions := y.yggCore.GetSessions()

	// Find our own coords from peers that report us
	var selfCoords []uint64
	for _, p := range peers {
		if p.Up {
			selfCoords = p.Coords
			break
		}
	}

	result := routingData{
		Self: selfData{
			Key:            hex.EncodeToString(selfInfo.Key),
			Address:        y.address,
			RoutingEntries: selfInfo.RoutingEntries,
			Coords:         selfCoords,
		},
	}

	for _, t := range tree {
		result.Tree = append(result.Tree, treeNode{
			Key:      hex.EncodeToString(t.Key),
			Parent:   hex.EncodeToString(t.Parent),
			Sequence: t.Sequence,
		})
	}
	for _, p := range paths {
		result.Paths = append(result.Paths, pathEntry{
			Key:      hex.EncodeToString(p.Key),
			Path:     p.Path,
			Sequence: p.Sequence,
		})
	}
	for _, s := range sessions {
		addr := address.AddrForKey(s.Key)
		addrIP := net.IP(addr[:])
		subnet := address.SubnetForKey(s.Key)
		// Subnet is 8 bytes (/64 prefix), pad to 16 for valid IPv6
		subnetBytes := make([]byte, 16)
		copy(subnetBytes, subnet[:])
		subnetIP := net.IP(subnetBytes)
		result.Sessions = append(result.Sessions, sessionEntry{
			Key:     hex.EncodeToString(s.Key),
			Address: addrIP.String(),
			Subnet:  subnetIP.String(),
			RXBytes: s.RXBytes,
			TXBytes: s.TXBytes,
			Uptime:  s.Uptime.Milliseconds(),
		})
	}
	for _, p := range peers {
		result.Peers = append(result.Peers, peerCoords{
			Key:    hex.EncodeToString(p.Key),
			URI:    p.URI,
			Coords: p.Coords,
			Root:   hex.EncodeToString(p.Root),
			Port:   p.Port,
			Up:     p.Up,
		})
	}

	// Add probe info for each role's currently-active failover node.
	for _, g := range []*nodeGroup{y.mainGroup, y.ruGroup} {
		if g == nil {
			continue
		}
		if ep, ok := g.current(); ok {
			result.Probes = append(result.Probes, probeInfo{
				Address: ep.ip.String(),
				Port:    ep.port,
				Tag:     g.tag,
				Up:      g.reachable.Load(),
			})
		}
	}

	data, _ := json.Marshal(result)
	return string(data)
}

// Close stops the Yggdrasil node and SOCKS5 proxy.
// StartLanPeerListener opens an Yggdrasil TLS peering listener bound to all
// interfaces on the given port, so LAN/hotspot clients can peer with this node
// (the client adds tls://<this-host>:<port> to its own Peers). It returns the
// bound listen address, or the existing one if already running. The listener
// accepts any peer key — the same open-peering trust model as the node's own
// outbound peers; restrict at a higher layer if needed.
//
// Stable local name: clients should address the phone by an mDNS "<name>.local"
// (advertised on the AP from the Kotlin side via NsdManager), because hotspot
// IPs change between sessions. The ygg listener itself is name-agnostic.
func (y *YggdrasilInstance) StartLanPeerListener(port int64) (string, error) {
	if port < 1 || port > 65535 {
		return "", fmt.Errorf("lan peer port out of range: %d", port)
	}
	y.lanMu.Lock()
	defer y.lanMu.Unlock()
	if y.lanListener != nil {
		return y.lanListener.Addr().String(), nil // already running
	}
	u, err := url.Parse(fmt.Sprintf("tls://[::]:%d", port))
	if err != nil {
		return "", fmt.Errorf("build listen url: %w", err)
	}
	ln, err := y.yggCore.Listen(u, "")
	if err != nil {
		return "", fmt.Errorf("listen %s: %w", u.String(), err)
	}
	y.lanListener = ln
	log.Printf("yggdrasil: LAN peer listener up on %s", ln.Addr().String())
	return ln.Addr().String(), nil
}

// StopLanPeerListener closes the LAN peering listener if running. Idempotent.
func (y *YggdrasilInstance) StopLanPeerListener() {
	y.lanMu.Lock()
	defer y.lanMu.Unlock()
	if y.lanListener != nil {
		y.lanListener.Cancel()
		y.lanListener = nil
		log.Printf("yggdrasil: LAN peer listener stopped")
	}
}

// LanPeerListenAddr returns the active LAN peer listen address, or "" when off.
func (y *YggdrasilInstance) LanPeerListenAddr() string {
	y.lanMu.Lock()
	defer y.lanMu.Unlock()
	if y.lanListener == nil {
		return ""
	}
	return y.lanListener.Addr().String()
}

func (y *YggdrasilInstance) Close() error {
	y.access.Lock()
	defer y.access.Unlock()
	if !y.started {
		return nil
	}
	y.started = false
	y.cancel()
	// Log final peer status BEFORE any teardown: the routing queries go through
	// ironwood's Debug actor, and once the core/PacketConn is closed a phony
	// query can block forever (seen live 2026-08-11: Close hung in GetSelf after
	// rwc.Close, wedging the service stop and black-holing the VPN for minutes).
	y.logPeerStatus()
	// Stop multicast before stopping core
	if y.mcast != nil {
		y.mcast.Stop()
	}
	// Stop the VK-TURN failback tunnel if active
	y.vkturnMu.Lock()
	if y.vkturnTunnel != nil {
		y.vkturnTunnel.Stop()
		y.vkturnTunnel = nil
	}
	y.vkturnActive = false
	y.vkturnMu.Unlock()
	// Clear the dialer hooks so they don't reference stale intfBox
	clearProtectHooks()
	y.StopLanPeerListener()
	if y.listener != nil {
		y.listener.Close()
	}
	if y.gStack != nil {
		y.gStack.Close()
	}
	// rwc.Close() already does core.Close()+core.Stop(); only stop the core
	// directly when there is no rwc (mirrors restartNodeLocked). A second Stop
	// on a stopped core is another post-close actor call we must not make.
	if y.rwc != nil {
		y.rwc.Close()
	} else if y.yggCore != nil {
		y.yggCore.Stop()
	}
	log.Println("yggdrasil: stopped")
	return nil
}

// serveSocks5 runs the minimal SOCKS5 proxy server.
func (y *YggdrasilInstance) serveSocks5() {
	for {
		conn, err := y.listener.Accept()
		if err != nil {
			select {
			case <-y.ctx.Done():
				return
			default:
				log.Printf("yggdrasil socks5: accept error: %v", err)
				continue
			}
		}
		go y.handleSocks5(conn)
	}
}

// handleSocks5 handles a single SOCKS5 connection.
// Minimal implementation supporting only CONNECT (0x01) with no auth.
func (y *YggdrasilInstance) handleSocks5(conn net.Conn) {
	y.activeSocksConns.Add(1)
	defer y.activeSocksConns.Add(-1)
	defer conn.Close()

	// 1. Read auth methods
	buf := make([]byte, 258)
	n, err := conn.Read(buf)
	if err != nil || n < 2 {
		return
	}
	if buf[0] != 0x05 { // SOCKS5
		return
	}

	// 2. Reply: no auth required
	_, err = conn.Write([]byte{0x05, 0x00})
	if err != nil {
		return
	}

	// 3. Read connect request
	n, err = conn.Read(buf)
	if err != nil || n < 7 {
		return
	}
	if buf[0] != 0x05 || buf[1] != 0x01 { // SOCKS5 CONNECT
		conn.Write([]byte{0x05, 0x07, 0x00, 0x01, 0, 0, 0, 0, 0, 0}) // command not supported
		return
	}

	var destAddr net.IP
	var destPort int

	switch buf[3] {
	case 0x01: // IPv4
		if n < 10 {
			return
		}
		destAddr = net.IP(buf[4:8])
		destPort = int(buf[8])<<8 | int(buf[9])
	case 0x03: // Domain
		domainLen := int(buf[4])
		if n < 5+domainLen+2 {
			return
		}
		domain := string(buf[5 : 5+domainLen])
		destPort = int(buf[5+domainLen])<<8 | int(buf[5+domainLen+1])
		ips, err := net.LookupIP(domain)
		if err != nil || len(ips) == 0 {
			log.Printf("yggdrasil socks5: resolve %s error: %v", domain, err)
			conn.Write([]byte{0x05, 0x04, 0x00, 0x01, 0, 0, 0, 0, 0, 0}) // host unreachable
			return
		}
		destAddr = ips[0]
	case 0x04: // IPv6
		if n < 22 {
			return
		}
		destAddr = net.IP(buf[4:20])
		destPort = int(buf[20])<<8 | int(buf[21])
	default:
		conn.Write([]byte{0x05, 0x08, 0x00, 0x01, 0, 0, 0, 0, 0, 0}) // address type not supported
		return
	}

	// Sentinel remap: sing-box targets a fixed per-role sentinel address; swap
	// in the role's currently-active failover node here so switching a node
	// never rebuilds the sing-box config (no VPN reload). Non-sentinel targets
	// (e.g. the ygg DNS detour to real overlay addresses) pass through unchanged.
	var matchedGroup *nodeGroup
	if g := y.matchSentinel(destAddr); g != nil {
		ep, ok := g.current()
		if !ok {
			log.Printf("yggdrasil socks5: sentinel %s has no nodes, reject", g.tag)
			conn.Write([]byte{0x05, 0x05, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
			return
		}
		// Only log the remap when we're on a fallback node (active != 0) — on
		// the primary it would fire on every single connection and flood the log.
		if idx := g.active.Load(); idx != 0 {
			log.Printf("yggdrasil socks5: sentinel %s -> fallback node #%d [%s]:%d",
				g.tag, idx, ep.ip, ep.port)
		}
		destAddr = ep.ip
		destPort = ep.port
		matchedGroup = g
		// Fail-fast: if the active node is known down, reject immediately rather
		// than block for socks5DialTimeout (15s). The probe loop advances the
		// cursor within ~2s, so the next connection lands on a live node.
		if !g.reachable.Load() {
			log.Printf("yggdrasil socks5: fast-reject %s active node (probe DOWN)", g.tag)
			conn.Write([]byte{0x05, 0x05, 0x00, 0x01, 0, 0, 0, 0, 0, 0}) // connection refused
			return
		}
	}

	// Dial through gVisor stack (which routes via Yggdrasil) with timeout.
	// Grab current stack under lock — it may be swapped by bridge restart.
	log.Printf("yggdrasil socks5: connecting to [%s]:%d", destAddr, destPort)
	y.access.Lock()
	currentStack := y.gStack
	y.access.Unlock()

	dialCtx, dialCancel := context.WithTimeout(y.ctx, socks5DialTimeout)
	defer dialCancel()

	addr, _ := netip.AddrFromSlice(destAddr)
	addrBytes := addr.As16()
	fullAddr := tcpip.FullAddress{
		NIC:  yggNICID,
		Addr: tcpip.AddrFromSlice(addrBytes[:]),
		Port: uint16(destPort),
	}
	remote, err := gonet.DialContextTCP(dialCtx, currentStack, fullAddr, ipv6.ProtocolNumber)
	if err != nil {
		log.Printf("yggdrasil socks5: dial [%s]:%d failed: %v", destAddr, destPort, err)
		// Reactive probe update: a failed dial to a sentinel's active node marks
		// the role DOWN and credits a strike, so the probe loop advances sooner
		// and subsequent requests get fast-rejected.
		if matchedGroup != nil && matchedGroup.reachable.CompareAndSwap(true, false) {
			matchedGroup.failCount.Add(1)
			log.Printf("yggdrasil socks5: reactive probe DOWN for %s [%s]:%d", matchedGroup.tag, destAddr, destPort)
		}
		conn.Write([]byte{0x05, 0x05, 0x00, 0x01, 0, 0, 0, 0, 0, 0}) // connection refused
		return
	}
	defer remote.Close()
	log.Printf("yggdrasil socks5: connected to [%s]:%d", destAddr, destPort)

	// 4. Reply: success
	reply := []byte{0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0}
	_, err = conn.Write(reply)
	if err != nil {
		return
	}

	// 5. Relay traffic bidirectionally
	relay(conn, remote)
}

// relay copies data bidirectionally between two connections.
func relay(left, right net.Conn) {
	var wg sync.WaitGroup
	wg.Add(2)

	go func() {
		defer wg.Done()
		io.Copy(right, left)
		if tc, ok := right.(*net.TCPConn); ok {
			tc.CloseWrite()
		}
	}()

	go func() {
		defer wg.Done()
		io.Copy(left, right)
		if tc, ok := left.(*net.TCPConn); ok {
			tc.CloseWrite()
		}
	}()

	wg.Wait()
}
