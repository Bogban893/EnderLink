package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/netip"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
)

type config struct {
	ControlURL            string `json:"control_url"`
	Hostname              string `json:"hostname"`
	Adapter               string `json:"adapter"`
	IPv4Prefix            string `json:"ipv4_prefix"`
	StateDirectory        string `json:"state_directory"`
	AuthKeyFile           string `json:"auth_key_file"`
	ConnectTimeoutSeconds int    `json:"connect_timeout_seconds"`
	AllowInsecureHTTP     bool   `json:"allow_insecure_http"`
	TLSCAFile             string `json:"tls_ca_file"`
	prefix                netip.Prefix
}

var nodeName = regexp.MustCompile(`^[a-zA-Z0-9][a-zA-Z0-9-]{0,62}$`)
var adapterName = regexp.MustCompile(`^[a-zA-Z][a-zA-Z0-9_-]{0,14}$`)

func loadConfig(path string) (config, error) {
	c := config{Adapter: "EnderLinkTest", IPv4Prefix: "100.120.0.0/24", ConnectTimeoutSeconds: 60}
	f, err := os.Open(path)
	if err != nil {
		return c, err
	}
	defer f.Close()
	data, err := io.ReadAll(io.LimitReader(f, 64*1024+1))
	if err != nil || len(data) > 64*1024 {
		return c, errors.New("cannot read configuration (maximum 64 KiB)")
	}
	// Windows editors can prepend a UTF-8 BOM.
	data = bytes.TrimPrefix(data, []byte{0xef, 0xbb, 0xbf})
	d := json.NewDecoder(bytes.NewReader(data))
	d.DisallowUnknownFields()
	if err := d.Decode(&c); err != nil {
		return c, errors.New("invalid configuration JSON (maximum 64 KiB; unknown fields are rejected)")
	}
	if err := d.Decode(new(any)); err != io.EOF {
		return c, errors.New("configuration must contain exactly one JSON object")
	}
	u, err := url.Parse(c.ControlURL)
	if err != nil || u.Hostname() == "" || u.User != nil || u.RawQuery != "" || u.Fragment != "" || (u.Path != "" && u.Path != "/") {
		return c, errors.New("control_url must be an explicit Headscale server URL without credentials, query or path")
	}
	if u.Scheme != "https" && !(c.AllowInsecureHTTP && u.Scheme == "http") {
		return c, errors.New("control_url requires HTTPS; allow_insecure_http is only for an isolated test server")
	}
	if !nodeName.MatchString(c.Hostname) || !adapterName.MatchString(c.Adapter) {
		return c, errors.New("invalid hostname or adapter name (adapter: 1–15 ASCII letters, digits, _ or -)")
	}
	c.prefix, err = netip.ParsePrefix(c.IPv4Prefix)
	if err != nil || !c.prefix.Addr().Is4() || c.prefix != c.prefix.Masked() || c.prefix.Bits() < 16 || c.prefix.Bits() > 30 || !netip.MustParsePrefix("100.64.0.0/10").Contains(c.prefix.Addr()) {
		return c, errors.New("ipv4_prefix must be a canonical /16–/30 subnet within 100.64.0.0/10 matching Headscale")
	}
	if c.ConnectTimeoutSeconds < 1 || c.ConnectTimeoutSeconds > 300 {
		return c, errors.New("connect_timeout_seconds must be in 1..300")
	}
	base, err := filepath.Abs(filepath.Dir(path))
	if err != nil {
		return c, err
	}
	if c.TLSCAFile != "" && !filepath.IsAbs(c.TLSCAFile) {
		c.TLSCAFile = filepath.Join(base, c.TLSCAFile)
	}
	if c.StateDirectory == "" {
		userConfig, err := os.UserConfigDir()
		if err != nil {
			return c, err
		}
		c.StateDirectory = filepath.Join(userConfig, "EnderLink", "network-prototype")
	} else if !filepath.IsAbs(c.StateDirectory) {
		c.StateDirectory = filepath.Join(base, c.StateDirectory)
	}
	if c.AuthKeyFile != "" && !filepath.IsAbs(c.AuthKeyFile) {
		c.AuthKeyFile = filepath.Join(base, c.AuthKeyFile)
	}
	return c, nil
}

// Default routes are deliberately untouched. Any more specific overlapping route
// belongs to another network and must not be replaced by this prototype.
func checkRouteConflict(prefix netip.Prefix, existing []netip.Prefix) error {
	for _, route := range existing {
		if route.IsValid() && route.Bits() != 0 && route.Overlaps(prefix) {
			return fmt.Errorf("virtual subnet %s overlaps existing route %s; choose another Headscale subnet", prefix, route)
		}
	}
	return nil
}
