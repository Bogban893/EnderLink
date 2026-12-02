package main

import (
	"context"
	"crypto/rand"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"sync"
	"time"
)

// This check deliberately uses OS sockets, not tsnet.Dial/Listen: success must
// prove that another application can use the virtual IP through the system TUN.
func probe(ctx context.Context, address string, emit func(any) error) error {
	if err := validateProbeAddress(address); err != nil {
		return err
	}
	for _, network := range []string{"tcp4", "udp4"} {
		if err := probeOne(ctx, network, address); err != nil {
			return fmt.Errorf("%s probe: %w", network, err)
		}
	}
	return emit(map[string]any{"version": 1, "event": "probe_ok", "peer": address, "tcp": true, "udp": true})
}

func validateProbeAddress(address string) error {
	ip, err := netip.ParseAddrPort(address)
	if err != nil || !ip.Addr().Is4() || ip.Addr().IsUnspecified() || ip.Addr().IsMulticast() || ip.Port() == 0 {
		return errors.New("probe requires a literal unicast IPv4:port")
	}
	return nil
}

func probeOne(ctx context.Context, network, address string) error {
	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	conn, err := new(net.Dialer).DialContext(ctx, network, address)
	if err != nil {
		return err
	}
	defer conn.Close()
	stop := context.AfterFunc(ctx, func() { conn.Close() })
	defer stop()
	deadline, _ := ctx.Deadline()
	_ = conn.SetDeadline(deadline)
	var request [32]byte
	if _, err := rand.Read(request[:]); err != nil {
		return err
	}
	if _, err := conn.Write(request[:]); err != nil {
		return err
	}
	var reply [32]byte
	var read int
	if network == "udp4" {
		read, err = conn.Read(reply[:])
	} else {
		read, err = io.ReadFull(conn, reply[:])
	}
	if err != nil {
		return err
	}
	if read != len(request) || request != reply {
		return errors.New("unexpected probe response")
	}
	return nil
}

func serveProbe(ctx context.Context, address string, emit func(any) error) error {
	if err := validateProbeAddress(address); err != nil {
		return err
	}
	listener, err := net.Listen("tcp4", address)
	if err != nil {
		return err
	}
	defer listener.Close()
	udp, err := net.ListenPacket("udp4", address)
	if err != nil {
		return err
	}
	defer udp.Close()
	stop := context.AfterFunc(ctx, func() { listener.Close(); udp.Close() })
	defer stop()
	var workers sync.WaitGroup
	workers.Add(1)
	errorsCh := make(chan error, 1)
	go func() {
		defer workers.Done()
		var payload [33]byte
		for {
			n, peer, err := udp.ReadFrom(payload[:])
			if err != nil {
				if ctx.Err() == nil {
					errorsCh <- err
					listener.Close()
				}
				return
			}
			if n == 32 {
				_, _ = udp.WriteTo(payload[:n], peer)
			}
		}
	}()
	defer func() { udp.Close(); workers.Wait() }()
	if err := emit(map[string]any{"version": 1, "event": "probe_listening", "address": address}); err != nil {
		return err
	}
	for {
		conn, err := listener.Accept()
		if err != nil {
			if ctx.Err() != nil {
				return nil
			}
			select {
			case udpError := <-errorsCh:
				return udpError
			default:
				return err
			}
		}
		_ = conn.SetDeadline(time.Now().Add(2 * time.Second))
		stopConn := context.AfterFunc(ctx, func() { conn.Close() })
		var payload [32]byte
		if _, err := io.ReadFull(conn, payload[:]); err == nil {
			_, _ = conn.Write(payload[:])
		}
		stopConn()
		conn.Close()
	}
}
