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
- Mutual exclusion: photo during recording returns 409; a second shutter press while capturing is ignored. Pre-record standby also holds the encoder (HAL `isRecording` true) but does not count as "recording": a photo pauses the buffer and resumes it afterwards without losing buffered footage.
- **Photo timeout fallback**: this HAL has a quirk — the first shot after a force-stop can hang until the 20s timeout. On the first failure (timeout / callback error / empty file) `capturePhoto()` force-rebuilds the session (`bindIdleInternal(force=true)`) and retries **exactly once**; only a second failure surfaces an error, so the user never stares at a dead shutter.
- **Pre-record**: settings toggle "预录" (default off) plus a 5/10/15/30s buffer length. While on and idle, short rolling segments are recorded (segment = max(2, length/2), keep the newest two `PREC_*.mp4`, hidden from the album). Pressing record freezes and promotes the buffer; on stop, `Mp4Concat` (MediaExtractor + MediaMuxer, same-encoder sample copy with per-clip timestamp rebasing) losslessly prepends it to the main clip — the result contains the N seconds before the shutter. The buffer runs on its own `rcam-prerec` thread (separate from `rcam-worker` used by loop/interval, otherwise the two would deadlock waiting on each other); loop/interval/manual recording park it first and resume standby afterwards via `resumePrerecAfter`. The toggle applies instantly: off stops the buffer and deletes PREC files. **The cover indicator is a small icon above the battery** (`GlyphView.Kind.PREREC`: a counter-clockwise arrow around a record dot — "the seconds before the shutter are kept"), always visible, amber (ACCENT) when on and gray-violet `#7E7391` when off, matching the top-bar lamps' color language; **tapping the icon toggles the feature** without opening settings. The color follows the persisted switch, not the momentary buffer state, so it does not blink gray whenever a shot or clip temporarily parks the buffer; the 3s ticker picks up changes made from the web console. Icon and battery form one left-hand vertical column, aligned to the mode strip by the battery's centerline (`batteryColumn.translationY` replaces `batteryRow.translationY`). Every measure is relative to the radius — the fixed-dp stroke used by `arcWithHead` would smear a 13px icon. **Threading constraint**: the toggle callback must run on `Dispatchers.IO`; calling `updateSettings` on the main thread deadlocks (`startPrerec` awaits the camera thread via `onCamera`, whose `onMain` awaits the main thread), showing up as "the setting is written but the buffer never starts and the lamp never recolors". The local Preview stays live (only the remote MJPEG pauses, `previewLive=false`, because the HAL refuses ImageAnalysis next to VideoCapture). `status.state` follows the user-visible recording state, so standby reports `idle`, not `recording`.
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

The preview screen carries three status lamps top-left (service / remote / web) with an IP:port line beneath; BLE detail lives on the settings page.

- **Remote (BLE)**: after every connect, disconnect and command, `BleControlServer` counts sessions that completed `AUTH OK` and writes `NodeState.remoteCount`. A connection that never authenticates does not count — it cannot control anything anyway.
- **Web page**: `WebPresence` stamps the time on every `/ui` or `/api/v1/status` request; a stamp within 12 seconds means "present". The page already polls every 2 seconds, so closing the tab or losing the network turns it grey within 12 seconds.
- Lamp style: self-drawn `GlyphView` power / bluetooth / globe icons at 40px. Service running = green `#34D07A`, remote connected = blue `#5AB0FF`, web present = amber (ACCENT); inactive = grey-violet `#7E7391`. The IP:port line below is 22px white at 80%.
- `/api/v1/status` returns `remoteCount`, which is how the web header shows "remote connected".

### 2.6 Shutter feedback, including remote shots

When a remote pressed the shutter, nothing moved on the camera screen, so anyone standing next to it could not tell whether the shot happened. A very small broadcast fixes it:

