package main

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"time"
)

// The agent owns this private directory. Only stop/lease files are read; no
// commands or executable paths are accepted by the elevated helper at runtime.
// A dead agent loses its lease so even an elevated Windows helper stops itself.
func runControlled(parent context.Context, dir string, action func(context.Context, func(any) error) error) error {
	if !filepath.IsAbs(dir) {
		return errors.New("control-dir must be absolute")
	}
	info, err := os.Stat(filepath.Join(dir, "lease"))
	if err != nil || !info.Mode().IsRegular() || time.Since(info.ModTime()) > 20*time.Second {
		return errors.New("agent lease missing or expired")
	}
	ctx, cancel := context.WithCancel(parent)
	defer cancel()
	finished := make(chan struct{})
	go func() {
		defer close(finished)
		watchControl(ctx, dir, 20*time.Second, 200*time.Millisecond, cancel)
	}()
	emit := func(event any) error {
		data, err := json.Marshal(event)
		if err != nil {
			return err
		}
		file, err := os.CreateTemp(dir, "event-")
		if err != nil {
			return err
		}
		name := file.Name()
		defer os.Remove(name)
		// The directory restricts access to the agent owner. On Linux the helper
		// can be root while its agent is not, so the snapshot itself is readable.
		if err = file.Chmod(0644); err == nil {
			_, err = file.Write(data)
		}
		err = errors.Join(err, file.Close())
		if err != nil {
			return err
		}
		return os.Rename(name, filepath.Join(dir, "event.json"))
	}
	err = action(ctx, emit)
	cancel()
	<-finished
	event := map[string]any{"version": 1, "event": "stopped"}
	if err != nil {
		event["event"], event["message"] = "error", err.Error()
	}
	return errors.Join(err, emit(event))
}

func watchControl(ctx context.Context, dir string, maximumAge, interval time.Duration, cancel context.CancelFunc) {
	ticker := time.NewTicker(interval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			_, stopErr := os.Stat(filepath.Join(dir, "stop"))
			lease, leaseErr := os.Stat(filepath.Join(dir, "lease"))
			if stopErr == nil || !os.IsNotExist(stopErr) || leaseErr != nil || time.Since(lease.ModTime()) > maximumAge {
				cancel()
				return
			}
		}
	}
}
