package main

import (
	"context"
	"errors"
	"net"
	"testing"
	"time"
)

func TestOSSocketProbeTCPUDPAndShutdown(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	listener, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	address := listener.Addr().String()
	listener.Close()
	ready := make(chan struct{})
	done := make(chan error, 1)
	go func() { done <- serveProbe(ctx, address, func(any) error { close(ready); return nil }) }()
	select {
	case <-ready:
	case err := <-done:
		t.Fatalf("server failed: %v", err)
	case <-time.After(3 * time.Second):
		t.Fatal("server did not become ready")
	}
	probeCtx, stopProbe := context.WithTimeout(ctx, 3*time.Second)
	defer stopProbe()
	if err := probe(probeCtx, address, func(any) error { return nil }); err != nil {
		t.Fatal(err)
	}
	// A connected TCP client sending no bytes must not prevent cancellation.
	stalled, err := net.DialTimeout("tcp4", address, time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer stalled.Close()
	cancel()
	select {
	case err := <-done:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("probe server did not close")
	}
	reopened, err := net.Listen("tcp4", address)
	if err != nil {
		t.Fatal("TCP port was not released:", err)
	}
	reopened.Close()
	udp, err := net.ListenPacket("udp4", address)
	if err != nil {
		t.Fatal("UDP port was not released:", err)
	}
	udp.Close()
}

func TestProbeRejectsWrongResponseAndHonorsCancellation(t *testing.T) {
	listener, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	go func() {
		conn, err := listener.Accept()
		if err != nil {
			return
		}
		defer conn.Close()
		_, _ = conn.Write(make([]byte, 32))
	}()
	if err := probeOne(context.Background(), "tcp4", listener.Addr().String()); err == nil {
		t.Fatal("wrong echo accepted")
	}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if err := probeOne(ctx, "tcp4", listener.Addr().String()); !errors.Is(err, context.Canceled) {
		t.Fatalf("cancellation lost: %v", err)
	}
}

func TestProbeRequiresExplicitUnicastEndpoint(t *testing.T) {
	for _, address := range []string{"", ":25571", "0.0.0.0:25571", "224.0.2.60:4445", "example.com:25571", "[::1]:25571", "100.120.0.1:0"} {
		if err := validateProbeAddress(address); err == nil {
			t.Errorf("accepted %q", address)
		}
	}
}