- `CameraNodeBackend.capturePhoto()` increments `NodeState.photoTick` on entry; the on-device button, HTTP and BLE all pass through it.
- The preview screen polls the counter every 120ms (simpler than a Flow collection, with no lifecycle edge cases) and on change plays: a white overlay at 0.55 alpha fading out over 400ms, the shutter key springing from 0.88× back to 1×, and the caption reading "已拍照" for 1.2 seconds.
- The white layer covers the viewfinder only, never the top status or bottom controls, so the whole screen does not blink.

### 2.7 On-device UI (iPhone-style, 2x scale)

- Full-bleed preview with self-drawn `GlyphView` icons (shutter, record, stop, flip, torch, remote, gear): no bitmap assets, crisp at any density.
- Landscape layout (682×422 cover panel, density 160 so 1dp≈1px):
  - **Top bar**: three status lamps on the left (power = service, bluetooth = remote, globe = web console), colored when live (green / blue / amber) and gray otherwise; **the lamps wear the same 72px glass circles with 33px glyphs as the right-hand keys, and the whole row is top-aligned** (user: "make the three icons the same size as the two buttons"). A single `IP:port` line beneath them (shows "starting… / service off" when not running, "recording / saving…" while capturing). **The whole lamp area is tappable and opens the info/QR page** (the old gear key was dropped — opening that page was its only job). Torch / tune as two 72px round keys pushed to the right edge (75% of the old 96px; 60% felt too small on-device).
  - **Bottom band** (one centered group): the 延时/视频/照片 (timelapse/video/photo) mode strip at **75% of its previous size** (60×30dp cells, 10sp labels) + a 12dp gap + the unified shutter (36dp button, same height as the strip, 30dp glyph; photo = white ring, video = red with white square, timelapse = red with dot), **caption above the button** ("停止"/stop while recording); the whole group is horizontally centered at the bottom edge. The strip keeps its glass capsule background and amber selection slider, swipeable left/right (160ms decelerate animation). The album thumbnail stack floats **mid-left, vertically centered**.
  - **Right corridor**: 0.6x / 1x zoom pills stacked vertically (**2x dropped per user request** — digital zoom past 1x only crops pixels). The label box is a 28dp square so "0.6x" stays on one line and the pill background stays circular.
  - **Battery readout**: cell icon + percent pinned bottom-left, **white** (user disliked green; red only ≤10% as a warning, gray when unavailable), 3s refresh, centerline aligned to the mode strip via measured anchors, row hugging the left edge clear of the strip group. Read straight from the system BatteryManager so it shows even before the service starts. The cell holds **four discrete segments** (the continuous bar was hard to read at this size; changed per user request); lit segments = ceil(level × 4). **While charging, the empty segments light up one by one in a looping wave** (450ms per segment, resets after a full sweep — the classic "filling up" animation; no bolt symbol anymore). Unplugging stops the wave and shows only the actual charge. Charging detection uses `EXTRA_PLUGGED != 0` from the sticky `ACTION_BATTERY_CHANGED` broadcast — on this vivo ROM `BatteryManager.isCharging` always returns false and `EXTRA_STATUS` stays stuck at CHARGING after unplugging, so neither is trustworthy; only `EXTRA_PLUGGED` tracks the real power-source flags.
  - **Status badges**: the REC timer has a fixed 36dp height (same as the circles, same top line) and is **horizontally centered in the actual gap between the lamps' right edge and the torch key's left edge** (both anchors measured after layout, then translationX; recomputed when the torch key hides) — not panel-center, which overlapped the lamps. Interval counter / loop segments keep their own left-aligned row below the top bar, single line ellipsized, tap to stop; interval and loop are mutually exclusive and share the slot.
  - **No auto time-lapse on boot**: `intervalSec` is a settings value (always >0) and no longer auto-starts shooting on launch/resume; it only resumes if the user left it running (`ui.intervalOn` flag), so an unattended converted unit never starts shooting by itself.
