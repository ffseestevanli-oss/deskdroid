// ddmsgd is DeskDroid's messages service. It pairs with Google Messages on the phone
// (the way messages.google.com does) and serves one local API and web UI that both
// the Android side and the DeskDroid desktop use.
package main

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"flag"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
)

var errNotPaired = errors.New("not paired with Google Messages yet")

func main() {
	listen := flag.String("listen", "127.0.0.1:7342", "address to serve the API and UI on (keep it loopback)")
	data := flag.String("data", defaultDataDir(), "directory for the session and token")
	demo := flag.Bool("demo", false, "serve made-up conversations instead of pairing with Google Messages")
	mode := flag.String("mode", ModeGoogle, "starting mode until the user picks one: google (RCS via Google Messages) or sms (phone's own SMS, no Google)")
	smsAddr := flag.String("sms-socket", smsSocket, "unix socket of the Android app's SMS bridge (@ = abstract namespace)")
	home := flag.String("home", os.Getenv("HOME"), "the desktop's home folder, where Etherium keeps its profile (for Google pairing)")
	tokenOut := flag.String("token-out", "", "extra comma-separated paths to copy the API token to (e.g. the desktop user's ~/.config/deskdroid/messages.token)")
	flag.Parse()

	if err := os.MkdirAll(*data, 0o700); err != nil {
		log.Fatal(err)
	}
	token, err := loadToken(filepath.Join(*data, "token"))
	if err != nil {
		log.Fatal(err)
	}
	for _, p := range strings.Split(*tokenOut, ",") {
		if p = strings.TrimSpace(p); p != "" {
			_ = os.MkdirAll(filepath.Dir(p), 0o700)
			if err := os.WriteFile(p, []byte(token), 0o600); err != nil {
				log.Printf("token copy to %s failed: %v", p, err)
			}
		}
	}

	fallback := *mode
	if *demo {
		fallback = ModeDemo
	}
	be := newSwitcher(filepath.Join(*data, "mode"), fallback, func(m string) Backend {
		switch m {
		case ModeDemo:
			return newDemo()
		case ModeSMS:
			return newSMS(*smsAddr)
		default:
			return newGM(filepath.Join(*data, "session.json"))
		}
	})
	h := newHub()
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	if err := be.Start(ctx, h.emit); err != nil {
		log.Printf("backend start: %v", err)
	}

	ln, err := net.Listen("tcp", *listen)
	if err != nil {
		log.Fatal(err)
	}
	_, port, _ := net.SplitHostPort(ln.Addr().String())
	s := &server{home: *home, be: be, hub: h, token: token, port: port}
	srv := &http.Server{Handler: s.routes()}
	go func() { <-ctx.Done(); _ = srv.Close() }()
	log.Printf("ddmsgd on http://%s/#token=%s", ln.Addr(), token)
	if err := srv.Serve(ln); err != nil && !errors.Is(err, http.ErrServerClosed) {
		log.Fatal(err)
	}
}

func defaultDataDir() string {
	if d, err := os.UserConfigDir(); err == nil {
		return filepath.Join(d, "ddmsgd")
	}
	return ".ddmsgd"
}

func loadToken(path string) (string, error) {
	if b, err := os.ReadFile(path); err == nil && len(b) >= 32 {
		return strings.TrimSpace(string(b)), nil
	}
	buf := make([]byte, 24)
	if _, err := rand.Read(buf); err != nil {
		return "", err
	}
	t := hex.EncodeToString(buf)
	return t, os.WriteFile(path, []byte(t), 0o600)
}
