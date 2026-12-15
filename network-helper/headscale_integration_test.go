//go:build integration && linux

package main

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/json"
	"encoding/pem"
	"fmt"
	"io"
	"math/big"
	"net"
	"net/http"
	"net/netip"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"testing"
	"time"

	"tailscale.com/envknob"
	"tailscale.com/tailcfg"
	"tailscale.com/tsnet"
)

// This opt-in test uses a real pinned Headscale and its embedded DERP on loopback.
// It verifies the common backend, not Wintun or system TUN routing.
func TestHeadscaleCompatibility(t *testing.T) {
	binary := os.Getenv("ENDERLINK_HEADSCALE_BINARY")
	if binary == "" {
		t.Fatal("set ENDERLINK_HEADSCALE_BINARY to the pinned Headscale 0.29.8 binary")
	}
	// Keep the Unix socket path below Linux's 108-byte limit.
	dir, err := os.MkdirTemp("", "elnet-")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = os.RemoveAll(dir) })
	caPath, certPath, keyPath, roots := testCertificate(t, dir)
	// Trust this test CA only inside this go test process, with normal TLS checks.
	t.Setenv("SSL_CERT_FILE", caPath)
	t.Setenv("SSL_CERT_DIR", t.TempDir())
	port := freeTCPPort(t)
	stun, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	stunAddress := stun.LocalAddr().String()
	stun.Close()
	url := fmt.Sprintf("https://127.0.0.1:%d", port)
	source, err := os.ReadFile("server/config.example.yaml")
	if err != nil {
		t.Fatal(err)
	}
	policySource, err := os.ReadFile("server/policy.hujson")
	if err != nil {
		t.Fatal(err)
	}
	policy := filepath.Join(dir, "policy.hujson")
	if err := os.WriteFile(policy, policySource, 0600); err != nil {
		t.Fatal(err)
	}
	replacements := strings.NewReplacer(
		"https://network.example.com", url,
		"0.0.0.0:8443", fmt.Sprintf("127.0.0.1:%d", port),
		"127.0.0.1:9090", "127.0.0.1:0", "127.0.0.1:50443", "127.0.0.1:0",
		"0.0.0.0:3478", stunAddress,
		"/var/lib/headscale", dir,
		"/etc/headscale/policy.hujson", policy,
		"/etc/headscale/certs/fullchain.pem", certPath,
		"/etc/headscale/certs/privkey.pem", keyPath,
	)
	configPath := filepath.Join(dir, "config.yaml")
	if err := os.WriteFile(configPath, []byte(replacements.Replace(string(source))), 0600); err != nil {
		t.Fatal(err)
	}
	runCLI := func(args ...string) []byte {
		t.Helper()
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		command := exec.CommandContext(ctx, binary, append([]string{"--config", configPath}, args...)...)
		command.Env = headscaleTestEnvironment()
		out, err := command.Output()
		if err != nil {
			// These commands return enrollment keys; never dump raw command output.
			if failure, ok := err.(*exec.ExitError); ok && len(args) == 1 && args[0] == "configtest" {
				t.Fatalf("Headscale configuration rejected: %s", failure.Stderr)
			}
			t.Fatalf("Headscale CLI %s failed: %v", args[0], err)
		}
		return out
	}
	runCLI("configtest")
	start := func() *headscaleProcess {
		t.Helper()
		process := startHeadscale(t, binary, configPath, dir)
		client := &http.Client{Timeout: time.Second, Transport: &http.Transport{TLSClientConfig: &tls.Config{RootCAs: roots, MinVersion: tls.VersionTLS12}}}
		defer client.CloseIdleConnections()
		deadline := time.Now().Add(15 * time.Second)
		for time.Now().Before(deadline) {
			if response, err := client.Get(url + "/health"); err == nil {
				response.Body.Close()
				if response.StatusCode == http.StatusOK {
					return process
				}
			}
			select {
			case <-process.done:
				t.Fatalf("Headscale exited during startup: %v", process.err)
			case <-time.After(100 * time.Millisecond):
			}
		}
		t.Fatal("Headscale did not become healthy on loopback")
		return nil
	}
	process := start()
	users := [3]string{"el-" + strings.Repeat("a", 64), "el-" + strings.Repeat("b", 64), "el-" + strings.Repeat("c", 64)}
	enroll := func(name string) string {
		t.Helper()
		var missing []json.RawMessage
		if err := json.Unmarshal(runCLI("users", "list", "--name", name, "--output", "json"), &missing); err != nil || len(missing) != 0 {
			t.Fatal("new Headscale identity must have no existing user")
		}
		var user struct {
			ID   json.Number `json:"id"`
			Name string      `json:"name"`
		}
		if err := json.Unmarshal(runCLI("users", "create", name, "--output", "json"), &user); err != nil || user.ID == "" || user.Name != name {
			t.Fatal("cannot create separate Headscale user:", err)
		}
		var listed []struct {
			ID   json.Number `json:"id"`
			Name string      `json:"name"`
		}
		if err := json.Unmarshal(runCLI("users", "list", "--name", name, "--output", "json"), &listed); err != nil || len(listed) != 1 || listed[0].Name != name || listed[0].ID != user.ID {
			t.Fatal("cannot resolve existing Headscale user by exact name")
		}
		var result struct {
			Key string `json:"key"`
		}
		if err := json.Unmarshal(runCLI("preauthkeys", "create", "--user", string(user.ID), "--expiration", "1h", "--output", "json"), &result); err != nil || result.Key == "" {
			t.Fatal("cannot decode enrollment key")
		}
		return result.Key
	}
	newClient := func(name, state, key string) *tsnet.Server {
		t.Helper()
		srv := newNode(config{ControlURL: url, Hostname: name, StateDirectory: state}, key, nil)
		t.Cleanup(func() { _ = srv.Close() })
		ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
		defer cancel()
		if _, err := srv.Up(ctx); err != nil {
			message := err.Error()
			if key != "" {
				message = strings.ReplaceAll(message, key, "[redacted]")
			}
			t.Fatalf("client %s could not enroll: %s", name, message)
		}
		lc, err := srv.LocalClient()
		if err != nil {
			t.Fatal(err)
		}
		derps, err := lc.CurrentDERPMap(ctx)
		if err != nil {
			t.Fatal(err)
		}
		if len(derps.Regions) != 1 || derps.Regions[901] == nil {
			t.Fatal("server supplied unexpected/public DERP regions")
		}
		return srv
	}
	// The engine debug knob disables its UDP sockets: traffic must use our DERP.
	envknob.SetenvForTest(t, "TS_DEBUG_ALWAYS_USE_DERP", "true")
	stateA := filepath.Join(dir, "client-a")
	a := newClient("pc-a", stateA, enroll(users[0]))
	b := newClient("pc-b", filepath.Join(dir, "client-b"), enroll(users[1]))
	ipA, _ := a.TailscaleIPs()
	ipB, _ := b.TailscaleIPs()
	waitPeerVisibility(t, a, ipB, true)
	localA, err := a.LocalClient()
	if err != nil {
		t.Fatal(err)
	}
	var identified []map[string]any
	deadline := time.Now().Add(10 * time.Second)
	for time.Now().Before(deadline) {
		query, cancel := context.WithTimeout(context.Background(), time.Second)
		identityStatus, statusErr := localA.Status(query)
		if statusErr != nil {
			cancel()
			t.Fatal(statusErr)
		}
		// Exercise delta-added peer resolution even if this particular snapshot
		// already contains the remote account's profile.
		identityStatus.User = nil
		identified = peerIdentities(query, identityStatus, netip.MustParsePrefix("100.120.0.0/24"), localA.UserProfile)
		cancel()
		if len(identified) == 1 && identified[0]["id"] == strings.TrimPrefix(users[1], "el-") && identified[0]["ipv4"] == ipB.String() {
			break
		}
		time.Sleep(100 * time.Millisecond)
	}
	if len(identified) != 1 || identified[0]["id"] != strings.TrimPrefix(users[1], "el-") || identified[0]["ipv4"] != ipB.String() {
		t.Fatalf("Headscale account did not resolve to the expected EnderLink peer ID: %+v", identified)
	}
	idA := nodeIdentity(t, a)
	prefix := netip.MustParsePrefix("100.120.0.0/24")
	if !prefix.Contains(ipA) || !prefix.Contains(ipB) || ipA == ipB {
		t.Fatal("invalid or duplicate IPv4 assignment")
	}
	t.Log("checking TCP and UDP through private DERP")
	checkBackendTraffic(t, a, b)
	checkDERPRoute(t, a, ipB)
	t.Log("checking client restart without an enrollment key")
	if err := a.Close(); err != nil {
		t.Fatal(err)
	}
	a = newClient("pc-a", stateA, "")
	restored, _ := a.TailscaleIPs()
	if restored != ipA || nodeIdentity(t, a) != idA {
		t.Fatal("IPv4 or node identity changed after restart")
	}
	checkBackendTraffic(t, a, b)
	checkDERPRoute(t, a, ipB)
	t.Log("checking server restart while both clients stay running")
	process.stop(t)
	process = start()
	restored, _ = a.TailscaleIPs()
	if restored != ipA {
		t.Fatal("IPv4 changed after server restart")
	}
	checkDERPRoute(t, a, ipB)
	checkBackendTraffic(t, a, b)
	t.Log("checking reenrollment-free client restart after server recovery")
	if err := a.Close(); err != nil {
		t.Fatal(err)
	}
	a = newClient("pc-a", stateA, "")
	restored, _ = a.TailscaleIPs()
	if restored != ipA || nodeIdentity(t, a) != idA {
		t.Fatal("IPv4 or node identity changed after server recovery")
	}
	checkDERPRoute(t, a, ipB)
	checkBackendTraffic(t, a, b)
	t.Log("checking two overlapping groups and ACL revocation")
	c := newClient("pc-c", filepath.Join(dir, "client-c"), enroll(users[2]))
	ipC, _ := c.TailscaleIPs()
	if !prefix.Contains(ipC) || ipC == ipA || ipC == ipB {
		t.Fatal("third node received an invalid or duplicate IPv4 address")
	}
	waitPeerVisibility(t, a, ipC, true)
	waitPeerVisibility(t, b, ipC, true)
	applyACLPolicy(t, runCLI, process, policy, [][2]string{{users[0], users[1]}})
	waitPeerVisibility(t, a, ipC, false)
	waitPeerVisibility(t, b, ipC, false)
	checkBlockedUDP(t, a, c)
	applyACLPolicy(t, runCLI, process, policy, [][2]string{{users[0], users[1]}, {users[1], users[2]}})
	waitPeerVisibility(t, b, ipC, true)
	checkBackendTraffic(t, b, c)
	checkBlockedUDP(t, a, c)
	applyACLPolicy(t, runCLI, process, policy, [][2]string{{users[1], users[2]}})
	waitPeerVisibility(t, a, ipB, false)
	checkBlockedUDP(t, a, b)
	checkBackendTraffic(t, b, c)
	process.stop(t)
	process = start()
	waitPeerVisibility(t, a, ipB, false)
	waitPeerVisibility(t, b, ipC, true)
	checkBlockedUDP(t, a, b)
	checkBackendTraffic(t, b, c)
	applyACLPolicy(t, runCLI, process, policy, nil)
	waitPeerVisibility(t, b, ipC, false)
	checkBlockedUDP(t, b, c)
	t.Log("checking database policy updates through Headscale CLI")
	process.stop(t)
	configBytes, err := os.ReadFile(configPath)
	if err != nil {
		t.Fatal(err)
	}
	updatedConfig := strings.Replace(string(configBytes), "mode: file", "mode: database", 1)
	if updatedConfig == string(configBytes) {
		t.Fatal("policy mode not found in test config")
	}
	if err := os.WriteFile(configPath, []byte(updatedConfig), 0600); err != nil {
		t.Fatal(err)
	}
	process = start()
	runCLI("policy", "set", "--file", policy)
	waitPeerVisibility(t, b, ipC, false)
	dbPolicy := fmt.Sprintf("{\"acls\":[{\"action\":\"accept\",\"src\":[\"%s@\",\"%s@\"],\"dst\":[\"%s@:*\",\"%s@:*\"]}]}", users[1], users[2], users[1], users[2])
	if err := os.WriteFile(policy, []byte(dbPolicy), 0600); err != nil {
		t.Fatal(err)
	}
	runCLI("policy", "set", "--file", policy)
	waitPeerVisibility(t, b, ipC, true)
	checkBackendTraffic(t, b, c)
	process.stop(t)
	process = start()
	waitPeerVisibility(t, a, ipB, false)
	waitPeerVisibility(t, b, ipC, true)
	checkBackendTraffic(t, b, c)
}