- **Uniform 2x scale funnel**: `UiToken.SCALE = 2f`; every chrome dimension is authored at the original design value and multiplied through `UiToken.dp()/sp()`. All text uses `COMPLEX_UNIT_PX` — the cover panel has `font_scale=1.88`, so SP would be polluted by the system font scale a second time. Icon stroke widths, focus ring and spirit level scale with it; the composition grid is content, not chrome, and stays unscaled.
- **In-view notices replace Toast**: `Toast.makeText` creates its own window outside the view tree, so it never inherits `root.rotation = 180f` and appeared upside down against the rotated UI. Notices are now a self-drawn TextView inside the root (near-solid dark fill, hairline stroke, rounded corners, 2x type, 2.2s auto fade-out), upright like everything else. "开始录像" / "录像已保存" / "已保存 IMG_…" verified upright on-device via screenshots.
- **Tuning sheet**: opened by the tune key; 9 option rows (quality / fps / stabilization / white balance / grid / level / interval / loop segment / loop budget). At 2x the content is ~1078px tall vs the 422px panel, so it lives in a fixed 660×390 `ScrollView` viewport with the background on the ScrollView so it covers the whole viewport. The 5 white-balance chips overflow the row width, so that row alone scrolls horizontally (`HorizontalScrollView` + fixed 88px chip cells). The sheet's `elevation` sits above all chrome so it behaves as a proper modal over the top bar and shutter band.
- **Info/QR page is now a modal card**: the old full-screen info page had broken touch mapping on the cover display ("返回相机"/back-to-camera untappable, BACK killed the activity and left the panel black). It is now a centered card like the tuning sheet (660×390 viewport over a translucent black backdrop); tapping the backdrop or "返回相机" closes it, the viewfinder keeps running underneath, and no BACK handling is needed. **The two QR codes sit side by side**: left "scan to bind the mini program" (`rcam://pair?...`), right "scan to join the hotspot" (`WIFI:T:WPA;S:...;P:...;;`, joinable directly by the iOS camera app; hidden while the hotspot is off), 240px each. The PIN is still used for QR and BLE auth, never shown as large text.

### 2.8 Lens self-selection on a folded, cover-only unit

When a foldable has its inner screen removed and the cover panel is the only display, the logical main camera may no longer see anything. On this unit CameraX reports `camera 0`: it opens and even streams frames, but every frame is black and the system log shows `ERROR_CAMERA_DEVICE`; vivo also pops "unfold the phone to use the camera" (shown by `com.vivo.daemonService/.cameraaction.server.CameraActionService`, now disabled on the system side - see section 10 of `大屏幕套件/vivo-XFlip-Root与SuperXflip修复记录.md`). `camera 1` is the one that actually delivers a picture.

The fallback is three layers deep and hard-codes no model:

1. Mean luma is sampled from analysis frames (one Y byte every 257), and a lens still below 6 after 1.2 s of binding counts as "black".
2. A black lens triggers a hop to the next one, at most one full round per session, so it never ping-pongs.
3. As soon as a lens delivers a real picture, its index is stored in the `rcam` preference `goodLens` and reused on the next start, skipping the 1.2 s black window.

The label reads "lens 2/2 · back #1", showing both the position and the camera id; pressing the lens button still overrides the automatic choice.

### 2.9 Cover-panel UI engineering traps (measured during the 2x round)

