package libcore

import (
	"crypto/ed25519"
	"crypto/rand"
	"encoding/binary"
	"encoding/hex"
	"fmt"
	"io"
	"log"
	"net"
	"net/netip"
	"os"
	"strings"
	"time"

	"github.com/sagernet/gvisor/pkg/tcpip"
	"github.com/sagernet/gvisor/pkg/tcpip/adapters/gonet"
	"github.com/sagernet/gvisor/pkg/tcpip/network/ipv6"
	"golang.org/x/crypto/ssh"
)

const supportSSHHandshakeTimeout = 30 * time.Second

// StartSupportSSH runs a restricted SSH server on the Yggdrasil (gVisor) stack
// at the given port. Authentication is public-key only; authorizedKeysText is
// an OpenSSH authorized_keys blob (one key per line, comments allowed).
//
// hostKeyHex is a hex-encoded ed25519 seed (32 bytes). Pass empty to generate
// a fresh key; the seed is returned so the caller can persist it. A stable
// host key lets the operator pin it per device.
//
// Accepted sessions support only exec with a whitelist of commands:
//
//	log          — stream the log file at logFilePath to stdout
//	ping         — reply "pong"
//	fingerprint  — reply with the server's host key SHA256 fingerprint
//
// No shell, no pty, no port forwarding, no sftp. The server lives entirely
// inside the app-process gVisor stack so a session can never escape the
// SimbaBox sandbox to touch /data/data of other apps.
func (y *YggdrasilInstance) StartSupportSSH(hostKeyHex, authorizedKeysText string, port int, logFilePath string) (string, error) {
	if port <= 0 || port > 65535 {
		return "", fmt.Errorf("invalid port: %d", port)
	}

	seed, err := loadOrGenerateEd25519Seed(hostKeyHex)
	if err != nil {
		return "", err
	}
	priv := ed25519.NewKeyFromSeed(seed)
	signer, err := ssh.NewSignerFromKey(priv)
	if err != nil {
		return "", fmt.Errorf("ssh signer: %w", err)
	}

	authorized, err := parseAuthorizedKeys(authorizedKeysText)
	if err != nil {
		return "", err
	}
	if len(authorized) == 0 {
		return "", fmt.Errorf("no authorized keys")
	}

	config := &ssh.ServerConfig{
		PublicKeyCallback: func(conn ssh.ConnMetadata, pubKey ssh.PublicKey) (*ssh.Permissions, error) {
			if _, ok := authorized[string(pubKey.Marshal())]; !ok {
				return nil, fmt.Errorf("unauthorized key")
			}
			return &ssh.Permissions{
				Extensions: map[string]string{
					"pubkey-fp": ssh.FingerprintSHA256(pubKey),
				},
			}, nil
		},
	}
	config.AddHostKey(signer)

	y.access.Lock()
	currentStack := y.gStack
	yggAddr := y.address
	y.access.Unlock()
	if currentStack == nil {
		return "", fmt.Errorf("gvisor stack not initialized")
	}
	ip := net.ParseIP(yggAddr)
	if ip == nil {
		return "", fmt.Errorf("invalid ygg address: %s", yggAddr)
	}
	addr, _ := netip.AddrFromSlice(ip)
	addrBytes := addr.As16()
	fullAddr := tcpip.FullAddress{
		NIC:  yggNICID,
		Addr: tcpip.AddrFromSlice(addrBytes[:]),
		Port: uint16(port),
	}
	listener, err := gonet.ListenTCP(currentStack, fullAddr, ipv6.ProtocolNumber)
	if err != nil {
		return "", fmt.Errorf("listen ssh: %w", err)
	}

	hostFp := ssh.FingerprintSHA256(signer.PublicKey())
	log.Printf("support ssh: listening on [%s]:%d host-fp=%s authorized=%d",
		yggAddr, port, hostFp, len(authorized))

	go y.serveSupportSSH(listener, config, logFilePath, hostFp)
	return hex.EncodeToString(seed), nil
}

func loadOrGenerateEd25519Seed(seedHex string) ([]byte, error) {
	if seedHex == "" {
		_, priv, err := ed25519.GenerateKey(rand.Reader)
		if err != nil {
			return nil, fmt.Errorf("generate host key: %w", err)
		}
		return priv.Seed(), nil
	}
	seed, err := hex.DecodeString(seedHex)
	if err != nil {
		return nil, fmt.Errorf("decode host key hex: %w", err)
	}
	if len(seed) != ed25519.SeedSize {
		return nil, fmt.Errorf("invalid host key seed length: got %d, want %d", len(seed), ed25519.SeedSize)
	}
	return seed, nil
}

