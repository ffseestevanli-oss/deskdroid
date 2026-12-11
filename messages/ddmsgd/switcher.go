package main

import (
	"context"
	"fmt"
	"os"
	"strings"
	"sync"
)

// Modes the user can pick. "google" pairs with Google Messages (RCS + SMS); "sms" uses the
// phone's own SMS/MMS through the DeskDroid app and never talks to Google.
const (
	ModeGoogle = "google"
	ModeSMS    = "sms"
	ModeDemo   = "demo"
)

// switcher is the Backend the API sees. It forwards to the backend for the current mode
// and can swap it at runtime, so a de-Googled user can move to SMS mode without a restart.
type switcher struct {
	mu       sync.Mutex
	cur      Backend
	mode     string
	modePath string
	make     func(mode string) Backend
	ctx      context.Context
	emit     func(Event)
}

func newSwitcher(modePath, fallback string, mk func(string) Backend) *switcher {
	mode := fallback
	if b, err := os.ReadFile(modePath); err == nil {
		if m := strings.TrimSpace(string(b)); m == ModeGoogle || m == ModeSMS {
			mode = m
		}
	}
	return &switcher{mode: mode, modePath: modePath, make: mk}
}

func (s *switcher) backend() Backend {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.cur
}

func (s *switcher) Start(ctx context.Context, emit func(Event)) error {
	s.mu.Lock()
	s.ctx, s.emit = ctx, emit
	s.cur = s.make(s.mode)
	be := s.cur
	s.mu.Unlock()
	return be.Start(ctx, s.stamped)
}

// stamped adds the mode to every status event a backend sends.
func (s *switcher) stamped(e Event) {
	if e.Status != nil {
		st := *e.Status
		st.Mode = s.Mode()
		e.Status = &st
	}
	s.emit(e)
}

func (s *switcher) Mode() string {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.mode
}

// SetMode stops the current backend, starts the new one and remembers the choice.
func (s *switcher) SetMode(mode string) error {
	if mode != ModeGoogle && mode != ModeSMS {
		return fmt.Errorf("unknown mode %q (use %q or %q)", mode, ModeGoogle, ModeSMS)
	}
	s.mu.Lock()
	if s.mode == mode || s.mode == ModeDemo {
		s.mu.Unlock()
		return nil
	}
	old := s.cur
	s.mode = mode
	s.cur = s.make(mode)
	be := s.cur
	s.mu.Unlock()
	old.Stop()
	if err := os.WriteFile(s.modePath, []byte(mode), 0o600); err != nil {
		return err
	}
	// Announce the new mode before the backend starts, so its own (newer) status events win.
	st := s.Status()
	s.emit(Event{Type: "status", Status: &st})
	if err := be.Start(s.ctx, s.stamped); err != nil {
		st := s.Status()
		st.Error = err.Error()
		s.emit(Event{Type: "status", Status: &st})
	}
	return nil
}

func (s *switcher) Status() Status {
	st := s.backend().Status()
	st.Mode = s.Mode()
	return st
}
func (s *switcher) Conversations(ctx context.Context) ([]Conversation, error) {
	return s.backend().Conversations(ctx)
}
func (s *switcher) Messages(ctx context.Context, convID, before string) ([]Message, string, error) {
	return s.backend().Messages(ctx, convID, before)
}
func (s *switcher) Send(ctx context.Context, convID, text, tmpID string) error {
	return s.backend().Send(ctx, convID, text, tmpID)
}
func (s *switcher) MarkRead(ctx context.Context, convID, msgID string) error {
	return s.backend().MarkRead(ctx, convID, msgID)
}
func (s *switcher) PairGoogle(ctx context.Context, cookies map[string]string) error {
	if s.Mode() != ModeGoogle {
		return fmt.Errorf("switch to Google mode before pairing")
	}
	return s.backend().PairGoogle(ctx, cookies)
}
func (s *switcher) PairQR(ctx context.Context) error {
	if s.Mode() != ModeGoogle {
		return fmt.Errorf("switch to Google mode before pairing")
	}
	return s.backend().PairQR(ctx)
}
func (s *switcher) Unpair(ctx context.Context) error { return s.backend().Unpair(ctx) }
func (s *switcher) Stop()                            { s.backend().Stop() }
