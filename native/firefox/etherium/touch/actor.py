"""Etherium's touch gestures (EtheriumTouchChild/Parent.sys.mjs) as a
Firefox window actor: the files, and the entry that registers them in
DesktopActorRegistry.sys.mjs. Used by native/firefox/deskdroid.py (a build
from source) and repack.py (an already built Etherium package)."""
import pathlib

HERE = pathlib.Path(__file__).resolve().parent
FILES = ["EtheriumTouchChild.sys.mjs", "EtheriumTouchParent.sys.mjs"]

ANCHOR = "  ClickHandler: {\n"
ENTRY = """  // DeskDroid: Etherium's touch gestures (native/firefox/etherium/touch).
  EtheriumTouch: {
    parent: {
      esModuleURI: "resource:///actors/EtheriumTouchParent.sys.mjs",
    },
    child: {
      esModuleURI: "resource:///actors/EtheriumTouchChild.sys.mjs",
      events: {
        touchstart: { mozSystemGroup: true, passive: true },
        touchmove: { mozSystemGroup: true, passive: true, createActor: false },
        touchend: { mozSystemGroup: true, passive: true, createActor: false },
        touchcancel: { mozSystemGroup: true, passive: true, createActor: false },
      },
    },
    allFrames: true,
    messageManagerGroups: ["browsers"],
    // Web pages' processes may load it: the parent only takes a swipe's
    // kind and length from it, for the tab in front.
    safeForUntrustedWebProcess: true,
  },

"""


def patch_registry(text):
    """DesktopActorRegistry.sys.mjs with the entry (once)."""
    if "EtheriumTouch:" in text:
        return text
    if text.count(ANCHOR) != 1:
        raise SystemExit("DesktopActorRegistry.sys.mjs: no single ClickHandler entry to put EtheriumTouch before")
    return text.replace(ANCHOR, ENTRY + ANCHOR)
