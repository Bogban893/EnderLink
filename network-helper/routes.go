package main

import (
	"net/netip"
	"sort"
	"strings"

	"tailscale.com/ipn/ipnstate"
)

// peerIdentities uses the account name supplied by our Headscale control plane,
// never a peer-provided hostname. One account may have several device IPs.
func peerIdentities(status *ipnstate.Status, prefix netip.Prefix) []map[string]any {
	peers := make([]map[string]any, 0)
	for _, peer := range status.Peer {
		user, ok := status.User[peer.UserID]
		if !ok {
			continue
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
	if len(id) != 52 {
		return false
	}
	for _, c := range id {
		if (c < 'a' || c > 'z') && (c < '0' || c > '9') {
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
