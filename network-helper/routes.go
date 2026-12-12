package main

import (
	"net/netip"
	"sort"

	"tailscale.com/ipn/ipnstate"
)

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
