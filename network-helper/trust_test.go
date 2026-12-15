package main

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"math/big"
	"os"
	"os/exec"
	"path/filepath"
	"testing"
	"time"
)

func TestCustomTrustPreservesCertificateValidation(t *testing.T) {
	if os.Getenv("ENDERLINK_TRUST_CHILD") == "1" {
		if err := configureTrust(os.Getenv("ENDERLINK_TRUST_CA")); err != nil {
			t.Fatal(err)
		}
		data, err := os.ReadFile(os.Getenv("ENDERLINK_TRUST_LEAF"))
		if err != nil {
			t.Fatal(err)
		}
		cert, err := x509.ParseCertificate(data)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := cert.Verify(x509.VerifyOptions{DNSName: "server.test"}); err != nil {
			t.Fatal(err)
		}
		if _, err := cert.Verify(x509.VerifyOptions{DNSName: "attacker.test"}); err == nil {
			t.Fatal("hostname verification disabled")
		}
		if _, err := cert.Verify(x509.VerifyOptions{DNSName: "server.test", CurrentTime: time.Now().Add(48 * time.Hour)}); err == nil {
			t.Fatal("expiration verification disabled")
		}
		return
	}
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	ca := &x509.Certificate{SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: "isolated test CA"}, IsCA: true,
		BasicConstraintsValid: true, KeyUsage: x509.KeyUsageCertSign, NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(24 * time.Hour)}
	caDER, err := x509.CreateCertificate(rand.Reader, ca, ca, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	leaf := &x509.Certificate{SerialNumber: big.NewInt(2), DNSNames: []string{"server.test"}, NotBefore: ca.NotBefore,
		NotAfter: ca.NotAfter, KeyUsage: x509.KeyUsageDigitalSignature, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth}}
	leafDER, err := x509.CreateCertificate(rand.Reader, leaf, ca, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	for _, format := range []string{"PEM", "DER"} {
		t.Run(format, func(t *testing.T) {
			dir := t.TempDir()
			data := caDER
			if format == "PEM" {
				data = pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: caDER})
			}
			caPath, leafPath := filepath.Join(dir, "ca"), filepath.Join(dir, "leaf")
			if err := os.WriteFile(caPath, data, 0600); err != nil {
				t.Fatal(err)
			}
			if err := os.WriteFile(leafPath, leafDER, 0600); err != nil {
				t.Fatal(err)
			}
			executable, err := os.Executable()
			if err != nil {
				t.Fatal(err)
			}
			ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
			defer cancel()
			command := exec.CommandContext(ctx, executable, "-test.run=^TestCustomTrustPreservesCertificateValidation$")
			command.Env = append(os.Environ(), "ENDERLINK_TRUST_CHILD=1", "ENDERLINK_TRUST_CA="+caPath, "ENDERLINK_TRUST_LEAF="+leafPath)
			if output, err := command.CombinedOutput(); err != nil {
				t.Fatalf("trust test: %v\n%s", err, output)
			}
		})
	}
}
