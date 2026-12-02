package main

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestControlledRunStopsGracefullyAndPublishesFinalSnapshot(t *testing.T) {
	dir := t.TempDir()
	if err := os.WriteFile(filepath.Join(dir, "lease"), []byte("1"), 0600); err != nil {
		t.Fatal(err)
	}
	started := make(chan struct{})
	done := make(chan error, 1)
	go func() {
		done <- runControlled(context.Background(), dir, func(ctx context.Context, emit func(any) error) error {
			if err := emit(map[string]any{"version": 1, "event": "connecting"}); err != nil {
				return err
			}
			close(started)
			<-ctx.Done()
			return os.WriteFile(filepath.Join(dir, "cleaned"), []byte("yes"), 0600)
		})
	}()
	select {
	case <-started:
	case <-time.After(3 * time.Second):
		t.Fatal("not started")
	}
	if err := os.WriteFile(filepath.Join(dir, "stop"), []byte("1"), 0600); err != nil {
		t.Fatal(err)
	}
	select {
	case err := <-done:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("did not stop")
	}
	if _, err := os.Stat(filepath.Join(dir, "cleaned")); err != nil {
		t.Fatal(err)
	}
	data, err := os.ReadFile(filepath.Join(dir, "event.json"))
	if err != nil {
		t.Fatal(err)
	}
	var snapshot map[string]any
	if err := json.Unmarshal(data, &snapshot); err != nil || snapshot["event"] != "stopped" {
		t.Fatalf("snapshot: %s (%v)", data, err)
	}
}

func TestExpiredAgentLeaseCancelsHelper(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "lease")
	if err := os.WriteFile(path, []byte("1"), 0600); err != nil {
		t.Fatal(err)
	}
	old := time.Now().Add(-time.Minute)
	if err := os.Chtimes(path, old, old); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go watchControl(ctx, dir, time.Second, time.Millisecond, cancel)
	select {
	case <-ctx.Done():
	case <-time.After(time.Second):
		t.Fatal("expired lease was ignored")
	}
	called := false
	if err := runControlled(context.Background(), dir, func(context.Context, func(any) error) error { called = true; return nil }); err == nil || called {
		t.Fatal("an expired lease started the network backend")
	}
}
