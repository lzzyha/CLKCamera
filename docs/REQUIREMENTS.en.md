# Remote Action Camera — Requirements

> This document explains *what we are building and why*, and **exactly what the on-device UI must look like** (every UI request the user made, round by round, is consolidated in §5).
> Implementation details: [DESIGN.en.md](DESIGN.en.md). Byte-level protocol: [PROTOCOL.md](PROTOCOL.md).
> Device specifics / new-machine deployment / disproven approaches: [交接.md](交接.md) (single handoff entry, Chinese).
>
> Baseline: `main @ a427b0c`, verified 2027-01-01.

## 1. Where this came from

I have a home-made action camera: a **vivo X Flip (V2256A / PD2256, Android 15)** with the inner screen removed, leaving only the **682×422** cover panel. The camera, recording and storage are fine, but using it as a camera is awkward — the viewfinder is tiny, framing is guesswork, and shooting yourself is basically impossible.

The obvious idea: leave it on a mount and drive it from a phone. Everyone already owns a phone, so there is no monitor to buy and no hardware to add.

This project is that idea, finished: **the camera shoots, the phone watches and presses the button.** The cover panel itself must also work as a normal camera — not "a service panel that only shows a QR code".

## 2. Roles

| Role | Runs on | Job |
| --- | --- | --- |
| Camera side (X, APK "CLK相机") | The converted vivo X Flip | Starts on boot and puts the viewfinder on the cover panel, creates a hotspot or joins the same Wi-Fi, streams the viewfinder, shoots/records, keeps the album, exposes HTTP and BLE control |
| Web console (built in, root path `/`) | Any phone or desktop browser | Preview, shoot, record, tune parameters, browse and bulk-download the album without installing anything |
| WeChat Mini Program ("CLK遥控相机") | WeChat on iOS or Android | BLE shutter/record, battery and connection status, one tap to the web view |
| iOS remote (Y) | iPhone | Native app: discovery, preview, control, album, save to Photos |

The three remotes are not substitutes. The web page is zero-install, the Mini Program is always in your pocket, and the native app gives the fullest experience.

**★ The shipping identity is `com.vivo.camera2pd`** (the `spoofpd` flavor — default and the only enabled one). This is not an arbitrary package name: the vivo camera HAL gates the ultra-wide physical stream on the caller's package, and under the original `com.lzzyha.rcam` every 0.6x frame is painted black. See [交接.md](交接.md) §8.

## 3. Real usage

**Alone, outdoors.** The camera sits on a tripod, I stand a few metres away. I open the Mini Program, tap Connect, tap the shutter, and see the camera's own screen flash — so I know it worked. If I want to reframe, I open the web console for the live view.

**Family photo at home.** The camera faces the living room and I am in the frame. I scan the Wi-Fi QR on the cover panel with the iPhone camera, open `http://IP:8765/`, frame the shot on screen, then select the good ones and download them as a zip.

**A long take or a time-lapse.** The phone stays in my pocket while I start and stop recording from the Mini Program; or I slide the cover-panel mode strip to "timelapse" and one tap keeps it shooting. Review or delete clips in the web console afterwards.

**Dashcam / long unattended sessions.** Switch the cover panel to video mode, set "loop segment" to 1/3/5 minutes in the tuning sheet, and one shutter tap starts fixed-length rolling segments that overwrite the oldest once the budget is full.

**No network at all.** The camera runs its own hotspot. No router, no data plan, no account.

**Fully unattended.** Turn on action-cam (kiosk) mode: the camera becomes the default HOME, boots straight into the viewfinder, never falls back to a launcher, and never loses the cover panel to the system launcher.

## 4. Functional requirements

### 4.1 Camera side (X)

