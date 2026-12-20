// Command olcrtc is a standalone helper binary: it joins an olcrtc carrier room
// and exposes a local SOCKS5 exit, then prints "READY <addr>" and blocks until
// the tunnel dies. Shipped as a per-ABI native binary (jniLibs/<abi>/libolcrtc.so)
// and exec'd by the Android app — a SEPARATE process so its heavy
// LiveKit/pion-webrtc Go runtime never collides with libcore.aar's gomobile
// runtime (two gomobile aars in one process is infeasible: duplicate go.Seq +
// libgojni.so).
package main

import (
	"bufio"
	"context"
	"flag"
	"fmt"
	"log"
	"net"
	"os"
	"time"

	"github.com/openlibrecommunity/olcrtc/pkg/olcrtc"
)

func main() {
	carrier := flag.String("carrier", "", "telemost|wbstream")
	roomID := flag.String("room", "", "room id")
	keyHex := flag.String("key", "", "64-hex room secret")
	transport := flag.String("transport", "vp8channel", "transport")
	localAddr := flag.String("local", "127.0.0.1:11080", "SOCKS5 bind host:port")
	dns := flag.String("dns", "", "DNS server host:port (required on Android — no resolv.conf)")
	protectPath := flag.String("protect-path", "", "unix socket to protect fds from the VPN tun (Android Plan B)")
	peer := flag.Bool("peer", false, "ygg-peer mode: expose -local as a raw tcp ygg peer endpoint (the client prints 'READY peer tcp://<addr>') instead of a SOCKS5 exit")
	flag.Parse()

	// Android has no /etc/resolv.conf, so Go's default resolver hits [::1]:53.
	// olcrtc threads -dns into its OWN dialers, but the embedded LiveKit SDK (WB
	// Stream signal + media) uses Go's default resolver — so we must also set it
	// process-wide, or lksdk's signal dial fails ("could not dial signal
	// connection"). NOTE: this resolver is NOT VPN-protected; under VPN-on the
	// lksdk sockets need protection too (olcrtc-src gap — flagged).
	if *dns != "" {
		net.DefaultResolver = &net.Resolver{
			PreferGo: true,
			Dial: func(ctx context.Context, network, _ string) (net.Conn, error) {
				d := net.Dialer{Timeout: 10 * time.Second}
				return d.DialContext(ctx, "udp", *dns)
			},
		}
	}

	// Bypass the VPN tun: under Plan B the sing-box tun routes the whole app uid
	// into dead ygg. We can't call VpnService.protect() from this separate process,
	// so we send each socket fd over the box process's `protect_path` unix socket
	// (SCM_RIGHTS), which protects it — the same mechanism libcore and Mieru use.
	// olcrtc runs this for both the carrier-auth HTTP client and the WebRTC/ICE
	// sockets (it threads protect.Protector into both). See olcrtc/TUN_BYPASS.md.
	if *protectPath != "" {
		path := *protectPath
		olcrtc.SetProtector(func(fd int) bool {
			if err := sendFdToProtect(fd, path); err != nil {
				log.Printf("protect fd=%d failed: %v", fd, err)
				return false
			}
			return true
		})
	}

	c, err := olcrtc.StartClient(olcrtc.ClientConfig{
		Carrier:   *carrier,
		RoomID:    *roomID,
		KeyHex:    *keyHex,
		Transport: *transport,
		LocalAddr: *localAddr,
		// olcrtc threads DNSServer into BOTH the egress tunnel and the carrier-auth
		// HTTP client (and protects the DNS socket itself), so -dns is all that's
		// needed on Android.
		DNSServer: *dns,
		// Peer mode: -local becomes a raw tcp ygg peer endpoint (no SOCKS); the
		// client prints "READY peer tcp://<addr>" itself, so we suppress our own
		// READY line below.
		Peer: *peer,
	})
	if err != nil {
		fmt.Fprintf(os.Stderr, "ERR %v\n", err)
		// Machine-classifiable exit marker so the Plan-B controller can blacklist
		// a dead room (ROOM_DEAD: carrier-auth/join 4xx — the failover "guests
		// cannot create rooms" signature) instead of retrying it, and retry a
		// TRANSIENT failure. This is the start-failure path (no READY).
		fmt.Fprintf(os.Stderr, "EXIT_CLASS=%s\n", olcrtc.ClassifyError(err))
		os.Exit(1)
	}

	// Signal the parent that the exit is up. In peer mode the embedded client
	// already printed "READY peer tcp://<addr>" on stdout, so don't double-print.
	if !*peer {
		w := bufio.NewWriter(os.Stdout)
		fmt.Fprintf(w, "READY %s\n", c.LocalAddr())
		_ = w.Flush()
	}

	<-c.Done()
	if e := c.Err(); e != nil {
		fmt.Fprintf(os.Stderr, "EXIT %v\n", e)
		// Post-READY death (room died mid-session): classify it too so a
		// rotation away from a now-dead room can blacklist it on the same rule.
		fmt.Fprintf(os.Stderr, "EXIT_CLASS=%s\n", olcrtc.ClassifyError(e))
		os.Exit(2)
	}
	os.Exit(0)
}
