# Remote Action Camera — Design

> Requirements background and the **hard UI requirements**: [REQUIREMENTS.en.md](REQUIREMENTS.en.md) §5. Byte-level protocol: [PROTOCOL.md](PROTOCOL.md).
> Device specifics / redeployment / disproven approaches: [交接.md](交接.md) (Chinese). This document explains *why it is built this way*.
>
> Baseline: `main @ f0447c2`, verified line by line against the code and the real unit on 2027-01-01.

## 1. Shape of the system

```
                    ┌──────────────────────────────┐
   web / (or /ui)──▶│                              │
   iOS app (HTTP)──▶│   X: converted vivo X Flip   │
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
service/  foreground service wiring the above together, owns the lifecycle
ui/       cover-screen UI (viewfinder + tuning sheet + info card)
```

`core` never touches Android APIs, so the whole HTTP surface can be exercised on a plain JVM over real sockets. Everything above `node` is the part that "needs a camera, Bluetooth and a hotspot". The payoff is direct: protocol changes do not need a device regression pass.

## 2. Camera side (X)

### 2.1 Service and lifecycle

- `CameraServerService` is a foreground service owning exactly one `CameraNodeBackend` (camera + album + HTTP + hotspot + BLE).
- The app starts the service by itself: `MainActivity.onStart/onResume` checks the state and launches it; there is no start button any more.
- `BootReceiver` handles `BOOT_COMPLETED` / `LOCKED_BOOT_COMPLETED` / `USER_UNLOCKED` / `MY_PACKAGE_REPLACED`, retrying at 0s, 2.5s and 6s via `goAsync` — right after boot the camera and notification channel are often not ready. During `LOCKED_BOOT_COMPLETED` the user has not unlocked yet, so camera and storage are unavailable; it skips and waits for the unlock broadcast.
- **After the service starts, `launchCoverUi()`** uses `ActivityOptions.launchDisplayId` to put MainActivity directly on the smallest physical display (the cover panel), so a reboot or package update no longer leaves the cover black waiting for a manual tap. `SYSTEM_ALERT_WINDOW` doubles as the background-activity-start exemption.
- Shutting the service down used to ANR, because `onDestroy` closed HTTP, camera, hotspot and BLE synchronously — any one of them blocking dragged the main thread down. Now it nulls the references, calls `stopForeground` and `super.onDestroy()` first, then tears everything down on an `rcam-teardown` thread.
- The foreground service declares only `camera`, not `microphone`. Recording audio is off by default and requested on demand, so boot auto-start is never rejected for a missing microphone permission.

### 2.2 ★ Thread model and the deadlock rule (the trap that bites hardest)

This is the project's **single most important engineering constraint**. Violate it and the UI "freezes".

The full executor set (all single-thread daemons):

| Thread name | Responsibility |
| --- | --- |
| `rcam-camera` | every CameraX session operation (bind, capture, record start/stop, apply settings) |
| `rcam-video` | `VideoCapture.Recorder` callbacks |
| `rcam-analysis` | `ImageAnalysis` frames (JPEG encode + black-frame detection) |
| `rcam-worker` | node-layer jobs: time-lapse, loop recording |
| `rcam-gallery` | `GalleryPublisher` MediaStore inserts |
| `rcam-http-accept` / `rcam-http-client` | HTTP accept loop / per-connection handling |
| `rcam-hotspot-ip` | hotspot IP polling |
| `rcam-teardown` | async teardown on service destroy |
| `rcam-ui` | UI trace file writes |

Two cross-thread wait primitives:

- `onCamera { }`: submits the block to `rcam-camera` and **blocks the caller until the result** (45s timeout).
- `onMain { }`: posts the block to the main thread and **blocks the caller until the result** (30s timeout). CameraX's `bindToLifecycle` must run on the main thread.

That creates a fixed chain: `applySettings → onCamera → bindIdleInternal → onMain`.

> **★ The rule: any call that reaches `onCamera` must NEVER be issued from the main thread.**
> The main thread waits on `rcam-camera`, and `rcam-camera` waits on the main thread → mutual wait →
> after 5 seconds the ROM raises an input-dispatch ANR. To the user the UI looks "frozen".

Hit once in practice (fixed in `f0447c2`): a tuning-sheet chip's `onClick` called `service.updateSettings()` directly.
The ANR trace is the smoking gun:

```
main         TimedWaiting  FutureTask.get       CameraController.kt:1068  (onCamera)
rcam-camera  TimedWaiting  CountDownLatch.await CameraController.kt:1092  (onMain)
```

**The uniform fix**: every UI callback goes through

```kotlin
lifecycleScope.launch {
    withContext(Dispatchers.IO) { /* blocking service call */ }
    /* back on the main thread to update views */
}
```

Shutter, record, thumbnails, album opening and tuning chips all follow this pattern.
The controller additionally offers `rebindAsync()` (fire-and-forget, submitted to `rcam-camera` to wait on itself) for UI-side rebinds that do not need the result.

**One more rule**: the analyzer and the camera thread **must stay separate**. If an analysis callback waits on the camera thread again, that is a self-deadlock.

### 2.3 Camera and capture

- Preview: `ImageAnalysis` frames → JPEG → `multipart/x-mixed-replace` at `/api/v1/preview.mjpg`, 10 fps / 960 wide by default (tunable 1–30 fps / 480–1920 wide).
- Photo: `ImageCapture` in `MINIMIZE_LATENCY` mode, written to app-private external storage (no storage permission). On success `GalleryPublisher` inserts a MediaStore row immediately, so the shot appears in the system gallery without waiting for a media scan.
- **Photo size ceiling 4032×3024** (`ULTRAWIDE_MAX_*`). The logical camera also offers 4096×3072, but that is main-sensor exclusive; a 4096-wide JPEG stream cannot be fed by the ultra-wide at zoom<1x, so the still stream is capped at what the ultra-wide can deliver.
- **Photos carry no GPS Exif**: location writing is not implemented. `ACCESS_FINE_LOCATION` is declared with `maxSdkVersion=32`, only for Wi-Fi/hotspot capabilities on Android 12 and below; Android 13+ uses `NEARBY_WIFI_DEVICES` (`neverForLocation`).
- Video: `VideoCapture` + `Recorder`; the recorder runs on its own `rcam-video` thread while preview stays bound. Stopping no longer rebuilds the pipeline: time from stop to ready dropped from 6.3–8.1s to 225–400ms.
- Mutual exclusion: photo during recording returns 409; starting time-lapse while a loop runs returns 409; starting a second recording returns 409; starting a loop with `loopSec<=0` returns 400 `loop_off`.
- **Photo timeout fallback**: this HAL has a quirk — the first shot after a force-stop can hang until the 20s timeout (`latch.await(20s)`). On the first `IllegalStateException`, `capturePhoto()` deletes the target file, force-rebuilds the session (`bindIdleInternal(force=true)`) and retries **exactly once**; only a second failure surfaces an error.
- Orientation: `OrientationMath` converts the physical device orientation into `targetRotation` (`captureTargetRotation()`: landscape → 2, upright portrait → 3, upside-down landscape → 0, upside-down portrait → 1; the front lens is `mirror()`ed first), re-read right before the shot, so landscape shots are not saved sideways. The UI's 180° rotation does not affect it. **Mirroring is per lens (final, 2027-01-02 evening)**: on the V2256A logical camera id 0 (main lens pinned by the 4K policy) streams mirrored frames, id 1 (the 0.6x everyday lens) does not. `NodeState.lensMirrored` fans out to three consumers: preview (lens 0 `scaleY = -1`, lens 1 untouched), stills `unmirrorPhoto(target, mirrored)` (lens 0: display-space `postScale(-1, 1)` after the EXIF rotation; lens 1: extra `postRotate(180)` for the 180° sensor-mount difference), and MJPEG (lens 1: plain `rotationDegrees`, no flip; lens 0: `+180` plus flip). Both lenses verified on device: stills, screen preview and web frame all show the bottle label reading correctly. **UI glyphs rotate in place with the pose**: `contentRotationFor(rotation)` yields the clockwise content angle (ROT_270→0, ROT_0→90, ROT_180→270, ROT_90→180), driven by `NodeState.deviceRotation/deviceReliable` (pushed from `DeviceOrientation.onChanged`, the same source as the stills) into `MainActivity.applyUiOrientation()`; only readable content turns — no button, slider or hit area moves or rescales (see §2.11).

