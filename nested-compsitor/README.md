# Nested compositors

A nested compositor is an ordinary AWL client whose root toplevel is a desktop
session. Its KWin output is not scheduled through the daemon EGL renderer;
the producer creates one `awl_anw_v1` Surface and renders directly into the
Android BufferQueue. Android composites the desktop surface itself.

## KDE (KWin 6.6.x)

`kde/anland_backend/` is a direct rewrite of the legacy KDE producer on the
6.x protocol set. It is an overlay for the distribution's `kwin` source tree;
`kde/ubuntu2604_v6/kwin.patch` adds the `--anland` selection and the small
scene/input hooks the backend needs. There is no compatibility layer for the
legacy 5.x device/scene APIs.

### Backend shape

- `AnlandBackend`: owns the `WaylandClient`, the single `AnlandOutput`, the
  render device, the `AnlandInputBackend`, the PipeWire `AudioEngine` /
  `CameraEngine`, and `AnlandTextInput`. It creates the ANW only after
  the Activity is ready and destroys/recreates it on a root-size change.
- `AnlandOutput` / `AnlandEglLayer`: one output, one primary layer. The layer
  imports the ANW DMA-BUFs lazily by low handle index and renders the scene
  into the current slot.
- `wayland/anland_wayland.*`: root `xdg_toplevel`, `awl_activity`,
  `awl_feature`, `awl_anw`, the root `awl_dmabuf` table, `awl_audio`,
  `awl_camera`, and `zwp_text_input_v3`. Handle decoding is
  O(1): `instance = (handle >> 8) & 0xffff`, `index = handle & 0xff`.
- `anland_audio.*`: persistent PipeWire `anland-speaker` (`Audio/Sink`) and
  `anland-mic` (`Audio/Source`) nodes bridged to `awl_audio_protocol_v1`
  `SOCK_STREAM` PCM sockets on demand (skip with `ANLAND_DISABLE_AUDIO=1`).
- `anland_camera.*`: dynamic PipeWire `anland-camera-<id>` (`Video/Source`)
  nodes bridged to `awl_camera_protcol_v1` sealed SHM `poll_frame` capture
  on demand (skip with `ANLAND_DISABLE_CAMERA=1`).
- `anland_text_input.*`: bridges host `zwp_text_input_v3` events to KWin's
  focused Wayland/Xwayland clients and mirrors KWin text-input enable/cursor
  rectangle state back to Android.
- `AnlandInputDevice`: `wl_seat` v5 pointer/keyboard/touch translated to KWin
  input events; absolute motion is mapped into the output's logical space.

### Session flow

1. Connect to `ANLAND_SOCKET`/`WAYLAND_DISPLAY` and present the root
   `xdg_toplevel` with a small shm start buffer.
2. On Activity ready: start `awl:nested-compsitor-services`, disable the
   daemon AWL EGL renderer, create the ANW and start `pop`ing slots. The ANW
   Surface is above the (now disabled) root EGL Surface.
3. `getvar` `awl:hdr:enable`, `awl:hdr:hdrw` and `awl:hdr:hdrg` from the root
   feature object and select the consumer format/HDR mode. The values come from
   a settings plugin registered under `awl:hdr`.
4. On root refresh/size changes update the output mode; a size change retires
   the ANW (after the current lease is returned) and creates a new one.
5. On Activity left or ANW ended: stop rendering, cancel the outstanding
   lease, release imported buffers and wait for the next ready.

Fences follow the legacy division of labour: the daemon's ANW producer waits
for the BufferQueue acquire fence after dequeue and sends `popped`; KWin only
creates a render fence with `EGLNativeFence` and submits it through
`queue_fenced`. KWin never performs an acquire wait.

Damage is per consumer slot: a freshly imported handle is marked
`Region::infinite()`, every frame's `damagedDeviceRegion` is added to every
slot's accumulator, and only the rendered slot is cleared. A new target
wakes the compositor through `scheduleBufferCatchUp()` only when that slot
still owes damage, matching the legacy target-ready path.

### Build and run

Build inside the container (Debian/Ubuntu, KWin 6.6 source tree):

```sh
KWIN_SOURCE_TREE=~/kwin-src/kwin-6.6.7 \
  kde/ubuntu2604_v6/build.sh
```

The script enables `deb-src`, applies `kwin.patch`, overlays
`kde/anland_backend/src/backends/anland`, and builds/installs the `kwin`
package. `ANLAND_SKIP_IMPLICIT_SYNC_WAIT=1` opts into the composited EGL fast
path; it is not required for correctness.

Start a session in the container with the daemon runtime mounted:

```sh
droidspaces -n Ubuntu -u Gold run -- \
  env HOME=/home/Gold XDG_RUNTIME_DIR=/run/user/1000 \
  /home/Gold/anland-kde-startup.sh
```

`startup.sh` points `WAYLAND_DISPLAY` at the `/run/anland/wayland-0` bind
mount, selects the anland backend with `ANLAND_SOCKET`, and execs
`dbus-run-session startplasma-wayland`. KWin manages its own Xwayland; do not
run the `anlandx` mini-wm session in the same Activity.

### Current scope & verification

Design contract for audio, camera and text input: [MEDIA_IME_INTEGRATION.md](MEDIA_IME_INTEGRATION.md).

Verified on host:
- `anland_wayland.cpp`, `anland_audio.cpp`, `anland_camera.cpp`, `anland_text_input.cpp`,
  and `anland_backend.cpp` compile cleanly with `-Wall -Wextra -Werror` against
  KWin 6.8.3 / Qt6 / KF6 / PipeWire 1.6 / Wayland headers.
- `kde/anland_backend/tests/run_media_ime_test.sh`: passes unit tests (device/spec
  selection, sealed SHM memfd), end-to-end mock-server tests for `awl_audio_protocol_v1`,
  `awl_camera_protcol_v1`, and `zwp_text_input_v3`, and PipeWire `AudioEngine` /
  `CameraEngine` lifecycle + EOF disconnect tests.

On-device verification status:
- Verified on Android 16 + Ubuntu 26.04 arm64 container (`kwin 6.6.7` rebuilt via
  `kde/ubuntu2604_v6/build.sh`): KDE Plasma desktop in `AwlWindowActivity`
  (`3392x2400`), PipeWire `Anland remote speaker` (`Audio/Sink`), `Anland remote
  microphone` (`Audio/Source`), and enumerated `Anland Back Camera (0)` /
  `Anland Front Camera (1)` (`Video/Source`) nodes registered live in WirePlumber.
- Previously verified: full-screen pointer mapping, ANW resize/recreate, the
  acquire/render fence split, and the `awl:hdr:*` key plumbing.
