package main

import (
	"errors"
	"fmt"
	"net/netip"

	"github.com/tailscale/wireguard-go/tun"
	"golang.org/x/sys/windows"
	"golang.zx2c4.com/wireguard/windows/tunnel/winipcfg"
)

type systemAdapter struct {
	device tun.Device
	luid   winipcfg.LUID
}

func openAdapter(name string, prefix netip.Prefix) (*systemAdapter, error) {
	if err := requireUnusedAdapter(name); err != nil {
		return nil, err
	}
	routes, err := winipcfg.GetIPForwardTable2(windows.AF_INET)
	if err != nil {
		return nil, err
	}
	existing := make([]netip.Prefix, 0, len(routes))
	for _, route := range routes {
		existing = append(existing, route.DestinationPrefix.Prefix())
	}
	if err := checkRouteConflict(prefix, existing); err != nil {
		return nil, err
	}
	// tstun.init sets CreateTUN's default GUID to the installed Tailscale
	// adapter's GUID. Explicit nil requests a new GUID owned by this process.
	device, err := tun.CreateTUNWithRequestedGUID(name, nil, 1280)
	if err != nil {
		return nil, fmt.Errorf("create Wintun adapter (Administrator rights and bundled wintun.dll required): %w", err)
	}
	return &systemAdapter{device: device, luid: winipcfg.LUID(device.(*tun.NativeTun).LUID())}, nil
}

func (a *systemAdapter) configure(ip netip.Addr, prefix netip.Prefix) error {
	row, err := a.luid.IPInterface(windows.AF_INET)
	if err != nil {
		return err
	}
	row.NLMTU = 1280
	row.UseAutomaticMetric = false
	row.Metric = 50
	if err := row.Set(); err != nil {
		return err
	}
	if err := a.luid.SetIPAddresses([]netip.Prefix{netip.PrefixFrom(ip, 32)}); err != nil {
		return err
	}
	return a.luid.AddRoute(prefix, netip.IPv4Unspecified(), 0)
}

func (a *systemAdapter) clear() error {
	// Only this newly created adapter is touched. Never alter global DNS,
	// default routes, an existing Tailscale service or Windows firewall settings.
	return errors.Join(a.luid.FlushRoutes(windows.AF_INET), a.luid.FlushIPAddresses(windows.AF_INET))
}

func (a *systemAdapter) close() { _ = a.device.Close() }