### 2.4 ★ Zoom and the 0.6x ultra-wide (settled; the journey is in 交接 §8/§9)

- **The only chips are 0.6x / 1x, and both are always rendered** (user decision, 2027-01-02 evening: photo mode must always show 0.6x and 1x). `refreshZoomChips()` reads the HAL's `minZoomRatio` for sub-1x availability: when available 0.6x is clickable, when not it is **grayed out** (alpha 0.35, not clickable) instead of hidden — the old hide-the-whole-stack logic is gone. **2x was dropped per user request** — digital zoom past 1x only crops pixels. The old documents' `MIN_USABLE_ZOOM=1.0f` + 1x/3x/5x no longer exist.
- **The root cause of black 0.6x frames is package-name gating, not request construction.** Same device, same minute, same code, same zoom=0.6:

  | applicationId | single-frame avgY | U/V | verdict |
  | --- | --- | --- | --- |
  | `com.lzzyha.rcam` | **0.0** | constant 128 | HAL actively paints black |
  | `com.vivo.camera2pd` | ≈97–133 | real colour variation | normal picture |

  Both runs have **identical** `activePhysicalId`, `cropRegion` and other metadata — so every earlier inference along the lines of "metadata looks fine, must be a stream-configuration problem" was a red herring. The black frame is painted by the HAL *after* the image is produced.
- **The shipping identity is therefore `com.vivo.camera2pd`** (the `spoofpd` flavor: HAL appType=17 whitelist entry, not preinstalled on this unit). Both `defaultConfig.applicationId` and `isDefault` point at it; the `plain`/`spoofeng` variants are disabled by default (`androidComponents.beforeVariants`) so the aggregate tasks `assembleDebug`/`installDebug` never install the black-frame plain package alongside. A/B comparison requires an explicit `-PclkAbFlavors=true`.
- **Do not retry any of these**: `persist.camera.privapp.list`, priv-app deployment, the `SYSTEM_CAMERA` permission, cloning all 119 request keys of the stock camera, the vendor tag `vivo.control.zoom_ratio` alone or combined, writing 0.6 into session parameters, adding a 4096×3072 JPEG stream + `USE_SCENE_MODE` — all measured ineffective (23 items in 交接 §9). `setVendorZoom()` and the SAT probes stay in the code for diagnostics only; all 404 in release.
- **4K policy (user-approved; mode-gated since 2027-01-02 evening)**: the 4K pin **only applies in video mode** (`wantsUhdPin() = wantsUhd() && captureKind=="video"`). Photo/time-lapse never pin — the time-lapse loop takes periodic stills (`CameraNodeBackend.startInterval` → `capturePhoto()`), it never touches the video encoder, so 0.6x works fully in time-lapse. While pinned, `applyUhdLensPolicy()` switches to the UHD-capable lens (cam0), clamps zoom to ≥1x, **grays out the 0.6x pill** (no longer hides it) and shows the notice "4K recording uses the main camera (from 1x); 0.6x unavailable". Switching back to FHD/HD, or to photo/time-lapse mode, restores the pre-pin lens and its 0.6x. The UI's `captureMode` reaches the controller via `syncCaptureKind()` → `CameraServerService.setCaptureKind()` → `CameraController.setCaptureKind()`; `startRecording()` (a recording initiated from the web UI) forces kind = video and pins first, so web recordings stay true 4K. **`goodLens` is never written while `uhdPinned`**. **Restore bug (fixed 2027-01-02 evening)**: `goodLens` can end up as 0 (the main lens); unpinning via `savedLensIndex()` then stayed on the main lens (zoomMin = 1, both zoom pills hidden). Now `preUhdLensIndex` is recorded before the pin and restored first on unpin. The device had been left on 4K, which is why the zoom chips were missing; quality is back on FHD, `goodLens` reset, `zoomMin = 0.6` and 0.6x switching verified.
- **60fps is unobtainable**: both logical cameras' standard `aeAvailableTargetFpsRanges` top out at 30; 60fps goes through vivo's private EIS channel. A fixed `[60,60]` request breaks stream negotiation and silently downgrades FHD to HD, so the code uses the **flexible range `[30, videoFps]`**. The option stays, with an honest downgrade + notice.
- **Remote preview necessarily freezes while recording**: with Preview+Analysis+Video in any combination the analyzed frame count stays 0, and three streams abort the recording. Rolled back to the stable Preview+Video; `StatusInfo.previewLive=false` makes the web page show "recording · preview paused" and drops polling to 2.5s. **Honest labelling beats faking a live feed.**

### 2.5 Lens self-selection (folded, converted unit)

When a foldable has its inner screen removed and the cover panel is the only display, the logical main camera may no longer see anything. On this unit `camera 0` opens and even streams frames, but every frame is black and the system log shows `ERROR_CAMERA_DEVICE`; vivo also pops "unfold the phone to use the camera" (shown by `com.vivo.daemonService/.cameraaction.server.CameraActionService`, now disabled on the system side). `camera 1` is the one that actually delivers a picture.

Three fallback layers, hard-coding no model:

1. **Default lens**: with no `goodLens` memory, `savedLensIndex()` picks the **last back-facing camera** (logical id 1 on this unit). The old default of index 0 would open the permanently-black one first whenever prefs were empty after an identity switch.
2. **Black-frame hop**: analysis frames sample one Y byte every 257 for mean luma; a lens still below `DARK_LEVEL=6` after 1.2s of binding counts as black and hops to the next one, at most "lens count" hops per round.
   **No-hop exceptions**: `uhdPinned` (deliberately chosen for 4K), `currentZoom() < 0.95` (black at 0.6x is a zoom problem, not a dead lens), the 2s settle window after a zoom change (brief black while the ultra-wide hands back to the main sensor), and **in photo mode, a next lens without sub-1x** (hopping to the main lens would take 0.6x away and pollute the memory — added 2027-01-02 evening).
3. **Memory**: as soon as a lens delivers a real picture its index is stored in the `rcam` preference `goodLens` and reused on the next start, skipping the 1.2s black window. **In photo mode only sub-1x-capable lenses are remembered** (added 2027-01-02 evening) — a polluted `goodLens=0` used to make every cold start open the main lens, which is why 0.6x "kept disappearing".
4. **Everyday-lens policy `applyEverydayLensPolicy()`** (added 2027-01-02 evening): at bind/start/quality-change/mode-switch, if in photo mode the session lens has `zoomMin ≥ 0.95` while another back lens supports sub-1x (read via `Camera2CameraInfo` + `CONTROL_ZOOM_RATIO_RANGE`), it switches automatically with the notice "已切回支持 0.6x 的镜头". It doubles as the **self-heal** for `goodLens` pollution: even with the memory still stuck at 0, a cold start is pulled back to the ultra-wide, and once it delivers frames `goodLens` flips back to 1 (verified on device that evening: `goodLens` 0→1, zoomMin 0.6, both pills clickable).