func applyACLPolicy(t *testing.T, runCLI func(...string) []byte, process *headscaleProcess,
	path string, pairs [][2]string) {
	t.Helper()
	type rule struct {
		Action string   `json:"action"`
		Src    []string `json:"src"`
		Dst    []string `json:"dst"`
	}
	rules := []rule{{"accept", []string{"el-policy-deny-sentinel@"}, []string{"el-policy-deny-sentinel@:*"}}}
	for _, pair := range pairs {
		rules = append(rules, rule{"accept",
			[]string{pair[0] + "@", pair[1] + "@"},
			[]string{pair[0] + "@:*", pair[1] + "@:*"}})
	}
	data, err := json.Marshal(struct {
		ACLs []rule `json:"acls"`
	}{rules})
	if err != nil {
		t.Fatal(err)
	}
	pending := path + ".pending"
	if err := os.WriteFile(pending, data, 0600); err != nil {
		t.Fatal(err)
	}
	runCLI("policy", "check", "--file", pending)
	if err := os.Rename(pending, path); err != nil {
		t.Fatal(err)
	}
	if err := process.command.Process.Signal(syscall.SIGHUP); err != nil {
		t.Fatal(err)
	}
}

func waitPeerVisibility(t *testing.T, from *tsnet.Server, peer netip.Addr, visible bool) {
	t.Helper()
	lc, err := from.LocalClient()
	if err != nil {
		t.Fatal(err)
	}
	deadline := time.Now().Add(10 * time.Second)
	for time.Now().Before(deadline) {
		ctx, cancel := context.WithTimeout(context.Background(), time.Second)
		status, err := lc.Status(ctx)
		cancel()
		if err == nil {
			found := false
			for _, candidate := range status.Peer {
				for _, address := range candidate.TailscaleIPs {
					found = found || address == peer
				}
			}
			if found == visible {
				return
			}
		}
		time.Sleep(100 * time.Millisecond)
	}
	t.Fatalf("peer %s visibility did not become %v", peer, visible)
}

