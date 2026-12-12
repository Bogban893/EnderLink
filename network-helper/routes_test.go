package main

import (
	"net/netip"
	"testing"

	"tailscale.com/ipn/ipnstate"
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
