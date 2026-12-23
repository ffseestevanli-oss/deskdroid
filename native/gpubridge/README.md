# DeskDroid HD (dd-hd)

Desktop OpenGL for Linux apps on phones whose GLES driver falls short of what
desktop programs expect, PowerVR first. It plays the part DXVK plays in
Proton: one well-tested translation (Mesa's Zink, OpenGL to Vulkan) plus a
thin layer of per-driver workarounds. The name is a nod to when "HD" was the
buzzword; in config files and logs it is `dd-hd` (backend id `zink`, and
`Backend=dd-hd` is accepted too).

```
Linux app (Flathub, store)            GPU server (APK, bionic)
  Mesa virpipe  ── vtest socket ──▶   virglrenderer
                                        │ desktop OpenGL 4.6 core (virgl patch 0018)
                                        ▼
                                      Mesa EGL + Zink   (native/mesa: libEGL_dd.so,
                                        │ Vulkan          libGLESv2_dd.so, libgallium-*.so)
                                        ▼
                                      GPU bridge        (libdd_vkbridge.so, vkbridge.c)
                                        │ quirks file applied, failures logged
                                        ▼
                                      the phone's own Vulkan driver (libvulkan.so)
```

Apps don't change: they still use Mesa's virpipe driver and the same server
socket as the virgl backend (`native/flatpak/adpk-run.sh`). Only what the
server draws with changes, so nothing is shared between processes and the
dma-buf export that stopped Venus on the Pixel 10 Pro isn't needed.

What it gains over the virgl backend (the server on the phone's GLES): the
server's host is desktop OpenGL 4.6 instead of GLES 3.2, so apps get OpenGL
4.3 core with dual-source blending (patch 0019), depth clamp, S3TC/BPTC/RGTC
textures and 16-bit formats from Zink, where GLES limited them to 3.1/3.2.
Texture uploads go through Vulkan instead of the GLES calls the PowerVR
driver refused for SuperTuxKart, which should avoid that crash (unconfirmed
until it runs on the phone).

## Choosing it

Plasma's System Settings › Display Settings writes `deskdroidrc` `[Graphics]`
`Backend` (`auto`, `virgl`, `zink`, `venus`, `turnip`, `software`); `GpuBackend.kt`
reads it, restarts the server when it changes, and writes `Available`. Auto is
still virgl until the layer has been proven on a phone. If the layer's server
fails to start, the app falls back to virgl and logs why. The Adreno path
(Turnip and Zink on `/dev/kgsl` for the proot desktop, `GpuProfile.kt`) is
unchanged.

### Venus (experimental)

`Backend=venus` (Display Settings: "DeskDroid HD Venus") starts the server in
Venus mode instead (`venus.sock`): apps get Vulkan through Mesa's Venus driver
and OpenGL through Zink inside the app, and the server's render server runs
the Vulkan calls on the phone's driver through the same GPU bridge
(`DD_VK_LIBRARY`, virgl patch 0020), so the quirks file applies here too.
Unlike `zink` it needs the driver to share memory with the app (dma-buf, or
AHardwareBuffer on drivers without dma-buf export); on the Pixel 10 Pro that
sharing failed before (export_blob -22). If the Venus server doesn't start,
the app falls back to virgl.

`FpsOverlay=true` adds Mesa's frame counter (`GALLIUM_HUD=simple,fps`) to
apps opened afterwards, through `$XDG_RUNTIME_DIR/gpu.env`.

## The GPU bridge

Zink loads `libdd_vkbridge.so` instead of the Vulkan loader
(`ZINK_VULKAN_LIB`, Mesa patch 0002). The bridge opens the real loader and
wraps a few functions:

- features, extensions and formats are filtered through the quirks file, so
  Zink takes its own fallback (emulation or a lower GL version) instead of
  hitting a driver bug;
- a refused pipeline (the driver's shader compiler), a lost device, failed
  submits and allocations are logged once each as `[gpubridge]` lines;
- the device's name, driver version and per-format support (sampled,
  filtered, colour target, blend, depth, storage) go to
  `files/gpu/vulkan-report.txt`, which Save log includes under `== GPU`.

## Quirks file

`app/src/main/assets/gpu-quirks.conf` (copied to `files/gpu/`), then
`files/config/deskdroid-gpu-quirks.conf` for local fixes without a new build.
The format is in the bundled file's header: sections match a GPU by vendor id
or name, and hold `hide-extension`, `disable-feature`, `disable-format` and
`env` lines.

## Building and testing

`native/mesa/build.sh <outdir> <ndk>` (called from `native/build.sh`) builds
libdrm, Mesa 26.2.8 (Zink only, surfaceless EGL, no LLVM) and the bridge.
Needs meson, ninja, bison, flex and python3 with mako and PyYAML.

Tested on desktop Linux with lavapipe as the Vulkan driver: the patched
virglrenderer server with `DD_VIRGL_EGL` pointing at Mesa's EGL, Zink through
the bridge, and a client on virpipe. The client got `OpenGL 4.3 (Core
Profile)`, `virgl (zink Vulkan 1.4 ...)`, and a GLSL 3.30 shader drew the
right pixels; quirk lines disabling `dualSrcBlend` and `depthClamp` took
Zink down to OpenGL 3.1 as expected.