func checkBlockedUDP(t *testing.T, from, to *tsnet.Server) {
	t.Helper()
	ip, _ := to.TailscaleIPs()
	listener, err := to.ListenPacket("udp4", net.JoinHostPort(ip.String(), "0"))
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	conn, err := from.Dial(ctx, "udp4", listener.LocalAddr().String())
	cancel()
	if err == nil {
		_, err = conn.Write([]byte("blocked"))
		conn.Close()
		if err != nil {
			t.Fatal(err)
		}
	}
	if err := listener.SetReadDeadline(time.Now().Add(2 * time.Second)); err != nil {
		t.Fatal(err)
	}
	var data [16]byte
	if n, _, err := listener.ReadFrom(data[:]); err == nil {
		t.Fatalf("revoked peer delivered %d UDP bytes", n)
	} else if timeout, ok := err.(net.Error); !ok || !timeout.Timeout() {
		t.Fatal(err)
	}
}

func nodeIdentity(t *testing.T, srv *tsnet.Server) tailcfg.StableNodeID {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	lc, err := srv.LocalClient()
	if err != nil {
		t.Fatal(err)
	}
	status, err := lc.StatusWithoutPeers(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if status.Self == nil || status.Self.ID == "" {
		t.Fatal("missing node identity")
	}
	return status.Self.ID
}

type headscaleProcess struct {
	command *exec.Cmd
	done    chan struct{}
	err     error // Read only after done closes.
}

func startHeadscale(t *testing.T, binary, configPath, dir string) *headscaleProcess {
	t.Helper()
	log, err := os.OpenFile(filepath.Join(dir, "headscale.log"), os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0600)
	if err != nil {
		t.Fatal(err)
	}
	process := &headscaleProcess{command: exec.Command(binary, "--config", configPath, "serve"), done: make(chan struct{})}
	process.command.Env = headscaleTestEnvironment()
	process.command.Stdout, process.command.Stderr = log, log
	if err := process.command.Start(); err != nil {
		log.Close()
		t.Fatal(err)
	}
	go func() { process.err = process.command.Wait(); log.Close(); close(process.done) }()
	t.Cleanup(func() { process.stop(t) })
	return process
}

func headscaleTestEnvironment() []string {
	var environment []string
	for _, entry := range os.Environ() {
		// A developer's server settings must never redirect this test's storage,
		// keys, listener or policy to a real installation.
		if !strings.HasPrefix(entry, "HEADSCALE_") {
			environment = append(environment, entry)
		}
	}
	return environment
}

func (p *headscaleProcess) stop(t *testing.T) {
	t.Helper()
	select {
	case <-p.done:
		return
	default:
	}
	_ = p.command.Process.Signal(syscall.SIGTERM)
	select {
	case <-p.done:
	case <-time.After(5 * time.Second):
		_ = p.command.Process.Kill()
		select {
		case <-p.done:
		case <-time.After(5 * time.Second):
			t.Error("Headscale did not exit after Kill")
		}
	}
}

type testAuthority struct {
	key         *ecdsa.PrivateKey
	certificate *x509.Certificate
	pem         []byte
}

// x509 caches system roots per process. Reuse this ephemeral test authority so
// repeated tests (-count) can trust new leaves without modifying the OS store.
var integrationAuthority = sync.OnceValues(func() (*testAuthority, error) {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, err
	}
	template := &x509.Certificate{
		SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: "EnderLink integration CA"},
		NotBefore: time.Now().Add(-time.Minute), NotAfter: time.Now().Add(time.Hour),
		IsCA: true, BasicConstraintsValid: true, KeyUsage: x509.KeyUsageCertSign,
	}
	der, err := x509.CreateCertificate(rand.Reader, template, template, &key.PublicKey, key)
	if err != nil {
		return nil, err
	}
	certificate, err := x509.ParseCertificate(der)
	if err != nil {
		return nil, err
	}
	return &testAuthority{key, certificate, pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})}, nil
})