1. **Ready when opened.** The service starts with the app; no "Start service" button. It recovers after a reboot, a package update or a system kill, **and brings the viewfinder straight up on the cover display** — no manual icon tap.
2. **Viewfinder.** Continuous MJPEG (10 fps at 960 wide by default, configurable) so the web console and iOS app see live frames.
3. **Photo.** Three triggers — the on-device shutter, the web page, the BLE remote — all produce a photo, and the shot appears both in the app album and in the system gallery album "CLK相机". Up to 4032×3024.
4. **Video.** Start/stop with an on-screen REC timer. Stop must be immediate: no multi-second freeze (measured 0.2–0.4s).
5. **Zoom.** **0.6x ultra-wide and 1x, two steps**, stacked vertically on the right edge. Digital zoom past 1x only crops pixels, so it is not offered.
6. **Focus and exposure.** Tap the preview to focus/meter, long-press to lock AE/AF, tap again to release; an EV slider above the focus ring, bounded by the HAL's real range.
7. **Time-lapse.** 2/5/10/30s intervals with an on-screen counter badge; tap the badge to stop. **Never auto-starts on boot** — it only resumes if the user left it running.
8. **Loop recording.** Fixed segments (1/3/5 min) plus a storage budget (1/2/4/8 GB), oldest overwritten when full. Loop segments are not published to the system gallery (they would flood it with soon-evicted files).
9. **Album.** Newest first, thumbnails, original download, delete. Deleting must also remove the system-gallery copy, leaving no broken entries. The web view must show the **whole device gallery** — pre-existing photos, screenshots, downloads and videos, not only what this app captured.
   **In-app gallery (2027-01-02).** Tapping the album stack on the cover opens a gallery inside this app instead of hopping to the system gallery: a 3-column grid of big cells for the whole device gallery (same source as the web album, video cells show a duration badge); tap for a full-screen viewer (photos, videos loop-play), swipe left/right for prev/next, back returns to the grid; the viewer top bar also carries a 删除 button (added 2027-01-02 evening): two-step confirm (删除 → 确认删除, reverts after 3 s) sends the shown item to the recycle bin and shows the next one in place, and deleting the last item closes the viewer; 选择 or long-press enters multi-select (check circle + amber ring) with select-all/deselect-all; delete is two-step (删除 n → 确认删除 n, auto-reverts after 3 s). **Deletes go to a recycle bin (2027-01-02).** Confirming a delete moves items into the bin instead of destroying them: the 回收站 button in the grid header opens a full-screen bin (title 回收站 · n 项, 3-column grid with thumbnails, newest deletion first); tapping a cell or its 恢复 pill restores one item, 恢复全部 restores everything, and 清空 (two-step 清空 → 确认清空, auto-revert after 3 s) empties the bin for good; a restored item returns to its original place (our own captures come back with their private copy and system-gallery copy, foreign photos are put back into their original MediaStore folder), and the grid/count refresh immediately; an empty bin says 回收站是空的. Deleting other apps' photos works directly without the system consent dialog (the watchdog grants MANAGE_MEDIA, since that dialog cannot be operated on this panel); rows that still refuse to delete are reported as 有 n 项无法删除 and no dialog is raised. During a batch the header shows live progress (正在移入回收站 k/n), the delete pill reads 删除中…, repeated taps and back are ignored, and select mode is left automatically when finished.
10. **Delete boundary.** Over the web/HTTP API and BLE, media captured by this app can be deleted (including the system-gallery copy) and does not go to the recycle bin; anything else is view/download only and deletion says to do so on the phone. The on-device in-app gallery is not bound by this limit (see item 9): it can delete media of any origin, and deletions enter the recycle bin first with single or restore-all. Deletes over the web/HTTP API and BLE stay permanent.
11. **Network.** Own hotspot, or share a router with the phone. The screen must show the current IP and port.
12. **Pairing and auth.** One scan pairs the device and returns a long-lived token; wrong PINs are rate-limited; tokens can be revoked and rotated.
13. **Two control channels.** HTTP for the web page and the native app; BLE for the Mini Program (which cannot reach LAN HTTP — see the design doc).
14. **Visible state.** At a glance: whether the service is running, its address, whether the remote and web page are connected, and the battery level.
15. **It should look like a camera.** Full-bleed preview, large shutter, mode switching, torch, zoom, album entry — not a pile of developer buttons. **The exact layout is §5, and it is a hard requirement, not a suggestion.**
16. **Action-cam (kiosk) mode.** One tap makes it the default HOME and keeps it on the cover panel; one tap exits and hands the launcher back to the system.

