package main

import (
	"crypto/x509"
	"errors"
	"io"
	"os"
	"strings"
)

// Trust is scoped to this helper process, including both control and DERP.
// No certificate is installed in the operating system and TLS verification
// (including hostname and expiration) stays enabled.
func configureTrust(path string) error {
	if path == "" {
		return nil
	}
	file, err := os.Open(path)
	if err != nil {
		return errors.New("cannot open tls_ca_file")
	}
	defer file.Close()
	data, err := io.ReadAll(io.LimitReader(file, 64*1024+1))
	if err != nil || len(data) > 64*1024 {
		return errors.New("cannot read tls_ca_file (maximum 64 KiB)")
	}
	// An explicit CA bundle is a separate trust scope, not the Windows
	// systemPool (whose platform verifier would ignore fallback additions).
	roots := x509.NewCertPool()
	if !roots.AppendCertsFromPEM(data) {
		cert, err := x509.ParseCertificate(data)
		if err != nil || !cert.IsCA {
			return errors.New("tls_ca_file must contain a PEM or DER CA certificate")
		}
		roots.AddCert(cert)
	}
	// Required on Windows too: its normal verifier uses the OS store. This
	// setting applies only to the separate helper, never to the user's system.
	var knobs []string
	for _, knob := range strings.Split(os.Getenv("GODEBUG"), ",") {
		if knob != "" && !strings.HasPrefix(knob, "x509usefallbackroots=") {
			knobs = append(knobs, knob)
		}
	}
	if err := os.Setenv("GODEBUG", strings.Join(append(knobs, "x509usefallbackroots=1"), ",")); err != nil {
		return err
	}
	x509.SetFallbackRoots(roots)
	return nil
}
