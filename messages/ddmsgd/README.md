# ddmsgd: DeskDroid Messages service (prototype)

One texting app shared by the Android side and the DeskDroid desktop. Android has no
public RCS API, so ddmsgd does not replace Google Messages: it pairs with it the way
messages.google.com does (through [libgm](https://github.com/mautrix/gmessages), AGPL-3.0)
and serves a local API plus one web UI that both sides open.

- `main.go`: flags, token, startup
- `api.go`: HTTP API on 127.0.0.1, bearer token, loopback-Host check, server-sent events, QR image
- `gm.go`: Google Messages backend (pairing by Google account or QR, list, history, send, read, typing)
- `demo.go`: made-up phone for building the UI without pairing (`-demo`)
- `web/`: the shared UI; two panes when wide (desktop), one pane at a time when narrow (phone)

## Run

    GOTOOLCHAIN=auto go run . -demo              # then open the URL it prints
    GOOS=android GOARCH=arm64 CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o ddmsgd .

The Android build is about 10.7 MB. `-token-out` copies the token to the desktop user's
`~/.config/deskdroid/messages.token` so the desktop window can authenticate.

## Status

Tested in demo mode only: API auth, live sync between a phone-sized and a desktop-sized
window, typing and read states. The Google Messages backend compiles against libgm
(main, 2026-12-08) but has not been paired with a real phone yet.

Not wired up yet: launching ddmsgd from the APK, the Android WebView activity with
Google sign-in (it calls `window.DeskDroidMessages.signInWithGoogle()` and should POST
the cookies to `/api/pair/google`), the desktop `.adpk`, pictures and attachments,
reactions, starting new chats, notifications.

## Licence

ddmsgd links libgm, so it is distributed under AGPL-3.0 (compatible with DeskDroid's GPL-3.0).
