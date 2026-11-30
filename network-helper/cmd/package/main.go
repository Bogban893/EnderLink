// Builds a self-contained prototype directory. No installer, service or live
// network configuration is changed on the build machine.
package main

import (
	"archive/zip"
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"sort"
	"strings"
	"time"
)

const wintunURL = "https://www.wintun.net/builds/wintun-0.14.1.zip"
const wintunSHA256 = "07c256185d6ee3652e09fa55c0b673e2624b565e02c4b9091c79ca7d2f24ef51"

func main() {
	if err := build(); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}

func build() error {
	target := flag.String("target", "windows-amd64", "windows-amd64 or linux-amd64")
	flag.Parse()
	if *target != "windows-amd64" && *target != "linux-amd64" {
		return errors.New("unsupported target")
	}
	if _, err := os.Stat("config.example.json"); err != nil {
		return errors.New("run this command from network-helper")
	}
	platform := strings.Split(*target, "-")[0]
	output := filepath.Join("build", *target)
	if err := os.MkdirAll(output, 0755); err != nil {
		return err
	}
	// Keep generated dependency notices outside the main module's ./... scan.
	if err := os.WriteFile(filepath.Join("build", "go.mod"), []byte("module enderlink.invalid/generated-artifacts\n"), 0644); err != nil {
		return err
	}
	goBinary := filepath.Join(runtime.GOROOT(), "bin", "go")
	if runtime.GOOS == "windows" {
		goBinary += ".exe"
	}
	env := append(os.Environ(), "GOOS="+platform, "GOARCH=amd64", "CGO_ENABLED=0")
	binary := "enderlink-network"
	if platform == "windows" {
		binary += ".exe"
	}
	compile := exec.Command(goBinary, "build", "-mod=readonly", "-trimpath", "-buildvcs=false", "-ldflags=-s -w", "-o", filepath.Join(output, binary), ".")
	compile.Env, compile.Stdout, compile.Stderr = env, os.Stdout, os.Stderr
	if err := compile.Run(); err != nil {
		return err
	}
	for _, name := range []string{"config.example.json", "README.md"} {
		if err := copyFile(name, filepath.Join(output, name)); err != nil {
			return err
		}
	}
	if platform == "windows" {
		for _, name := range []string{"Start-Network.ps1", "Start-Probe.ps1"} {
			if err := copyFile(filepath.Join("scripts", name), filepath.Join(output, name)); err != nil {
				return err
			}
		}
		if err := addWintun(output); err != nil {
			return err
		}
	}
	// Include notices from the modules actually linked for this platform.
	list := exec.Command(goBinary, "list", "-mod=readonly", "-deps", "-json", ".")
	list.Env = env
	data, err := list.Output()
	if err != nil {
		return err
	}
	decoder := json.NewDecoder(bytes.NewReader(data))
	modules := make(map[string]string)
	for {
		var pkg struct {
			Module *struct{ Path, Version, Dir string }
		}
		if err := decoder.Decode(&pkg); err == io.EOF {
			break
		} else if err != nil {
			return err
		}
		if m := pkg.Module; m != nil && m.Version != "" {
			modules[m.Path+"@"+m.Version] = m.Dir
		}
	}
	var names []string
	for name := range modules {
		names = append(names, name)
	}
	sort.Strings(names)
	for _, name := range names {
		entries, err := os.ReadDir(modules[name])
		if err != nil {
			return err
		}
		for _, entry := range entries {
			upper := strings.ToUpper(entry.Name())
			if entry.IsDir() || !(strings.HasPrefix(upper, "LICENSE") || strings.HasPrefix(upper, "COPYING") || strings.HasPrefix(upper, "NOTICE")) {
				continue
			}
			destination := filepath.Join(output, "licenses", strings.ReplaceAll(name, "/", "_"), entry.Name())
			if err := copyFile(filepath.Join(modules[name], entry.Name()), destination); err != nil {
				return err
			}
		}
	}
	if err := copyFile(filepath.Join(runtime.GOROOT(), "LICENSE"), filepath.Join(output, "licenses", "Go-LICENSE")); err != nil {
		return err
	}
	if err := os.WriteFile(filepath.Join(output, "dependencies.txt"), []byte(strings.Join(names, "\n")+"\n"), 0644); err != nil {
		return err
	}
	var hashes []string
	for _, name := range []string{binary, "wintun.dll"} {
		data, err := os.ReadFile(filepath.Join(output, name))
		if os.IsNotExist(err) {
			continue
		} else if err != nil {
			return err
		}
		hash := sha256.Sum256(data)
		hashes = append(hashes, hex.EncodeToString(hash[:])+"  "+name)
	}
	if err := os.WriteFile(filepath.Join(output, "SHA256SUMS"), []byte(strings.Join(hashes, "\n")+"\n"), 0644); err != nil {
		return err
	}
	fmt.Println("Package:", output)
	return nil
}

func copyFile(source, destination string) error {
	data, err := os.ReadFile(source)
	if err != nil {
		return err
	}
	if err := os.MkdirAll(filepath.Dir(destination), 0755); err != nil {
		return err
	}
	return os.WriteFile(destination, data, 0644)
}

func addWintun(output string) error {
	client := &http.Client{Timeout: 60 * time.Second}
	response, err := client.Get(wintunURL)
	if err != nil {
		return err
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return fmt.Errorf("Wintun download: HTTP %d", response.StatusCode)
	}
	data, err := io.ReadAll(io.LimitReader(response.Body, 16*1024*1024+1))
	if err != nil {
		return err
	}
	hash := sha256.Sum256(data)
	if hex.EncodeToString(hash[:]) != wintunSHA256 {
		return errors.New("Wintun archive SHA-256 mismatch")
	}
	archive, err := zip.NewReader(bytes.NewReader(data), int64(len(data)))
	if err != nil {
		return err
	}
	for _, needed := range []struct{ source, destination string }{
		{"wintun/bin/amd64/wintun.dll", "wintun.dll"},
		{"wintun/LICENSE.txt", "licenses/Wintun-LICENSE.txt"},
	} {
		file, err := archive.Open(needed.source)
		if err != nil {
			return err
		}
		content, err := io.ReadAll(io.LimitReader(file, 16*1024*1024+1))
		file.Close()
		if err != nil {
			return err
		}
		destination := filepath.Join(output, filepath.FromSlash(needed.destination))
		if err := os.MkdirAll(filepath.Dir(destination), 0755); err != nil {
			return err
		}
		if err := os.WriteFile(destination, content, 0644); err != nil {
			return err
		}
	}
	return nil
}