func testCertificate(t *testing.T, dir string) (string, string, string, *x509.CertPool) {
	t.Helper()
	authority, err := integrationAuthority()
	if err != nil {
		t.Fatal(err)
	}
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	template := &x509.Certificate{
		SerialNumber: big.NewInt(2), Subject: pkix.Name{CommonName: "EnderLink local test"},
		NotBefore: time.Now().Add(-time.Minute), NotAfter: time.Now().Add(time.Hour),
		KeyUsage:    x509.KeyUsageDigitalSignature,
		ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth}, IPAddresses: []net.IP{net.ParseIP("127.0.0.1")},
	}
	der, err := x509.CreateCertificate(rand.Reader, template, authority.certificate, &key.PublicKey, authority.key)
	if err != nil {
		t.Fatal(err)
	}
	cert := append(pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}), authority.pem...)
	privateKey, err := x509.MarshalPKCS8PrivateKey(key)
	if err != nil {
		t.Fatal(err)
	}
	caPath, certPath, keyPath := filepath.Join(dir, "ca.pem"), filepath.Join(dir, "cert.pem"), filepath.Join(dir, "key.pem")
	for path, data := range map[string][]byte{
		caPath: authority.pem, certPath: cert,
		keyPath: pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: privateKey}),
	} {
		if err := os.WriteFile(path, data, 0600); err != nil {
			t.Fatal(err)
		}
	}
	roots := x509.NewCertPool()
	roots.AddCert(authority.certificate)
	return caPath, certPath, keyPath, roots
}

