package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"net"
	"net/netip"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"
)

func main() {
	ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer cancel()
	if err := command(ctx, os.Args[1:]); err != nil {
		_ = json.NewEncoder(os.Stdout).Encode(map[string]any{"version": 1, "event": "error", "message": err.Error()})
		os.Exit(1)
	}
}

func command(ctx context.Context, args []string) error {
	if len(args) == 0 {
		return errors.New("usage: enderlink-network run --config config.json | probe --peer IP:port | probe-server --bind IP:port")
	}
	flags := flag.NewFlagSet(args[0], flag.ContinueOnError)
	flags.SetOutput(os.Stderr)
	path := flags.String("config", "config.json", "configuration file")
	peer := flags.String("peer", "", "peer virtual IPv4:port for TCP and UDP checks")
	bind := flags.String("bind", "", "local virtual IPv4:port for probe server")
	controlDir := flags.String("control-dir", "", "private agent directory with lease, stop and event files")
	if err := flags.Parse(args[1:]); err != nil {
		if errors.Is(err, flag.ErrHelp) {
			return nil
		}
		return err
	}
	if flags.NArg() != 0 {
		return errors.New("unexpected positional arguments")
	}
	emit := func(event any) error { return json.NewEncoder(os.Stdout).Encode(event) }
	switch args[0] {
	case "run":
		action := func(ctx context.Context, emit func(any) error) error {
			c, err := loadConfig(*path)
			if err != nil {
				return err
			}
			if err := configureTrust(c.TLSCAFile); err != nil {
				return err
			}
			return run(ctx, c, emit)
		}
		if *controlDir != "" {
			return runControlled(ctx, *controlDir, action)
		}
		return action(ctx, emit)
	case "probe":
		return probe(ctx, *peer, emit)
	case "probe-server":
		return serveProbe(ctx, *bind, emit)
	default:
		return errors.New("unknown command; use run, probe or probe-server")
	}
}

func run(ctx context.Context, c config, emit func(any) error) (result error) {
	if err := os.MkdirAll(c.StateDirectory, 0700); err != nil {
		return err
	}
	lock, err := lockState(c.StateDirectory)
	if err != nil {
		return err
	}
	defer lock.Close()
	key, err := readAuthKey(c.AuthKeyFile)
	if err != nil {
		return err
	}
	adapter, err := openAdapter(c.Adapter, c.prefix)
	if err != nil {
		return err
	}
	defer adapter.close()
	srv := newNode(c, key, adapter.device)
	defer srv.Close()
	defer func() { result = errors.Join(result, adapter.clear()) }()
	if err := emit(map[string]any{"version": 1, "event": "connecting", "adapter": c.Adapter}); err != nil {
		return err
	}
	connectCtx, cancel := context.WithTimeout(ctx, time.Duration(c.ConnectTimeoutSeconds)*time.Second)
	defer cancel()
	status, err := srv.Up(connectCtx)
	if err != nil {
		if ctx.Err() != nil {
			return nil
		}
		// The authentication URL and raw backend diagnostics are not a public event.
		return errors.New("Headscale connection failed or timed out; check the server URL, enrollment key and server logs")
	}
	var ip netip.Addr
	for _, candidate := range status.TailscaleIPs {
		if candidate.Is4() && c.prefix.Contains(candidate) {
			ip = candidate
			break
		}
	}
	if !ip.IsValid() {
		return errors.New("Headscale did not assign an IPv4 address inside ipv4_prefix")
	}
	if ctx.Err() != nil {
		return nil
	}
	if err := adapter.configure(ip, c.prefix); err != nil {
		return fmt.Errorf("configure virtual adapter: %w", err)
	}
	if ctx.Err() != nil {
		return nil
	}
	if err := emit(map[string]any{"version": 1, "event": "ready", "ipv4": ip.String(), "adapter": c.Adapter, "prefix": c.IPv4Prefix}); err != nil {
		return err
	}
	lc, err := srv.LocalClient()
	if err != nil {
		return err
	}
	ticker := time.NewTicker(5 * time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return nil
		case <-ticker.C:
			query, stop := context.WithTimeout(ctx, 3*time.Second)
			current, err := lc.Status(query)
			if err != nil {
				stop()
				return errors.New("cannot read network backend state")
			}
			identities := peerIdentities(query, current, c.prefix, lc.UserProfile)
			stop()
			if current.BackendState != "Running" || !hasIP(current.TailscaleIPs, ip) {
				return errors.New("network identity or backend state changed; restart the helper to reconfigure the adapter")
			}
			if err := emit(map[string]any{"version": 1, "event": "status", "backend": current.BackendState, "peer_count": len(current.Peer), "ipv4": ip.String(), "adapter": c.Adapter, "prefix": c.IPv4Prefix, "routes": peerRoutes(current, c.prefix), "peer_identities": identities}); err != nil {
				return err
			}
		}
	}
}

func hasIP(ips []netip.Addr, ip netip.Addr) bool {
	for _, candidate := range ips {
		if candidate == ip {
			return true
		}
	}
	return false
}

func readAuthKey(path string) (string, error) {
	if path == "" {
		return "", nil // A previously enrolled state can reconnect without a key.
	}
	f, err := os.Open(path)
	if err != nil {
		return "", errors.New("cannot open auth_key_file")
	}
	defer f.Close()
	data, err := io.ReadAll(io.LimitReader(f, 4097))
	if err != nil || len(data) > 4096 {
		return "", errors.New("cannot read auth_key_file (maximum 4096 bytes)")
	}
	key := strings.TrimSpace(strings.TrimPrefix(string(data), "\ufeff"))
	if key == "" || strings.ContainsAny(key, "\r\n\t ") {
		return "", errors.New("auth_key_file must contain one nonempty enrollment key")
	}
	return key, nil
}

func requireUnusedAdapter(name string) error {
	interfaces, err := net.Interfaces()
	if err != nil {
		return err
	}
	for _, adapter := range interfaces {
		if strings.EqualFold(adapter.Name, name) {
			return fmt.Errorf("adapter %s already exists; refusing to modify it", name)
		}
	}
	return nil
}
