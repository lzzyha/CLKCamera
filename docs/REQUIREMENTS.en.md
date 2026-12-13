# Remote Action Camera — Requirements

> This document explains *what we are building and why*. Implementation details live in [DESIGN.en.md](DESIGN.en.md); byte-level protocol details live in [PROTOCOL.md](PROTOCOL.md).

## 1. Where this came from

I have a home-made action camera: an OPPO flip phone with a cracked inner screen, so only the small 3-inch outer display still works. The camera, recording and storage are fine, but using it as a camera is awkward — the viewfinder is tiny, framing is guesswork, and shooting yourself is basically impossible.

The obvious idea: leave it on a mount and drive it from a phone. Everyone already owns a phone, so there is no monitor to buy and no hardware to add.

This project is that idea, finished: **the camera shoots, the phone watches and presses the button.**

## 2. Roles

| Role | Runs on | Job |
| --- | --- | --- |
| Camera side (X, APK "CLK相机") | The modified Android camera | Starts on boot, creates a hotspot, streams the viewfinder, takes photos/records video, keeps the album, exposes HTTP and BLE control |
| Web console (`/ui`, built into the camera) | Any phone or desktop browser | Preview, shoot, record, browse and bulk-download the album without installing anything |
| WeChat Mini Program ("CLK遥控相机") | WeChat on iOS or Android | BLE shutter/record, battery and connection status, one tap to the web view |
| iOS remote (Y) | iPhone | Native app: discovery, preview, control, album, save to Photos |

The three remotes are not substitutes. The web page is zero-install, the Mini Program is always in your pocket, and the native app gives the fullest experience.

## 3. Real usage

**Alone, outdoors.** The camera sits on a tripod, I stand a few metres away. I open the Mini Program, tap Connect, tap the shutter, hear the click and see the preview flash — so I know it worked. If I want to reframe, I open the web console for the live view.

**Family photo at home.** The camera faces the living room and I am in the frame. I scan the Wi-Fi QR code with the iPhone camera, open `/ui`, frame the shot on screen, and afterwards select the good ones and download them as a zip.

**A long take.** The phone stays in my pocket while I start and stop recording from the Mini Program, then review or delete clips in the web console or the native app.

**No network at all.** The camera runs its own hotspot. No router, no data plan, no account.

## 4. Functional requirements

### 4.1 Camera side (X)

1. **Ready when opened.** The service starts with the app; no "Start service" button. It also recovers after a reboot or after the system kills the app.
2. **Viewfinder.** Continuous MJPEG so the web console and iOS app see live frames.
3. **Photo.** Three triggers — the on-device button, the web page, the BLE remote — all produce a photo, and the shot appears both in the app album and in the system gallery album "CLK相机".
4. **Video.** Start/stop with an on-screen REC timer. Stop must be immediate: no multi-second freeze.
5. **Album.** Newest first, thumbnails, original download, delete. Deleting must also remove the copy in the system gallery, leaving no broken entries. The web view must show the **whole device gallery** — pre-existing photos, screenshots, downloads and videos, not only what this app captured.
6. **Delete boundary.** Media captured by this app can be deleted (including the system-gallery copy). Anything else is view/download only; deleting it must say to do so on the phone.
7. **Network.** Own hotspot by default, or share a router with the phone. The screen must show the current IP and port.
8. **Pairing and auth.** One scan pairs the device and returns a long-lived token; wrong PINs are rate-limited; tokens can be revoked and rotated.
9. **Two control channels.** HTTP for the web page and the native app; BLE for the Mini Program (which cannot reach LAN HTTP — see the design doc).
10. **Visible state.** At a glance the screen shows whether the service is running, its address, and whether the remote and the web page are connected.
11. **It should look like a camera.** Full-bleed preview, large shutter, record key, lens switch, torch, zoom steps, album entry at bottom left — not a pile of developer buttons.

### 4.2 Web console (`/ui`)

1. Zero friction: `http://IP:8765/ui` in any browser just works — no pairing code. The camera ships the page with its own credential, and the address bar is cleaned afterwards.
2. Live preview, shutter, record, status (battery, recording).
3. Album with multi-select, one-zip bulk download, bulk delete.
4. Tapping a photo opens a viewer; swipe left/right for previous/next, show "n of total", auto-load the next page at the end.
5. Show whether the BLE remote is connected — so you know if the Mini Program is still attached.