### 4.2 Web console (root path `/`)

1. Zero friction: **`http://IP:8765/`** in any browser just works — **no `/ui` suffix** (explicit user request) and no pairing code. The camera ships the page with its own credential and cleans the address bar afterwards. `/ui` is kept for old bookmarks and QR codes.
2. Live preview, shutter, record, status (battery, recording, loop segments, time-lapse count).
3. **Remote tuning**: quality, recording fps, stabilization, white balance, zoom, focus, EV, grid/level, time-lapse interval, loop segment and budget — plus start/stop for time-lapse and loop.
4. Album with multi-select, one-zip bulk download, bulk delete.
5. Tapping a photo opens a viewer; swipe left/right for previous/next, show "n of total", auto-load the next page at the end.
6. Show whether the BLE remote is connected, so you know if the Mini Program is still attached.
7. **The preview freezes while recording and must say so** ("recording · preview paused"); a stale still frame must never pretend to be live.

### 4.3 Mini Program

1. Bind by scanning, never by typing a PIN. Multiple cameras are supported, most recently used first.
2. Each row has two actions: **Unbind** on the left, **Connect** at the far right. Connect is the frequent action and belongs under the thumb; destructive actions stay inboard to reduce mis-taps.
3. After connecting: battery, connection state with signal strength, and counts of photos taken and clips recorded in this session.
4. Coming back from the background must self-heal: probe first, then reconnect on a 1s → 2.5s → 5s → 8s → 12s ladder. Shutter and record stay disabled until reconnect succeeds, so a tap never silently does nothing.
5. No album inside the Mini Program. LAN images are slow and awkward there; "copy web address" into a browser is the better answer.
6. A status line above the buttons states whether you are idle, shooting or recording — never make the user guess from button colours.
7. Four buttons in the control area: shoot, start/stop recording, copy web address, disconnect.

### 4.4 iOS remote (Y)

1. Bonjour discovery, manual IP, and QR scan; when the QR carries hotspot credentials, try to join automatically.
2. Live preview, shutter, record, status bar, album browsing, download, save to Photos, capture settings.
3. Long-term target. For now the bar is: compiles on macOS CI and speaks the same protocol as the camera.

## 5. UI requirements (★ settled by the user, round by round)

The cover panel is only **682×422** at density 160 (1dp≈1px), and the whole device runs `font_scale=1.88`. Every requirement below was converged on-device at that size. **Read this section before changing the layout; do not overturn it because something "looks nicer".**

### 5.1 Overall

- **Full-bleed preview**, controls floating over it (glass material on the control layer only, never on the image content).
- **Everything doubled in size**: the original 11–15sp type was unreadable on this panel. All chrome goes through the `UiToken.SCALE = 2f` funnel.
- **All text in pixel units**, never SP — otherwise the system `font_scale=1.88` scales it a second time and lines wrap/overflow.
- **The whole UI is rotated 180°**: the panel's natural landscape orientation is 180° away from how the folded phone is held, so the root is flipped and text, buttons and preview turn together.
- **Placement-aware glyphs (landscape / portrait, 2027-01-02 evening)**: every button and hint keeps its **exact position and size**; only readable content (icons + text) rotates in place by 0/90/180/270° with the device pose: the three top-left lamp glyphs, the mode-strip labels 延时 / 视频 / 照片, the flash glyph, 调校, zoom-pill labels, the battery icon + percentage and the caption above the shutter. The **`IP:port` line never rotates** (too long; stays horizontal). **Mode-strip cells, the glass capsule and the amber slider keep their size, position and slide animation — only the label text turns.** The battery icon and percentage must stay fully visible (not clipped) when turned for portrait. Lying flat (meaningless roll) keeps the previous pose instead of flipping back and forth.
- **Four-state flash (2027-01-02 evening)**: tapping the top-right flash key opens a four-choice menu to pick `OFF / TORCH (steady fill) / ON (forced capture flash) / AUTO (luma-triggered capture flash)` directly — no more cycling. The active choice is highlighted amber plus an icon corner mark and an in-view notice, and survives restart. TORCH holds the LED on; ON and AUTO fire only across a still, with AUTO deciding from ambient brightness. The key's position, size and hitbox do not change.
- **No Toasts**: a Toast is its own window and does not inherit the root's 180° rotation, so it appeared upside down. Replaced by an in-view notice that fades out after 2.2s.
- Self-drawn vector icons, no bitmap assets, crisp at any density.

