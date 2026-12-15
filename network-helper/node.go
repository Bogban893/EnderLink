package main

import (
	"github.com/tailscale/wireguard-go/tun"
	"tailscale.com/envknob"
	"tailscale.com/tsnet"
)

// Used by the system adapter and the Headscale integration check. A nil device
// is only used by tests to check the backend without privileged OS networking.
func newNode(c config, key string, device tun.Device) *tsnet.Server {
	// Do not inherit enrollment settings from another VPN instance.
	for _, variable := range []string{"TS_AUTHKEY", "TS_AUTH_KEY", "TS_CLIENT_SECRET", "TS_CLIENT_ID", "TS_ID_TOKEN", "TS_AUDIENCE", "TSNET_FORCE_LOGIN"} {
		envknob.Setenv(variable, "")
	}
	envknob.SetNoLogsNoSupport()
	return &tsnet.Server{
		Dir: c.StateDirectory, Hostname: c.Hostname, ControlURL: c.ControlURL,
		AuthKey: key, Tun: device, UserLogf: func(string, ...any) {},
	}
}