func freeTCPPort(t *testing.T) int {
	t.Helper()
	listener, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	return listener.Addr().(*net.TCPAddr).Port
}

func checkDERPRoute(t *testing.T, from *tsnet.Server, peer netip.Addr) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	lc, err := from.LocalClient()
	if err != nil {
		t.Fatal(err)
	}
	for {
		attempt, stop := context.WithTimeout(ctx, 2*time.Second)
		result, err := lc.Ping(attempt, peer, tailcfg.PingDisco)
		var observed bool
		if err == nil && result.Err == "" && result.DERPRegionID == 901 {
			status, statusErr := lc.Status(attempt)
			if statusErr == nil {
				for _, route := range peerRoutes(status, netip.MustParsePrefix("100.120.0.0/24")) {
					if route["ipv4"] == peer.String() && route["route"] == "DERP" {
						observed = true
					}
				}
			}
		}
		stop()
		if observed {
			return
		}
		select {
		case <-ctx.Done():
			t.Fatalf("private DERP route did not recover: %v", err)
		case <-time.After(100 * time.Millisecond):
		}
	}
}

func checkBackendTraffic(t *testing.T, from, to *tsnet.Server) {
	t.Helper()
	ip, _ := to.TailscaleIPs()
	// Each attempt gets a fresh destination port: restarting a client resets its
	// ephemeral port allocator, while the other endpoint may retain TCP TIME_WAIT.
	tcp, err := to.Listen("tcp4", net.JoinHostPort(ip.String(), "0"))
	if err != nil {
		t.Fatal(err)
	}
	defer tcp.Close()
	address := tcp.Addr().String()
	udp, err := to.ListenPacket("udp4", address)
	if err != nil {
		t.Fatal(err)
	}
	defer udp.Close()
	errors := make(chan error, 2)
	go func() {
		conn, err := tcp.Accept()
		if err != nil {
			errors <- err
			return
		}
		defer conn.Close()
		_ = conn.SetDeadline(time.Now().Add(10 * time.Second))
		var data [32]byte
		_, err = io.ReadFull(conn, data[:])
		if err == nil {
			_, err = conn.Write(data[:])
		}
		errors <- err
	}()
	go func() {
		_ = udp.SetDeadline(time.Now().Add(10 * time.Second))
		var data [32]byte
		n, peer, err := udp.ReadFrom(data[:])
		if err == nil {
			_, err = udp.WriteTo(data[:n], peer)
		}
		errors <- err
	}()
	for _, network := range []string{"tcp4", "udp4"} {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		conn, err := from.Dial(ctx, network, address)
		cancel()
		if err != nil {
			t.Fatal(network, err)
		}
		_ = conn.SetDeadline(time.Now().Add(10 * time.Second))
		request := bytes.Repeat([]byte{0x42}, 32)
		_, err = conn.Write(request)
		if err != nil {
			conn.Close()
			t.Fatal(err)
		}
		response := make([]byte, len(request))
		_, err = io.ReadFull(conn, response)
		conn.Close()
		if err != nil || !bytes.Equal(response, request) {
			t.Fatalf("%s payload failed: %v", network, err)
		}
	}
	for range 2 {
		select {
		case err := <-errors:
			if err != nil {
				t.Fatal(err)
			}
		case <-time.After(10 * time.Second):
			t.Fatal("echo worker did not stop")
		}
	}
}
