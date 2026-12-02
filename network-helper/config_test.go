package main

import (
	"encoding/json"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestConfigRejectsUnsafeOrAmbiguousSettings(t *testing.T) {
	for name, override := range map[string]map[string]any{
		"missing control":        {"control_url": ""},
		"implicit public server": {"control_url": "https://"},
		"insecure server":        {"control_url": "http://example.com"},
		"URL credentials":        {"control_url": "https://secret@example.com"},
		"URL token":              {"control_url": "https://example.com?key=secret"},
		"unknown field":          {"auth_key": "secret"},
		"route through shell":    {"adapter": "name;cmd"},
		"default route":          {"ipv4_prefix": "0.0.0.0/0"},
		"LAN route":              {"ipv4_prefix": "192.168.0.0/24"},
		"noncanonical route":     {"ipv4_prefix": "100.120.0.1/24"},
		"IPv6 route":             {"ipv4_prefix": "fd00::/64"},
		"unbounded wait":         {"connect_timeout_seconds": 0},
	} {
		t.Run(name, func(t *testing.T) {
			c := map[string]any{"control_url": "https://network.example.com", "hostname": "pc-a"}
			for key, value := range override {
				c[key] = value
			}
			data, err := json.Marshal(c)
			if err != nil {
				t.Fatal(err)
			}
			path := filepath.Join(t.TempDir(), "config.json")
			if err := os.WriteFile(path, data, 0600); err != nil {
				t.Fatal(err)
			}
			if _, err := loadConfig(path); err == nil {
				t.Fatal("unsafe configuration accepted")
			}
		})
	}
}

func TestConfigPathsAreRelativeToConfigNotWorkingDirectory(t *testing.T) {
	base := t.TempDir()
	path := filepath.Join(base, "config.json")
	if err := os.WriteFile(path, []byte(`{"control_url":"https://network.example.com","hostname":"pc-a","state_directory":"state","auth_key_file":"enroll.key","tls_ca_file":"ca.pem"}`), 0600); err != nil {
		t.Fatal(err)
	}
	c, err := loadConfig(path)
	if err != nil {
		t.Fatal(err)
	}
	if c.StateDirectory != filepath.Join(base, "state") || c.AuthKeyFile != filepath.Join(base, "enroll.key") || c.TLSCAFile != filepath.Join(base, "ca.pem") {
		t.Fatalf("paths: %+v", c)
	}
}

func TestWindowsUTF8BOMInConfigAndEnrollmentFile(t *testing.T) {
	base := t.TempDir()
	path := filepath.Join(base, "config.json")
	if err := os.WriteFile(path, []byte("\ufeff"+`{"control_url":"https://network.example.com","hostname":"pc-a"}`), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := loadConfig(path); err != nil {
		t.Fatal(err)
	}
	path = filepath.Join(base, "enroll.key")
	if err := os.WriteFile(path, []byte("\ufefftest-enrollment-key\r\n"), 0600); err != nil {
		t.Fatal(err)
	}
	if key, err := readAuthKey(path); err != nil || key != "test-enrollment-key" {
		t.Fatalf("key could not be read: %v", err)
	}
}

func TestConfigRejectsTrailingJSONAndOversize(t *testing.T) {
	base := `{"control_url":"https://network.example.com","hostname":"pc-a"}`
	for _, content := range []string{base + `{}`, base + strings.Repeat(" ", 64*1024)} {
		path := filepath.Join(t.TempDir(), "config.json")
		if err := os.WriteFile(path, []byte(content), 0600); err != nil {
			t.Fatal(err)
		}
		if _, err := loadConfig(path); err == nil {
			t.Fatal("invalid JSON file accepted")
		}
	}
}

func TestRoutesDoNotOverrideOtherNetworks(t *testing.T) {
	prefix := netip.MustParsePrefix("100.120.0.0/24")
	for _, other := range []string{"100.64.0.0/10", "100.120.0.0/24", "100.120.0.42/32", "0.0.0.0/1"} {
		if err := checkRouteConflict(prefix, []netip.Prefix{netip.MustParsePrefix(other)}); err == nil {
			t.Errorf("overlap with %s accepted", other)
		}
	}
	if err := checkRouteConflict(prefix, []netip.Prefix{netip.MustParsePrefix("0.0.0.0/0"), netip.MustParsePrefix("192.168.0.0/24"), netip.MustParsePrefix("100.121.0.0/24")}); err != nil {
		t.Fatal(err)
	}
}

func TestStateLockReleasedWithoutDeletingState(t *testing.T) {
	dir := t.TempDir()
	state := filepath.Join(dir, "tailscaled.state")
	if err := os.WriteFile(state, []byte("existing identity"), 0600); err != nil {
		t.Fatal(err)
	}
	first, err := lockState(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer first.Close()
	if second, err := lockState(dir); err == nil {
		second.Close()
		t.Fatal("two owners accepted")
	}
	first.Close()
	third, err := lockState(dir)
	if err != nil {
		t.Fatal(err)
	}
	third.Close()
	data, err := os.ReadFile(state)
	if err != nil || string(data) != "existing identity" {
		t.Fatalf("state changed: %q, %v", data, err)
	}
}

func TestInvalidKeyNeverAppearsInErrors(t *testing.T) {
	path := filepath.Join(t.TempDir(), "enroll.key")
	for _, key := range []string{"secret token", strings.Repeat("secret", 1000), ""} {
		if err := os.WriteFile(path, []byte(key), 0600); err != nil {
			t.Fatal(err)
		}
		if _, err := readAuthKey(path); err == nil || strings.Contains(err.Error(), "secret") {
			t.Fatalf("key validation: %v", err)
		}
	}
}
