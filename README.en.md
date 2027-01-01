# CLKCamera · Android camera node ("CLK Camera")

Turns a retired phone (here: an OPPO flip with a cracked inner screen, only the 3-inch outer display left) into a remote-controllable camera. It starts its service on boot, raises its own Wi-Fi hotspot, and serves HTTP so a web page, a WeChat Mini Program or the iOS app can preview, shoot, record, browse and download.

There is nothing remote-specific in the camera: any HTTP client can drive it (see [docs/PROTOCOL.md](docs/PROTOCOL.md)). The Mini Program talks BLE GATT instead.

## Docs

- Requirements and trade-offs: [docs/REQUIREMENTS.en.md](docs/REQUIREMENTS.en.md) · [中文](docs/需求说明.md)
- Architecture and implementation: [docs/DESIGN.en.md](docs/DESIGN.en.md) · [中文](docs/设计说明.md)
- HTTP and BLE protocol: [docs/PROTOCOL.md](docs/PROTOCOL.md)

## Features

- **Ready on launch.** The foreground service starts with the app and recovers after a reboot or a system kill (`BootReceiver` retries three times to cover permissions and channels that are not ready right after boot), and brings the viewfinder straight up on the cover display — no manual tap needed.
- **Pre-record.** A settings toggle (off by default) with a 5/10/15/30s buffer. When on, the saved clip includes the N seconds before the record shutter was pressed (lossless concat, no re-encode). A small lamp above the battery on the cover shows the state — amber when on, gray when off — and **a single tap toggles it**.
- **Viewfinder.** CameraX `ImageAnalysis` → JPEG → `multipart/x-mixed-replace` (MJPEG), 10 fps at 960 wide by default, configurable.
- **Photo / video.** `ImageCapture` and `VideoCapture` (FHD default; HD/UHD/SD available). Recording runs on its own `rcam-video` thread, so stop-to-ready is about 0.2–0.4s.
- **Remote shutter feedback.** A shutter from any source makes the camera screen flash white, bounce the shutter key and show "已拍照".
- **Album.** List, thumbnails, original download (Range supported), delete. The web page lists the **whole device gallery** — existing photos, screenshots, downloads and videos included, not just what this app shot. Deleting is limited to this app's own media; other entries tell you to delete them on the phone. Shots are published to the system album "CLK相机".
- **Web console.** `http://IP:8765/ui`, works as soon as it is opened — no pairing code; multi-select zip download, bulk delete, swipeable viewer with preloading.
- **BLE control.** A built-in GATT peripheral (service `7A1C0001-…`) lets the Mini Program pair, shoot, record and read album metadata; media still travels over HTTP.
- **Pairing.** One scan binds the device and returns a long-lived token (rotatable, revocable); wrong PINs are rate-limited.
- **Visible state.** Two translucent chips on the preview show remote and web presence (green dot when connected); settings shows BLE state and remote count.
- **Network.** `LocalOnlyHotspot`, or share a router with the phone; mDNS advertises `_rcam._tcp`.
- **Always on.** Foreground service plus `PARTIAL_WAKE_LOCK`; the notification shows the address.

## Build

JDK 17 and Android SDK 34 (platform 34 + build-tools 34.0.0):

```bash
export JAVA_HOME=/path/to/jdk17
export ANDROID_HOME=/path/to/android-sdk
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest     # 28 JVM tests, no device needed
```

Output: `app/build/outputs/apk/debug/app-debug.apk`

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The debug build uses the default debug key and installs directly; configure a release key before distributing.

## Using it

1. Grant camera, notifications and "nearby devices" (needed for the hotspot on Android 13+) on first launch.
2. The service starts by itself. The screen shows the address, two status chips and two QR codes (top: join camera Wi-Fi; bottom: bind with WeChat).
3. Web: join the camera hotspot (or the same Wi-Fi) and open `http://IP:8765/ui`; no pairing code needed.
4. Mini Program: scan the lower QR code to bind, then tap Connect to shoot; use "copy web address" for the live view.
5. Settings (gear, top right) has switches for service, hotspot and start-on-boot.

The hotspot comes from `LocalOnlyHotspot`: the password is random and cannot be set without root. Some devices disable it; in that case put the phone and the camera on the same router.

## Layout

```
app/src/main/java/com/lzzyha/rcam/
├── core/          # pure JVM: HTTP server, router, auth, JSON, Range, API, web page
├── ble/           # BLE GATT peripheral + line protocol (Mini Program)
├── node/          # CameraX control, media repository, hotspot, mDNS, state
├── service/       # foreground service wiring camera + HTTP + hotspot
└── ui/            # on-device screens (preview + settings)
app/src/test/      # fake-backend protocol and API tests
docs/              # protocol, requirements, design (zh + en)
```

## Verified

- `assembleDebug` passes (AGP 8.5.2 / Kotlin 1.9.24 / compileSdk 34).
- 28 JVM tests pass: auth and pairing limits, 401s, album listing, Range 206/416, delete, settings validation, photo/record state machine, MJPEG framing, CORS, `?t=` auth, the built-in page, BLE protocol.
- Real device (Lenovo TB322FC / Android 16): cold start with live preview, web login and multi-select, photo/video, delete propagation, web album listing the whole device gallery (15 items incl. existing photos and videos), remote shutter feedback, thumbnail opening the system gallery, no ANR when toggling the service.

## Known limits

- After a force-stop, the first photo can time out after 20 seconds (half-dead HAL); restarting the app recovers. A session rebuild on timeout is planned.
- No MJPEG preview while recording (some devices forbid `VideoCapture` together with `ImageAnalysis`).
- Photo and preview share the camera: shooting during recording returns 409.
- Background survival depends on the OEM ROM; keep it charging with battery optimisation off for long sessions.
- Plain HTTP on the LAN: trusted networks only; the token and PIN are the only access control.

## License

MIT, see [LICENSE](LICENSE).
