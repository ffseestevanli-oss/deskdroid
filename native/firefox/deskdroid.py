#!/usr/bin/env python3
"""DeskDroid's own changes to Firefox, on top of Termux's (termux-patches/),
for what Termux does differently: Termux has PulseAudio, DeskDroid plays
sound through Android itself (AAudio, as GeckoView does).

    deskdroid.py <firefox source dir>
"""
import pathlib
import sys

src = pathlib.Path(sys.argv[1])


def edit(path, old, new, count=1):
    p = src / path
    s = p.read_text()
    if s.count(old) != count:
        sys.exit(f"{path}: expected {count} of {old.strip()[:80]!r}, found {s.count(old)}")
    p.write_text(s.replace(old, new))


# Sound: AAudio, Android's own audio API, which cubeb (Firefox's audio
# library) has a backend for. Upstream allows it only with GeckoView.
edit("toolkit/moz.configure",
     '    if any("aaudio" in value for value in values) and target.os != "Android":\n',
     '    if any("aaudio" in value for value in values) and target.kernel != "Linux":  # DeskDroid: Bionic\n')
# cubeb asks GeckoView's Java side for the Android context, only to tell the
# output latency; without one it reports "not supported", as its docs say.
(src / "media/libcubeb/src/cubeb-jni-instances.h").write_text("""\
#ifndef _CUBEB_JNI_INSTANCES_H_
#define _CUBEB_JNI_INSTANCES_H_
// DeskDroid: no GeckoView, so no Java context: cubeb's JNI parts say
// "not supported" (stream position falls back to its own clock).
#include <jni.h>
JNIEnv *cubeb_get_jni_env_for_thread() { return nullptr; }
jobject cubeb_jni_get_context_instance() { return nullptr; }
#endif
""")

# Wayland only and no D-Bus (as Termux): Gecko's "remote" (a second start
# hands its command line to the running browser) would fall back to its X11
# version. DeskDroid's goes over a Unix socket instead (remote/), so a second
# start opens a new window in the running browser rather than saying it's
# already running.
import shutil
here = pathlib.Path(__file__).resolve().parent
R = "toolkit/components/remote/"
for f in ("nsSocketRemote.h", "nsSocketRemote.cpp"):
    shutil.copy(here / "remote" / f, src / R / f)
edit(R + "moz.build",
     '    else:\n        SOURCES += [\n            "nsGTKRemoteServer.cpp",',
     '    elif not CONFIG["MOZ_X11"]:  # DeskDroid\n        SOURCES += ["nsSocketRemote.cpp"]\n'
     '    else:\n        SOURCES += [\n            "nsGTKRemoteServer.cpp",')
edit(R + "nsRemoteService.cpp",
     '#  else\n#    include "nsGTKRemoteServer.h"',
     '#  elif !defined(MOZ_X11)  // DeskDroid\n#    include "nsSocketRemote.h"\n#  else\n#    include "nsGTKRemoteServer.h"')
edit(R + "nsRemoteService.cpp",
     '#  else\n  client = std::make_unique<nsXRemoteClient>(mStartupToken);',
     '#  elif !defined(MOZ_X11)  // DeskDroid\n  client = std::make_unique<nsSocketRemoteClient>(mStartupToken);\n#  else\n  client = std::make_unique<nsXRemoteClient>(mStartupToken);')
edit(R + "nsRemoteService.cpp",
     '#  else\n  mRemoteServer = std::make_unique<nsGTKRemoteServer>();',
     '#  elif !defined(MOZ_X11)  // DeskDroid\n  mRemoteServer = std::make_unique<nsSocketRemoteServer>();\n#  else\n  mRemoteServer = std::make_unique<nsGTKRemoteServer>();')

# D-Bus is on (MPRIS: the desktop's media controls and Android's media
# notification show what Etherium plays). Gecko's remote would then go over
# D-Bus; it keeps DeskDroid's socket remote above, which works with or
# without a session bus.
edit(R + "moz.build",
     '        CXXFLAGS += CONFIG["MOZ_DBUS_CFLAGS"]\n    elif not CONFIG["MOZ_X11"]:  # DeskDroid\n',
     '        CXXFLAGS += CONFIG["MOZ_DBUS_CFLAGS"]\n'
     '        if not CONFIG["MOZ_X11"]:  # DeskDroid: the socket remote, D-Bus or not\n'
     '            SOURCES += ["nsSocketRemote.cpp"]\n'
     '    elif not CONFIG["MOZ_X11"]:  # DeskDroid\n')
edit(R + "nsRemoteService.cpp",
     '#  ifdef MOZ_ENABLE_DBUS\n#    include "nsDBusRemoteServer.h"',
     '#  if defined(MOZ_ENABLE_DBUS) && defined(MOZ_X11)  // DeskDroid\n#    include "nsDBusRemoteServer.h"')
edit(R + "nsRemoteService.cpp",
     '#  if defined(MOZ_ENABLE_DBUS)\n  client = std::make_unique<nsDBusRemoteClient>',
     '#  if defined(MOZ_ENABLE_DBUS) && defined(MOZ_X11)  // DeskDroid\n  client = std::make_unique<nsDBusRemoteClient>')
edit(R + "nsRemoteService.cpp",
     '#  if defined(MOZ_ENABLE_DBUS)\n  mRemoteServer = std::make_unique<nsDBusRemoteServer>();',
     '#  if defined(MOZ_ENABLE_DBUS) && defined(MOZ_X11)  // DeskDroid\n  mRemoteServer = std::make_unique<nsDBusRemoteServer>();')
