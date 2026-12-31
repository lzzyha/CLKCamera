# Remote Action Camera — Design

> Background and goals: [REQUIREMENTS.en.md](REQUIREMENTS.en.md). Byte-level protocol: [PROTOCOL.md](PROTOCOL.md). This document explains *why it is built this way*.

## 1. Shape of the system

```
                    ┌──────────────────────────────┐
   web /ui  ───────▶│                              │
   iOS app (HTTP)──▶│   X: Android camera          │
   Mini Program ───▶│   HTTP 8765 + BLE GATT       │──▶ CameraX ──▶ photo / video
      (BLE)         │   foreground service         │──▶ MediaStore (album "CLK相机")
                    └──────────────────────────────┘
```

The camera is the only stateful party. Every remote just sends requests and reads results, and none of them keeps a private copy of camera state — so a shutter pressed on any screen behaves identically.

Inside the app, layers are split by "can this run on a laptop":

```
core/     pure JVM: HTTP server, router, auth, JSON, Range, API, built-in web page  ← unit-tested
ble/      BLE GATT peripheral + line-based text protocol (Mini Program channel)
node/     CameraX control, media repository, hotspot, mDNS, shared state
service/  foreground service wiring the above together
ui/       on-device screens (preview + settings)
```

`core` never touches Android APIs, so the whole HTTP surface can be exercised on a plain JVM over real sockets. The payoff is direct: protocol changes do not need a device regression pass.

## 2. Camera side (X)

### 2.1 Service and lifecycle

- `CameraServerService` is a foreground service owning exactly one `CameraNodeBackend` (camera + album + HTTP + hotspot + BLE).
- The app starts the service by itself from `onStart`/`onResume`; there is no start button any more.
- `BootReceiver` handles `BOOT_COMPLETED`, `USER_UNLOCKED` and `MY_PACKAGE_REPLACED`, retrying at 0s, 2.5s and 6s via `goAsync` — right after boot the camera and notification channel are often not ready.
- Shutting the service down used to ANR, because `onDestroy` closed HTTP, camera, hotspot and BLE synchronously. Now it nulls the references, calls `stopForeground` and `super.onDestroy()` first, then tears everything down on an `rcam-teardown` thread.
- The foreground service declares only `camera`, not `microphone`. Recording audio is off by default and requested on demand, so boot auto-start is never rejected for a missing microphone permission.

### 2.2 Camera and capture