### 4.3 Mini Program

1. Bind by scanning, never by typing a PIN. Multiple cameras are supported, most recently used first.
2. Each row has two actions: **Unbind** on the left, **Connect** at the far right. Connect is the frequent action and belongs under the thumb; destructive actions stay inboard to reduce mis-taps.
3. After connecting: battery, connection state with signal strength, and counts of photos taken and clips recorded in this session.
4. Coming back from the background must self-heal: probe first, then reconnect on a 1s → 2.5s → 5s → 8s → 12s ladder. Shutter and record stay disabled until reconnect succeeds, so a tap never silently does nothing.
5. No album inside the Mini Program. Images over LAN HTTP are slow and awkward there; opening the web console is the better answer.
7. A status line above the four capture buttons states whether you are in photo or video mode.

### 4.4 iOS remote (Y)

1. Bonjour discovery, manual IP, and QR scan; when the QR carries hotspot credentials, try to join automatically.
2. Live preview, shutter, record, status bar, album browsing, download, save to Photos, capture settings.
3. Long-term target. For now the bar is: compiles on macOS CI and speaks the same protocol as the camera.

## 5. Non-functional requirements

- **No cloud.** Everything stays on the LAN: no server, no accounts, no third-party SDK.
- **Zero-cost distribution.** Sideloaded APK; a web page that needs no install; a Mini Program that needs no registered domain; and on iOS, Safari can bypass signing entirely.
- **Testable.** The protocol layer (routes, auth, album, BLE text protocol) must be exercisable by unit tests on a normal computer, without a device.
- **Recoverable.** After the service is reclaimed, the camera is grabbed by another app, or BLE drops, the system must return to a usable state — and explain itself in plain language when it cannot.
- **Restrained UI.** System switches, rounded buttons, a gear icon: things Android users already know. No invented controls.

## 6. Deliberate trade-offs

- **No pairing code on the web console.** Opening `/ui` is the login: the camera hands the page its credential. The cost is that anyone on the same LAN who knows the address can open it, so the camera belongs on trusted networks. The PIN remains for WeChat binding and BLE auth.
- **No "merged" QR code.** WeChat only accepts `rcam://pair`, the iOS camera only accepts the `WIFI:` scheme; they cannot share one code. So there are two: join Wi-Fi, bind device. Android phones can scan the Wi-Fi code too, but most only recognise it without joining — the reliable paths are WeChat's scanner or BLE inside the Mini Program.
- **The hotspot password cannot be chosen.** Android's `startLocalOnlyHotspot` generates it randomly and exposes no setter; without root it cannot be changed. Pinning it to `88888888` would mean switching to a manually started system hotspot, i.e. turning it on by hand after every boot — rejected.
- **No album in the Mini Program** (see 4.3.5).
- **No auto-connect on cold start.** The Mini Program opens on the device list and waits for a tap, so it never grabs the camera behind your back.
- **No preview while recording.** Some devices refuse to bind `VideoCapture` and `ImageAnalysis` together. Better no frames than a failed recording.

## 7. Acceptance criteria (current build)

- `/api/v1/status` returns `idle` within 2 seconds of a cold start; the screen shows the address and two status chips.
- Opening `/ui` in a browser logs in with no pairing prompt; preview, shutter and album all work.
- Multi-select download yields one zip; deleting also removes the system gallery copy.
- Pressing the shutter on the web page makes the camera screen flash, the shutter key bounce, and the label read "已拍照".
- Binding one camera produces one row; re-binding from another phone does not duplicate it.
- Returning to the Mini Program after 10 seconds in the background reconnects and re-enables the buttons; until then they are greyed out.
- Stop recording to ready-to-record again in under a second.
- Toggling the service off and on does not ANR.
- 28 JVM unit tests green; all three repositories build (iOS via CI).

## 8. Not done yet

- Long-session device testing of the Mini Program BLE link.
- Running the iOS app on a real device (CI builds the simulator target only).
- Verifying boot auto-start across a real reboot.
- One-shot recovery for a wedged capture: the first shot after a force-stop can wait 20 seconds and time out; restarting the app fixes it.
- Aligning the package name `com.lzzyha.rcam` with the display name "CLK相机" (renaming would break upgrades of installed builds).
- Time-lapse, segmented recording, remote exposure/white balance.
