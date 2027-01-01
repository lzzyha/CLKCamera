# CLKCamera · Android camera node ("CLK Camera")

Turns a retired flip phone into a remote-controllable camera. It starts its service on boot and brings the viewfinder straight up on the cover display, raises its own Wi-Fi hotspot (or shares a router with your phone), and serves HTTP so a web page, a WeChat Mini Program or the iOS app can preview, shoot, record, browse and download.

The current primary unit is a **converted vivo X Flip** (V2256A / PD2256, Android 15, inner screen removed, only the 682×422 cover panel in use). Device specifics, new-machine deployment and every disproven approach live in [docs/交接.md](docs/交接.md) (Chinese).

There is nothing remote-specific in the camera: any HTTP client can drive it (see [docs/PROTOCOL.md](docs/PROTOCOL.md)). The Mini Program talks BLE GATT instead.

## Docs

- Requirements and trade-offs: [docs/REQUIREMENTS.en.md](docs/REQUIREMENTS.en.md) · [中文](docs/需求说明.md)
- Architecture and implementation: [docs/DESIGN.en.md](docs/DESIGN.en.md) · [中文](docs/设计说明.md)
- HTTP and BLE protocol: [docs/PROTOCOL.md](docs/PROTOCOL.md)
- **Handoff / new machine / device specifics: [docs/交接.md](docs/交接.md) (single handoff entry, Chinese)**

## Features

