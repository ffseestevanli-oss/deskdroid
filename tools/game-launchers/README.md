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

## What a start does

1. `game-run.sh` (Android's shell): FEX and the x86 system installed? If not,
   a Konsole window sets them up (`deskdroid-steam --install`), then starts
   the game. Otherwise `deskdroid-steam --run-x86` runs `game-x86.sh` under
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
(MinGW with posix threads, meson, glslang, spirv-headers, librsvg2-bin).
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

Not tested yet: on a phone, under real FEX, Venus or virgl from the x86
system, and The Sims 3 itself.