### 5.2 Top bar (everything top-aligned)

- **Three status lamps on the left**: power = service, bluetooth = remote, globe = web console. Colored when live (green `#34D07A` / blue `#5AB0FF` / amber), otherwise uniform grey-violet `#7E7391`.
- **The three lamps must be exactly as large as the two right-hand keys**: the same 72px glass circle with a 33px glyph (design 36dp / 16.5dp × 2). User's words: "make the three icons the same size as the two buttons".
- **One `IP:port` line beneath the lamps**; shows "starting… / service off" when not running, and the recording state while capturing.
- **Only the three lamp tiles themselves (114×36dp) open the info/QR card**; empty space above/right of them does not respond, preventing accidental taps (2027-01-02 evening user feedback). The old gear key was **removed** — opening that page was its only job, so keeping it was redundant.
- **Torch and tune keys on the right, right-aligned** (weight layout pushes them to the edge). They are **75%** of the original 96px (=72px); 60% was tried and the user said it was too small, so it went back to 75%.
- **REC timer badge**: fixed 36dp height (same as the circles, same top line, so it is vertically centred too). Horizontally it is **centred in the actual gap between the lamps' right edge and the torch key's left edge** — not panel-centre, which overlapped the lamps (the user explicitly flagged that overlap). Recompute when the torch key hides.
- The time-lapse counter / loop-segment badge keeps its own left-aligned row below the top bar, single line ellipsized, tap to stop; the two are mutually exclusive and share the slot.

### 5.3 Bottom band (one centred group)

- **The "timelapse / video / photo" mode strip plus the shutter**, together as **one horizontally centred group at the bottom edge**.
- The strip is **75%** of its previous size: 60×30dp cells with 10sp labels (design values; 120×60px / 20px type after ×2).
- Glass capsule background with an amber selection slider; **tappable and swipeable** left/right, the slider following with a 160ms decelerate animation.
- **The shutter sits to the right of the strip**, 12dp gap, **the same height as the strip** (36dp button = 30dp cell + 2×3dp padding), 30dp glyph.
- **The shutter caption goes above the button** (explicit user request): "stop" while recording, "stop loop" while looping, "start" for an idle time-lapse.
- **One shutter, three faces**: photo = white ring; video = red dot; time-lapse = amber ring; running = solid red with a white STOP square.
- **The album thumbnail stack floats mid-left, vertically centred** (not bottom-left — that corner belongs to the battery). Tap opens the in-app gallery (no more hop to the system gallery; long-press removed).

### 5.4 Right-hand zoom corridor

- **0.6x / 1x stacked vertically** against the right edge. **2x was dropped per user request** (digital zoom past 1x only crops pixels).
- A 28dp square label box keeps "0.6x" on one line and stops the circular background from becoming an oval.
- 32dp design touch target (=64px) with a smaller visible circle — the finger never misses, yet it looks compact.
- **Both pills are always rendered; the stack is never hidden entirely** (user decision, 2027-01-02 evening). Availability has three cases:
  - **Photo / time-lapse mode**: 0.6x and 1x are always usable. Time-lapse is periodic stills (`capturePhoto`), so video quality never affects it;
  - **Video mode + 4K**: 0.6x is **grayed out** (translucent, not clickable), 1x stays normal — hidden never, 1x never disabled;
  - **Video mode + FHD/HD**: both usable.
