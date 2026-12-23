package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"sort"
	"strconv"
	"strings"
	"sync"

	"github.com/rs/zerolog"
	"go.mau.fi/util/exhttp"

	"go.mau.fi/mautrix-gmessages/pkg/libgm"
	"go.mau.fi/mautrix-gmessages/pkg/libgm/events"
	"go.mau.fi/mautrix-gmessages/pkg/libgm/gmproto"
)

// gm is the real backend: a Google Messages "browser" session through libgm.
type gm struct {
	path string
	log  zerolog.Logger

	mu     sync.Mutex
	cli    *libgm.Client
	auth   *libgm.AuthData
	status Status
	convs  map[string]*gmproto.Conversation
	emit   func(Event)
}

func newGM(sessionPath string) *gm {
	return &gm{
		path:   sessionPath,
		log:    zerolog.New(zerolog.NewConsoleWriter()).With().Timestamp().Str("component", "libgm").Logger().Level(zerolog.InfoLevel),
		status: Status{Backend: "gmessages"},
		convs:  map[string]*gmproto.Conversation{},
	}
}

func (g *gm) Start(ctx context.Context, emit func(Event)) error {
	g.emit = emit
	b, err := os.ReadFile(g.path)
	if errors.Is(err, os.ErrNotExist) {
		return nil // wait for /api/pair/*
	} else if err != nil {
		return err
	}
	ad := &libgm.AuthData{}
	if err := json.Unmarshal(b, ad); err != nil {
		return fmt.Errorf("session file: %w", err)
	}
	g.newClient(ad)
	g.setStatus(func(s *Status) { s.Paired = true })
	return g.cli.Connect(ctx)
}

func (g *gm) newClient(ad *libgm.AuthData) {
	g.mu.Lock()
	defer g.mu.Unlock()
	g.auth = ad
	g.cli = libgm.NewClient(ad, nil, g.log, exhttp.SensibleClientSettings)
	g.cli.SetEventHandler(g.onEvent)
}

func (g *gm) save() {
	g.mu.Lock()
	ad := g.auth
	g.mu.Unlock()
	if ad == nil {
		return
	}
	b, err := json.Marshal(ad)
	if err != nil {
		g.log.Err(err).Msg("marshal session")
		return
	}
	tmp := g.path + ".tmp"
	if err := os.WriteFile(tmp, b, 0o600); err == nil {
		_ = os.Rename(tmp, g.path)
	}
}

func (g *gm) setStatus(f func(*Status)) {
	g.mu.Lock()
	f(&g.status)
	st := g.status
	g.mu.Unlock()
	if g.emit != nil {
		g.emit(Event{Type: "status", Status: &st})
	}
}

// onEvent runs on libgm's goroutine and must not block or call back into libgm.
func (g *gm) onEvent(raw any) {
	switch evt := raw.(type) {
	case *events.ClientReady:
		g.setStatus(func(s *Status) { s.Connected, s.PhoneOnline, s.Error = true, true, "" })
		for _, c := range evt.Conversations {
			g.remember(c)
		}
	case *events.PairSuccessful:
		g.save()
		g.setStatus(func(s *Status) { s.Paired, s.PairEmoji, s.PairQR, s.Error = true, "", "", "" })
	case *events.AuthTokenRefreshed:
		g.save()
	case *events.PhoneNotResponding:
		g.setStatus(func(s *Status) { s.PhoneOnline = false })
	case *events.PhoneRespondingAgain:
		g.setStatus(func(s *Status) { s.PhoneOnline = true })
	case *events.ListenFatalError:
		g.setStatus(func(s *Status) { s.Connected, s.Error = false, evt.Error.Error() })
	case *events.ListenTemporaryError:
		g.setStatus(func(s *Status) { s.Connected = false })
	case *events.ListenRecovered:
		g.setStatus(func(s *Status) { s.Connected = true })
	case *gmproto.RevokePairData, *events.GaiaLoggedOut:
		_ = os.Remove(g.path)
		g.setStatus(func(s *Status) {
			*s = Status{Backend: "gmessages", Mode: s.Mode, Error: "Google Messages unpaired this device"}
		})
	case *gmproto.Conversation:
		c := g.remember(evt)
		g.emit(Event{Type: "conversation", Conv: &c})
	case *libgm.WrappedMessage:
		if evt.IsOld {
			return
		}
		m := g.toMessage(evt.Message)
		g.emit(Event{Type: "message", Msg: &m})
	case *gmproto.TypingData:
		g.emit(Event{Type: "typing", ConvID: evt.GetConversationID(), Typing: evt.GetType() == gmproto.TypingTypes_STARTED_TYPING})
	}
}

