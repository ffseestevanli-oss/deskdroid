package main

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net"
	"sync"
	"time"
)

// SMS mode: no Google at all. The DeskDroid Android app (SmsBridge.kt) owns the phone's
// SMS/MMS through the official Telephony APIs, ideally as the default SMS app, and serves
// them to ddmsgd over a local socket. ddmsgd only relays; the messages stay in Android's
// own SMS database, so any other SMS app the user installs later sees the same history.
//
// Protocol: one JSON object per line, both ways.
//
//	ddmsgd -> app   {"id":1,"op":"status"}
//	                {"id":2,"op":"conversations"}
//	                {"id":3,"op":"messages","conv":"42","before":"1796751367438"}
//	                {"id":4,"op":"send","conv":"42","text":"hi","tmp":"tmp_1"}
//	                {"id":5,"op":"read","conv":"42"}
//	app -> ddmsgd   {"id":1,"ok":true,"result":...}  or  {"id":1,"ok":false,"error":"..."}
//	                {"event":{...}}   an Event, the same shape the UIs get from /api/events
//
// The app's socket is in Linux's abstract namespace and it only accepts peers with its own
// uid, so other apps on the phone can't read texts through it.
const smsSocket = "@io.deskdroid.messages.sms"

type smsBridgeStatus struct {
	DefaultApp  bool `json:"defaultApp"`
	Permissions bool `json:"permissions"`
}

type sms struct {
	addr string
	emit func(Event)

	mu      sync.Mutex
	conn    net.Conn
	enc     *json.Encoder
	nextID  int64
	waiting map[int64]chan smsReply
	status  Status
	cancel  context.CancelFunc
}

type smsReply struct {
	ID     int64           `json:"id"`
	OK     bool            `json:"ok"`
	Result json.RawMessage `json:"result"`
	Error  string          `json:"error"`
	Event  *Event          `json:"event"`
}

func newSMS(addr string) *sms {
	return &sms{addr: addr, waiting: map[int64]chan smsReply{}, status: Status{Backend: "sms", NeedsSetup: "bridge"}}
}

func (b *sms) Start(ctx context.Context, emit func(Event)) error {
	b.emit = emit
	ctx, b.cancel = context.WithCancel(ctx)
	go b.loop(ctx)
	return nil
}

func (b *sms) Stop() {
	if b.cancel != nil {
		b.cancel()
	}
	b.mu.Lock()
	if b.conn != nil {
		_ = b.conn.Close()
	}
	b.mu.Unlock()
}

// loop keeps one connection to the app open, reconnecting with backoff.
func (b *sms) loop(ctx context.Context) {
	wait := 500 * time.Millisecond
	for ctx.Err() == nil {
		var d net.Dialer
		conn, err := d.DialContext(ctx, "unix", b.addr)
		if err != nil {
			b.setStatus(func(s *Status) {
				*s = Status{Backend: "sms", NeedsSetup: "bridge", Error: "Waiting for the DeskDroid app's SMS bridge"}
			})
			select {
			case <-ctx.Done():
				return
			case <-time.After(wait):
			}
			wait = min(wait*2, 10*time.Second)
			continue
		}
		wait = 500 * time.Millisecond
		b.mu.Lock()
		b.conn, b.enc = conn, json.NewEncoder(conn)
		b.mu.Unlock()
		go b.refreshStatus(ctx)
		b.read(conn)
		b.mu.Lock()
		b.conn, b.enc = nil, nil
		for id, c := range b.waiting {
			c <- smsReply{ID: id, Error: "SMS bridge disconnected"}
			delete(b.waiting, id)
		}
		b.mu.Unlock()
	}
}

func (b *sms) read(conn net.Conn) {
	sc := bufio.NewScanner(conn)
	sc.Buffer(make([]byte, 64*1024), 16*1024*1024)
	for sc.Scan() {
		var r smsReply
		if err := json.Unmarshal(sc.Bytes(), &r); err != nil {
			log.Printf("sms bridge: bad line: %v", err)
			continue
		}
		if r.Event != nil {
			if r.Event.Type == "status" {
				go b.refreshStatus(context.Background())
				continue
			}
			b.emit(*r.Event)
			continue
		}
		b.mu.Lock()
		c := b.waiting[r.ID]
		delete(b.waiting, r.ID)
		b.mu.Unlock()
		if c != nil {
			c <- r
		}
	}
}

func (b *sms) call(ctx context.Context, op string, args map[string]any, out any) error {
	b.mu.Lock()
	if b.enc == nil {
		b.mu.Unlock()
		return errors.New("the DeskDroid app's SMS bridge isn't running")
	}
	b.nextID++
	id := b.nextID
	c := make(chan smsReply, 1)
	b.waiting[id] = c
	req := map[string]any{"id": id, "op": op}
	for k, v := range args {
		req[k] = v
	}
	err := b.enc.Encode(req)
	b.mu.Unlock()
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	select {
	case r := <-c:
		if !r.OK {
			if r.Error == "" {
				r.Error = op + " failed"
			}
			return errors.New(r.Error)
		}
		if out != nil {
			return json.Unmarshal(r.Result, out)
		}
		return nil
	case <-ctx.Done():
		b.mu.Lock()
		delete(b.waiting, id)
		b.mu.Unlock()
		return fmt.Errorf("SMS bridge: %s timed out", op)
	}
}

func (b *sms) refreshStatus(ctx context.Context) {
	var bs smsBridgeStatus
	err := b.call(ctx, "status", nil, &bs)
	b.setStatus(func(s *Status) {
		*s = Status{Backend: "sms", Connected: err == nil, PhoneOnline: err == nil, DefaultApp: bs.DefaultApp}
		switch {
		case err != nil:
			s.NeedsSetup, s.Error = "bridge", err.Error()
		case !bs.Permissions:
			s.NeedsSetup = "permission"
		case !bs.DefaultApp:
			// Usable: reading and sending work, but another app stores incoming texts.
			s.Paired, s.NeedsSetup = true, "default"
		default:
			s.Paired = true
		}
	})
}

func (b *sms) setStatus(f func(*Status)) {
	b.mu.Lock()
	old := b.status
	f(&b.status)
	st := b.status
	b.mu.Unlock()
	if st != old && b.emit != nil {
		b.emit(Event{Type: "status", Status: &st})
	}
}

func (b *sms) Status() Status {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.status
}

func (b *sms) Conversations(ctx context.Context) ([]Conversation, error) {
	var out []Conversation
	return out, b.call(ctx, "conversations", nil, &out)
}

func (b *sms) Messages(ctx context.Context, convID, before string) ([]Message, string, error) {
	var out struct {
		Messages []Message `json:"messages"`
		Before   string    `json:"before"`
	}
	err := b.call(ctx, "messages", map[string]any{"conv": convID, "before": before}, &out)
	return out.Messages, out.Before, err
}

func (b *sms) Send(ctx context.Context, convID, text, tmpID string) error {
	return b.call(ctx, "send", map[string]any{"conv": convID, "text": text, "tmp": tmpID}, nil)
}

func (b *sms) MarkRead(ctx context.Context, convID, msgID string) error {
	return b.call(ctx, "read", map[string]any{"conv": convID}, nil)
}

var errSMSMode = errors.New("SMS mode doesn't pair with Google; switch to Google mode for RCS")

func (b *sms) PairGoogle(ctx context.Context, cookies map[string]string) error { return errSMSMode }
func (b *sms) PairQR(ctx context.Context) error                                { return errSMSMode }
func (b *sms) Unpair(ctx context.Context) error                                { return nil }