# A download's "Show in Folder": with D-Bus, Firefox asks a file manager
# service (org.freedesktop.FileManager1) to show the file, which nothing on
# the desktop provides. It opens the file's folder through GIO instead, as
# without D-Bus (Dolphin, gio-launch-desktop.sh).
edit("toolkit/system/gnome/nsGIOService.cpp",
     "  } else if (NS_SUCCEEDED(RevealDirectory(aFile, /* aForce = */ false))) {",
     "  } else if (NS_SUCCEEDED(RevealDirectory(aFile, /* aForce = */ true))) {  // DeskDroid")

# Android runs programs only from the APK's library folder, so Firefox's
# program is a link in its own folder to a file there, and /proc/self/exe
# names the library folder. bin/firefox (native/nativedesk/firefox.sh) says
# where the link is; Firefox finds its files next to it, and starts its child
# processes through it.
edit("xpcom/build/BinaryPath.h",
     "#elif defined(XP_UNIX)\n#  include <stdlib.h>\n",
     "#elif defined(XP_UNIX)\n#  include <stdio.h>  // DeskDroid: snprintf\n#  include <stdlib.h>\n")
edit("xpcom/build/BinaryPath.h",
     """    ssize_t len = readlink(path, aResult, MAXPATHLEN - 1);
    if (len < 0) {
      return NS_ERROR_FAILURE;
    }
""",
     """    if (const char* deskdroid = getenv("DESKDROID_FIREFOX_BINARY")) {  // DeskDroid
      snprintf(aResult, MAXPATHLEN, "%s", deskdroid);
      return NS_OK;
    }
    ssize_t len = readlink(path, aResult, MAXPATHLEN - 1);
    if (len < 0) {
      return NS_ERROR_FAILURE;
    }
""")

# The window's Wayland app_id, which the taskbar matches to Etherium's menu
# entry (org.deskdroid.firefox.desktop) for its icon. Upstream finds GTK's
# setter with dlsym(RTLD_DEFAULT), which on Android doesn't see GTK (a
# dependency of libxul, not of the program), so no app_id was ever set and
# the taskbar showed a generic icon. Call it directly, always with Etherium's.
edit("widget/gtk/nsWindow.cpp",
     """  static auto sGdkWaylandWindowSetApplicationId =
      (void (*)(GdkWindow*, const char*))dlsym(
          RTLD_DEFAULT, "gdk_wayland_window_set_application_id");

  if (GdkIsWaylandDisplay() && sGdkWaylandWindowSetApplicationId &&
      !mGtkWindowAppClass.IsEmpty()) {
    sGdkWaylandWindowSetApplicationId(gdkWindow, mGtkWindowAppClass.get());
  }""",
     """  // DeskDroid: GTK's setter directly (dlsym(RTLD_DEFAULT) misses it on
  // Android), with Etherium's desktop file name.
  if (GdkIsWaylandDisplay()) {
    gdk_wayland_window_set_application_id(gdkWindow, "org.deskdroid.firefox");
  }""")
edit("widget/gtk/nsWindow.cpp",
     "void nsWindow::RefreshWindowClass(void) {\n",
     'extern "C" void gdk_wayland_window_set_application_id(GdkWindow*, const char*);  // DeskDroid\n'
     "void nsWindow::RefreshWindowClass(void) {\n")

# WebGPU's DMABuf shared textures (Firefox 161): the C++ side is built for
# any Linux target, but the Rust functions it calls are only built for
# target_os = "linux", and DeskDroid's Rust target is Android, so libxul
# wouldn't link. They need GBM/DMABuf, which DeskDroid has none of: leave
# them out (DeskDroid builds without X11) and present without a shared
# texture, the same as when Linux has no DMABuf device.
G = "defined(XP_LINUX) && !defined(MOZ_WIDGET_ANDROID)"
edit("dom/webgpu/moz.build",
     'if CONFIG["OS_TARGET"] == "Linux":\n    EXPORTS.mozilla.webgpu += [\n        "SharedTextureDMABuf.h",',
     'if CONFIG["OS_TARGET"] == "Linux" and CONFIG["MOZ_X11"]:  # DeskDroid\n    EXPORTS.mozilla.webgpu += [\n        "SharedTextureDMABuf.h",')
edit("dom/webgpu/SharedTexture.cpp", G, G + " && defined(MOZ_X11)", count=2)
edit("dom/webgpu/ipc/WebGPUParent.cpp", G, G + " && defined(MOZ_X11)", count=3)
edit("dom/webgpu/CanvasContext.cpp",
     "#elif " + G + "\n  // When DMABufDevice is not enabled",
     "#elif " + G + " && !defined(MOZ_X11)  // DeskDroid: no DMABuf\n"
     "  mUseSharedTextureInSwapChain = false;\n"
     "#elif " + G + "\n  // When DMABufDevice is not enabled")

# Touch gestures in Etherium (etherium/touch): swipe sideways for Back and
# Forward, pull down at the top of a page to refresh. A window actor: its
# two modules among the browser's actors (moz.build keeps them in order),
# registered with the others.
sys.path.insert(0, str(here / "etherium" / "touch"))
import actor as etherium_touch
for f in etherium_touch.FILES:
    shutil.copy(etherium_touch.HERE / f, src / "browser/actors" / f)
edit("browser/actors/moz.build",
     '    "EncryptedMediaParent.sys.mjs",\n',
     '    "EncryptedMediaParent.sys.mjs",\n' + "".join(f'    "{f}",\n' for f in etherium_touch.FILES))
reg = src / "browser/components/DesktopActorRegistry.sys.mjs"
reg.write_text(etherium_touch.patch_registry(reg.read_text()))

print("deskdroid changes: applied")