- **If 0.6x is gray in photo mode**: the session lens cannot do sub-1x (`zoomMin ≥ 0.95`). The everyday-lens policy `applyEverydayLensPolicy()` switches back to the sub-1x lens at bind time and self-heals the `goodLens` memory; if it still fails, check the quality setting plus the current mode (only "video + 4K" graying 0.6x is intended behavior).

### 5.5 Bottom-left battery

- **Cell icon plus percentage**, in **white** (the user disliked green). Red only at ≤10% as a warning; grey when the reading is unavailable.
- **Four discrete segments inside the cell** (a solid continuous bar was hard to read at this size; changed per user request); lit segments = ceil(level × 4).
- **While charging, the empty segments light up one by one in a looping wave** (450ms per segment, resetting after a full sweep — the classic "filling up" animation). **No bolt symbol.** Unplugging stops the wave and shows only the actual charge.
- **The battery's centreline must match the mode strip's centreline** (user: "that looks better"). Implemented by measuring both anchors after layout and translating, not by a hard-coded margin.
- **The row hugs the left edge**, keeping clear of the centred slider group — the user reported the percentage overlapping the strip, so the icon and text were tightened.
- Refreshed every 3s straight from the system `BatteryManager`, so it **shows even before the service starts**.
- Charging detection uses **only `EXTRA_PLUGGED != 0`**: on this vivo ROM `isCharging` always returns false and `EXTRA_STATUS` stays stuck at CHARGING after unplugging, so neither is trustworthy.

### 5.6 Tuning sheet and info card

- **Tuning sheet**: 10 option rows (photo quality 85/92/100 / video quality 720p/1080p/4K / fps / stabilization / white balance / grid / level / time-lapse interval / loop segment / loop budget). The content is taller than the panel, so it lives in a fixed-viewport `ScrollView`; the 5 white-balance chips overflow, so that row alone scrolls horizontally. It is modal, with `elevation` above all chrome. A **System settings** pill sits immediately left of 返回相机 and opens Android Settings on the cover display; the kiosk watchdog yields while Settings is foreground.
- **Top-bar tune key is an Android-style system gear icon** in the same 36dp glass circle (no 调校 text).
- **Info/QR card header also has the System settings pill** immediately left of 返回相机.
- **The tuning sheet must be easy to dismiss** (user report: "very hard to close" — a 660×390 card on a 682×422 screen left only an ~11px rim to tap). All three exits are required: ① a **"back to camera" pill at the sheet's top-right** (same pattern as the info card; explicitly requested by the user); ② a **full-screen dim backdrop behind the card, tappable anywhere outside to close** (not just a thin rim); ③ tapping the tune button again toggles it shut. The backdrop also eats taps so they never fall through to the viewfinder and trigger focus.
- **Back gesture / BACK closes layers, never the camera** (user: "this camera IS the launcher" — under kiosk the camera is HOME): close the tuning sheet first if open → then the info card → then the EV panel → otherwise swallow the event and **never finish the activity** (previously one edge swipe switched the whole app away and left the cover screen black). System gesture-exclusion rects also reserve 24dp on each side edge for the app to reduce accidental system-back triggers. The parked inner-screen copy is the exception: it defers to the default back behaviour.
- **The info/QR page is a centred modal card** (the old full-screen page had broken touch mapping on the cover panel: "back to camera" was untappable and BACK killed the activity, leaving a black screen). Tapping the backdrop or "back to camera" closes it and the viewfinder keeps running underneath; BACK now closes it too (see the layering rule above).
- **Two QR codes side by side**: left "scan to bind the Mini Program", right "scan to join the hotspot" (joinable directly by the iOS camera; hidden while the hotspot is off), 240px each.
- The card holds three system switches (service running / hotspot / start on boot) plus the enter/exit action-cam-mode buttons.
- **Settings use system switches and rounded buttons — things Android users already know. No invented controls.**

### 5.7 Feedback

