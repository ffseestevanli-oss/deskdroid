package main

import (
	"context"
	"crypto/subtle"
	"embed"
	"encoding/json"
	"fmt"
	"io/fs"
	"net"
	"net/http"
	"strings"
	"sync"
	"time"

	qrcode "github.com/skip2/go-qrcode"
)

//go:embed web
var webFS embed.FS

// hub fans events out to every connected UI.
type hub struct {
	mu   sync.Mutex
	subs map[chan Event]struct{}
}

func newHub() *hub { return &hub{subs: map[chan Event]struct{}{}} }

func (h *hub) emit(e Event) {
	h.mu.Lock()
	defer h.mu.Unlock()
	for c := range h.subs {
		select {
		case c <- e:
		default: // a stuck client misses events and resyncs on reconnect
		}
	}
}

func (h *hub) sub() chan Event {
	c := make(chan Event, 64)
	h.mu.Lock()
	h.subs[c] = struct{}{}
	h.mu.Unlock()
	return c
}

func (h *hub) unsub(c chan Event) {
	h.mu.Lock()
	delete(h.subs, c)
	h.mu.Unlock()
}

type server struct {
	home  string // where Etherium's profile is, for Google pairing
	be    *switcher
	hub   *hub
	token string
	port  string
}

func (s *server) routes() http.Handler {
	mux := http.NewServeMux()
	static, _ := fs.Sub(webFS, "web")
	mux.Handle("/", http.FileServerFS(static))

	api := http.NewServeMux()
	api.HandleFunc("GET /api/status", func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, s.be.Status())
	})
	api.HandleFunc("POST /api/pair/google", func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			Cookies map[string]string `json:"cookies"`
		}
		if err := json.NewDecoder(r.Body).Decode(&body); err != nil || len(body.Cookies) == 0 {
			http.Error(w, "cookies required", http.StatusBadRequest)
			return
		}
		// Pairing waits for the user to tap the emoji on the phone, so it runs on.
		go func() {
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Minute)
			defer cancel()
			if err := s.be.PairGoogle(ctx, body.Cookies); err != nil {
				st := s.be.Status()
				st.Error = err.Error()
				s.hub.emit(Event{Type: "status", Status: &st})
			}
		}()
		w.WriteHeader(http.StatusAccepted)
	})
	api.HandleFunc("POST /api/pair/etherium", func(w http.ResponseWriter, r *http.Request) {
		cookies, err := googleCookiesFromFirefox(s.home)
		if err != nil {
			http.Error(w, err.Error(), http.StatusConflict)
			return
		}
		go func() {
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Minute)
			defer cancel()
			if err := s.be.PairGoogle(ctx, cookies); err != nil {
				st := s.be.Status()
				st.Error = err.Error()
				s.hub.emit(Event{Type: "status", Status: &st})
			}
		}()
		w.WriteHeader(http.StatusAccepted)
	})
	api.HandleFunc("POST /api/pair/qr", func(w http.ResponseWriter, r *http.Request) {
		if err := s.be.PairQR(context.Background()); err != nil {
			httpErr(w, err)
			return
		}
		writeJSON(w, s.be.Status())
	})
	api.HandleFunc("GET /api/pair/qr.png", func(w http.ResponseWriter, r *http.Request) {
		qr := s.be.Status().PairQR
		if qr == "" {
			http.NotFound(w, r)
			return
		}
		png, err := qrcode.Encode(qr, qrcode.Medium, 264)
		if err != nil {
			httpErr(w, err)
			return
		}
		w.Header().Set("Content-Type", "image/png")
		w.Header().Set("Cache-Control", "no-store")
		_, _ = w.Write(png)
	})
	api.HandleFunc("POST /api/mode", func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			Mode string `json:"mode"`
		}
		if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
			http.Error(w, "mode required", http.StatusBadRequest)
			return
		}
		if err := s.be.SetMode(body.Mode); err != nil {
			http.Error(w, err.Error(), http.StatusBadRequest)
			return
		}
		writeJSON(w, s.be.Status())
	})
	api.HandleFunc("POST /api/unpair", func(w http.ResponseWriter, r *http.Request) {
		if err := s.be.Unpair(r.Context()); err != nil {
			httpErr(w, err)
			return
		}
		w.WriteHeader(http.StatusNoContent)
	})
	api.HandleFunc("GET /api/conversations", func(w http.ResponseWriter, r *http.Request) {
		convs, err := s.be.Conversations(r.Context())
		if err != nil {
			httpErr(w, err)
			return
		}
		writeJSON(w, convs)
	})
	api.HandleFunc("GET /api/conversations/{id}/messages", func(w http.ResponseWriter, r *http.Request) {
		msgs, next, err := s.be.Messages(r.Context(), r.PathValue("id"), r.URL.Query().Get("before"))
		if err != nil {
			httpErr(w, err)
			return
		}
		writeJSON(w, map[string]any{"messages": msgs, "before": next})
	})
	api.HandleFunc("POST /api/conversations/{id}/messages", func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			Text  string `json:"text"`
			TmpID string `json:"tmp"`
		}
		if err := json.NewDecoder(r.Body).Decode(&body); err != nil || strings.TrimSpace(body.Text) == "" {
			http.Error(w, "text required", http.StatusBadRequest)
			return
		}
		if body.TmpID == "" {
			body.TmpID = fmt.Sprintf("tmp_%d", time.Now().UnixNano())
		}
		if err := s.be.Send(r.Context(), r.PathValue("id"), body.Text, body.TmpID); err != nil {
			httpErr(w, err)
			return
		}
		writeJSON(w, map[string]string{"tmp": body.TmpID})
	})
	api.HandleFunc("POST /api/conversations/{id}/read", func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			MsgID string `json:"msg"`
		}
		_ = json.NewDecoder(r.Body).Decode(&body)
		if err := s.be.MarkRead(r.Context(), r.PathValue("id"), body.MsgID); err != nil {
			httpErr(w, err)
			return
		}
		w.WriteHeader(http.StatusNoContent)
	})
	api.HandleFunc("GET /api/events", s.events)
	mux.Handle("/api/", s.auth(api))
	return s.localOnly(mux)
}

