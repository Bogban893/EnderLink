package main

import (
	"context"
	"net/netip"
	"sort"
	"strings"

	"tailscale.com/ipn/ipnstate"
	"tailscale.com/tailcfg"
)

// peerIdentities uses the account name supplied by our Headscale control plane,
// never a peer-provided hostname. One account may have several device IPs.
// Missing profiles are queried once per account within the caller's context.
func peerIdentities(ctx context.Context, status *ipnstate.Status, prefix netip.Prefix,
	lookup func(context.Context, tailcfg.UserID) (*tailcfg.UserProfile, error)) []map[string]any {
	peers := make([]map[string]any, 0)
	resolved := make(map[tailcfg.UserID]*tailcfg.UserProfile)
	for _, peer := range status.Peer {
		if ctx.Err() != nil {
			break
		}
		user, ok := status.User[peer.UserID]
		if !ok {
			// Delta-added peers can be newer than Status.User in tsnet. The
			// local API reads the live profile map. Retry missing profiles on
			// the next status poll; never substitute a peer-provided hostname.
			profile, queried := resolved[peer.UserID]
			if !queried {
				var err error
				profile, err = lookup(ctx, peer.UserID)
				if err != nil {
					profile = nil
				}
				resolved[peer.UserID] = profile
			}
			if profile == nil || profile.ID != peer.UserID {
				continue
			}
			user = *profile
		}
		name := strings.SplitN(user.LoginName, "@", 2)[0]
		if !strings.HasPrefix(name, "el-") || !validEnderLinkID(strings.TrimPrefix(name, "el-")) {
			continue
		}
		for _, ip := range peer.TailscaleIPs {
			if ip.Is4() && prefix.Contains(ip) {
				peers = append(peers, map[string]any{"id": strings.TrimPrefix(name, "el-"), "ipv4": ip.String(), "online": peer.Online})
				break
			}
		}
	}
	sort.Slice(peers, func(i, j int) bool { return peers[i]["ipv4"].(string) < peers[j]["ipv4"].(string) })
	if len(peers) > 32 {
		peers = peers[:32]
	}
	return peers
}

func validEnderLinkID(id string) bool {
	if len(id) != 64 {
		return false
	}
	for _, c := range id {
		if (c < 'a' || c > 'f') && (c < '0' || c > '9') {
			return false
		}
	}
	return true
}

// peerRoutes reports recently active paths. A peer's home DERP alone does not
// prove that its traffic used a relay, so inactive peers have no route here.
func peerRoutes(status *ipnstate.Status, prefix netip.Prefix) []map[string]string {
	routes := make([]map[string]string, 0)
	for _, peer := range status.Peer {
		if !peer.Active {
			continue
		}
		kind := ""
		switch {
		case peer.CurAddr != "":
			kind = "DIRECT"
		case peer.PeerRelay != "":
			kind = "PEER_RELAY"
		case peer.Relay != "":
			kind = "DERP"
		default:
			continue
		}
		for _, ip := range peer.TailscaleIPs {
			if ip.Is4() && prefix.Contains(ip) {
				routes = append(routes, map[string]string{"ipv4": ip.String(), "route": kind})
				break
			}
		}
	}
	sort.Slice(routes, func(i, j int) bool { return routes[i]["ipv4"] < routes[j]["ipv4"] })
	if len(routes) > 32 {
		routes = routes[:32]
	}
	return routes
}