- **A shutter from any source must give feedback**: a white flash over the viewfinder (never over the controls), the shutter key bouncing; a completed shot shows 已保存 above the shutter for 2 s (保存中 first when saving is slow) — no black 已保存 toast any more. Someone standing next to the camera must be able to tell the shot happened.
- In-view notices replace Toasts (see 5.1); 已保存 style feedback now lives above the shutter instead of in a notice.

## 6. Non-functional requirements

- **No cloud.** Everything stays on the LAN: no server, no accounts, no third-party SDK.
- **Zero-cost distribution.** Sideloaded APK; a web page that needs no install; a Mini Program that needs no registered domain; and on iOS, Safari can bypass signing entirely.
- **Testable.** The protocol layer (routes, auth, album, BLE text protocol, orientation math) must be exercisable by unit tests on a normal computer, without a device.
- **Recoverable.** After the service is reclaimed, the camera is grabbed by another app, or BLE drops, the system must return to a usable state — and explain itself in plain language when it cannot.
- **Restrained UI.** See the last bullet of §5.6.
- **Leave a way back before changing device state.** Any operation that touches system settings, launchers or permissions needs a one-tap rollback (kiosk has an exit button; root modules can be disabled).

## 7. Deliberate trade-offs

- **No pairing code on the web console.** Opening `/` is the login: the camera hands the page its credential. The cost is that anyone on the same LAN who knows the address can open it, so the camera belongs on trusted networks. The PIN remains for WeChat binding and BLE auth.
- **No "merged" QR code.** WeChat only accepts `rcam://pair`, the iOS camera only accepts the `WIFI:` scheme; they cannot share one code. So there are two, side by side.
- **The hotspot password cannot be chosen.** Android's `startLocalOnlyHotspot` generates it randomly and exposes no setter. Pinning it to `88888888` would mean a manually started system hotspot, i.e. turning it on by hand after every boot — rejected. Day to day, just put both devices on the same router.
- **No album in the Mini Program** (see 4.3.5).
- **No auto-connect on cold start.** The Mini Program opens on the device list and waits for a tap, so it never grabs the camera behind your back.
- **No auto time-lapse.** `intervalSec` is only a settings value; launching or resuming never starts shooting by itself, so an unattended unit never fires away.
- **4K and 0.6x are mutually exclusive in video mode only** (accepted by the user; refined 2027-01-02 evening): the logical camera carrying the ultra-wide only reaches FHD, so in video mode 4K pins the main sensor at 1x and up with a notice and the 0.6x pill grays out; switching back to FHD, or to photo/time-lapse mode, restores 0.6x. In photo/time-lapse mode 0.6x stays available regardless of the quality setting — verified on device: photo 0.6x/1x switchable (zoomMin 0.6), video+UHD 0.6x gray with zoomMin 1.0, back to photo both pills live.
- **The 60fps option stays but downgrades honestly.** Both logical cameras cap the standard frame-rate range at 30; 60fps goes through vivo's private EIS path and is unobtainable. No pretending — downgrade and say so.
- **The remote preview freezes while recording.** A HAL limit on this unit: no combination of Preview+Analysis+Video yields analysis frames, and three streams abort the recording. Better no frames than a failed recording — but it must be labelled honestly.
- **Photos carry no GPS.** Writing location into Exif is not implemented. `ACCESS_FINE_LOCATION` exists only for Wi-Fi/hotspot capability on Android 12 and below, not for geotagging.
- **★ The pre-record rolling buffer was removed and will not be reimplemented.** It competes for the same HAL encoder as loop, time-lapse and manual recording, requiring four-way arbitration, lossless concatenation and re-binding at every rollover. Maintenance cost exceeded its value. User's words: "too much hassle".
- **★ Truce with the inner-display copy, not a fight.** The vivo ROM force-creates a duplicate activity on the inner display and resurrects it on any removal. The final strategy parks that copy inert and never fights it — the earlier hop-based approach made the two copies ping-pong forever, which the user experienced as a freeze.