// localOnly refuses requests whose Host is not loopback, which blocks DNS-rebinding
// pages in a browser from reaching the API.
func (s *server) localOnly(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		host, _, err := net.SplitHostPort(r.Host)
		if err != nil {
			host = r.Host
		}
		if host != "127.0.0.1" && host != "localhost" && host != "::1" {
			http.Error(w, "forbidden host", http.StatusForbidden)
			return
		}
		w.Header().Set("X-Content-Type-Options", "nosniff")
		w.Header().Set("Content-Security-Policy", "default-src 'self'; img-src 'self' data: blob:; style-src 'self' 'unsafe-inline'")
		next.ServeHTTP(w, r)
	})
}

// auth: every other app on the phone shares loopback, so the token is what keeps them out.
// EventSource can't set headers, so the token may also come as ?token=.
func (s *server) auth(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		got := strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer ")
		if got == "" {
			got = r.URL.Query().Get("token")
		}
		if subtle.ConstantTimeCompare([]byte(got), []byte(s.token)) != 1 {
			http.Error(w, "unauthorized", http.StatusUnauthorized)
			return
		}
		next.ServeHTTP(w, r)
	})
}

func (s *server) events(w http.ResponseWriter, r *http.Request) {
	fl, ok := w.(http.Flusher)
	if !ok {
		http.Error(w, "streaming unsupported", http.StatusInternalServerError)
		return
	}
	w.Header().Set("Content-Type", "text/event-stream")
	w.Header().Set("Cache-Control", "no-cache")
	c := s.hub.sub()
	defer s.hub.unsub(c)
	st := s.be.Status()
	send := func(e Event) {
		b, _ := json.Marshal(e)
		fmt.Fprintf(w, "data: %s\n\n", b)
		fl.Flush()
	}
	send(Event{Type: "status", Status: &st})
	ping := time.NewTicker(25 * time.Second)
	defer ping.Stop()
	for {
		select {
		case <-r.Context().Done():
			return
		case e := <-c:
			send(e)
		case <-ping.C:
			fmt.Fprint(w, ": ping\n\n")
			fl.Flush()
		}
	}
}

func writeJSON(w http.ResponseWriter, v any) {
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(v)
}

func httpErr(w http.ResponseWriter, err error) {
	code := http.StatusBadGateway
	if err == errNotPaired {
		code = http.StatusConflict
	}
	http.Error(w, err.Error(), code)
}