func parseAuthorizedKeys(text string) (map[string]ssh.PublicKey, error) {
	out := make(map[string]ssh.PublicKey)
	for _, raw := range strings.Split(text, "\n") {
		line := strings.TrimSpace(raw)
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		key, _, _, _, err := ssh.ParseAuthorizedKey([]byte(line))
		if err != nil {
			log.Printf("support ssh: skip invalid key %q: %v", line, err)
			continue
		}
		out[string(key.Marshal())] = key
		log.Printf("support ssh: authorized %s", ssh.FingerprintSHA256(key))
	}
	return out, nil
}

func (y *YggdrasilInstance) serveSupportSSH(listener net.Listener, config *ssh.ServerConfig, logFilePath, hostFp string) {
	defer listener.Close()
	for {
		conn, err := listener.Accept()
		if err != nil {
			select {
			case <-y.ctx.Done():
				return
			default:
				log.Printf("support ssh: accept error: %v (stopping)", err)
				return
			}
		}
		go y.handleSupportSSHConn(conn, config, logFilePath)
	}
}

func (y *YggdrasilInstance) handleSupportSSHConn(nConn net.Conn, config *ssh.ServerConfig, logFilePath string) {
	defer nConn.Close()
	_ = nConn.SetDeadline(time.Now().Add(supportSSHHandshakeTimeout))
	sshConn, chans, reqs, err := ssh.NewServerConn(nConn, config)
	if err != nil {
		log.Printf("support ssh: handshake %s failed: %v", nConn.RemoteAddr(), err)
		return
	}
	_ = nConn.SetDeadline(time.Time{})
	defer sshConn.Close()
	fp := ""
	if sshConn.Permissions != nil {
		fp = sshConn.Permissions.Extensions["pubkey-fp"]
	}
	log.Printf("support ssh: session from %s user=%s client=%s fp=%s",
		nConn.RemoteAddr(), sshConn.User(), string(sshConn.ClientVersion()), fp)
	go ssh.DiscardRequests(reqs)

	for newCh := range chans {
		if newCh.ChannelType() != "session" {
			_ = newCh.Reject(ssh.UnknownChannelType, "not allowed")
			continue
		}
		go handleSupportSession(newCh, logFilePath, fp)
	}
}

func handleSupportSession(newCh ssh.NewChannel, logFilePath, clientFp string) {
	ch, reqs, err := newCh.Accept()
	if err != nil {
		return
	}
	defer ch.Close()

	for req := range reqs {
		switch req.Type {
		case "exec":
			cmd, ok := parseSSHStringPayload(req.Payload)
			if !ok {
				_ = req.Reply(false, nil)
				return
			}
			_ = req.Reply(true, nil)
			code := execSupportCmd(ch, strings.TrimSpace(cmd), logFilePath, clientFp)
			var status [4]byte
			binary.BigEndian.PutUint32(status[:], uint32(code))
			_, _ = ch.SendRequest("exit-status", false, status[:])
			return
		case "shell":
			// No interactive shell.
			_ = req.Reply(false, nil)
			return
		case "env", "window-change", "pty-req":
			// Tolerate but ignore.
			_ = req.Reply(true, nil)
		default:
			_ = req.Reply(false, nil)
		}
	}
}

func parseSSHStringPayload(p []byte) (string, bool) {
	if len(p) < 4 {
		return "", false
	}
	n := binary.BigEndian.Uint32(p[:4])
	if 4+int(n) > len(p) {
		return "", false
	}
	return string(p[4 : 4+int(n)]), true
}

func execSupportCmd(ch ssh.Channel, cmd, logFilePath, clientFp string) int {
	log.Printf("support ssh: exec cmd=%q by fp=%s", cmd, clientFp)
	switch cmd {
	case "log":
		f, err := os.Open(logFilePath)
		if err != nil {
			fmt.Fprintf(ch.Stderr(), "open %s: %v\n", logFilePath, err)
			return 1
		}
		defer f.Close()
		if _, err := io.Copy(ch, f); err != nil {
			return 1
		}
		return 0
	case "ping":
		_, _ = ch.Write([]byte("pong\n"))
		return 0
	case "fingerprint":
		fmt.Fprintf(ch, "client=%s\n", clientFp)
		return 0
	default:
		fmt.Fprintf(ch.Stderr(), "unknown command %q\nAllowed: log, ping, fingerprint\n", cmd)
		return 127
	}
}
