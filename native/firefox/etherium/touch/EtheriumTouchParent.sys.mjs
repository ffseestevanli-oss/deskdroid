/* DeskDroid: Etherium's touch gestures, the browser window's side
 * (EtheriumTouchChild follows the finger). While a swipe goes on, a round
 * button slides in over the page: an arrow from the left or right edge for
 * Back or Forward, a reload arrow from the top for refresh. It lights up
 * once letting go would do it; letting go earlier does nothing. Back or
 * Forward with nowhere to go shows the arrow dimmed.
 *
 * On or off: $HOME/gestures.json (System Settings › Gestures › Edge Swipes),
 * etherium_swipe_nav and etherium_pull_refresh, both on unless set to false.
 * Read again whenever it changed, at most once a second. */

const HTML = "http://www.w3.org/1999/xhtml";
const SIZE = 44; // the button, CSS pixels

let config = { nav: true, pull: true };
let configChecked = 0;
let configModified = -1;

function readConfig() {
  const now = Date.now();
  if (now - configChecked < 1000) {
    return config;
  }
  configChecked = now;
  let modified = 0;
  let o = {};
  try {
    const f = Services.dirsvc.get("Home", Ci.nsIFile);
    f.append("gestures.json");
    if (f.exists()) {
      modified = f.lastModifiedTime;
      if (modified === configModified) {
        return config;
      }
      const stream = Cc["@mozilla.org/network/file-input-stream;1"].createInstance(Ci.nsIFileInputStream);
      stream.init(f, -1, 0, 0);
      try {
        o = JSON.parse(new TextDecoder().decode(new Uint8Array(readBytes(stream))));
      } finally {
        stream.close();
      }
    }
  } catch (e) {
    console.error("Etherium touch gestures: gestures.json:", e);
  }
  configModified = modified;
  const next = { nav: o.etherium_swipe_nav !== false, pull: o.etherium_pull_refresh !== false };
  config = next;
  return config;
}

function readBytes(stream) {
  const bin = Cc["@mozilla.org/binaryinputstream;1"].createInstance(Ci.nsIBinaryInputStream);
  bin.setInputStream(stream);
  return bin.readByteArray(Math.min(stream.available(), 1 << 20));
}

const STYLE = `
#etherium-touch {
  position: fixed;
  z-index: 2147483647;
  width: ${SIZE}px;
  height: ${SIZE}px;
  margin: 0;
  padding: 0;
  box-sizing: border-box;
  border-radius: 50%;
  border: 1px solid #2A2A3D;
  background: #12121E;
  color: #A6A6C0;
  box-shadow: 0 2px 10px rgba(0, 0, 0, 0.55);
  pointer-events: none;
  display: none;
  align-items: center;
  justify-content: center;
  transition: background-color 120ms, color 120ms, border-color 120ms;
}
#etherium-touch[armed] {
  background: #990045;
  border-color: #B8105A;
  color: #F2F2F7;
}
#etherium-touch[disabled] {
  opacity: 0.45 !important;
}
#etherium-touch > img {
  width: 20px;
  height: 20px;
  -moz-context-properties: fill;
  fill: currentColor;
}
#etherium-touch[leaving] {
  transition: opacity 220ms, transform 220ms;
  opacity: 0 !important;
}
#etherium-touch[spin] > img {
  animation: etherium-touch-spin 500ms linear infinite;
}
@keyframes etherium-touch-spin {
  to { transform: rotate(360deg); }
}
`;

const ICONS = {
  back: "chrome://browser/skin/back.svg",
  forward: "chrome://browser/skin/forward.svg",
  pull: "chrome://global/skin/icons/reload.svg",
};

/* The button, one per browser window. */
function indicator(win) {
  const doc = win.document;
  let el = doc.getElementById("etherium-touch");
  if (el) {
    return el;
  }
  const style = doc.createElementNS(HTML, "style");
  style.textContent = STYLE;
  doc.documentElement.appendChild(style);
  el = doc.createElementNS(HTML, "div");
  el.id = "etherium-touch";
  el.appendChild(doc.createElementNS(HTML, "img"));
  doc.documentElement.appendChild(el);
  return el;
}

