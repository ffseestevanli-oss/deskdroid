/* DeskDroid: Etherium's touch gestures, the page's side (EtheriumTouchParent
 * draws and acts). One finger, in Direct touch:
 *   - sideways across a page that can't scroll that way any further: Back
 *     (finger moving right) or Forward (finger moving left), like a phone's
 *     browser;
 *   - down on a page that is already at its top: pull to refresh.
 * The page keeps every touch: the listeners are passive, in the system group
 * (after the page's own), and a page that handles the swipe itself (it calls
 * preventDefault, or its touch-action doesn't allow the pan, as maps,
 * carousels and games do) isn't second-guessed. A second finger, the
 * desktop's own gestures (they cancel the touch) and fullscreen end it.
 * Whether each one is on (System Settings › Gestures) is the parent's to
 * check: it reads the setting while a swipe goes on. */

// CSS pixels a finger moves before the swipe's direction counts.
const SLOP = 12;
// How much more one way than the other a swipe must go to be sideways or down.
const STRAIGHT = 1.4;

export class EtheriumTouchChild extends JSWindowActorChild {
  handleEvent(event) {
    try {
      switch (event.type) {
        case "touchstart":
          this.#start(event);
          break;
        case "touchmove":
          this.#move(event);
          break;
        case "touchend":
          this.#end(event, false);
          break;
        case "touchcancel":
          this.#end(event, true);
          break;
      }
    } catch (e) {
      this.#g = null;
      console.error("Etherium touch gestures:", e);
    }
  }

  // The touch being followed: where it started, and what it turned out to be
  // (mode: null while undecided, "back", "forward", "pull", or "off").
  #g = null;

