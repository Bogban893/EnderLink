package main

import (
	"context"
	"errors"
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
	got := peerIdentities(context.Background(), status, netip.MustParsePrefix("100.120.0.0/24"),
		func(_ context.Context, user tailcfg.UserID) (*tailcfg.UserProfile, error) {
			if user != 3 {
				t.Errorf("unexpected lookup of account already in status: %d", user)
			}
			return nil, errors.New("account not found")
		})
	if len(got) != 2 || got[0]["id"] != id || got[0]["ipv4"] != "100.120.0.2" || got[0]["online"] != true ||
		got[1]["id"] != id || got[1]["ipv4"] != "100.120.0.3" || got[1]["online"] != false {
		t.Fatalf("unexpected peer identities: %+v", got)
	}
}

func TestPeerIdentitiesResolveProfilesMissingFromStatus(t *testing.T) {
	id := strings.Repeat("b", 64)
	status := &ipnstate.Status{Peer: map[key.NodePublic]*ipnstate.PeerStatus{
		key.NewNode().Public(): {UserID: 2, TailscaleIPs: []netip.Addr{netip.MustParseAddr("100.120.0.2")}, Online: true},
		key.NewNode().Public(): {UserID: 2, TailscaleIPs: []netip.Addr{netip.MustParseAddr("100.120.0.3")}},
	}}
	ctx := context.Background()
	lookups := 0
	got := peerIdentities(ctx, status, netip.MustParsePrefix("100.120.0.0/24"),
		func(query context.Context, user tailcfg.UserID) (*tailcfg.UserProfile, error) {
			if query != ctx || user != 2 {
				t.Fatal("lookup did not receive the query context and peer account")
			}
			lookups++
			return &tailcfg.UserProfile{ID: user, LoginName: "el-" + id}, nil
		})
	if len(got) != 2 || got[0]["id"] != id || got[1]["id"] != id {
		t.Fatalf("peer profiles missing from Status.User were not resolved: %+v", got)
	}
	if lookups != 1 || got[0]["online"] != true || got[1]["online"] != false {
		t.Fatalf("unexpected lookups (%d) or device status: %+v", lookups, got)
	}
}

func TestPeerIdentitiesDoNotTrustUnresolvedOrMismatchedProfiles(t *testing.T) {
	id := strings.Repeat("a", 64)
	for _, test := range []struct {
		name    string
		profile *tailcfg.UserProfile
		err     error
	}{
		{name: "lookup failure", err: errors.New("account not found")},
		{name: "nil profile"},
		{name: "wrong account", profile: &tailcfg.UserProfile{ID: 3, LoginName: "el-" + id}},
		{name: "unrelated login", profile: &tailcfg.UserProfile{ID: 2, LoginName: "other@example.com"}},
		{name: "invalid ID", profile: &tailcfg.UserProfile{ID: 2, LoginName: "el-" + strings.Repeat("g", 64)}},
	} {
		t.Run(test.name, func(t *testing.T) {
			status := &ipnstate.Status{Peer: map[key.NodePublic]*ipnstate.PeerStatus{
				key.NewNode().Public(): {UserID: 2, HostName: "el-" + id,
					TailscaleIPs: []netip.Addr{netip.MustParseAddr("100.120.0.2")}},
			}}
			lookup := func(context.Context, tailcfg.UserID) (*tailcfg.UserProfile, error) {
				return test.profile, test.err
			}
			if got := peerIdentities(context.Background(), status, netip.MustParsePrefix("100.120.0.0/24"), lookup); len(got) != 0 {
				t.Fatalf("untrusted identity was reported: %+v", got)
			}
		})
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