func (g *gm) remember(c *gmproto.Conversation) Conversation {
	g.mu.Lock()
	g.convs[c.GetConversationID()] = c
	g.mu.Unlock()
	return toConversation(c)
}

func toConversation(c *gmproto.Conversation) Conversation {
	snippet := c.GetLatestMessage().GetDisplayContent()
	if c.GetLatestMessage().GetFromMe() == 1 {
		snippet = "You: " + snippet
	}
	return Conversation{
		ID:      c.GetConversationID(),
		Name:    c.GetName(),
		Snippet: snippet,
		Time:    c.GetLastMessageTimestamp() / 1000,
		Unread:  c.GetUnread(),
		Group:   c.GetIsGroupChat(),
		RCS:     c.GetType() == gmproto.ConversationType_RCS,
		Color:   c.GetAvatarHexColor(),
	}
}

func (g *gm) toMessage(m *gmproto.Message) Message {
	st := m.GetMessageStatus().GetStatus()
	out := Message{
		ID:     m.GetMessageID(),
		ConvID: m.GetConversationID(),
		Me:     st < 100, // OUTGOING_* statuses are below 100, INCOMING_* from 100 up
		Time:   m.GetTimestamp() / 1000,
		TmpID:  m.GetTmpID(),
		Status: statusWord(st),
	}
	if p := m.GetSenderParticipant(); p != nil {
		out.Me = out.Me || p.GetIsMe()
		out.From = firstNonEmpty(p.GetFullName(), p.GetFormattedNumber())
	}
	if out.Me {
		out.From = "You"
	}
	var text []string
	for _, info := range m.GetMessageInfo() {
		if mc := info.GetMessageContent(); mc != nil && mc.GetContent() != "" {
			text = append(text, mc.GetContent())
		}
		if md := info.GetMediaContent(); md != nil {
			out.Media = append(out.Media, Media{ID: md.GetMediaID(), Name: md.GetMediaName(), Mime: md.GetMimeType(), Size: md.GetSize()})
		}
	}
	out.Text = strings.Join(text, "\n")
	return out
}

func statusWord(st gmproto.MessageStatusType) string {
	switch st {
	case gmproto.MessageStatusType_OUTGOING_DISPLAYED:
		return "read"
	case gmproto.MessageStatusType_OUTGOING_DELIVERED:
		return "delivered"
	case gmproto.MessageStatusType_OUTGOING_COMPLETE:
		return "sent"
	case gmproto.MessageStatusType_OUTGOING_YET_TO_SEND, gmproto.MessageStatusType_OUTGOING_SEND_AFTER_PROCESSING:
		return "sending"
	}
	if st >= 100 {
		return "received"
	}
	if strings.Contains(st.String(), "FAIL") {
		return "failed"
	}
	return "sending"
}

func (g *gm) Status() Status {
	g.mu.Lock()
	defer g.mu.Unlock()
	return g.status
}

func (g *gm) client() (*libgm.Client, error) {
	g.mu.Lock()
	defer g.mu.Unlock()
	if g.cli == nil || !g.status.Paired {
		return nil, errNotPaired
	}
	return g.cli, nil
}

func (g *gm) Conversations(ctx context.Context) ([]Conversation, error) {
	cli, err := g.client()
	if err != nil {
		return nil, err
	}
	resp, err := cli.ListConversations(ctx, &gmproto.ListConversationsRequest{Count: 50, Folder: gmproto.ListConversationsRequest_INBOX})
	if err != nil {
		return nil, err
	}
	out := make([]Conversation, 0, len(resp.GetConversations()))
	for _, c := range resp.GetConversations() {
		out = append(out, g.remember(c))
	}
	return out, nil
}