> **Two SharedPreferences files — do not mix them up**: `rcam_a.xml` holds settings/auth/UI toggles (`Prefs.kt`); `rcam.xml` holds only `goodLens` (opened by `CameraController` itself).

### 2.6 Node-layer jobs: time-lapse and loop recording

Both run on `rcam-worker`; **UI / web / BLE share the same job**, and the screens only start/stop it and render its state.

- **Time-lapse**: `startInterval(sec)` clamps the period to 2–3600s; each round sleeps and skips the shot if a recording is in progress. The badge shows the shot count, tapping stops it, and leaving timelapse mode stops it automatically.
  **No auto-shooting on boot**: `intervalSec` is just a settings value (always >0); it only resumes if the user left it running (`ui.intervalOn` flag), so an unattended unit never starts shooting by itself.
- **Loop recording**: fixed-length segments (`loopSec`, 0=off) + a capacity budget (`loopMaxMb`, default 2048).
  - Segments `sleep(200ms)` at a time instead of one long sleep, so `cancel(true)` can interrupt promptly.
  - `enforceLoopQuota()` evicts `LOOP_*.mp4` oldest-first and **always keeps the newest segment**.
  - Loop segments are **not published to MediaStore** — a file created and evicted every 1–5 minutes would flood the system album.
  - **★ The interrupt-flag trap**: after `cancel(true)` sets the interrupt flag, `latch.await` inside `stopRecording` returns immediately and produces a half-finished MP4. The `finally` block must **clear the flag with `Thread.interrupted()` first**, then finalize the rolling segment.
- Time-lapse and loop are mutually exclusive and share one badge slot.

### 2.7 Album

