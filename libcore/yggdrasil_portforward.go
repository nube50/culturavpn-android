package libcore

import (
	"fmt"
	"log"
	"net"
	"net/netip"
	"strconv"
	"strings"
	"time"

	"github.com/sagernet/gvisor/pkg/tcpip"
	"github.com/sagernet/gvisor/pkg/tcpip/adapters/gonet"
	"github.com/sagernet/gvisor/pkg/tcpip/network/ipv6"
)

const portForwardDialTimeout = 10 * time.Second

// StartYggPortForward binds a TCP listener on the Yggdrasil (gVisor) stack at
// yggPort and forwards each accepted connection to localHost:localPort on the
// Android kernel stack. This lets remote Yggdrasil peers reach a kernel-space
// service (e.g. sshd) that otherwise has no route from the overlay.
//
// Returns after the listener is running; goroutines keep accepting until the
// YggdrasilInstance is closed (gStack.Close causes Accept to error out).
func (y *YggdrasilInstance) StartYggPortForward(yggPort int, localHost string, localPort int) error {
	if yggPort <= 0 || yggPort > 65535 {
		return fmt.Errorf("invalid ygg port: %d", yggPort)
	}
	if localPort <= 0 || localPort > 65535 {
		return fmt.Errorf("invalid local port: %d", localPort)
	}
	if localHost == "" {
		localHost = "127.0.0.1"
	}

	y.access.Lock()
	currentStack := y.gStack
	yggAddrStr := y.address
	y.access.Unlock()

	if currentStack == nil {
		return fmt.Errorf("gvisor stack not initialized")
	}

	yggIP := net.ParseIP(yggAddrStr)
	if yggIP == nil {
		return fmt.Errorf("invalid ygg address: %s", yggAddrStr)
	}
	addr, _ := netip.AddrFromSlice(yggIP)
	addrBytes := addr.As16()

	fullAddr := tcpip.FullAddress{
		NIC:  yggNICID,
		Addr: tcpip.AddrFromSlice(addrBytes[:]),
		Port: uint16(yggPort),
	}

	listener, err := gonet.ListenTCP(currentStack, fullAddr, ipv6.ProtocolNumber)
	if err != nil {
		return fmt.Errorf("listen gvisor [%s]:%d: %w", yggAddrStr, yggPort, err)
	}

	log.Printf("yggdrasil portforward: [%s]:%d -> %s:%d listening",
		yggAddrStr, yggPort, localHost, localPort)

	go y.servePortForward(listener, yggPort, localHost, localPort)
	return nil
}

// StartYggPortForwards parses a comma-separated list of ports and starts a
// forwarder for each to 127.0.0.1:<port>. Invalid entries are logged and
// skipped. Returns the number of forwarders successfully started.
func (y *YggdrasilInstance) StartYggPortForwards(portsCsv string) int {
	if portsCsv == "" {
		return 0
	}
	started := 0
	for _, raw := range strings.Split(portsCsv, ",") {
		raw = strings.TrimSpace(raw)
		if raw == "" {
			continue
		}
		port, err := strconv.Atoi(raw)
		if err != nil {
			log.Printf("yggdrasil portforward: skip invalid port %q: %v", raw, err)
			continue
		}
		if err := y.StartYggPortForward(port, "127.0.0.1", port); err != nil {
			log.Printf("yggdrasil portforward: start port %d: %v", port, err)
			continue
		}
		started++
	}
	return started
}

func (y *YggdrasilInstance) servePortForward(listener net.Listener, yggPort int, localHost string, localPort int) {
	defer listener.Close()
	for {
		conn, err := listener.Accept()
		if err != nil {
			select {
			case <-y.ctx.Done():
				return
			default:
				log.Printf("yggdrasil portforward %d: accept error: %v (stopping)", yggPort, err)
				return
			}
		}
		go y.handlePortForward(conn, localHost, localPort)
	}
}

func (y *YggdrasilInstance) handlePortForward(ygConn net.Conn, localHost string, localPort int) {
	defer ygConn.Close()

	target := net.JoinHostPort(localHost, strconv.Itoa(localPort))
	dialer := net.Dialer{Timeout: portForwardDialTimeout}
	localConn, err := dialer.DialContext(y.ctx, "tcp", target)
	if err != nil {
		log.Printf("yggdrasil portforward: dial %s: %v", target, err)
		return
	}
	defer localConn.Close()

	relay(ygConn, localConn)
}
