# ddmsgd: DeskDroid Messages service (prototype)

One texting app shared by the Android side and the DeskDroid desktop. Android has no
public RCS API, so ddmsgd does not replace Google Messages: it pairs with it the way
messages.google.com does (through [libgm](https://github.com/mautrix/gmessages), AGPL-3.0)
and serves a local API plus one web UI that both sides open.

- `main.go`: flags, token, startup
- `api.go`: HTTP API on 127.0.0.1, bearer token, loopback-Host check, server-sent events, QR image
- `gm.go`: Google Messages backend (pairing by Google account or QR, list, history, send, read, typing)
- `sms.go`: SMS mode, no Google: talks to the Android app's SMS bridge (protocol in the file)
- `browser.go`: Google pairing from Etherium's sign-in (Google blocks sign-in inside apps)
- `switcher.go`: the user's mode choice (`google` or `sms`), switchable at runtime and remembered
- `demo.go`: made-up phone for building the UI without pairing (`-demo`)
- Android side: `app/src/main/java/io/deskdroid/app/messages/` (SMS bridge, default-SMS-app
  receivers, the phone's WebView activity, the ddmsgd launcher)
- `web/`: the shared UI; two panes when wide (desktop), one pane at a time when narrow (phone)

## Modes

- **Google** (default): RCS and SMS through Google Messages, which stays installed.
- **SMS only**: for phones without Google services. The DeskDroid app reads and sends texts
  with Android's own Telephony APIs and keeps them in Android's SMS database. Best as the
  default SMS app (then it receives, stores and notifies); without that it can still read
  and send while another app stores incoming texts. No RCS in this mode.

## Run

    GOTOOLCHAIN=auto go run . -demo              # then open the URL it prints
    GOOS=android GOARCH=arm64 CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o ddmsgd .

The Android build is about 10.7 MB. The app starts ddmsgd with the desktop (and from the phone's Messages icon) with
`-home <filesDir>`, the native desktop's home: desktop programs find the token at
`~/messages/token`. The desktop menu's Messages entry opens the phone's Messages
window (`android-open deskdroid:messages`).

## Status

Tested here: the Go service (`go test ./...`: SMS mode against a stand-in for the Android
bridge, reading Google cookies from a Firefox profile), and the shared UI in a browser in
demo, SMS and Google-pairing screens. The Kotlin code type-checks against Android 36 but
has not run on a phone, and Google mode has not been paired with a real phone yet.

Pairing with Google: sign in at messages.google.com in Etherium on the desktop, then
press Continue; Google Messages on the phone asks to confirm an emoji. A QR code is the
fallback (it needs a second screen to scan).

Not done yet: MMS (pictures, group texts) in SMS mode, attachments and reactions,
starting a new chat. The APK contains ddmsgd when Go is installed where it's built
(tools/cloud-build.sh installs it; CI uses setup-go).

## Licence

ddmsgd links libgm, so it is distributed under AGPL-3.0 (compatible with DeskDroid's GPL-3.0).
