# Winamp (Steventechno Edition) for DeskDroid

Steven's Winamp for Linux (lord3nd3r/winamp-linux plus the `steventechno`
branch) as a DeskDroid store package: arm64, on Flathub's KDE 6.11 runtime
(Qt 6.11 with its FFmpeg media backend), packed like ViPER FX and STStudio
with `tools/flathub-adpk` (store id `winamp`, Flatpak id
`org.deskdroid.WinampSE`, needs `runtime-kde-6.11` and `runtime-mesa-25.08`).

## What differs from the desktop build

- **No AVS.** The Advanced Visualization Studio engine is 32-bit x86 code
  and isn't built for arm64, so the Visualizer tab shows the spectrum.
  Milkdrop (projectM 3.1.12, Debian trixie's arm64 build, 4,193 presets) is
  there.
- **No CDs, DVDs or Blu-rays** (`-DENABLE_DISC=OFF`).
- **Power saving** (`0001-power-saving.patch`, for the Winamp project too;
  `-DWINAMP_PHONE_POWER=ON` adds the phone-only parts):
  - the main window's 20 fps display timer runs only while it shows
    playback; hidden or minimized (on Wayland: not exposed, which is also
    how every window looks while the phone sleeps) only the CUE-end and
    crossfade checks run, 4 times a second, and with nothing playing it stops;
  - the title scroll stops while the window is hidden;
  - Qt copies decoded samples to Winamp (QAudioBufferOutput) only while the
    EQ/balance output or a visible meter (main window, Milkdrop, the
    preferences' strip, the terminal UI) reads them;
  - Milkdrop renders only while music plays and its window shows;
  - phone only: the EQ/balance sound output buffers 500 ms (was 200 ms),
    pause suspends it and Stop drops it, and the sound server is asked for
    long cycles (`PIPEWIRE_LATENCY=4096/48000`, `PULSE_LATENCY_MSEC=85`
    unless already set).

  Measured under qemu-aarch64 (CPU time of the process, 20 s, a 128 kb/s
  MP3 with the EQ on): playing minimized 1222 → 522 ticks, playing visible
  2080 → 1388, idle visible 579 → 141, idle minimized 22 → 0.

## Build

    git clone https://github.com/lord3nd3r/winamp-linux && cd winamp-linux
    git fetch <steventechno.bundle> steventechno:steventechno && git checkout steventechno
    native/winamp/build.sh <winamp-linux> <out>
    DDAPP_BIN=... WINAMP_VERSION=1.5.2-12 native/winamp/adpk.sh <out> winamp-1.5.2-12.adpk
    tools/store-publish.py winamp-1.5.2-12.adpk

The version is Winamp's (`project(... VERSION)`) then the edition's build
number (`kEditionBuild` in `src/constants.h`), so each new edition build is
newer in Agora.

`build.sh` cross-compiles with clang against the SDK; Qt's moc, rcc and uic
are the SDK's aarch64 programs, run through qemu-aarch64's binfmt_misc entry.

## Tested

Installed with `tools/flathub-adpk/test/store-install.py` into a folder laid
out like the phone, with build 1167's glibc loader, ddflatpak and the
runtime packages, under qemu-aarch64 on Xvfb with PulseAudio: it starts,
plays an MP3 (EQ on and off), keeps playing minimized, pauses and resumes,
and Milkdrop's projectM starts with its presets. Not tried on a phone yet.
