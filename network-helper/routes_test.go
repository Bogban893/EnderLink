package main

import (
	"net/netip"
	"strings"
	"testing"

	"tailscale.com/ipn/ipnstate"
	"tailscale.com/tailcfg"
	"tailscale.com/types/key"
)

func TestPeerRoutesReportsOnlyActiveObservedPaths(t *testing.T) {
	peers := make(map[key.NodePublic]*ipnstate.PeerStatus)
	add := func(ip, direct, relay, peerRelay string, active bool) {
		peers[key.NewNode().Public()] = &ipnstate.PeerStatus{
			TailscaleIPs: []netip.Addr{netip.MustParseAddr(ip)},
			CurAddr:      direct, Relay: relay, PeerRelay: peerRelay, Active: active,
		}
	}
	add("100.120.0.4", "203.0.113.4:54321", "own", "", true)
	add("100.120.0.2", "", "own", "", true)
	add("100.120.0.3", "", "own", "relay.example:443:vni:1", true)
	add("100.120.0.5", "", "own", "", false)
	add("100.121.0.6", "", "own", "", true)
	got := peerRoutes(&ipnstate.Status{Peer: peers}, netip.MustParsePrefix("100.120.0.0/24"))
	if len(got) != 3 || got[0]["ipv4"] != "100.120.0.2" || got[0]["route"] != "DERP" ||
		got[1]["ipv4"] != "100.120.0.3" || got[1]["route"] != "PEER_RELAY" ||
		got[2]["ipv4"] != "100.120.0.4" || got[2]["route"] != "DIRECT" {
		t.Fatalf("unexpected routes: %+v", got)
	}
}

func TestPeerIdentitiesUseAccountAndIncludeInactiveDevices(t *testing.T) {
	id := strings.Repeat("a", 64)
	peers := make(map[key.NodePublic]*ipnstate.PeerStatus)
	add := func(ip string, user tailcfg.UserID, online bool) {
		peers[key.NewNode().Public()] = &ipnstate.PeerStatus{UserID: user,
			TailscaleIPs: []netip.Addr{netip.MustParseAddr(ip)}, HostName: "forged-host", Active: false, Online: online}
	}
	add("100.120.0.2", 1, true)
	add("100.120.0.3", 1, false)
	add("100.120.0.4", 2, true)
	add("100.120.0.5", 3, true)
	add("100.121.0.6", 1, true)
	status := &ipnstate.Status{Peer: peers, User: map[tailcfg.UserID]tailcfg.UserProfile{
		1: {LoginName: "el-" + id + "@"},
		2: {LoginName: "unrelated@example.com"},
	}}
	got := peerIdentities(status, netip.MustParsePrefix("100.120.0.0/24"))
	if len(got) != 2 || got[0]["id"] != id || got[0]["ipv4"] != "100.120.0.2" || got[0]["online"] != true ||
		got[1]["id"] != id || got[1]["ipv4"] != "100.120.0.3" || got[1]["online"] != false {
		t.Fatalf("unexpected peer identities: %+v", got)
	}
}

func TestValidEnderLinkIDRequiresCanonicalHex(t *testing.T) {
	for _, test := range []struct {
		id   string
		want bool
	}{
		{strings.Repeat("a", 64), true},
		{strings.Repeat("a", 52), false},
		{strings.Repeat("g", 64), false},
		{strings.Repeat("A", 64), false},
	} {
		if got := validEnderLinkID(test.id); got != test.want {
			t.Errorf("validEnderLinkID(%q) = %t, want %t", test.id, got, test.want)
		}
	}
}
