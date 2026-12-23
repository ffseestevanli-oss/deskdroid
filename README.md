# DeskDroid

**KDE Plasma, ported to Android natively.** KWin and plasmashell are built with the Android NDK: no root, no proot, no Linux image. It's a pocket computer: your home launcher on the phone, and a desktop computer when you plug in a monitor, a keyboard and a mouse. It runs KDE apps natively, Flathub apps, and x86-64 Linux software through Box64 and FEX.

**DeskDroid is for everyone who's ever wanted a real computer in their pocket, without leaning on emulation to get there.** The desktop and its KDE apps are native Android code on your phone's own GPU, and ARM64 Linux apps from Flathub run natively too. Box64 and FEX are there for the x86 programs that need them, not as the foundation.

**[Download the latest APK](https://github.com/ffseestevanli-oss/deskdroid/releases/latest)** · Website: **https://ffseestevanli-oss.github.io/deskdroid/** · License: GPL-3.0 · Status: **Beta**

<!-- Demo video link goes here once it's recorded. -->

![The DeskDroid desktop in DD Party Glass: Dolphin, Kate and Konsole](https://ffseestevanli-oss.github.io/deskdroid/img/hero-glass.webp)

| App drawer | DD Menu | DeskDroid Sober |
|---|---|---|
| <img src="https://ffseestevanli-oss.github.io/deskdroid/img/app-drawer.webp" alt="The app drawer, with Android apps, search and Private Space" width="220"> | <img src="https://ffseestevanli-oss.github.io/deskdroid/img/ddmenu.webp" alt="The DD Menu, DeskDroid's control center" width="220"> | <img src="https://ffseestevanli-oss.github.io/deskdroid/img/sober-glass.webp" alt="The Sober flavor: Dolphin, Konsole and the launcher in Graphite greys" width="420"> |

## What it is

DeskDroid runs Plasma as Android code. KWin, plasmashell and the KDE apps are built with the Android NDK and draw with the phone's own GPU driver. There is no proot, no Linux image for the desktop itself, and no GPU forwarding. Under it sits **ddmask**, DeskDroid's loader, which lets ordinary Linux (glibc) programs and Flatpaks run inside an Android app, and hands x86-64 programs to Box64 or FEX.

It's an actual Linux computer running actual desktop software. Your Android apps are listed in the same menu and open on the phone's own screen, so with a monitor connected the desktop stays on the monitor and Android stays on the phone.

## How it differs

| Approach | Examples | How the desktop runs |
|---|---|---|
| A Linux distro in an app | Termux with proot-distro, Andronix, UserLAnd | A full Linux system image under proot or chroot; the desktop is a guest, shown through an X11 or VNC viewer |
| Android's desktop mode | Samsung DeX, Android desktop windowing | Android apps in windows; no Linux desktop apps on their own |
| Replace Android | postmarketOS with Plasma Mobile | A different operating system, flashed onto the phone |
| **DeskDroid** | | **Plasma itself is Android code** (NDK, Android's libc, the phone's own GPU driver). Linux programs are the guests, through ddmask, Box64 and FEX. Android apps are listed in the same menu and open on the phone's screen, and it can be your home launcher. |

DeskDroid is an ordinary app: no unlocked bootloader, no root and no system changes.

## Features

**The desktop**
- KWin with a DeskDroid backend and plasmashell: panel, Kickoff (plus Application Menu and Start 7 Plus), system tray, Folder View desktop, notifications, End Session screen and panel editing, the way Plasma works on a PC.
- System Settings with DeskDroid's own pages: About This Phone, power profiles (Power Save, Balanced, Performance), Gestures, Cursors, Wallpaper, Sounds, Splash Screen, Shortcuts and Accessibility.
- KWin with X11 support: Xwayland starts on demand, so X11-only apps become normal windows next to Wayland ones.
- PipeWire and WirePlumber for sound, with EasyEffects and ViPER FX available.

**Power**
Light enough to be a daily home launcher. With the screen off, the compositor draws one frame a second, the desktop's threads move to background priority and the efficient cores, and the sound server switches to large buffers (about 6 cycles a second instead of almost 200) so music keeps playing without keeping the phone warm. Power Save, Balanced and Performance set the frame rate (30, 60 or the screen's rate), the CPU cores and a per-app CPU cap; Android's Battery Saver switches to Power Save. All of it uses only what an app may do to its own processes (frame caps in its own compositor, CPU affinity, pausing apps over their budget), so no root is needed.

**External displays and peripherals**
- Plug in a monitor and the desktop moves to it, with its own scale. The phone becomes a touchpad, with a MENU button and edge swipes. Android's own desktop mode and DeX are kept off the monitor.
- Keyboard and mouse work like on a PC. On the phone screen you get direct touch or touchpad mode, a three-finger tap, edge swipes, and the phone's keyboard (swipe typing and suggestions included) whenever a text field has focus.

**Android integration**
- **Launcher mode:** DeskDroid can be your home app. Your Android apps are in Kickoff and in a phone app drawer with a Private Space section; they open on the phone's own screen, not in desktop windows.
- Files open in Android apps through Open With, Android widgets can sit on the desktop, and Restart or Power Off opens Android's power menu.

**Installing software**
- **Agora**, DeskDroid's store: apps built for Android (KDE apps, GIMP, Sasha and more) plus ready-made `.adpk` packages, installed or removed in seconds.
- **Flathub inside Agora:** browse Flathub by category and install with `flatpak`. ARM64 apps run natively; x86-64 apps run through FEX. LibreOffice, Inkscape, Kdenlive, Audacity, Haruna and EasyEffects run on the phone (screenshots on the website), and 30+ apps are packaged in all, some still waiting for their first run on a phone.
- **Etherium**, DeskDroid's browser: Firefox rebuilt with telemetry, studies and Mozilla accounts turned off and uBlock Origin included, installed from Agora.

**Two design languages, one app**
Party and Sober are both built into the same app; there is no separate Sober download. The first start asks you to pick one, and Settings › Style changes it later. It styles the phone app and the desktop together.
- **DeskDroid Party:** DD Party Glass, DeskDroid's own look: near-black surfaces, #990045 magenta, rainbow accents, chamfered corners, blur and its own icon set. It covers Plasma, window decorations, Qt and GTK apps, the splash screen and Etherium. It also works as a theme on any Plasma 6 desktop ([theme/dd-party](theme/dd-party/README.md)).
- **DeskDroid Sober:** Sober Glass, the same glass and chamfers in Graphite greys with one steel-blue accent and no rainbow.

Breeze and the other Plasma themes remain in System Settings.

## Requirements

- Android 10 or newer, on a 64-bit ARM (arm64) phone or tablet. Private Space in the app drawer needs Android 15.
- GPU: tested daily on a Pixel 10 Pro (Tensor G5, PowerVR). Qualcomm Adreno has its own code path in KWin. Other GPUs, such as Mali, haven't been tried yet.
- Storage: about 250 MB to download, more once it unpacks. Flathub apps need a runtime (200 to 400 MB each, shared between apps).
- For a monitor: a phone that outputs video over USB-C, and a hub or dock for the keyboard and mouse.

## Install

1. Download the newest APK from the [latest release](https://github.com/ffseestevanli-oss/deskdroid/releases/latest) on your phone, and allow installing it when Android asks.
2. Open DeskDroid and pick your look, Party or Sober (both are built in). The first start sets the desktop up.
3. Optional: make DeskDroid your home app in Android's default apps settings.

Builds are numbered and install over each other, keeping your files and settings, since every build is signed with the same key.

**Beta** means it's a daily driver with rough edges: some packaged Flathub apps haven't run on a phone yet, Steam games are a work in progress, and a new build can break something. Debug Mode's Save log (DD Menu) puts everything for a bug report into one zip on the Desktop.

## Coming next

- **Steam:** Steam on FEX starts from the Steam Installation Assistant, and games draw with OpenGL on the phone's GPU. Wine and Proton games, and Vulkan for x86 games, are the work in progress.
- More Agora apps, and more phones tested.

## Fork it, contribute

DeskDroid started with one person wanting a real computer that fits in a pocket, without a stack of emulators underneath. If you've ever wanted one too, fork it and make it yours: forks are welcome, whether you send changes back or not. Help is especially wanted with:

- **Device testing**, especially Snapdragon (Adreno) and Mali phones. A Save log zip from a phone that misbehaves helps a lot.
- **GPU paths:** KWin on more drivers, and Vulkan for x86 programs.
- **Packaging apps for Agora** with `tools/flathub-adpk`.

The desktop runs Plasma 6.8.3 with Qt 6.12 and KDE Frameworks 6.32. The map below and [Build](#build) are the place to start.

## Repository layout

- `app/`: the Android app (Kotlin): setup, DDHome, the native desktop host (`NativeDesk.kt`, `QtHost.kt`), external display handling, gestures, Agora and the Flathub catalog.
- `native/plasma/`: builds Qt 6, KDE Frameworks, KWin, plasmashell, System Settings and the KDE apps for Android with the NDK.
- `native/nativedesk/`: KWin's DeskDroid backend and the compositor glue.
- `native/ddmask/`: the loader that runs glibc programs, Flatpaks and x86-64 programs (Box64, FEX) inside the app.
- `native/flatpak/`, `native/glibc/`, `native/sound/`: Flatpak tooling, glibc for ddmask, and the PipeWire sound server.
- `native/firefox/`: the Etherium browser build. `native/store/`: Agora's package builder.
- `fex/`: FEX-Emu for Android. `theme/dd-party/`: the DD Party theme (and Sober, generated from it). `messages/`: the Messages app (ddmsgd, the texting service).
- `tools/cloud-build.sh`: the full APK build in one script. `tools/flathub-adpk/`: turns Flathub apps into `.adpk` packages.
- `docs/`: design notes ([docs/native-plasma.md](docs/native-plasma.md) is the design log of the native desktop, from its first experiments).

## Build

Needs Linux x86_64, JDK 17, the Android SDK, the NDK pinned in `app/build.gradle.kts`, and the usual build tools.

    git clone --recurse-submodules https://github.com/ffseestevanli-oss/deskdroid
    cd deskdroid
    tools/cloud-build.sh

The first run builds Qt, KDE Frameworks, KWin and Plasma from source, which takes a few hours. The script keeps that prefix, so later APK builds take about ten minutes. Everything is compiled from source, with no prebuilt binaries.

The GitHub Actions workflows in `.github/workflows/` are kept for reference and only run when started by hand.

## Older docs

The first DeskDroid desktop ran Plasma on Debian under proot through Termux:X11. It has been replaced by the native desktop. Its notes are still here for reference: [README.txt](README.txt), [docs/plan.md](docs/plan.md), [docs/steam-checklist.md](docs/steam-checklist.md) and [docs/gpu-venus-checklist.md](docs/gpu-venus-checklist.md).
