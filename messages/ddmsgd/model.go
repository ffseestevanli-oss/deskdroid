package main

import "context"

// Conversation is one chat as both UIs see it.
type Conversation struct {
	ID      string `json:"id"`
	Name    string `json:"name"`
	Snippet string `json:"snippet"`
	Time    int64  `json:"time"` // unix ms
	Unread  bool   `json:"unread"`
	Group   bool   `json:"group"`
	RCS     bool   `json:"rcs"`
	Color   string `json:"color,omitempty"`
}

// Message is one message in a conversation.
type Message struct {
	ID     string  `json:"id"`
	ConvID string  `json:"conv"`
	From   string  `json:"from"`
	Me     bool    `json:"me"`
	Text   string  `json:"text"`
	Time   int64   `json:"time"` // unix ms
	Status string  `json:"status"`
	Media  []Media `json:"media,omitempty"`
	TmpID  string  `json:"tmp,omitempty"`
}

type Media struct {
	ID   string `json:"id"`
	Name string `json:"name"`
	Mime string `json:"mime"`
	Size int64  `json:"size"`
}

// Status is what /api/status reports.
type Status struct {
	Backend     string `json:"backend"` // "demo", "gmessages" or "sms"
	Mode        string `json:"mode"`    // the mode the user picked: "google" or "sms" ("demo" with -demo)
	Paired      bool   `json:"paired"`
	Connected   bool   `json:"connected"`
	PhoneOnline bool   `json:"phoneOnline"`
	PairEmoji   string `json:"pairEmoji,omitempty"`
	PairQR      string `json:"pairQR,omitempty"`
	Error       string `json:"error,omitempty"`
	// SMS mode only: whether DeskDroid is the phone's default SMS app, and what setup is still
	// missing ("bridge" = the DeskDroid app isn't running its SMS bridge, "permission", "default").
	DefaultApp bool   `json:"defaultApp,omitempty"`
	NeedsSetup string `json:"needsSetup,omitempty"`
}

// Event is pushed to every UI over /api/events.
type Event struct {
	Type   string        `json:"type"` // message, conversation, status, typing
	Conv   *Conversation `json:"conv,omitempty"`
	Msg    *Message      `json:"msg,omitempty"`
	Status *Status       `json:"status,omitempty"`
	ConvID string        `json:"convId,omitempty"`
	Typing bool          `json:"typing,omitempty"`
}

// Backend is the source of messages: the real Google Messages pairing or the demo.
type Backend interface {
	Start(ctx context.Context, emit func(Event)) error
	Status() Status
	Conversations(ctx context.Context) ([]Conversation, error)
	Messages(ctx context.Context, convID, before string) ([]Message, string, error)
	Send(ctx context.Context, convID, text, tmpID string) error
	MarkRead(ctx context.Context, convID, msgID string) error
	PairGoogle(ctx context.Context, cookies map[string]string) error
	PairQR(ctx context.Context) error
	Unpair(ctx context.Context) error
	Stop()
}
