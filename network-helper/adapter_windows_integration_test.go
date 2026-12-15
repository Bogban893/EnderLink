//go:build integration && windows

package main

import (
	"net/netip"
	"os"
	"testing"

	"github.com/tailscale/wireguard-go/tun"
	"golang.org/x/sys/windows"
)

func TestWindowsAdapterDoesNotReuseDefaultGUID(t *testing.T) {
	if os.Getenv("ENDERLINK_WINTUN_TEST") != "1" {
		t.Skip("requires an elevated Windows terminal, wintun.dll and ENDERLINK_WINTUN_TEST=1")
	}
	if !windows.GetCurrentProcessToken().IsElevated() {
		t.Fatal("run the Wintun integration test as Administrator")
	}
	guid, err := windows.GenerateGUID()
	if err != nil {
		t.Fatal(err)
	}
	// Occupy a private GUID instead of touching an installed Tailscale adapter.
	// This reproduces the global default assigned by tstun.init in production.
	previousGUID := tun.WintunStaticRequestedGUID
	tun.WintunStaticRequestedGUID = &guid
	t.Cleanup(func() { tun.WintunStaticRequestedGUID = previousGUID })
	name := "EL" + guid.String()[1:9]
	for _, candidate := range []string{name + "A", name + "B"} {
		if err := requireUnusedAdapter(candidate); err != nil {
			t.Fatal(err)
		}
	}
	blocker, err := tun.CreateTUNWithRequestedGUID(name+"A", &guid, 1280)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = blocker.Close() })
	adapter, err := openAdapter(name+"B", netip.MustParsePrefix("100.120.0.0/24"))
	if err != nil {
		t.Fatalf("cannot create EnderLink adapter while default GUID is occupied: %v", err)
	}
	t.Cleanup(adapter.close)
	actualGUID, err := adapter.luid.GUID()
	if err != nil {
		t.Fatal(err)
	}
	if *actualGUID == guid {
		t.Fatal("EnderLink reused the occupied default adapter GUID")
	}
}