- Preview: `ImageAnalysis` frames → JPEG → `multipart/x-mixed-replace` at `/api/v1/preview.mjpg`, 10 fps, 960 wide by default.
- Photo: `ImageCapture` in `MINIMIZE_LATENCY` mode, written to app-private external storage (no storage permission). On success `GalleryPublisher` inserts a MediaStore row immediately, so the shot appears in the system gallery without waiting for a media scan.
- Video: `VideoCapture` + `Recorder`; the recorder runs on its own `rcam-video` thread while preview stays bound. Stopping no longer rebuilds the pipeline: time from stop to ready dropped from 6.3–8.1s to 225–400ms.
- Mutual exclusion: photo during recording returns 409; a second shutter press while capturing is ignored.
- Orientation: `OrientationMath` converts the physical device orientation into `targetRotation`, re-read right before the shot, so landscape shots are not saved sideways.
- Cover-panel orientation: the folded vivo X Flip cover screen (display 1) is a 682×422 landscape panel. SuperXflip's rotate-watch flips `wm user-rotation -d 1` between lock 3 (portrait) and lock 0 (landscape) from the foreground app's requestedOrientation; CLKCamera declares `screenOrientation="landscape"`, so the cover panel switches to lock 0 (682×422, display rotation 0) while it is in front. CameraX's `PreviewView` then computes its transform from rotation 0, so the portrait-era fix in `applyCoverPreviewRotation()` (swapped layout + -90°, only active when the secondary display reports rotation 270) resets itself to MATCH_PARENT / 0°. The lock-0 natural landscape is 180° away from how the folded phone is held, so `buildLayout()` rotates the whole root by 180° (`root.rotation = 180f`), turning text, buttons and preview together. The cover panel runs at density 160 (1dp=1px), pinned by the KernelSU `density160` module. The accelerometer-driven `targetRotation` for photo/video capture is unchanged.
Zoom floor: clamped to 1x (`MIN_USABLE_ZOOM = 1.0f`), chips are 1x/3x/5x. **The ultra-wide itself is fine** — the stock vivo camera (`com.android.camera`, hosted on the cover panel by SuperXflip's `FullCameraHost`) shows a real, visibly wider 0.6x picture; third-party clients get all-black frames from the same sensor. Exhaustive raw-Camera2 checks on logical camera "1": avgY ~107 at 1x and a constant 0 at 0.6x — mid-session switch, 0.6 written into session parameters, the vendor tag `vivo.control.zoom_ratio` alone, vendor tag plus `CONTROL_ZOOM_RATIO`, adding a 4096x3072 JPEG stream with `USE_SCENE_MODE` / `vivo.control.streamsUsage`, and even cloning all 119 applicable keys of the stock camera's request. Same logical id, same stream sizes, same request content — only the client identity differs, so the vivo camera stack appears to gate the ultra-wide per client. `persist.camera.privapp.list` already contains `com.lzzyha.rcam` and restarting the provider does not help. `setVendorZoom()` (Camera2CameraControl writing `vivo.control.zoom_ratio`) is kept in the code for the day that restriction is lifted; the `skipIfDark` hop and its zoom guard stay.

### 2.3 Album

- `MediaRepository` keeps metadata newest-first and caches thumbnails separately.
- Deletion removes both copies: the private file first, then the MediaStore row via `GalleryPublisher.remove` (matched by file name). Deleting only the former leaves broken tiles in the system gallery.
- Bulk download is `GET /api/v1/media.zip?ids=`, streamed as it is built rather than assembled in memory.
- The web UI (and every HTTP client) sees the **whole device gallery**, not just what this app shot: `GalleryRepository` queries MediaStore's `external/file` for `media_type in (image, video)`, newest first. Photos taken before this app existed, screenshots, downloads and other family photos all show up together.
- Entries are distinguished by id prefix: `ms_<MediaStore id>` is a system gallery item, anything else is a private app album item. Thumbnails come from `loadThumbnail` and are cached in app-private storage; originals are streamed through `ContentResolver.openInputStream` with Range skip, so videos play while downloading.
- Deletion is limited to rows the app owns (`OWNER_PACKAGE_NAME`). Other media returns 409 `read_only` with a hint to delete on the phone — a remote page should not be able to wipe someone else's photos.
- Permission: Android 13+ needs `READ_MEDIA_IMAGES` / `READ_MEDIA_VIDEO`, requested once when the app comes to the foreground. Without it `/status` reports `galleryAvailable:false`, the web page shows a hint bar, and the album falls back to private items only.
- Implementation trap: Android 11+ MediaProvider rejects `LIMIT/OFFSET` inside `sortOrder`. Appending it made the whole query throw, the exception was swallowed by `runCatching`, and the list came back empty. The query now sorts normally, skips `offset` while walking the cursor, and takes the total from `cursor.count`.

### 2.4 Auth

- A 6-digit PIN is generated at start-up and embedded in the QR code as `rcam://pair?...&c=<pin>`.
- `POST /api/v1/pair` exchanges the PIN for a long-lived token. Remotes send `Authorization: Bearer ...`; the web page can log in with `?t=` or `?c=`.
- Wrong PINs are rate-limited (three strikes then cooldown); tokens can be rotated (`/api/v1/auth/rotate`); the web page calls `history.replaceState` after login so credentials do not linger in the address bar.
- Plain HTTP, no TLS. A deliberate trade-off for a LAN appliance: no certificates or trust chain, at the cost of trusting the network.

### 2.5 State and "who is in control"

The preview screen carries three lines top-left: service status + address, two status chips, and (on the settings page) BLE state.

- **Remote (BLE)**: after every connect, disconnect and command, `BleControlServer` counts sessions that completed `AUTH OK` and writes `NodeState.remoteCount`. A connection that never authenticates does not count — it cannot control anything anyway.
- **Web page**: `WebPresence` stamps the time on every `/ui` or `/api/v1/status` request; a stamp within 12 seconds means "present". The page already polls every 2 seconds, so closing the tab or losing the network turns it grey within 12 seconds.
- Chip style: translucent black (`#73000000`), 1dp light stroke, 7dp radius, `遥控器：● 已连接`. Green dot `#34D07A` when connected, grey-violet `#7E7391` when not. The background exists because bare text dissolves into a bright scene.
- `/api/v1/status` returns `remoteCount`, which is how the web header shows "remote connected".

### 2.6 Shutter feedback, including remote shots

When a remote pressed the shutter, nothing moved on the camera screen, so anyone standing next to it could not tell whether the shot happened. A very small broadcast fixes it:

- `CameraNodeBackend.capturePhoto()` increments `NodeState.photoTick` on entry; the on-device button, HTTP and BLE all pass through it.
- The preview screen polls the counter every 120ms (simpler than a Flow collection, with no lifecycle edge cases) and on change plays: a white overlay at 0.55 alpha fading out over 400ms, the shutter key springing from 0.88× back to 1×, and the caption reading "已拍照" for 1.2 seconds.
- The white layer covers the viewfinder only, never the top status or bottom controls, so the whole screen does not blink.

### 2.7 On-device UI

- Full-bleed preview with self-drawn `GlyphView` icons (shutter, record, stop, flip, torch, remote, gear): no bitmap assets, crisp at any density.
- Landscape layout (682×422): a vertical column on the right edge holds the 88dp shutter (top) and the 88dp record key (below); top-left has the status line, remote/web chips, torch and settings; bottom-left has the zoom chips (1x/3x/5x, generated from the camera's usable zoom range; the 0.6x ultra-wide is black on this unit and is no longer offered), the album thumbnail (three stacked "sheets") and the lens switch.
- Gear at top right opens settings. The two old "start/stop service" buttons are replaced by system `Switch` rows (whole row tappable); the three action buttons are 48dp rounded with ripples, matching Android touch conventions.
- Two QR codes remain: "join camera Wi-Fi" (`WIFI:T:WPA;S:...;P:...;;`, which the iOS camera app can join directly) and "bind with WeChat" (`rcam://pair?...`). The PIN is still generated and still used for QR and BLE auth, but is no longer shown as large text — scanning covers the typing case.

### 2.8 Lens self-selection on a folded, cover-only unit

When a foldable has its inner screen removed and the cover panel is the only display, the logical main camera may no longer see anything. On this unit CameraX reports `camera 0`: it opens and even streams frames, but every frame is black and the system log shows `ERROR_CAMERA_DEVICE`; vivo also pops "unfold the phone to use the camera" (shown by `com.vivo.daemonService/.cameraaction.server.CameraActionService`, now disabled on the system side - see section 10 of `大屏幕套件/vivo-XFlip-Root与SuperXflip修复记录.md`). `camera 1` is the one that actually delivers a picture.

The fallback is three layers deep and hard-codes no model:

1. Mean luma is sampled from analysis frames (one Y byte every 257), and a lens still below 6 after 1.2 s of binding counts as "black".
2. A black lens triggers a hop to the next one, at most one full round per session, so it never ping-pongs.
3. As soon as a lens delivers a real picture, its index is stored in the `rcam` preference `goodLens` and reused on the next start, skipping the 1.2 s black window.

The label reads "lens 2/2 · back #1", showing both the position and the camera id; pressing the lens button still overrides the automatic choice.

## 3. Web console (`/ui`)

- One page, no framework, no build step, assembled as a string by `WebUiPage`. The camera side should not need a Node toolchain, and it must work offline.
- Login: no pairing code any more. When serving `/ui`, the camera substitutes `__RCAM_TOKEN__` with its current token, so the browser is authenticated on load and the address bar is cleaned. Old `?c=<pin>` / `?t=<token>` links still work. The trade-off: anyone on the same LAN who can open that address can control the camera — part of the "trusted network" assumption.
- Album: grid plus "Select", chosen items outlined in magenta with a check ring, and a bar with "Cancel / Download (n) / Delete (n)". Download is one zip; delete uses `DELETE`.
- Viewer: swipe left/right for previous/next (horizontal travel >45px and clearly larger than vertical, so vertical scrolling still works; video pages are exempt), header shows "file name + n of total", desktop supports ← → Esc, reaching the loaded end fetches the next page and preloads one image on each side.
- Status: `/status` every 2 seconds; the chip in the header reflects whether the BLE remote is attached — this is how the web page knows the Mini Program is still online.

## 4. Mini Program

### 4.1 Why BLE plus image components

In a released Mini Program, `wx.request` may only reach registered HTTPS domains, so `http://192.168.x.x:8765` simply cannot be called. `<image>`, `wx.previewImage`, `<video>` are not subject to that restriction. Hence the split:

- **BLE**: discovery, connect, auth, shutter, record start/stop, status, album metadata, delete.
- **Image/video components**: point straight at the camera's HTTP service, built from the IP/port delivered over BLE and authenticated with `?t=<token>`.
- **Live view**: the Mini Program cannot play MJPEG; "copy web address" opens `/ui` in a browser instead.

### 4.2 Device list and pairing

- Local `rcam.devices` array of `{id, name, host, port, token, lastUsed}`. Legacy single-device keys `rcam.token` / `rcam.device` migrate on first launch, so existing users need not re-bind.
- Binding only via `wx.scanCode` on `rcam://pair?...`; there is no numeric entry.
- The list sorts by `lastUsed`; `mergeDevices()` deduplicates by device id, fixing the earlier "bind twice, two rows" bug.
- Row actions: `解绑` left, `连接` far right. Connect is the frequent action and belongs under the thumb; destructive actions stay inboard.

### 4.3 Connection state and auto-reconnect

- A badge next to battery: `已连接 -62dBm` / `信号弱` / `重连中…` / `已断开`, RSSI refreshed every 6 seconds.
- `onShow` sends `STATUS` as a liveness probe; no `ST` within 4.5 seconds means the link is dead. `onHide` marks it explicitly, so returning always re-handshakes.
- Reconnect ladder 1s → 2.5s → 5s → 8s → 12s, and "connected" is restored only on `AUTH OK`. Buttons stay disabled while reconnecting, so nobody taps into a dead link.
- An explicit disconnect or unbind sets `manualClose` and stops auto-reconnect.
- Session line: `本次连接 · 拍照 N 张 · 录像 M 段`, incremented on `OK PHOTO` / `OK RECSTOP` and reset on connect or re-bind.

### 4.4 UI trade-offs

- The album card and thumbnails are gone: loading large LAN images inside the Mini Program is slow and worse than the web page.
- A status line above the four capture buttons states photo vs. recording instead of relying on button colour.

## 5. iOS app (Y)

- SwiftUI, iOS 16+, project generated by XcodeGen (no `.xcodeproj` in the repo, to avoid binary churn).
- Discovery: Bonjour `_rcam._tcp`, QR scan, manual IP. When the QR carries hotspot credentials, `NEHotspotConfiguration` is used to join (falls back to a manual prompt when the capability is unavailable).
- Preview: a hand-written `multipart/x-mixed-replace` parser decoding frame by frame.
- Album: grid, paging, long-press delete, save to Photos, video downloaded before playback.
- Status: builds on the GitHub Actions macOS runner (Xcode 16.4, 0 errors); has not run on a device yet, and signing/team must be configured in Xcode once.

## 6. HTTP surface

| Method | Path | Purpose |
| --- | --- | --- |
| GET | `/api/v1/info` | device info, capabilities, version |
| POST | `/api/v1/pair` | exchange PIN for a token |
| GET | `/api/v1/pairing` | current PIN and QR payload |
| POST | `/api/v1/pairing/refresh` | rotate the PIN |
| POST | `/api/v1/auth/rotate` | rotate the token |
| GET | `/api/v1/status` | state, battery, free space, `remoteCount` |
| GET | `/api/v1/preview.mjpg` | MJPEG live stream |
| GET | `/api/v1/preview.jpg` | single frame |
| POST | `/api/v1/photo` | capture, 201 with the new item |
| POST | `/api/v1/record/start` / `stop` | recording control |
| GET | `/api/v1/media?offset&limit` | paged album |
| GET | `/api/v1/media/:id` | one item's metadata |
| GET | `/api/v1/media/:id/thumb` / `file` | thumbnail / original (Range supported) |
| GET | `/api/v1/media.zip?ids=` | streamed bulk download |
| DELETE | `/api/v1/media/:id` | delete, including the gallery copy |
| GET/PUT | `/api/v1/settings` | capture settings |
| GET/POST | `/api/v1/hotspot`, `/hotspot/start`, `/hotspot/stop` | hotspot state and control |
| GET | `/ui` | built-in web console (`?c=` / `?t=` supported) |

Everything except `/ui`, `/pair` and `/pairing` requires a bearer token (or `?t=`).

## 7. BLE text protocol (summary)

Service `7A1C0001-5B6E-4D2A-9F10-2C8A1B3D4E5F`, CMD `…0002…`, EVT `…0003…`, newline-delimited:

```
HELLO <json>            → device information
AUTH <pin|token>        → AUTH OK <token> / AUTH BAD <-1|n> / AUTH WAIT
STATUS                  → ST <json>
PHOTO                   → OK PHOTO
REC START / REC STOP    → OK RECSTART / OK RECSTOP
MEDIA / DEL …           → album metadata and deletion
ERR <code>              → error
```

Field-level detail is in [PROTOCOL.md](PROTOCOL.md) section 6.

## 8. Testing

- **28 JVM unit tests**: BleProtocol 7, ApiRoutes 16, OrientationMath 5, over real sockets or pure functions, no device needed.
- **Device**: Lenovo TB322FC (Android 16, 1904×3040). Verified cold start with live preview, web login, photo/video, delete propagation, remote shutter feedback, thumbnail opening the system gallery, and no ANR when stopping the service.
- **Web**: headless Edge driven over CDP for login, multi-select, swipe, unpair scenarios, with screenshots kept.
- **Mini Program**: preview builds via the WeChat devtools CLI, then a real device for BLE connect, reconnect and counters.
- **iOS**: CI compile only; no on-device run yet.

## 9. Known issues

1. **First shot after a force-stop can time out.** If the process is killed abruptly, the camera HAL occasionally ends up half-dead: `takePicture` never calls back and the request fails after 20 seconds with "photo capture timed out". Restarting the app recovers. A "rebuild the camera session after a timeout" fallback is planned.
2. No preview while recording (device limitation).
3. Background survival depends on the OEM ROM; for long sessions keep it charging and disable battery optimisation.
4. Plain HTTP, and the web console logs in on open: trusted networks only.
5. The hotspot password cannot be customised (system API, no root).
6. Package `com.lzzyha.rcam` still differs from the display name "CLK相机" — historical.

## 10. Repositories

- `CLKCamera` — camera app (this repo), including the web console.
- `CLKCameraMiniapp` — WeChat Mini Program.
- `RmtCameraY` — iOS remote.

```
CLKCamera/
├── app/src/main/java/com/lzzyha/rcam/{core,ble,node,service,ui}
├── app/src/test/            protocol and pure-logic tests
├── docs/PROTOCOL.md         HTTP and BLE protocol
├── docs/需求说明.md / REQUIREMENTS.en.md
└── docs/设计说明.md / DESIGN.en.md
```
