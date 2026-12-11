package main

import (
	"bufio"
	"context"
	"encoding/json"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"testing"
	"time"
)

// fakeBridge plays the Android app's side of the SMS bridge protocol.
func fakeBridge(t *testing.T, addr string, defaultApp bool) (sent chan map[string]any) {
	ln, err := net.Listen("unix", addr)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { ln.Close() })
	sent = make(chan map[string]any, 4)
	go func() {
		conn, err := ln.Accept()
		if err != nil {
			return
		}
		enc := json.NewEncoder(conn)
		sc := bufio.NewScanner(conn)
		for sc.Scan() {
			var req map[string]any
			_ = json.Unmarshal(sc.Bytes(), &req)
			id := req["id"]
			switch req["op"] {
			case "status":
				enc.Encode(map[string]any{"id": id, "ok": true, "result": map[string]bool{"defaultApp": defaultApp, "permissions": true}})
			case "conversations":
				enc.Encode(map[string]any{"id": id, "ok": true, "result": []Conversation{{ID: "42", Name: "Sam", Snippet: "yo", Time: 1}}})
			case "messages":
				enc.Encode(map[string]any{"id": id, "ok": true, "result": map[string]any{"messages": []Message{{ID: "sms-1", ConvID: "42", Text: "yo"}}, "before": ""}})
			case "send":
				sent <- req
				enc.Encode(map[string]any{"id": id, "ok": true})
				enc.Encode(map[string]any{"event": Event{Type: "message", Msg: &Message{ID: "sms-2", ConvID: "42", Me: true, Text: fmt.Sprint(req["text"]), Status: "sent", TmpID: fmt.Sprint(req["tmp"])}}})
			default:
				enc.Encode(map[string]any{"id": id, "ok": false, "error": "unknown op"})
			}
		}
	}()
	return sent
}

func waitFor(t *testing.T, what string, f func() bool) {
	for i := 0; i < 100; i++ {
		if f() {
			return
		}
		time.Sleep(20 * time.Millisecond)
	}
	t.Fatalf("timed out waiting for %s", what)
}

func TestSMSBackend(t *testing.T) {
	addr := fmt.Sprintf("@ddmsgd-test-%d", os.Getpid())
	sent := fakeBridge(t, addr, false)
	events := make(chan Event, 16)
	b := newSMS(addr)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	b.Start(ctx, func(e Event) { events <- e })
	defer b.Stop()

	waitFor(t, "bridge status", func() bool { return b.Status().Connected })
	if st := b.Status(); !st.Paired || st.NeedsSetup != "default" || st.DefaultApp {
		t.Fatalf("status %+v: want usable, asking to become default", st)
	}
	convs, err := b.Conversations(ctx)
	if err != nil || len(convs) != 1 || convs[0].Name != "Sam" {
		t.Fatalf("conversations %v %v", convs, err)
	}
	msgs, _, err := b.Messages(ctx, "42", "")
	if err != nil || len(msgs) != 1 {
		t.Fatalf("messages %v %v", msgs, err)
	}
	if err := b.Send(ctx, "42", "hello", "tmp_9"); err != nil {
		t.Fatal(err)
	}
	if req := <-sent; req["text"] != "hello" || req["conv"] != "42" {
		t.Fatalf("bridge got %v", req)
	}
	for e := range events {
		if e.Type == "message" {
			if e.Msg.TmpID != "tmp_9" {
				t.Fatalf("event %+v", e.Msg)
			}
			break
		}
	}
	if err := b.PairQR(ctx); err != errSMSMode {
		t.Fatalf("PairQR in SMS mode: %v", err)
	}
}

func TestSMSWithoutBridge(t *testing.T) {
	b := newSMS("@ddmsgd-test-nobody")
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	b.Start(ctx, func(Event) {})
	defer b.Stop()
	if _, err := b.Conversations(ctx); err == nil {
		t.Fatal("want an error with no bridge")
	}
	if st := b.Status(); st.NeedsSetup != "bridge" {
		t.Fatalf("status %+v", st)
	}
}

func TestSwitchModes(t *testing.T) {
	dir := t.TempDir()
	addr := fmt.Sprintf("@ddmsgd-test-sw-%d", os.Getpid())
	fakeBridge(t, addr, true)
	sw := newSwitcher(filepath.Join(dir, "mode"), ModeGoogle, func(m string) Backend {
		if m == ModeSMS {
			return newSMS(addr)
		}
		return newGM(filepath.Join(dir, "session.json"))
	})
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	sw.Start(ctx, func(Event) {})
	if st := sw.Status(); st.Mode != ModeGoogle || st.Paired {
		t.Fatalf("start %+v", st)
	}
	if err := sw.SetMode(ModeSMS); err != nil {
		t.Fatal(err)
	}
	waitFor(t, "sms connected", func() bool { return sw.Status().Paired })
	if st := sw.Status(); st.Mode != ModeSMS || !st.DefaultApp || st.NeedsSetup != "" {
		t.Fatalf("after switch %+v", st)
	}
	if b, _ := os.ReadFile(filepath.Join(dir, "mode")); string(b) != ModeSMS {
		t.Fatalf("mode file %q", b)
	}
	// The choice survives a restart.
	if again := newSwitcher(filepath.Join(dir, "mode"), ModeGoogle, nil); again.Mode() != ModeSMS {
		t.Fatalf("restart mode %q", again.Mode())
	}
	if err := sw.SetMode("carrier-pigeon"); err == nil {
		t.Fatal("want an error for an unknown mode")
	}
	sw.Stop()
}
