# RmtCameraX · Android 相机端

把一台废旧手机（本项目用屏幕破裂的 OPPO 小折叠改造）变成可控的远程相机：开机后自建 Wi-Fi 热点，跑一个 HTTP 服务，供遥控端（RmtCameraY，iOS）预览画面、拍照、录像、浏览和下载相册。

相机端没有任何"遥控端专属"逻辑，任何能发 HTTP 请求的客户端都能接入，协议见 [docs/PROTOCOL.md](docs/PROTOCOL.md)。

## 功能

- **取景推流**：CameraX `ImageAnalysis` → JPEG → `multipart/x-mixed-replace`（MJPEG），默认 10 fps / 960 宽，可在设置里调。
- **拍照 / 录像**：CameraX `ImageCapture` / `VideoCapture`（FHD 默认，可切 HD/UHD/SD），文件写入应用私有外置目录，无需存储权限。
- **相册**：列表、缩略图（照片缩放、视频抽帧）、原始文件下载（支持 Range 断点续传）、删除。
- **网页控制台**：`http://IP:8765/ui` 是内置的移动端页面，iPhone Safari 打开就能预览、拍照、录像、看相册、下载，不需要装 App，也不需要 Apple 签名。
- **蓝牙控制**：内置 BLE GATT 外设（Service `7A1C0001-…`），微信小程序可以蓝牙配对、拍照、录像、拉相册元数据；图片和视频通过相机 HTTP 服务加载。协议见 [docs/PROTOCOL.md](docs/PROTOCOL.md) 第 6 节。
- **配对**：6 位配对码 + 二维码（含热点 SSID/密码），配对后发长期 token，可吊销；配对码错误限速。
- **网络**：`LocalOnlyHotspot` 自建热点（无需路由器），或与手机同连一个 Wi-Fi；mDNS 广播 `_rcam._tcp` 便于自动发现。
- **常驻**：前台服务 + `PARTIAL_WAKE_LOCK`，锁屏后继续工作；通知栏显示地址与配对码。

## 构建

需要 JDK 17 与 Android SDK 34：

```bash
export JAVA_HOME=/path/to/jdk17
export ANDROID_HOME=/path/to/android-sdk   # 需要 platform 34 + build-tools 34.0.0
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest          # 23 个 JVM 单元测试，不需要设备
```

产物：`app/build/outputs/apk/debug/app-debug.apk`，安装：

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Debug 包用 Android 默认调试签名，可直接安装；发布给他人使用请自行配置 release 签名。

## 使用

1. 首次打开授予相机、麦克风、通知、"附近设备"权限（Android 13+ 热点需要）。
2. 点"启动服务"。屏幕会显示二维码、配对码、`http://IP:端口`，以及自动开启的热点名称与密码。
3. 遥控端扫码即可自动入网并配对；也可以手动连接热点后输入 IP + 配对码。
4. 通知栏可查看地址/配对码，点"停止"结束服务。

热点由系统 `LocalOnlyHotspot` 提供，个别机型/系统会禁用（返回失败），此时改用"手机与相机连同一个路由器 Wi-Fi"即可；屏幕会给出提示。

## 目录

```
app/src/main/java/com/lzzyha/rcam/
├── core/          # 纯 JVM：HTTP 服务器、路由、鉴权、JSON、Range、API、内置网页
├── ble/           # BLE GATT 外设 + 文本协议（小程序控制通道）
├── node/          # CameraX 控制、相册仓库、热点、mDNS、状态
├── service/       # 前台服务，串起相机 + HTTP + 热点
└── ui/            # 设备上的状态页（二维码、配对码、按钮）
app/src/test/      # 用假 backend 驱动的接口/协议测试
docs/PROTOCOL.md   # 与 Y 端共享的协议
```

`core` 不依赖 Android，因此可以在普通 JVM 上把整条 HTTP 协议跑一遍；`node`/`service` 才是设备相关部分。

## 已经验证的部分

- `assembleDebug` 通过（AGP 8.5.2 / Kotlin 1.9.24 / compileSdk 34）。
- 23 个 JVM 单元测试通过，覆盖：鉴权与配对限速、401、相册列表、Range 206/416、删除、设置校验、拍照/录像状态机、MJPEG 多段帧、CORS、`?t=` 查询鉴权、内置网页、蓝牙协议（鉴权、三振出局、拍照、录像、相册分块、错误码）。
- 本机无可用模拟器（镜像下载只有约 100 KB/s），尚未做安装启动与实机联调；BLE 外设部分必须有真机才能验证。

## 已知限制

- 录像期间不提供 MJPEG 预览（部分机型不允许 `VideoCapture` 与 `ImageAnalysis` 并存），前端显示"录像中"。
- 拍照与预览共用相机，录像时拍照返回 409。
- 后台保活受各家 ROM 限制；已用前台服务 + WakeLock 尽量延长，长期使用建议插电并关闭电池优化。
- 未做局域网加密（HTTP 明文），请只在可信网络使用；token 与配对码是唯一的访问控制。

## 路线图

- [ ] 录像时低帧率预览
- [ ] 多客户端会话与"谁在控制"提示
- [ ] 断线自动重连的 UDP 广播发现（不依赖 mDNS）
- [ ] 相机参数（曝光、白平衡、变焦）远程调节
- [ ] 录像分段与循环覆盖

## 许可证

MIT，见 [LICENSE](LICENSE)。