// before is "<messageID>:<timestamp>" from the previous page, or empty for the newest page.
func (g *gm) Messages(ctx context.Context, convID, before string) ([]Message, string, error) {
	cli, err := g.client()
	if err != nil {
		return nil, "", err
	}
	var cur *gmproto.Cursor
	if id, ts, ok := strings.Cut(before, ":"); ok {
		n, _ := strconv.ParseInt(ts, 10, 64)
		cur = &gmproto.Cursor{LastItemID: id, LastItemTimestamp: n}
	}
	resp, err := cli.FetchMessages(ctx, convID, 30, cur)
	if err != nil {
		return nil, "", err
	}
	out := make([]Message, 0, len(resp.GetMessages()))
	for _, m := range resp.GetMessages() {
		out = append(out, g.toMessage(m))
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Time < out[j].Time })
	next := ""
	if c := resp.GetCursor(); c != nil && c.GetLastItemID() != "" {
		next = c.GetLastItemID() + ":" + strconv.FormatInt(c.GetLastItemTimestamp(), 10)
	}
	return out, next, nil
}

func (g *gm) Send(ctx context.Context, convID, text, tmpID string) error {
	cli, err := g.client()
	if err != nil {
		return err
	}
	g.mu.Lock()
	conv := g.convs[convID]
	g.mu.Unlock()
	if conv == nil {
		if conv, err = cli.GetConversation(ctx, convID); err != nil {
			return err
		}
		g.remember(conv)
	}
	req := &gmproto.SendMessageRequest{
		ConversationID: convID,
		MessagePayload: &gmproto.MessagePayload{
			TmpID:          tmpID,
			TmpID2:         tmpID,
			ConversationID: convID,
			ParticipantID:  conv.GetDefaultOutgoingID(),
			MessageInfo: []*gmproto.MessageInfo{{
				Data: &gmproto.MessageInfo_MessageContent{MessageContent: &gmproto.MessageContent{Content: text}},
			}},
		},
		SIMPayload: conv.GetSimCard().GetSIMData().GetSIMPayload(),
		TmpID:      tmpID,
	}
	resp, err := cli.SendMessage(ctx, req)
	if err != nil {
		return err
	}
	if resp.GetStatus() != gmproto.SendMessageResponse_SUCCESS {
		return fmt.Errorf("phone refused the message: %s", resp.GetStatus())
	}
	return nil
}

func (g *gm) MarkRead(ctx context.Context, convID, msgID string) error {
	cli, err := g.client()
	if err != nil {
		return err
	}
	return cli.MarkRead(ctx, convID, msgID)
}

// PairGoogle pairs through the user's Google account: the phone shows an emoji prompt.
func (g *gm) PairGoogle(ctx context.Context, cookies map[string]string) error {
	ad := libgm.NewAuthData()
	ad.SetCookies(cookies)
	g.newClient(ad)
	g.mu.Lock()
	cli := g.cli
	g.mu.Unlock()
	return cli.DoGaiaPairing(ctx, func(emoji string) {
		g.setStatus(func(s *Status) { s.PairEmoji, s.Error = emoji, "" })
	})
}

// PairQR is the fallback: show the code on an external monitor and scan it with the phone.
func (g *gm) PairQR(ctx context.Context) error {
	g.newClient(libgm.NewAuthData())
	g.mu.Lock()
	cli := g.cli
	g.mu.Unlock()
	qr, err := cli.StartLogin(context.Background())
	if err != nil {
		return err
	}
	g.setStatus(func(s *Status) { s.PairQR, s.Error = qr, "" })
	return nil
}

func (g *gm) Unpair(ctx context.Context) error {
	g.mu.Lock()
	cli := g.cli
	g.cli, g.auth = nil, nil
	g.mu.Unlock()
	if cli != nil {
		_ = cli.Unpair(ctx)
		cli.Disconnect()
	}
	_ = os.Remove(g.path)
	g.setStatus(func(s *Status) { *s = Status{Backend: "gmessages", Mode: s.Mode} })
	return nil
}

func firstNonEmpty(s ...string) string {
	for _, v := range s {
		if v != "" {
			return v
		}
	}
	return ""
}

func (g *gm) Stop() {
	g.mu.Lock()
	cli := g.cli
	g.mu.Unlock()
	if cli != nil {
		cli.Disconnect()
	}
}
