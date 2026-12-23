package main

import (
	"context"
	"fmt"
	"sort"
	"strconv"
	"sync"
	"time"
)

// demo is a made-up phone so the UIs can be built and tested without pairing.
type demo struct {
	mu    sync.Mutex
	convs map[string]*Conversation
	msgs  map[string][]Message
	emit  func(Event)
	seq   int
}

func newDemo() *demo { return &demo{convs: map[string]*Conversation{}, msgs: map[string][]Message{}} }

func (d *demo) Start(ctx context.Context, emit func(Event)) error {
	d.emit = emit
	now := time.Now()
	add := func(id, name string, group, rcs bool, color string, lines ...string) {
		d.convs[id] = &Conversation{ID: id, Name: name, Group: group, RCS: rcs, Color: color}
		for i, l := range lines {
			me := l[0] == '>'
			if me {
				l = l[1:]
			}
			from := name
			if me {
				from = "You"
			}
			t := now.Add(-time.Duration(len(lines)-i) * 7 * time.Minute)
			if id != "c1" {
				t = t.Add(-3 * time.Hour)
			}
			d.push(Message{ConvID: id, From: from, Me: me, Text: l, Time: t.UnixMilli(), Status: map[bool]string{true: "read", false: "received"}[me]})
		}
	}
	add("c1", "Alex Rivera", false, true, "#4f8ef7",
		"Did the external monitor work with DeskDroid?",
		">Yes! Full Plasma on the TV, mouse and keyboard over Bluetooth",
		"No way. Can you text from it?",
		">That's literally what I'm doing right now")
	add("c2", "Family", true, true, "#e57373",
		"Dinner at 7 on Sunday?",
		">I'll bring dessert")
	add("c3", "+1 555-0134", false, false, "#81c784",
		"Your verification code is 482913")
	d.convs["c1"].Unread = true
	return nil
}

func (d *demo) push(m Message) Message {
	d.seq++
	m.ID = "m" + strconv.Itoa(d.seq)
	d.msgs[m.ConvID] = append(d.msgs[m.ConvID], m)
	c := d.convs[m.ConvID]
	c.Snippet, c.Time = m.Text, m.Time
	if m.Me {
		c.Snippet = "You: " + m.Text
	}
	return m
}

func (d *demo) Status() Status {
	return Status{Backend: "demo", Paired: true, Connected: true, PhoneOnline: true}
}

func (d *demo) Conversations(ctx context.Context) ([]Conversation, error) {
	d.mu.Lock()
	defer d.mu.Unlock()
	out := make([]Conversation, 0, len(d.convs))
	for _, c := range d.convs {
		out = append(out, *c)
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Time > out[j].Time })
	return out, nil
}

func (d *demo) Messages(ctx context.Context, convID, before string) ([]Message, string, error) {
	d.mu.Lock()
	defer d.mu.Unlock()
	if _, ok := d.convs[convID]; !ok {
		return nil, "", fmt.Errorf("no conversation %q", convID)
	}
	return append([]Message(nil), d.msgs[convID]...), "", nil
}

func (d *demo) Send(ctx context.Context, convID, text, tmpID string) error {
	d.mu.Lock()
	c, ok := d.convs[convID]
	if !ok {
		d.mu.Unlock()
		return fmt.Errorf("no conversation %q", convID)
	}
	m := d.push(Message{ConvID: convID, From: "You", Me: true, Text: text, Time: time.Now().UnixMilli(), Status: "sent", TmpID: tmpID})
	cc := *c
	d.mu.Unlock()
	d.emit(Event{Type: "message", Msg: &m})
	d.emit(Event{Type: "conversation", Conv: &cc})

	// Pretend the other side reads it, types, and answers.
	go func() {
		time.Sleep(800 * time.Millisecond)
		m.Status = "read"
		d.emit(Event{Type: "message", Msg: &m})
		d.emit(Event{Type: "typing", ConvID: convID, Typing: true})
		time.Sleep(1500 * time.Millisecond)
		d.emit(Event{Type: "typing", ConvID: convID, Typing: false})
		d.mu.Lock()
		r := d.push(Message{ConvID: convID, From: c.Name, Text: "Got it: “" + text + "”", Time: time.Now().UnixMilli(), Status: "received"})
		c.Unread = true
		cc := *c
		d.mu.Unlock()
		d.emit(Event{Type: "message", Msg: &r})
		d.emit(Event{Type: "conversation", Conv: &cc})
	}()
	return nil
}

func (d *demo) MarkRead(ctx context.Context, convID, msgID string) error {
	d.mu.Lock()
	c, ok := d.convs[convID]
	if ok {
		c.Unread = false
	}
	var cc Conversation
	if ok {
		cc = *c
	}
	d.mu.Unlock()
	if ok {
		d.emit(Event{Type: "conversation", Conv: &cc})
	}
	return nil
}

func (d *demo) PairGoogle(ctx context.Context, cookies map[string]string) error { return nil }
func (d *demo) PairQR(ctx context.Context) error                                { return nil }
func (d *demo) Unpair(ctx context.Context) error                                { return nil }

func (d *demo) Stop() {}