1. **LinearLayout WRAP_CONTENT nesting trap**: a weight=1 / width=0 child inside a WRAP_CONTENT parent gets re-measured against "leftover space", collapsing chip rows into one-character-wide vertical strips. Fix: give key columns an **explicit pixel width** (top-bar status column 320px), add `maxLines=1 + ellipsize=END` to chips, tighten padding/margins. 682px top-bar budget: 20 left + 320 status + 3×96 keys + 2×8 gaps + 16 right = 640 ≤ 682.
2. **Z-order trap**: the tuning sheet viewport covers nearly the whole panel but is added to the layer **before** the top bar / shutter band, so the later chrome draws over it — first and last rows hidden, looking like "clipping / translucency". Fix: raise the sheet's `elevation` above all chrome and below notices. During debugging this was briefly misdiagnosed as a ScrollView scroll-restore issue; `scrollY` was in fact always 0.
3. **ScrollView position restore**: after rebuilding children, ScrollView restores its old scroll offset during layout, overriding any `scrollTo(0,0)` issued before layout. Now `isSaveEnabled=false` plus manual `sheetScrollY` management (reset on open, preserved across chip picks).
4. **vivo ROM swallows app logs**: `Log.i` is completely invisible in logcat. Debugging uses a file trace instead (`getExternalFilesDir(null)/ui_trace.txt`; `uiTrace()` stays in the code).
5. **Two coordinate systems on the cover panel**: `uiautomator dump` bounds are raw coordinates and can be fed straight to `input -d 1 tap`; `screencap` needs the physical display ID (`4630946993847360387`; `-d 1` fails with Status -2), and screenshots must be rotated 180° (PIL) to read upright. **Vertical direction is inverted**: scrolling the sheet down means `swipe` from small y to large y. A swipe starting inside a chip/row container gets swallowed by the child, and short swipes register as taps; the reliable lane is the blank column at the sheet's right edge.
6. **Verification timing**: notices only show for 2.2s and each adb command round-trips 1–2s, so "tap in one command, screencap in the next" always misses the window. Chain them in **one shell**: `input tap; sleep 1; screencap`.
7. **The cover-display instance gets killed by the system**: after a chip pick triggers a rebuild, the display-1 MainActivity is occasionally reclaimed (cover panel goes black, only d0 remains in topResumedActivity). Recover with `am start --display 1 -n com.vivo.camera2pd/com.lzzyha.rcam.ui.MainActivity`. ROM behavior, not an app crash.
8. **Inner-display duplicate resurrects on removal — truce strategy**: every cover launch makes the vivo ROM force-create a duplicate MainActivity on the inner display (display 0, `type=undefined`, rootTaskId under home), and any removal (`finish()`, `moveTaskToBack()`, `am stack remove`) instantly resurrects a fresh-taskId copy; fighting it with hops made the two copies ping-pong forever (87 hops in one trace). Final strategy: the inner copy **parks itself inert** in `onStart` once it sees it is not on the smallest physical display (`innerParked=true` + `moveTaskToBack` + decorView INVISIBLE) — never hops, never touches the service, preview, sensors or notices; the cover copy is the only real UI. Arbitration runs in `onStart`/`onResume`/the 3s watchdog (in `onCreate` the window is not attached and `display` always reads 0, so hopping from there self-loops). Display selection excludes virtual displays via `flags and FLAG_PRIVATE == 0` and picks the smallest physical panel (`Display.getType()` is a hidden API and does not compile).
9. **Boot straight to the cover**: after `BootReceiver` starts the service it calls `launchCoverUi()`, using `ActivityOptions.launchDisplayId` to put MainActivity on the smallest physical display (SYSTEM_ALERT_WINDOW doubles as the background-activity exemption), so a reboot or package update lands on the viewfinder instead of a black cover. Verified on-device with a `MY_PACKAGE_REPLACED` broadcast: logcat `cover UI launched on display 1`.

## 3. Web console (root `/`, `/ui` kept for compatibility)

- One page, no framework, no build step, assembled as a string by `WebUiPage`. The camera side should not need a Node toolchain, and it must work offline.
- Entry: **the root path `/` serves the console directly** (user: the link should work without `/ui`); `/ui` is kept for old bookmarks/QR codes and returns the identical page.
- Login: no pairing code any more. When serving the page, the camera substitutes `__RCAM_TOKEN__` with its current token, so the browser is authenticated on load and the address bar is cleaned. Old `?c=<pin>` / `?t=<token>` links still work. The trade-off: anyone on the same LAN who can open that address can control the camera — part of the "trusted network" assumption.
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
| GET | `/` or `/ui` | built-in web console (`?c=` / `?t=` supported; root is the primary entry, `/ui` kept for compatibility) |

Everything except `/`, `/ui`, `/pair` and `/pairing` requires a bearer token (or `?t=`).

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

1. **First shot after a force-stop can time out.** If the process is killed abruptly, the camera HAL occasionally ends up half-dead: `takePicture` never calls back and the request fails after 20 seconds with "photo capture timed out". Now mitigated: the first failure force-rebuilds the session and retries exactly once (see §2.2); a second failure still surfaces the error.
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