- `MediaRepository` keeps metadata newest-first and caches thumbnails separately. File-name prefixes separate purposes: `IMG_` (photo), `VID_` (regular recording), `LOOP_` (loop segment — quota cleanup only touches this prefix).
- Deletion removes both copies: the private file first, then the MediaStore row via `GalleryPublisher.remove` (matched by file name). Deleting only the former leaves broken tiles in the system gallery.
- Bulk download is `GET /api/v1/media.zip?ids=`, streamed as it is built rather than assembled in memory.
- The web UI (and every HTTP client) sees the **whole device gallery**: `GalleryRepository` queries MediaStore's `external/file` for `media_type in (image, video)`, newest first by modification time. Pre-existing photos, screenshots and downloaded images all show up together.
- Entries are distinguished by id prefix: `ms_<MediaStore id>` is a system gallery item, anything else is a private app album item. Thumbnails come from `loadThumbnail(400×400)` and are cached; originals are streamed through `ContentResolver.openInputStream` with Range skip, so videos play while downloading.
- Deletion is limited to rows the app owns (`OWNER_PACKAGE_NAME`). Media inserted by other apps returns 409 `read_only`.
- Permission: Android 13+ needs `READ_MEDIA_IMAGES` / `READ_MEDIA_VIDEO`, requested once when the app comes to the foreground. Without it `/status` reports `galleryAvailable:false`, the web page shows a hint bar, and the album falls back to private items only.
- **Implementation trap**: Android 11+ MediaProvider rejects `LIMIT/OFFSET` inside `sortOrder`. Appending it made the whole query throw, the exception was swallowed by `runCatching`, and the list came back empty. The query now sorts normally, skips `offset` while walking the cursor, and takes the total from `cursor.count`. Paging defaults to `limit=60` (clamped 1–200).
- **In-app gallery `GalleryPanel` (2027-01-02, replaces the system-gallery hop)**: a full-screen overlay inside `MainActivity.root` (above `infoLayer`, below notices) inheriting `root.rotation=180f`, so coordinates and type follow the same 2x design scale; `registerForActivityResult` is registered at construction time (`onCreate → buildLayout()`).
  - Data: `CameraServerService.listMedia()` reuses `backend.listMedia` (whole MediaStore gallery; falls back to the private album when the permission is off), fetched 200 per page up to `MAX_ITEMS=2000`, `DATE_MODIFIED DESC`. `mediaUri()` builds a MediaStore content uri for `ms_` ids and a FileProvider uri otherwise; `deleteMedia()` forwards to the backend.
  - Grid: 3 columns of big square cells (`(panel width − 2×14 − 2×8)/3` ≈ 212px), `ScrollView` + row container built lazily for visible rows (`ensureVisibleRows()` on scroll/layout, `ensureRows()` only fills up to the target row, trailing cells padded to keep left alignment); thumbnails decode `mediaThumbOf`'s 400px cache file on a 3-thread pool into a 12MB `LruCache`, checking `image.tag == id` before applying on the main thread.
  - Viewer: photos via `ImageDecoder` (API 28+, honours EXIF orientation; target ≤1364×844 to save memory; `BitmapFactory` + `inSampleSize` fallback below 28); videos loop in a `VideoView`; top bar shows 返回 + `i / n · filename` + 删除; swipe switches when |dx| > 56px and exceeds |dy| × 1.5 (local coordinates are the user's view). Viewer 删除 (added 2027-01-02 evening): two-step confirm (删除 → 确认删除, reverts after 3 s); on confirm the shown item goes through the same four-step recycle-bin flow as the batch (`trashPrepare → deleteForTrash → trashCommit/abort`), the neighbour sliding into that slot is displayed in place (deleting the last item closes the viewer via `removeEntries`), a refusal reports 无法删除这一项, and while `viewerDeleting` is set back/swipe are ignored and the pill reads 删除中….
  - Selection and delete (delete now goes to the recycle bin, 2027-01-02): 选择 or long-press enters; selected = amber ✓ circle + amber ring, unselected = translucent black circle with a white outline; 全选/取消全选; delete is two-step (auto-reverts after 3 s). Four-step data flow: `service.trashPrepare(entry)` copies the bytes into `filesDir/trash/t<ms>_<n>.<ext>.part` (`TrashRepository.prepare` records name/size/duration/original MediaStore `RELATIVE_PATH`/whether a private capture copy exists as `privateName`); `service.deleteForTrash(entry)` removes the original (own `ms_` rows go through `backend.deleteMedia`: MediaStore row + private copy; private ids via `MediaRepository.delete` + `GalleryPublisher.remove`; foreign MediaStore rows via `GalleryRepository.delete` when `MANAGE_MEDIA` is granted); on success `service.trashCommit` renames the `.part` file and writes `trash/index.json`, otherwise `service.trashAbort` drops the copy and counts it as failed, and the batch ends with 有 n 项无法删除. **No `MediaStore.createDeleteRequest` consent dialog any more** (2027-01-02 evening: that dialog cannot be tapped on the cover panel; removed from the delete flow entirely). **Batch latch + live progress (2027-01-02 evening)**: a `deleting` flag ignores 删除/全选/取消/返回 while the batch runs; the title shows 正在移入回收站 k/n and the delete pill reads 删除中…; select mode is left automatically when done. Measured: select-all 144 items / 1 GB finishes in ~24 s with no duplicate entries. On first load `TrashRepository` sweeps files not referenced by the index (`.part`/orphans).
  - Recycle bin (`TrashRepository` + `GalleryPanel.trashRoot`): overlay above the grid/viewer (last layer inside `root`), header 回收站 · n 项 + 恢复全部 / 清空/确认清空 (3 s auto-revert) / 返回; lazily built 3-column cells reusing `cellPx/rowStep`, tapping a cell opens the full-screen preview (viewer slice reused: top bar 关闭 + i/n · name + 恢复 (amber, no confirm)), swipe walks the bin and restoring auto-advances to the next slide; a bare tap NEVER restores directly (2027-01-02 evening); thumbnails built on demand by `TrashRepository.thumb()` (sampled `decodeFile` for photos, `MediaMetadataRetriever` first frame for videos), cached as `trash/.thumbs/<id>.jpg` and in the `LruCache` under key `t:<id>`. Restore is `CameraNodeBackend.restoreTrash()`: `privateName != null` (our captures, videos included) writes the private file back under its original name (`MediaRepository.restoreTarget`) and calls `GalleryPublisher.publish` to recreate the gallery copy; foreign rows are re-inserted into MediaStore at the recorded `relativePath` + name via `GalleryPublisher.publishInto` (falling back to `Pictures/CLK相机/`). 恢复全部 loops over every item and reloads the bin list afterwards (failures stay); 清空 calls `TrashRepository.clear()` to wipe index and payloads. If `trashDirty` is set, leaving the bin calls `refresh()` on the grid.
  - Back chain: `galleryPanel.handleBack()` sits first in `installBackGuard()` — viewer → recycle bin → exit select mode → close gallery → only then tuning/info/EV/swallow.
  - Traps: reset `scroll.scrollTo(0,0)` on every fresh open (otherwise the previous scroll position is kept and looks like "the gallery did not refresh"); only mid-session rebuilds after a delete keep `scrollY`. `open()` also dismisses tuning/info/EV so only one overlay sits over the preview at a time. Three recycle-bin traps: ① `MANAGE_MEDIA` must be declared in the manifest and then granted with `pm grant`; `cmd appops set … allow` is silently ignored on this ROM; ② the system delete-consent dialog does appear on the cover display (upside down) but cannot be operated — `mCurrentFocus=null`, taps and back are swallowed and only `am force-stop com.android.providers.media.module` clears it — so it is **no longer used at all** (it was a fallback once and popped 5 times over a select-all delete); ③ `TrashRepository.clear()` deletes the `.thumbs` directory too, so `thumb()` has to `mkdirs()` it; ④ batch delete once had no progress and no re-entry guard: ~50 s of an unchanged screen, impatient repeated taps launched several coroutines that `trashPrepare`d the same batch (141 items became 196 bin entries, 55 duplicate names) — fixed by the `deleting` latch, live progress and removing the consent fallback.

### 2.8 Auth

- A 6-digit PIN is generated at start-up and embedded in the QR code as `rcam://pair?...&c=<pin>`.
- `POST /api/v1/pair` exchanges the PIN for a long-lived token. Remotes store it and send `Authorization: Bearer ...`; `?t=` / `?c=` also work.
- Wrong PINs are rate-limited (three strikes then cooldown); tokens can be rotated (`/api/v1/auth/rotate`); the web page calls `history.replaceState` after login so credentials do not linger in the address bar.
- Plain HTTP, no TLS. A deliberate trade-off for a LAN appliance: no certificates or trust chain, at the cost of trusting the network.

### 2.9 State and "who is in control"

Three status lamps top-left on the cover screen (service / remote / web) + an `IP:port` line beneath; BLE detail lives in the info card.

- **Remote (BLE)**: after every connect, disconnect and command, `BleControlServer` counts sessions that completed `AUTH OK` and writes `NodeState.remoteCount`. A connection that never sends `AUTH` does not count.
- **Web page**: `WebPresence` stamps the time on every `/`, `/ui` or `/api/v1/status` request; a stamp within **12 seconds** means "present". The page polls every 2 seconds anyway, so closing the tab turns the lamp grey within 12 seconds.
- Lamp colours: service running green `#34D07A`, remote connected blue `#5AB0FF`, web present amber (ACCENT `#FFC857`); inactive is uniformly grey-violet `#7E7391`.
- **IP selection**: prefer the IPv4 from `activeNetwork`'s `LinkProperties` rather than enumerating interfaces. After switching from hotspot back to station, vivo leaves a stale hotspot IP on `wlan2` and enumeration picks the wrong one (it once displayed `192.168.78.98`). The address is republished when the default network changes.
- `/api/v1/status` returns `remoteCount`, which is how the web header shows the remote's connection state.
- **`state` determination**: `NodeState.recording.value && controller.isRecording`, and `recordingStartedAt` must be >0 — so a stale timestamp cannot compute an hours-long fake `recordingMs`.

### 2.10 Shutter feedback, including remote shots

When a remote pressed the shutter, nothing moved on the camera screen, so anyone standing next to it could not tell whether the shot happened. A very small broadcast fixes it:

- `CameraNodeBackend.capturePhoto()` increments `NodeState.photoTick` on entry; the on-device button, HTTP and BLE all pass through it.
- The preview screen polls the counter every **120ms** and on change plays: a white overlay at alpha 0.55 fading out over 400ms; the shutter key springing from 0.88× over 240ms with `OvershootInterpolator(2.5)`. **Save feedback moved above the shutter (2027-01-02 evening)**: no black 已保存 toast and no 1.2 s 已拍照 caption any more; photos and video show 保存中 above the shutter when finalizing takes >0.3 s, then 已保存 for 2 s before the mode caption returns; a failed photo shows 保存失败; loop recording opts out. The `shutterCaption` overrides the mode caption (停止/开始) and is cleared as soon as recording or looping starts.
- The white layer covers the viewfinder only, never the top status or bottom controls, so the whole screen does not blink.

### 2.11 Cover-screen UI implementation (maps to requirements §5)

The layout requirements themselves live in REQUIREMENTS.en.md §5; this section records only implementation notes and where the sizes come from.

- **Uniform 2x scale funnel**: `UiToken.SCALE = 2f`; every chrome dimension is authored at the original design value and multiplied through `UiToken.dp()/sp()`. All text uses `COMPLEX_UNIT_PX` — the cover panel has `font_scale=1.88`, so SP would be polluted by the system font scale a second time. Icon stroke widths, focus ring and spirit level scale with it; the composition grid is a content aid and stays unscaled.
- **Key sizes (design dp → actual px)**: status lamps and torch/tune keys 36 → 72, glyphs 16.5 → 33; mode-strip cells 60×30 → 120×60, labels 10sp → 20px; shutter button 36 → 72 (same height as the strip's 30+2×3), glyph 30 → 60; shutter-to-strip gap 12 → 24; zoom pill hit area 32 → 64, label box 28 → 56; album thumbnail stack 44 → 88 (outer frame 56×52); battery icon 24×13 → 48×26; tuning/info viewport 330×195 → 660×390; QR codes 120 → 240.
- **REC badge dynamic centering**: after layout, `positionRecBadge()` measures `lampRow.right` and `torchButton.left` via `offsetDescendantRectToMyCoords`, takes the midpoint and applies `translationX`; two `addOnLayoutChangeListener`s recompute when the torch key hides or changes width. The fixed 36dp height matches the round keys, so it is vertically centered too.
- **Battery centerline alignment**: `alignBattery()` measures the `centerY()` difference between `modeStrip` and `batteryRow` the same way and translates the whole row. Not a hard-coded margin.
- **Battery drawing**: `GlyphView.Kind.BATTERY`, four discrete segments, lit count = ceil(level×4); while `charging=true` the empty segments light up one by one in a loop (450ms per segment). White `#F2FFFFFF`, red `#E53935` at ≤10%, grey `#7E7391` when unavailable. 3s refresh, read straight from `BatteryManager`, shown even before the service starts.
  **Charging detection trusts only `EXTRA_PLUGGED != 0` from the sticky `ACTION_BATTERY_CHANGED`**: on this ROM `isCharging` always returns false and `EXTRA_STATUS` stays stuck at CHARGING after unplugging.
- **In-view notices replace Toast**: `Toast.makeText` creates its own window and never inherits `root.rotation = 180f`, so it appeared upside down against the rotated UI. Notices are now a self-drawn TextView inside the root (near-solid dark fill, hairline stroke, rounded corners, 2x type, **2.2s** auto fade-out).
- **Tuning sheet**: 9 `optionRow`s. At 2x the content exceeds the 422px panel height, so it lives in a fixed 660×390 `ScrollView` viewport with the background on the ScrollView so it covers the whole viewport. The 5 white-balance chips overflow the row width, so that row alone gets a `HorizontalScrollView` + fixed 44dp chip cells. The sheet's `elevation` sits above all chrome.
  **Modal rework (2027-01-01, `5da2b6d`)**: the ScrollView is wrapped in a full-screen `settingsBackdrop` (FrameLayout, `0xB3000000` dim, `isClickable=true` so taps never fall through to the viewfinder's focus handler); tapping any dim area outside the card closes it. `rebuildSettingsSheet()` starts with a header row: the "调校" title plus a **"back to camera" pill at the top-right** (same pattern as the info card). **Visibility is owned solely by the backdrop; the ScrollView itself must stay VISIBLE** — a GONE view never measures (0×0), so the sheet "opens" completely blank (see §2.12 item 10).
  **A chip's `onClick` must put `onPick` on `Dispatchers.IO`** (see the §2.2 rule), then rebuild back on the main thread.
- **Back-gesture guard `installBackGuard()` (kiosk: the camera IS home, never exit)**: `onBackPressedDispatcher.addCallback` with an always-enabled `OnBackPressedCallback` consumes back in layers — in-app gallery (viewer → select mode → close) → tuning sheet → info card → EV panel → otherwise swallow; it **never finishes the activity** (previously one edge swipe let system back kill the activity and the cover went black). The parked inner-screen copy is the exception: it sets `isEnabled=false` and forwards to the default behaviour. Also, inside `decorView.post` once real dimensions exist, `systemGestureExclusionRects` (API 29+) reserves `dp(24)=48px` on each side edge for the app, reducing accidental system-back triggers.
- **Info/QR card**: the same centered modal as the tuning sheet (660×390 viewport + translucent black backdrop); tapping the backdrop or "back to camera" closes it and the viewfinder keeps running underneath; BACK closes it too via the layered guard above. The two QR codes sit side by side, 240px each.
- **Pose-aware glyph rotation (2027-01-02 evening)**: the cover panel is locked landscape but the device may be held landscape or portrait. `applyUiOrientation(rotation, reliable)` only sets `View.rotation` on readable content (0/90/180/270° clockwise); **layout position, size and touch targets never change**, and `reliable=false` (flat on a desk) keeps the last pose. Rotated views: `serviceIcon/remoteIcon/webIcon`, the three mode labels, `torchGlyph`, `tuneGlyph` (Android-style settings gear replacing the old 调校 text), zoom pill labels, `batteryIcon/batteryText`, `shutterLabel` (`ipView`, REC / interval / loop badges, tuning sheet and gallery are not rotated). **`ipView` stays horizontal** (too long to turn), with one exception added 2027-01-02 evening: at the flipped-landscape pose (content 180°) it turns 180° too, position and tap target unchanged; it still lives on the full-screen `layer` at `leftMargin=dp(10), topMargin=dp(46)` (the same slot it had in the top bar, with a 15dp spacer left behind so the bar height and scrim are unchanged) and keeps its tap target. **Battery clipping fix**: `batteryRow` is only 13dp tall, so in portrait the rotated icon (24dp tall) / percent (~22dp) lost its top and bottom to clipping → `batteryRow`, the root `layer`, `bottomPanel` and `shutterColumn` are ALL unclipped (`clipChildren=false; clipToPadding=false`; any single clipping ancestor cuts them); they stay centred on the original centreline and the overflow remains on-screen. The shutter caption benefits from the same chain. Mode cells became "fixed clickable 60×30 cell → inner wrap_content label": the cell, glass capsule and amber slider keep their geometry and animation; only the label turns. `uiTrace` logs `ui orient: device=N -> glyphs X°`; all four poses were screenshotted on device with the `settings put global clk_ui_orient 0..3` hook (ROT constants, NOT degrees; applies within 3 s, delete to release) — kept permanently as a regression tool; delete it after testing.
- **Self-drawn icons**: `GlyphView.Kind` = SHUTTER / RECORD / STOP / FLIP / FLASH / REMOTE / GEAR / POWER / BT / WEB / BATTERY — no bitmap assets. (GEAR / REMOTE / FLIP remain in the enum but are no longer used by any on-screen control.) `Kind.FLASH` adds a four-state corner mark from `GlyphView.flashMode`: OFF struck-through outline, TORCH three rays, ON four-point burst, AUTO "A".
- **Polling cadence**: 3s (battery + info-page refresh + cover-display arbitration watchdog), 1.5s (grid/level, covering external changes from web/BLE), 500ms (zoom pill highlight + REC timer), 120ms (shutter tick).

### 2.12 Cover-screen UI engineering traps (measured)

1. **LinearLayout WRAP_CONTENT nesting trap**: a weight=1 / width=0 child inside a WRAP_CONTENT parent gets re-measured against "leftover space", collapsing chip rows into one-character-wide vertical strips. Fix: explicit sizes for key columns, `maxLines=1 + ellipsize=END` on chips, tightened padding/margins. The top-bar status column uses `weight=1` to push the two keys to the far right instead of a hard-coded 320px.
2. **Z-order trap**: the tuning sheet viewport covers nearly the whole panel but is added to the layer **before** the top bar / shutter band, so the later chrome draws over it — first and last rows hidden, looking like "clipping / translucency". Fix: raise the sheet's `elevation` above chrome and below notices. During debugging this was briefly misdiagnosed as a ScrollView scroll-restore issue; `scrollY` was in fact always 0.
3. **ScrollView position restore**: after rebuilding children, ScrollView restores its old scroll offset during layout, overriding any `scrollTo(0,0)` issued before layout. Now `isSaveEnabled=false` plus manual `sheetScrollY` management (reset on open, preserved across chip picks, set again inside a `post`).
4. **vivo ROM swallows app logs**: `Log.i` is completely invisible in logcat. Debugging uses a file trace instead (`getExternalFilesDir(null)/ui_trace.txt`; `uiTrace()` stays in the code).
5. **★ Cover-panel coordinate systems (final verdict)**: `uiautomator dump` bounds centers **can be tapped directly** with `input -d 1 tap` (proven via uiTrace). The earlier "left-right mirrored, needs conversion" claim was a misdiagnosis — actually a blank-sheet bug plus the EV panel's 3.5s overlay. The visual difference comes only from `root.rotation=180f`: the raw screencap buffer needs PIL rotate 180 to match the user's view, while dump and input share the logical coordinate space.
   Screenshots must use the physical uniqueId: `screencap -d 4630946993847360387 -p` (`-d 1` returns status −2); after PIL `rotate(180)` the file must be written to disk before viewing. **If a tap misses, add uiTrace before retrying coordinates.** Details in 交接 §7.1.
6. **Verification timing**: notices only show for 2.2s and each adb command round-trips 1–2s, so "tap in one command, screencap in the next" always misses the window. Chain them in **one shell**: `input tap; sleep 1; screencap`.
7. **Mode-switch verification cannot rely on the dump alone**: video/photo modes have no text labels, so the dump cannot show the selection difference — a screenshot of the shutter face / selection colour is mandatory. This once caused several rounds of misdiagnosing "swipe broken".
8. **The cover-display instance gets killed by the system**: after a chip pick triggers a rebuild, the display-1 MainActivity is occasionally reclaimed. Recover with `am start --display 1 -n com.vivo.camera2pd/com.lzzyha.rcam.ui.MainActivity`. ROM behavior, not an app crash.
9. **★ Inner-display duplicate resurrects on removal — truce strategy**: every cover launch makes the ROM force-create a duplicate MainActivity on the inner display (display 0), and any removal (`finish()`, `moveTaskToBack()`, `am stack remove`) instantly resurrects a fresh-taskId copy; fighting it with hops made the two copies ping-pong forever (87 hops in one trace) — what the user saw was a "freeze".
   Final strategy: the inner copy **parks itself inert in `onStart`** once it sees it is not on the smallest physical display (`innerParked=true` + `moveTaskToBack(true)` + decorView INVISIBLE) — never hops, never touches the service, preview, sensors or notices.
   **Arbitration timing**: must run in `onStart`/`onResume`/the 3s watchdog — in `onCreate` the window is not attached and `display` always reads 0, so hopping from there self-loops.
   **Hidden-API avoidance**: `Display.getType()`/`TYPE_INTERNAL` are not in the SDK; virtual displays (`vivo_rms_screen`) are excluded via `flags and FLAG_PRIVATE == 0`, then the smallest physical panel is picked by `mode.physicalWidth * physicalHeight`.
10. **★ A GONE view never measures — the visibility-ownership trap**: after wrapping the ScrollView in the new backdrop, if the ScrollView itself still has `visibility=GONE` it never participates in measurement (`width/height=0`); the backdrop renders fine but the content is entirely blank, which looks exactly like "the tap missed". Trace proof: `sheet opened backdrop=682x422 scroll=0x0 vis=8` → after removing the ScrollView's GONE, `scroll=660x390 vis=0`. **Rule: a wrapper's visibility is managed only by its outermost layer; inner views stay VISIBLE.** This bug once triggered a misdiagnosis of a "mirrored" coordinate system and 40+ rounds of blind coordinate guessing (stopped by the user); adding uiTrace found the real cause in 3 rounds — reconfirming item 5's "add a trace before retrying coordinates".
11. **Cover-panel orientation, preview and photo heading (corrected 2027-01-02, rechecked ~14:2x)**: the cover is a 682×422 landscape panel. SuperXflip's rotate-watch switches `wm user-rotation -d 1` between lock 3 and lock 0 from the foreground app's `requestedOrientation`; this app declares `screenOrientation="landscape"`, so **with the camera in front the cover is normally at lock 0 (display rotation 0, window 682×422)** — lock 3 turns the window into 422×682, which is not this app's normal form. The panel sits 180° flipped against logical coordinates, and `root.rotation = 180f` already turns the whole view tree (preview included) by 180°. At rotation 0 the preview transform is **per lens**: only logical camera id 0 (main lens pinned by the 4K policy) mirrors; id 1 (the 0.6x everyday lens) renders upright and correctly handed. The rotation-0 branch of `applyCoverPreviewRotation()` reads `NodeState.lensMirrored`: lens 1 → `rotation=0, scaleX=1, scaleY=1`; lens 0 → `scaleY=-1` (180° plus mirror). It is re-applied from `onConfigurationChanged` and whenever `lensMirrored` changes (a 0↔3 flip does not always change the layer bounds); the `quarterTurn` branch (swapped width/height + −90° + `scaleY = -1`) stays for rotation 270. Separately, the accelerometer axes are remapped by SuperXflip's `sensor-axes.sh`, so `captureRotation()` applies `(rot + 3) % 4` before handing it to CameraX, otherwise stills carry a 90°-wrong EXIF (`targetRotation` 3→2, EXIF 3→8 verified). Density 160 is pinned by the KernelSU `density160` module.

### 2.13 Boot and cover-screen keep-alive (three layers)

1. **`BootReceiver`**: see §2.1; after starting the service, `launchCoverUi()` lands directly on the cover.
2. **Kiosk mode (default HOME + root watchdog)**: the in-app "action camera mode" button writes a marker file `/data/local/tmp/rcam_kiosk_req` (on/off); the KernelSU module `clkcam_kiosk`'s `service.sh` polls it as root every 3s.
   - **Why so roundabout**: KernelSU only grants `com.android.shell`; the camera app has no su; editing the `.allowlist` file does nothing (grants are cached in a kernel hash table); the manager UI is Compose-rendered and uiautomator sees no nodes. → **App writes a file (no root needed) + root watchdog executes**.
   - vivo's three interceptions: ① a non-system app as HOME gets flushed by the role-qualification check → `cmd role set-bypassing-role-qualification true`; ② **every Home press makes vivo re-certify the role and flush back to bbk.launcher2** → both launchers must be disabled and **re-asserted every round**; ③ the cover uses the `SECONDARY_HOME` category → the manifest must declare both HOME and SECONDARY_HOME.
   - Two extra safety nets every round (added 2027-01-02): **`ensure_cover`** slices only the `Display #1` block out of `dumpsys activity activities` (awk range; the parked inner-display copy would otherwise interfere) and requires the **top task on that display to be `com.vivo.camera2pd`** (mere presence is not enough: after the boot exploit, KernelSU's manager gets pushed to the top of display 1 over the camera), otherwise `am start --display 1` (measured: back within 1s of a force-stop); **`ensure_power_whitelist`** runs once on each `kiosk ON` transition — re-asserts `cmd deviceidle whitelist +com.vivo.camera2pd` / `+df.root` and `appops RUN_IN_BACKGROUND/RUN_ANY_IN_BACKGROUND=allow` and `pm grant com.vivo.camera2pd android.permission.MANAGE_MEDIA` (for deleting other apps' photos from the gallery, see §2.7), and checks/fixes this package's row in vivo's ABE high-power list (`content://com.vivo.abe.highpower.provider/malicelist`), which must read `userKill=0, isUserChoice=1, buttonStatus=1` (same as `df.root`); otherwise pem force-stops it with `WithOutCancelNoti` a few minutes after screen-off (see handover §5.4-4).
   - Source in-repo at `tools/kiosk_watchdog/{service.sh,module.prop}`; rollback: the in-app exit button / `echo off > marker file` / `touch /data/adb/modules/clkcam_kiosk/disable`.
3. **Cover-copy truce self-healing**: see §2.12 item 9.

## 3. Web console (root `/`, `/ui` kept for compatibility)

- One page, no framework, no build step, assembled as a string by `WebUiPage`. The camera side needs no Node toolchain and works offline.
- Entry: **the root path `/` serves the console directly** (user: the link should work without `/ui`); `/ui` is kept for old bookmarks/QR codes and returns the identical page.
- Login: no pairing code required. When serving the page, the camera substitutes `__RCAM_TOKEN__` with its current token, so the browser is authenticated on load and the address bar is cleaned. Old `?c=<pin>` / `?t=<token>` links still work. The trade-off: anyone on the same LAN who can open that address can control the camera — part of the "trusted network" assumption.
- Album: grid plus "Select", chosen items outlined in magenta with a check ring, and a bar with "Cancel / Download (n) / Delete (n)". Download is one zip; delete uses `DELETE`.
- Viewer: swipe left/right for previous/next (horizontal travel >45px and clearly larger than vertical; video pages are exempt), header shows "file name + n of total", desktop supports ← → Esc, reaching the loaded end fetches the next page and preloads one image on each side.
- **Tuning panel**: photo quality (JPEG 85 / 92 / 100), video quality (HD / FHD / UHD), video fps, stabilization, white balance, interval period (with start/stop), loop segment and budget (with start/stop), plus zoom/focus/EV. A **系统设置 (System settings)** pill sits immediately left of 返回相机 in both the tuning sheet and the info/QR card; it calls `openSystemSettings()` (`Settings.ACTION_SETTINGS` with `launchDisplayId` = cover display).
  **Photo quality takes effect immediately**: `CameraController.applySettings()` clears `imageCapture` when `photoQuality` changes and calls `bindIdleInternal(force = true)`, so the new `setJpegQuality()` is applied instead of reusing the cached use case. Device is now on **100 (max)**; video quality remains **FHD** to keep 0.6x/1x available.
  **Kiosk watchdog grace**: `clkcam_kiosk/service.sh:ensure_cover` re-launches the camera whenever display 1's top task is not our app, which bounced Android Settings after ~2.5 s. The app writes epoch seconds to `sys_settings_open` before starting Settings and resets it to `0` in `onResume()`; the watchdog skips re-launch for up to 180 s while the top task matches `com.android.settings*` (its task affinity is `com.android.settings.root`) and during a 5 s launch window.
- Status: `/status` every 2 seconds; the header chip reflects the BLE remote's connection. **When `previewLive=false` it shows "recording · preview paused" and drops preview polling to 2.5s** — no frozen frame pretending to be live.

## 4. Mini Program

### 4.1 Why BLE plus image components

In a released Mini Program, `wx.request` may only reach registered HTTPS domains, so `http://192.168.x.x:8765` simply cannot be called. `<image>`, `wx.previewImage`, `<video>` are not subject to that restriction. Hence the split:

- **BLE**: discovery, connect, auth, shutter, record start/stop, status, album metadata, delete.
- **Image/video components**: point straight at the camera's HTTP service, built from the IP/port delivered over BLE and authenticated with `?t=<token>`.
- **Live view**: the Mini Program cannot play MJPEG; to watch the picture, "copy web address" opens it in Safari/a browser.

### 4.2 Device list and pairing

- Local `rcam.devices` array of `{id, name, host, port, token, lastUsed}`. Legacy single-device keys `rcam.token` / `rcam.device` migrate on first launch.
- Binding only via `wx.scanCode` on `rcam://pair?...`; there is no numeric entry.
- The list sorts by `lastUsed`; `mergeDevices()` deduplicates by device id, fixing the earlier "bind twice, two rows" bug.
- Row actions: `解绑` (unbind) left, `连接` (connect) far right.

### 4.3 Connection state and auto-reconnect

- A badge next to battery: `已连接 -62dBm` / `信号弱` / `重连中…` / `已断开`, RSSI refreshed every 6 seconds.
- `onShow` sends `STATUS` as a liveness probe; no `ST` within 4.5 seconds means the link is dead. `onHide` marks it explicitly, so returning always re-handshakes.
- Reconnect ladder **1s → 2.5s → 5s → 8s → 12s** looping, and "connected" is restored only on `AUTH OK`. Shutter/record buttons stay disabled while reconnecting.
- An explicit disconnect or unbind sets `manualClose` and stops auto-reconnect.
- Session line: `本次连接 · 拍照 N 张 · 录像 M 段`, incremented on `OK PHOTO` / `OK RECSTOP` and reset on connect or re-bind.
- On pairing timeout or a rotated PIN the binding is reset (`9e94b28`), so a dead token is not retried forever.

### 4.4 UI trade-offs

- The album card and thumbnails are gone: loading large LAN images inside the Mini Program is slow. To view pictures, jump to the web page.
- Four buttons: photo, start/stop recording, copy web address, disconnect. A status line above them states standby / capturing / recording explicitly instead of relying on colour.

## 5. iOS app (Y)

- SwiftUI, iOS 16+, project generated by XcodeGen (no `.xcodeproj` in the repo, to avoid binary churn).
- Discovery: Bonjour `_rcam._tcp`, QR scan, manual IP. When the QR carries hotspot credentials, `NEHotspotConfiguration` joins automatically (falls back to a manual prompt when the capability is unavailable).
- Preview: a hand-written `multipart/x-mixed-replace` parser decoding frame by frame.
- Album: grid, paging, long-press delete, save to Photos, video downloaded before playback.
- Status: builds on the GitHub Actions macOS runner (`.github/workflows/ios.yml`); **has not run on a device yet**; signing/team must be configured in Xcode once.

## 6. HTTP surface

Port `8765` (increments when busy; the on-screen QR code is authoritative). Everything except `/`, `/ui`, `/health` and pairing requires `Authorization: Bearer <token>` or `?t=`.

| Method | Path | Purpose |
| --- | --- | --- |
| GET | `/health` | liveness probe, no auth |
| GET | `/` or `/ui` | built-in web console (identical page; root is the primary entry) |
| GET | `/api/v1/info` | device info, capabilities, version |
| POST | `/api/v1/pair` | exchange PIN for a token |
| GET | `/api/v1/pairing` | current PIN and QR payload |
| POST | `/api/v1/pairing/refresh` | rotate the PIN |
| POST | `/api/v1/auth/rotate` | rotate the token |
| GET | `/api/v1/status` | state, battery, free space, `remoteCount`, `loop*`, `interval*`, `previewLive`, `galleryAvailable` |
| GET | `/api/v1/preview.mjpg` | MJPEG live stream |
| GET | `/api/v1/preview.jpg` | single frame (black-frame check: pure black mean≈0, healthy ≈97–145) |
| POST | `/api/v1/photo` | capture, 201 with the new item |
| POST | `/api/v1/record/start` / `stop` | recording control |
| GET | `/api/v1/camera` | zoom/ev ranges and current values, focus lock, grid/level, job state |
| POST | `/api/v1/zoom` | zoom (`{"ratio":0.6}`) |
| POST | `/api/v1/focus` / `focus/cancel` | focus/meter, release lock |
| POST | `/api/v1/ev` | exposure compensation |
| POST | `/api/v1/overlay` | grid / spirit-level toggles |
| POST | `/api/v1/interval/start` / `stop` | time-lapse control |
| POST | `/api/v1/loop/start` / `stop` | loop control (`loopSec<=0` → 400 `loop_off`) |
| GET | `/api/v1/media?offset&limit` | paged album (default limit 60, clamped 1–200) |
| GET | `/api/v1/media/:id` | one item's metadata |
| GET | `/api/v1/media/:id/thumb` / `file` | thumbnail / original (Range supported) |
| GET | `/api/v1/media.zip?ids=` | streamed bulk download |
| DELETE | `/api/v1/media/:id` | delete, including the gallery copy |
| GET / **PUT** | `/api/v1/settings` | read / change capture settings |
| GET / POST | `/api/v1/hotspot`, `/hotspot/start`, `/hotspot/stop` | hotspot state and control |
| GET/POST | `/api/v1/debug/sat/*` | **debug-only** SAT probes (`info`/`keys`/`attach`/`raw`/`raw/close`/`raw/sample`); all 404 in release |

> **★ Settings is `PUT`, not POST**; `/photo`, `/record/*`, `/loop/*`, `/interval/*`, `/zoom`, `/ev`, `/focus`, `/overlay` are all POST.

`NodeSettings` fields: `photoQuality` (50–100), `videoQuality` (HD/FHD/UHD), `previewFps` (1–30), `previewWidth` (480–1920), `recordAudio`, `videoFps` (30/60), `stabilization`, `whiteBalance` (AUTO/DAYLIGHT/CLOUDY/INCANDESCENT/FLUORESCENT), `intervalSec`, `loopSec`, `loopMaxMb`.
**`prerecOn` / `prerecSec` / `prerecActive` were removed with the pre-record feature**; old clients reading them get undefined.

## 7. BLE text protocol (summary)

Service `7A1C0001-5B6E-4D2A-9F10-2C8A1B3D4E5F`, CMD `…0002…`, EVT `…0003…`, newline-delimited:

```
HELLO                   → HELLO <json> (name / last 6 of id / version / ip / port)
AUTH <pin|token>        → AUTH OK [<token>] / AUTH BAD / ERR PIN
PING                    → PONG                        (the three above need no auth)
STATUS                  → ST <json>
PHOTO                   → OK PHOTO
REC START / REC STOP    → OK RECSTART / OK RECSTOP
MEDIA [offset] [limit]  → album metadata (defaults 0 / 10)
DEL <id>                → delete
anything else           → ERR CMD; unauthenticated → ERR AUTH
```

Field-level detail is in [PROTOCOL.md](PROTOCOL.md) section 6.

## 8. Testing and verification

- **42 JVM unit tests**: `ApiRoutesTest` 28, `BleProtocolTest` 7, `OrientationMathTest` 7. All over real sockets or pure functions, no device needed.
  Command: `:app:testDebugUnitTest` (unambiguously spoofpd by default).
- **Device**: converted vivo X Flip (V2256A / Android 15 / 682×422 cover). Verified: cold start with live picture, real-scene 0.6x, 4032×3024 photos, 4K recording and return to idle after stop, loop 10s×2 segments, time-lapse 2s×3 shots, photo after loop stop, web login and multi-select, delete propagation to the system gallery, whole-device gallery listing, remote shutter feedback, no ANR on service stop, rapid tuning-sheet taps without freezing, reboot landing directly on the cover.
- Earlier protocol and album verification also ran on a Lenovo TB322FC (Android 16).
- **Web**: headless browser + CDP scripts for login, multi-select, swipe scenarios.
- **Mini Program**: preview builds via the WeChat devtools CLI, then a real device for BLE connect, reconnect and counters.
- **iOS**: CI compile only; no on-device run yet.

> **Verification discipline**: the build must be judged by the `BUILD SUCCESSFUL/FAILED` line (grep/tail misreads have deployed stale APKs before);
> UI verification must confirm via screenshot what was actually tapped, never just a successful command return; verification screenshots and dumps are deleted after use.

## 9. Known issues and limits

1. **Remote preview freezes while recording** (this HAL's limitation, not a bug), honestly labelled via `previewLive`.
2. **60fps is unobtainable**; the option stays but downgrades to 30 with a notice.
3. **4K and 0.6x are mutually exclusive**; choosing 4K switches to the main camera automatically.
4. **Photos carry no GPS Exif** (not implemented).
5. Background survival depends on the OEM ROM; for long sessions keep it charging and disable battery optimisation.
6. Plain HTTP, and the web console logs in on open: trusted networks only.
7. The hotspot password cannot be customised (system API limitation).
8. **Boot is now fully unattended** (2027-01-02): `cmd deviceidle whitelist +df.root` lets DirtyFrag's BootReceiver receive `LOCKED_BOOT_COMPLETED` and run the exploit by itself at boot (`boot: exploit rc=0`) → KernelSU loads → the kiosk watchdog starts on its own; `cover_recover.py` is no longer needed after every reboot (kept as a fallback). Also, once the camera's row in vivo's high-power list (`content://com.vivo.abe.highpower.provider/malicelist`) is marked `userKill=0/isUserChoice=1/buttonStatus=1`, pem no longer force-stops it with `WithOutCancelNoti` after screen-off. Note: the KernelSU manager pops up on the cover display right after each boot exploit; the watchdog's top-task check puts the camera back on top within ~3s.
9. The Kotlin namespace `com.lzzyha.rcam` differs from the applicationId `com.vivo.camera2pd` — **this is deliberate** (HAL gating), not a leftover. The display name is still "CLK相机".
10. **The four-state flash depends on a device-side root watcher** (2027-01-02 evening): the vivo HAL refuses to hold `FLASH_MODE_TORCH` in a camera session (it lights for one frame then the next repeating request resets it to 0 within 20–90 ms), and `CameraManager.setTorchMode` fails because the camera is in use. Tapping the flash key opens a 2×2 four-choice menu to select `OFF / TORCH (steady) / ON (forced flash on capture) / AUTO (luma-triggered flash)` directly (no cycling), persisted in `rcam.xml:flashMode`. The app writes a `torch_on` flag in its own files dir — `"1"` = TORCH steady, `"F"` = ON/AUTO capture burst (flag held 250 ms before opening the shutter and 900 ms after it so the burst is visible), `"0"` = off — and `torch-watch.sh` in the `superxflip_cover` module uses the **exact sysfs nodes verified against the ROM's own flashlight** (`VivoFlashlightService` + QS `flashlight` tile, visually confirmed by the user): `"1"` → `led:torch_1/2/3=20 + led:switch_2=1` (left main LED, max 65); `"F"` → `torch_1/2/3=65 + switch_2=1` plus the auxiliary nodes `torch_0=500 / flash_0=400 / switch_0=1 / switch_1=1`. `"F"` auto-clears after 3 s of wall-clock time (via `date +%s`, not loop count) so a killed app cannot leave the LED stuck on; `service.sh` starts it at boot and babysits it. The earlier `torch_0 + switch_0` path was NOT the main flash LED and explains why full power still looked dark. **A device migration must carry this module change** — see 交接 §7.5.
11. **Info/QR hitbox matches the three lamps (2027-01-02 evening)**: `statusColumn` uses `weight=1` and stretched across the whole left half of the top bar; making it clickable meant empty space above/right of the lamps opened the QR page. Now only `lampRow` (`WRAP_CONTENT`, 114×36dp) is clickable — `statusColumn` and the three tiles do not intercept, `ipView` keeps its own tap, and the layout is untouched. The `flashBackdrop` picker is added last to the full-screen `layer` with `elevation=dp(6)`; dismiss via the dim backdrop, 返回相机, tapping the flash key again or BACK, and it is mutually exclusive with the tuning sheet and info card.

## 10. Repositories and layout

- `CLKCamera` (local `RmtCameraX`) — camera app (this repo), including the web console.
- `CLKCameraMiniapp` (local `CLKMiniapp`) — WeChat Mini Program.
- `RmtCameraY` — iOS remote.

```
CLKCamera/
├── app/src/main/java/com/lzzyha/rcam/{core,ble,node,service,ui}
├── app/src/test/            protocol and pure-logic tests (40)
├── tools/                   deploy / recovery / kiosk watchdog / HAL analysis scripts
├── docs/PROTOCOL.md         HTTP and BLE protocol
├── docs/交接.md             ★ the single handover entry (device specifics, disproven list)
├── docs/需求说明.md / REQUIREMENTS.en.md
└── docs/设计说明.md / DESIGN.en.md
```
