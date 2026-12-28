# Game launchers

Small Agora packages that run one Windows game each, in the spirit of
Winlator/GameHub game wrappers: the person copies their own game to the phone,
opens the launcher from the menu, and it sets up everything else. No game
files are ever shipped.

Windows games run through **Wine** in DeskDroid's x86 system (**FEX-Emu**,
the same one Steam uses: `files/x86`, set up by the Steam Installation
Assistant or on the launcher's first start). Box64 isn't in the APK yet, so
FEX it is; nothing here depends on which emulator runs the x86 side.

## Packages

| Package | What's in it | Size |
|---|---|---|
| `runtime-wine` | Wine (WineHQ's Ubuntu 24.04 build, staging) in **WoW64 mode**: its 64-bit Linux side runs 32-bit Windows games, so the x86 system needs no 32-bit libraries. DXVK built from source. The launcher engine (`runtime/game-run.sh`, `runtime/game-x86.sh`), a /tmp shim for Wine (`ddgame-tmp.so`) and a folder picker (`pickfolder.exe`). | about 200 MB |
| `game-<name>` | `game.conf` (settings), `game.sh` (the game's own setup steps), menu entry with actions, icon. Needs `runtime-wine`. | a few KB |

The engine is in the runtime, so a fix there reaches every game without
rebuilding the game packages.

## Games

| Game | Package | How it runs | State |
|---|---|---|---|
| The Sims 3 | `game-sims3` | Your Windows copy, through `runtime-wine` (Wine, DXVK, FEX-Emu) | In Agora (1.1) |
| Garry's Mod | `game-gmod` | Your Steam copy's 64-bit Linux build, through Steam on FEX-Emu (its own launcher, not in `games/`) | Built (1.0) |
| The Sims (Plumbob Engine) | `game-plumbob` | [Plumbob Engine](https://github.com/testinglol/plumbob-engine) (GPL-3.0), a free new engine for The Sims 1 (C#/.NET 9 and SDL3), built for aarch64 so nothing is emulated, playing your own copy's `GameData` and `UIGraphics` | Listed; build and game-file support to come |

### Plumbob Engine (planned)

Plumbob Engine reads the files of a Sims 1 install (Complete or Legacy
Collection) and never changes them; no game files ship with it. Its releases
are for macOS arm64, Windows x64 and Linux x64 only, so DeskDroid needs its
own `dotnet publish -r linux-arm64 --self-contained` build with an aarch64
SDL3 (the engine's `tools/package_linux.sh` is the x64 recipe to start from).
It is not a Wine game, so it gets its own package like `game-gmod`, not a
`games/` folder (build.sh would try to pack one as a Wine game). Still to do:

- the build: an aarch64 package on the KDE or freedesktop runtime, with its
  SDL_GPU on the phone's Vulkan driver (Venus) or OpenGL;
- game-file support: finding the person's `GameData`/`UIGraphics` folder
  (the engine's `--game <dir>` or `SIMS_GAME_DIR`), a folder picker, and its
  save folder (`$XDG_DATA_HOME/PlumbobEngine`) in the app's home;
- an original icon, never the game's own plumbob artwork.

## What a start does

1. `game-run.sh` (Android's shell): FEX and the x86 system installed? If not,
   a Konsole window sets them up (`deskdroid-steam --install`), then starts
   the game. Then the launcher window (below) when the KDE runtime package is
   installed; Play there (or the menu's Play now, `--play`) goes on. Then `deskdroid-steam --run-x86` runs `game-x86.sh` under
   FEX with an X server (KWin's, else its own Xwayland).
2. `game-x86.sh`: makes the game's Wine prefix the first time
   (`~/.local/share/deskdroid-games/<id>/prefix`; the phone's storage is D:),
   finds the game (the saved folder, a search of the usual places, or Windows'
   folder picker), picks the graphics path, runs `game_prepare` from game.sh,
   and starts the game, in a Wine desktop of `RESOLUTION` if set.
3. If it stops with an error, Software's crash dialog offers the log.

Graphics (`RENDERER=auto`): **DXVK on Venus** when the desktop runs a Venus
server and the x86 system's own Venus driver gets a device from it (checked
with vulkaninfo once per desktop start), else **WineD3D on virgl** (OpenGL to
the phone's GLES), else WineD3D on llvmpipe. A DXVK start that finds no device
switches the next ones to WineD3D.

The person's settings: `~/.config/deskdroid-games/<id>.conf` (menu entry >
Settings), written on the first start with every setting commented out. Log:
`~/.local/share/deskdroid-games/<id>/run.log` (menu entry > Show the log).

## The launcher window

`frontend/`: a Qt Quick window (`ddgame-frontend`, `main.cpp` and
`qml/Main.qml`), blue with DD Party's chamfered panels, rainbow bars and
drifting confetti shapes. It runs on `runtime-kde-6.11` (and
`runtime-mesa-25.08`), started by `runtime/frontend.sh` the way
`tools/flathub-adpk/run.sh` starts Flathub apps, with runtime-wine's
`frontend/` as its `/app`. It shows whether the game was found, the graphics
path (DeskDroid HD or not), packs, saves and mods, and the settings (graphics,
window size, FPS limit, the game's own switches). game-run.sh writes what it
knows as JSON; the window hands back an action (play, pick-folder, winecfg,
log, open, setup-mods, close) and the changed settings, which go into the
person's settings file. Choose folder, Wine settings, Show the log and the
mods setup come back to the window. Without the KDE runtime, or if the window
can't start, the game starts directly as before (`run.log.frontend` says why).
`DDGAME_FRONTEND=0` in the environment skips it; tests set
`DDGAME_FRONTEND_CMD` to a host build of the window.

A game adds to it in `game.conf` (`GAME_TAGLINE`, `FRONT_PACKS_*`,
`FRONT_DOCS*`, `FRONT_TOGGLES`) and an optional `front.sh` (Android's sh:
`front_mods_ready`, `front_setup_mods`). The window is built for aarch64
against Ubuntu 24.04's Qt 6.4 (headers and libraries from ports.ubuntu.com)
and runs on the runtime's newer Qt 6 without moc.

## Adding a game

Make `games/<name>/` with:

- `package.json`: id (`game-<name>`), name, summary, version, menu texts,
  description.
- `game.conf`: `GAME_NAME`, `GAME_EXES` (the main program relative to the game
  folder), `GAME_SEARCH` (folder names to look for), and any of RENDERER,
  RESOLUTION, FPS_LIMIT, GPU_VENDOR_ID/GPU_DEVICE_ID/GPU_NAME/VRAM_MB (a
  graphics card the game knows), DXVK_EXTRA, DLL_OVERRIDES, WINE_ENV,
  WINDOWS_VERSION. The full list is at the top of `runtime/game-x86.sh`.
- `game.sh` (optional): `game_prepare`, for registry keys, patches and so on.
- `front.sh` (optional): the launcher window's game parts (see above).
- `icon.svg`: an original icon, never the game's own artwork or logo.

Then `tools/game-launchers/build.sh OUT games`.

## The Sims 3 (`games/sims3`)

The person copies the game folder (with `Game/Bin/TS3W.exe`) from a PC,
disc install or Steam, to the phone, for example `Games/The Sims 3` on its
storage. The launcher:

- writes the registry keys a copied folder lacks
  (`HKLM\SOFTWARE\[Wow6432Node\]Sims\The Sims 3`: Install Dir, ExePath,
  Locale), and the same for expansion packs copied next to it in folders named
  `The Sims 3 <pack name>`;
- runs a 4 GB copy of TS3W.exe (`TS3W-4GB.exe`, large-address-aware), the
  usual fix for crashes with packs and big saves; the original is untouched;
- tells the game it has a GeForce GTX 460 with 2 GB (vendor 10de, device
  0e22), which its card list knows, instead of an unknown phone GPU;
- caps it at 30 FPS (DXVK) and runs it in a 1280x720 Wine desktop.

It skips EA's launcher (Sims3Launcher.exe, .NET) and starts TS3W.exe directly.
EA App/Origin copies whose TS3W.exe needs EA's client running won't start
this way.

## Build

    tools/game-launchers/build.sh OUTDIR [runtime|games|all]

On x86-64 Ubuntu 24.04 with the packages listed at the top of `build.sh`
(MinGW with posix threads, meson, glslang, spirv-headers, librsvg2-bin,
g++-aarch64-linux-gnu for the launcher window).
Wine comes from dl.winehq.org; DXVK's source from Debian's archive (GitHub's
release files aren't needed). `ddapp`, the packages' bionic main program, is
built with the NDK, or taken from `DDAPP_BIN`.

## Tested so far

On x86-64 Linux with a stand-in for the phone (`files/` folder, FEX as a
pass-through, Xvfb as KWin's X server, the APK's deskdroid-steam,
steam-x86.sh and deskdroid-tmp.so) and a stand-in 32-bit DX9 program as
TS3W.exe: first start makes the prefix; the game is found, or picked in the
folder picker; registry keys are read by the program; the 4 GB copy has 4 GB
of address space; the program sees a GTX 460 through both DXVK (on lavapipe)
and WineD3D; DXVK's FPS cap and settings are in effect; wineserver lives in
DeskDroid's temp folder and nothing is written to /tmp.

The launcher window: its aarch64 build runs on the KDE runtime package's Qt
6.11 (qemu-user, the runtime's own libraries) and hands back Play; the whole
loop (game found by itself, packs listed, mods set up, a setting saved, Play
starts the game) works with a host build. Wine's code runs with PROT_EXEC on
file mappings refused, as Android refuses it (runtime 11.22-2's fix).

Not tested yet: on a phone, under real FEX, Venus or virgl from the x86
system, and The Sims 3 itself.
