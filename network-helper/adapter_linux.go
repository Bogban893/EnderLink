package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net/netip"
	"os/exec"
	"strings"
	"time"

	"github.com/tailscale/wireguard-go/tun"
)

type systemAdapter struct {
	device tun.Device
	name   string
}

func ipCommand(args ...string) ([]byte, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	out, err := exec.CommandContext(ctx, "ip", args...).CombinedOutput()
	if err != nil {
		return nil, fmt.Errorf("ip %s: %w (%s)", strings.Join(args, " "), err, strings.TrimSpace(string(out)))
	}
	return out, nil
}

func openAdapter(name string, prefix netip.Prefix) (*systemAdapter, error) {
	if err := requireUnusedAdapter(name); err != nil {
		return nil, err
	}
	data, err := ipCommand("-j", "-4", "route", "show", "table", "all")
	if err != nil {
		return nil, err
	}
	var routes []struct {
		Destination string `json:"dst"`
	}
	if err := json.Unmarshal(data, &routes); err != nil {
		return nil, fmt.Errorf("cannot read IPv4 routes: %w", err)
	}
	var existing []netip.Prefix
	for _, route := range routes {
		if route.Destination == "default" || route.Destination == "" {
			continue
		}
		parsed, err := netip.ParsePrefix(route.Destination)
		if err != nil {
			if ip, parseErr := netip.ParseAddr(route.Destination); parseErr == nil {
				parsed = netip.PrefixFrom(ip, 32)
			} else {
				return nil, fmt.Errorf("cannot parse existing route %q", route.Destination)
			}
		}
		existing = append(existing, parsed)
	}
	if err := checkRouteConflict(prefix, existing); err != nil {
		return nil, err
	}
	device, err := tun.CreateTUN(name, 1280)
	if err != nil {
		return nil, fmt.Errorf("create TUN adapter (CAP_NET_ADMIN and /dev/net/tun required): %w", err)
	}
	return &systemAdapter{device: device, name: name}, nil
}

func (a *systemAdapter) configure(ip netip.Addr, prefix netip.Prefix) error {
	for _, args := range [][]string{
		{"address", "add", ip.String() + "/32", "dev", a.name},
		{"link", "set", "dev", a.name, "mtu", "1280", "up"},
		{"route", "add", prefix.String(), "dev", a.name},
	} {
		if _, err := ipCommand(args...); err != nil {
			return err
		}
	}
	return nil
}

// Closing the nonpersistent TUN removes its addresses and routes atomically.
func (a *systemAdapter) clear() error { return nil }
func (a *systemAdapter) close()       { _ = a.device.Close() }