## 8. Acceptance criteria (current build)

- `/api/v1/status` returns `idle` within 2 seconds of a cold start; the cover panel shows three status lamps and `IP:port`.
- Opening **`http://IP:8765/`** (no `/ui`) logs in with no pairing prompt; preview, shutter, album and tuning all work.
- Switching to 0.6x yields a real ultra-wide picture (single-frame mean luma ≈ 97–145, **not 0**); 1x narrows the field of view.
- 4032×3024 stills; 4K recording starts and stops and returns to `idle`; loop 10s × 2 segments and time-lapse 2s × 3 shots both work; a photo succeeds right after stopping a loop.
- Multi-select download yields one zip; deleting also removes the system-gallery copy.
- Tapping the album stack opens the in-app gallery (whole device gallery, newest first) → tap for the viewer, swipe for prev/next, back to grid → 选择 or long-press to multi-select → two-step delete → back to the viewfinder, never leaving the app.
- Recycle bin: delete one own photo and one foreign photo → 回收站 shows 2 items → restore one via its cell preview (tap opens the preview; 恢复 inside) and the other via 恢复全部 → files and gallery rows are back and the bin reads 0; delete two again → 清空 with two-step confirm → payloads and index are gone (measured 2027-01-02).
- Pressing the shutter on the web page makes the cover screen flash and the shutter key bounce.
- The cover layout matches §5: lamps and keys the same size on the same top line, REC centred between lamps and torch without overlap, strip + shutter centred as one group at the bottom, zoom pills stacked on the right, a white four-segment battery whose centreline matches the strip, album stack mid-left.
- **Placement-aware glyphs (verified 2027-01-02)**: at the standard landscape pose everything stays at 0°; for upside-down portrait, portrait and upside-down landscape every button, slider and capsule keeps its exact pixel position and size while only the icons and labels named in §5.1 turn 0/90/180/270°; the vertical IP column is complete, never clipped by the bar and never overlaps the lamps or album stack. Photo targetRotation maps 2/3/1/0 for the four poses. **Horizontal mirroring is per lens (final, 2027-01-02 evening)**: logical camera id 0 mirrors, id 1 (the 0.6x lens) does not; preview, stills and web frames are corrected per active lens, verified by reading a bottle label on both lenses.
- Binding one camera produces one row; re-binding from another phone does not duplicate it.
- Returning to the Mini Program after 10 seconds in the background reconnects and re-enables the buttons; until then they are greyed out.
- Stop recording to ready-to-record again in under a second.
- Toggling the service off and on does not ANR.
- After a reboot (once root is restored) the device boots straight into the cover viewfinder and the inner copy never steals focus.
- **42 JVM unit tests green** (ApiRoutes 28 + BleProtocol 7 + OrientationMath 7); all three repositories build (iOS via CI).

## 9. Not done yet

Mirrors [交接.md](交接.md) §13:

| Item | State |
| --- | --- |
| Whether the spoofed identity still passes the HAL gate after a device swap / OTA | Unverified |
| The `com.iqoo.engineermode` (spoofeng) alternate identity | Unverified; variant disabled by default |
| Visual effect of stabilization | Settings path confirmed; outdoor footage still to be judged |
| ~~Watchdog boot start depends on DirtyFrag restoring root~~ | **Solved (2027-01-02)**: whitelisting df.root for Doze lets its BootReceiver run the exploit at boot; the whole chain is self-healing (see handoff §5.4/§7.2) |
| Long-session device testing of the Mini Program BLE link | Short-session verification only so far |
| Running the iOS app on a real device | CI builds the simulator target only |

**Done and removed from the backlog**: formalising the shipping identity (default flavor = spoofpd, `a427b0c`), one-shot recovery for a wedged capture, time-lapse, segmented loop recording, remote exposure/white balance, boot auto-start verified on a real reboot.

**Explicitly not doing**: the pre-record feature, the HAL binary-patch route for 0.6x (the package-name approach already bypasses it), and every disproven item in [交接.md](交接.md) §9.