- **Ready on launch.** The foreground service starts with the app and recovers after a reboot or a system kill (`BootReceiver` retries three times to cover permissions and channels that are not ready right after boot), and brings the viewfinder straight up on the cover display — no manual tap needed.
- **Viewfinder.** CameraX `ImageAnalysis` → JPEG → `multipart/x-mixed-replace` (MJPEG), 10 fps at 960 wide by default, configurable.
- **Photo / video.** `ImageCapture` and `VideoCapture` (FHD default; HD/UHD available). Recording runs on its own `rcam-video` thread, so stop-to-ready is about 0.2–0.4s. Stills up to 4032×3024.
- **0.6x ultra-wide.** Two vertically stacked zoom pills: 0.6x / 1x. Choosing 4K pins the main sensor (1x and up, 0.6x temporarily unavailable); switching back to FHD restores it automatically.
- **Time-lapse / loop recording.** Time-lapse at 2/5/10/30s; dashcam-style loop with fixed segments (1/3/5 min) and oldest-first eviction against a 1/2/4/8 GB budget. Mutually exclusive; tap the badge to stop.
- **Tap-to-focus / metering + EV.** Tap to focus, long-press to lock AE/AF, glass EV slider above the focus ring using the HAL's real range.
- **Remote shutter feedback.** A shutter from any source makes the camera screen flash white, bounce the shutter key and show "已拍照".
- **Album.** List, thumbnails, original download (Range supported), delete. The web page lists the **whole device gallery** — existing photos, screenshots, downloads and videos included, not just what this app shot. Deleting is limited to this app's own media; other entries tell you to delete them on the phone. Shots are published to the system album "CLK相机".
- **Web console.** `http://IP:8765/` — the root path *is* the console (`/ui` kept for compatibility). Works as soon as it is opened, no pairing code; multi-select zip download, bulk delete, swipeable viewer with preloading, plus remote quality / fps / stabilization / white balance / zoom / focus / EV and time-lapse / loop start-stop.
- **BLE control.** A built-in GATT peripheral (service `7A1C0001-…`) lets the Mini Program pair, shoot, record and read album metadata; media still travels over HTTP.
- **Pairing.** One scan binds the device and returns a long-lived token (rotatable, revocable); wrong PINs are rate-limited.
- **Visible state.** Three status lamps top-left (service / remote / web), colored when live and grey when not, with an `IP:port` line beneath. The whole lamp area is tappable and opens the info/QR card. Bottom-left: a four-segment battery cell plus percentage, with a filling animation while charging.
- **Action-cam kiosk mode.** Makes itself the default HOME so a boot lands on the viewfinder instead of a launcher; a KernelSU watchdog keeps re-asserting it (vivo's launchers fight for the cover panel). One button exits back to the stock launcher.
- **Network.** `LocalOnlyHotspot`, or share a router with the phone; mDNS advertises `_rcam._tcp`.
- **Always on.** Foreground service plus `PARTIAL_WAKE_LOCK`; the notification shows the address.

## Build

JDK 17 and Android SDK 34 (platform 34 + build-tools 34.0.0):

```bash
export JAVA_HOME=/path/to/jdk17
export ANDROID_HOME=/path/to/android-sdk
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest     # 40 JVM tests, no device needed
```

Output: `app/build/outputs/apk/spoofpd/debug/app-spoofpd-debug.apk`

**★ The shipping identity is `com.vivo.camera2pd` (the `spoofpd` flavor — default and the only enabled one).**
The vivo camera HAL gates the ultra-wide physical stream on the caller package name: under
`com.lzzyha.rcam` every 0.6x frame is painted black, while the whitelisted `com.vivo.camera2pd`
gets a real picture with zero code changes (evidence in [docs/交接.md](docs/交接.md) §8).
The Kotlin namespace is still `com.lzzyha.rcam`, so the main activity component is
`com.vivo.camera2pd/com.lzzyha.rcam.ui.MainActivity`.

`plain` (`com.lzzyha.rcam`) is an A/B control only and is not built by default. Opt in explicitly:

```bash
./gradlew :app:assemblePlainDebug -PclkAbFlavors=true
```

Installing (a plain `adb install` stalls on vivo's manual confirmation dialog):

```bash
# With root: silent install
adb push app/build/outputs/apk/spoofpd/debug/app-spoofpd-debug.apk /data/local/tmp/clk.apk
adb shell "su -c 'pm install -r -g /data/local/tmp/clk.apk'"
# Without root: the script auto-taps vivo's installer confirmation
python tools/vivo_install.py
```

The debug build uses the default debug key and installs directly; configure a release key before distributing.

## Using it

1. Grant camera, notifications and "nearby devices" (needed for the hotspot on Android 13+) on first launch.
2. The service starts by itself. Three status lamps and `IP:port` sit top-left; **tap the lamp area** to open the info card, where two QR codes sit side by side (left: bind the Mini Program with WeChat; right: join the hotspot).
3. Web: join the camera hotspot (or the same Wi-Fi) and open `http://IP:8765/`; no pairing code needed.
4. Mini Program: scan the left QR code to bind, then tap Connect to shoot; use "copy web address" for the live view.
5. The "调校" key (top right) opens the capture-settings sheet. The info card holds the service / hotspot / start-on-boot switches plus the enter/exit action-cam-mode buttons.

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

- `assembleDebug` passes (AGP 8.5.2 / Kotlin 1.9.24 / compileSdk 34); the APK's package is `com.vivo.camera2pd`.
- **40 JVM tests** pass (`ApiRoutesTest` 28 + `BleProtocolTest` 7 + `OrientationMathTest` 5): auth and pairing limits, 401s, album listing, Range 206/416, delete, settings validation, photo/record state machine, MJPEG framing, CORS, `?t=` auth, the built-in page, BLE protocol, orientation math.
- Real device (converted vivo X Flip / Android 15 / 682×422 cover panel): cold start with live preview, real 0.6x ultra-wide frames (avgY ≈ 97–133), 4032×3024 stills, 4K recording returning to idle after stop, loop 10s × 2 segments, time-lapse 2s × 3 shots, web login and multi-select, delete propagation to the system gallery, whole-device gallery listing, remote shutter feedback, no ANR when toggling the service, boot straight to the cover viewfinder.
- The protocol and album paths were also verified earlier on a Lenovo TB322FC / Android 16.

## Known limits

- After a force-stop the first photo can hang until the 20s timeout (half-dead HAL). **A fallback is in place**: the first failure force-rebuilds the session and retries exactly once.
- **The remote MJPEG preview necessarily freezes while recording** (a HAL limit on this unit). `/status` reports `previewLive=false` and the web page shows "recording · preview paused" instead of pretending the still frame is live.
- **60fps is unobtainable**: both logical cameras cap the standard `aeAvailableTargetFpsRanges` at 30; 60fps goes through vivo's private EIS path. The option stays but downgrades honestly with a notice.
- **4K and 0.6x are mutually exclusive**: the logical camera carrying the ultra-wide only reaches FHD, so 4K pins the main sensor.
- Photos carry **no GPS Exif** (location writing is not implemented; `ACCESS_FINE_LOCATION` is only for Wi-Fi/hotspot on Android 12 and below).
- Photo and preview share the camera: shooting during recording returns 409.
- Background survival depends on the OEM ROM; keep it charging with battery optimisation off for long sessions.
- Plain HTTP on the LAN: trusted networks only; the token and PIN are the only access control.
- The pre-record rolling buffer was **removed**: maintenance cost exceeded its value, and it will not be reimplemented.

## License

MIT, see [LICENSE](LICENSE).