/* How far a swipe goes before letting go does it, in the window's CSS pixels. */
function threshold(mode, rect) {
  if (mode === "pull") {
    return Math.min(Math.max(rect.height * 0.18, 90), 140);
  }
  return Math.min(Math.max(rect.width * 0.25, 80), 180);
}

function canDo(browser, mode) {
  if (mode === "back") {
    return browser.canGoBack;
  }
  if (mode === "forward") {
    return browser.canGoForward;
  }
  return true;
}

export class EtheriumTouchParent extends JSWindowActorParent {
  receiveMessage(msg) {
    const browser = this.browsingContext.top.embedderElement;
    const win = browser?.ownerDocument?.defaultView;
    if (!win || !win.gBrowser || win.gBrowser.selectedBrowser !== browser) {
      return;
    }
    const { mode, dist: devicePx, cancelled } = msg.data;
    if (!["back", "forward", "pull"].includes(mode) || !Number.isFinite(devicePx)) {
      return;
    }
    const on = readConfig();
    const enabled = mode === "pull" ? on.pull : on.nav;
    const el = indicator(win);
    const rect = browser.getBoundingClientRect();
    const dist = devicePx / win.devicePixelRatio;
    const limit = threshold(mode, rect);
    const possible = enabled && canDo(browser, mode);
    const armed = possible && dist >= limit;

    if (msg.name === "EtheriumTouch:end") {
      if (armed && !cancelled) {
        this.#act(browser, win, mode);
        this.#leave(el, mode === "pull");
      } else {
        this.#leave(el, false);
      }
      return;
    }
    if (!enabled || dist <= 0) {
      this.#hide(el);
      return;
    }

    // The button follows the finger at half its speed, up to just past where
    // it lights up, and turns with it.
    const travel = Math.min(dist, limit * 1.3) * 0.5;
    const progress = Math.min(dist / limit, 1);
    const img = el.firstChild;
    if (img.getAttribute("src") !== ICONS[mode]) {
      img.setAttribute("src", ICONS[mode]);
    }
    el.removeAttribute("leaving");
    el.removeAttribute("spin");
    el.toggleAttribute("armed", armed);
    el.toggleAttribute("disabled", !possible);
    el.style.display = "flex";
    el.style.opacity = String(0.35 + 0.65 * progress);
    if (mode === "pull") {
      el.style.left = `${rect.left + rect.width / 2 - SIZE / 2}px`;
      el.style.top = `${rect.top - SIZE + travel + 8}px`;
      el.style.transform = `rotate(${Math.round(progress * 270)}deg)`;
    } else {
      el.style.top = `${rect.top + rect.height / 2 - SIZE / 2}px`;
      el.style.left = mode === "back" ? `${rect.left - SIZE + travel + 8}px` : `${rect.right - travel - 8}px`;
      el.style.transform = `scale(${0.8 + 0.2 * progress})`;
    }
  }

  #act(browser, win, mode) {
    if (mode === "back") {
      browser.goBack();
    } else if (mode === "forward") {
      browser.goForward();
    } else if (win.BrowserCommands?.reload) {
      win.BrowserCommands.reload();
    } else {
      browser.reload();
    }
  }

  #hide(el) {
    el.style.display = "none";
    el.removeAttribute("leaving");
    el.removeAttribute("spin");
  }

  #leave(el, spin) {
    if (el.style.display === "none") {
      return;
    }
    el.toggleAttribute("spin", spin);
    el.style.transform = spin ? el.style.transform : "scale(0.6)";
    el.setAttribute("leaving", "");
    el.ownerDocument.defaultView.setTimeout(() => {
      if (el.hasAttribute("leaving")) {
        this.#hide(el);
      }
    }, spin ? 450 : 230);
  }
}