  #start(event) {
    if (event.touches.length !== 1) {
      this.#abort();
      return;
    }
    const t = event.changedTouches[0];
    this.#g = {
      id: t.identifier,
      x: t.clientX,
      y: t.clientY,
      target: event.composedTarget || event.originalTarget,
      mode: event.defaultPrevented ? "off" : null,
      dist: 0,
    };
  }

  #move(event) {
    const g = this.#g;
    if (!g || g.mode === "off") {
      return;
    }
    if (event.touches.length !== 1 || event.defaultPrevented) {
      this.#abort();
      return;
    }
    const t = [...event.touches].find(x => x.identifier === g.id);
    if (!t) {
      this.#abort();
      return;
    }
    const dx = t.clientX - g.x;
    const dy = t.clientY - g.y;
    if (!g.mode) {
      if (Math.hypot(dx, dy) < SLOP) {
        return;
      }
      g.mode = this.#decide(g.target, dx, dy);
      if (g.mode === "off") {
        return;
      }
    }
    // How far past the slop, in the swipe's direction, in device pixels
    // (the parent's window turns them into its own).
    const along = g.mode === "pull" ? dy : g.mode === "back" ? dx : -dx;
    const dist = Math.round((along - SLOP) * this.#scale());
    if (dist === g.dist) {
      return;
    }
    g.dist = dist;
    this.sendAsyncMessage("EtheriumTouch:move", { mode: g.mode, dist });
  }

  #end(event, cancelled) {
    const g = this.#g;
    if (!g) {
      return;
    }
    // Another finger lifting while ours stays down isn't the end.
    if (!cancelled && ![...event.changedTouches].some(x => x.identifier === g.id)) {
      return;
    }
    this.#g = null;
    if (g.mode && g.mode !== "off") {
      this.sendAsyncMessage("EtheriumTouch:end", { mode: g.mode, dist: g.dist, cancelled });
    }
  }

  #abort() {
    const g = this.#g;
    this.#g = g ? { ...g, mode: "off" } : null;
    if (g && g.mode && g.mode !== "off") {
      this.sendAsyncMessage("EtheriumTouch:end", { mode: g.mode, dist: g.dist, cancelled: true });
    }
  }

  // Device pixels per CSS pixel of this page, with its zoom and pinch-zoom.
  #scale() {
    const win = this.contentWindow;
    return win.devicePixelRatio * (win.visualViewport?.scale || 1);
  }

  /* What a swipe that has just left the slop is: "back", "forward", "pull",
   * or "off" (the page's, as any touch). */
  #decide(target, dx, dy) {
    const win = this.contentWindow;
    if (!win || win.document.fullscreenElement) {
      return "off";
    }
    let mode = "off";
    if (Math.abs(dx) > Math.abs(dy) * STRAIGHT) {
      mode = dx > 0 ? "back" : "forward";
    } else if (dy > 0 && dy > Math.abs(dx) * STRAIGHT) {
      mode = "pull";
    }
    if (mode === "off" || !this.#ours(target, mode)) {
      return "off";
    }
    return mode;
  }

  /* True when nothing under the finger would take the swipe: no element or
   * frame that can still scroll that way, no touch-action without the pan,
   * no slider or text field. Walks out of shadow roots and same-process
   * frames up to the tab's page. */
  #ours(target, mode) {
    // "back": content would move right (scroll left); "forward": scroll right;
    // "pull": content moves down (scroll up).
    let node = target;
    let win = this.contentWindow;
    while (win) {
      const doc = win.document;
      for (let el = node; el; el = el.parentNode || el.host) {
        if (el.nodeType !== el.ELEMENT_NODE) {
          continue;
        }
        if (el.isContentEditable || el.localName === "textarea" || el.localName === "select") {
          return false;
        }
        if (el.localName === "input" && ["range", "text", "search", "url", "email", "number", "password"].includes(el.type)) {
          return false;
        }
        const style = win.getComputedStyle(el);
        if (!style) {
          continue;
        }
        if (!this.#panAllowed(style.touchAction, mode)) {
          return false;
        }
        if (el !== doc.scrollingElement && this.#canScroll(el, style, mode)) {
          return false;
        }
      }
      if (this.#windowCanScroll(win, mode)) {
        return false;
      }
      if (!win.browsingContext.parent) {
        return true; // the tab's own page
      }
      // A frame: its page counts too, when it is in this process.
      let frame = null;
      try {
        frame = win.frameElement;
      } catch (e) {}
      if (!frame) {
        // A frame from another site, in its own process: sideways swipes
        // still navigate, pull to refresh needs the whole tab at its top.
        return mode !== "pull";
      }
      node = frame;
      win = frame.ownerDocument.defaultView;
    }
    return false;
  }

  #panAllowed(touchAction, mode) {
    if (!touchAction || touchAction === "auto" || touchAction === "manipulation") {
      return true;
    }
    const v = touchAction.split(/\s+/);
    if (mode === "pull") {
      return v.includes("pan-y") || v.includes("pan-up");
    }
    return v.includes("pan-x") || v.includes(mode === "back" ? "pan-left" : "pan-right");
  }

  #canScroll(el, style, mode) {
    const overflow = mode === "pull" ? style.overflowY : style.overflowX;
    if (overflow !== "auto" && overflow !== "scroll" && overflow !== "overlay") {
      return false;
    }
    if (mode === "pull") {
      return el.scrollTop > (el.scrollTopMin ?? 0) + 0.5;
    }
    const min = el.scrollLeftMin ?? Math.min(0, -(el.scrollWidth - el.clientWidth));
    const max = el.scrollLeftMax ?? Math.max(0, el.scrollWidth - el.clientWidth);
    return mode === "back" ? el.scrollLeft > min + 0.5 : el.scrollLeft < max - 0.5;
  }

  #windowCanScroll(win, mode) {
    if (mode === "pull") {
      if (win.scrollY > (win.scrollMinY ?? 0) + 0.5) {
        return true;
      }
    } else if (mode === "back" ? win.scrollX > (win.scrollMinX ?? 0) + 0.5 : win.scrollX < win.scrollMaxX - 0.5) {
      return true;
    }
    // Pinch-zoomed in: the zoomed view can still pan inside the page.
    const vv = win.visualViewport;
    if (vv && vv.scale > 1.01) {
      if (mode === "pull") {
        return vv.offsetTop > 0.5;
      }
      return mode === "back" ? vv.offsetLeft > 0.5 : vv.offsetLeft + vv.width < win.innerWidth - 0.5;
    }
    return false;
  }
}
