# CLKCamera · 安卓相机端「CLK相机」

把一台废旧手机（本项目是一台内屏碎裂的 OPPO 小折叠，只剩 3 寸外屏）变成一台能远程控制的相机：开机自动起服务，自建 Wi-Fi 热点，跑一个 HTTP 服务，供网页、微信小程序、iOS App 预览画面、拍照、录像、浏览和下载相册。

相机端没有任何"某个遥控端专属"的逻辑：任何能发 HTTP 请求的客户端都能接入（协议见 [docs/PROTOCOL.md](docs/PROTOCOL.md)），微信小程序则通过蓝牙 GATT 控制。

## 文档

- 需求与取舍：[docs/需求说明.md](docs/需求说明.md) · [English](docs/REQUIREMENTS.en.md)
- 架构与实现：[docs/设计说明.md](docs/设计说明.md) · [English](docs/DESIGN.en.md)
- 接口与蓝牙协议：[docs/PROTOCOL.md](docs/PROTOCOL.md)

## 功能

- **开机即用**：App 启动即拉起前台服务；重启手机、被系统杀掉后重新打开都能自恢复（`BootReceiver` 三次重试兜住开机早期的权限/通道未就绪），并直接把取景器拉到外屏，不用手动点。
- **预录**：设置页开关（默认关）+ 5/10/15/30 秒缓冲。开启后按下录像快门的成片会包含按下前 N 秒的画面（无损拼接，不重编码）。外屏电池上方有个小图标指示状态：开了琥珀色、关了灰色，**点一下就能开关**。
- **取景**：CameraX `ImageAnalysis` → JPEG → `multipart/x-mixed-replace`（MJPEG），默认 10fps / 960 宽，可调。
- **拍照 / 录像**：`ImageCapture` / `VideoCapture`（默认 FHD，可切 HD/UHD/SD）。停止录像走独立 `rcam-video` 线程，停止到可再按约 0.2–0.4 秒。
- **远端快门也有反馈**：任何来源的快门都会让相机屏幕白光一闪、快门键回弹、文案变「已拍照」。
- **相册**：列表、缩略图、原文件下载（支持 Range）、删除。网页端列的是**整机图库**（手机里原有的照片、截图、下载的图片和视频都在），不只是本程序拍的；删除只对本程序拍的开放，其他条目提示到手机上删。照片/视频同时发布到系统相册「CLK相机」。
- **网页控制台**：`http://IP:8765/ui`，浏览器打开即用，不需要配对码；多选打包下载 zip、批量删除、查看器左右滑动切换并预加载。
- **蓝牙控制**：内置 BLE GATT 外设（Service `7A1C0001-…`），微信小程序可配对、拍照、录像、拉相册元数据；图片和视频仍走相机 HTTP 服务。
- **配对**：扫一次二维码即绑定，换长期 token（可轮换、可吊销）；配对码错误限速。
- **状态可见**：预览页两枚半透明胶囊显示「遥控器」「网页端」连接情况（绿点已连接），设置页显示蓝牙状态与遥控器数量。
- **网络**：`LocalOnlyHotspot` 自建热点，或与手机同连一个路由器；mDNS 广播 `_rcam._tcp`。
- **常驻**：前台服务 + `PARTIAL_WAKE_LOCK`，锁屏继续工作；通知栏显示地址。

## 构建

需要 JDK 17 与 Android SDK 34（platform 34 + build-tools 34.0.0）：

```bash
export JAVA_HOME=/path/to/jdk17
export ANDROID_HOME=/path/to/android-sdk
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest     # 28 个 JVM 单测，不需要设备
```

产物 `app/build/outputs/apk/debug/app-debug.apk`：

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Debug 包使用默认调试签名，可直接安装；对外分发请自备 release 签名。

## 使用

1. 首次打开授予相机、通知、"附近设备"权限（Android 13+ 建热点需要）。
2. 服务会自动启动，屏幕显示服务地址、两枚状态胶囊、两个二维码（上：连相机 Wi-Fi；下：微信扫码绑定）。
3. 网页：手机/电脑连上相机热点（或同一 Wi-Fi）后直接打开 `http://IP:8765/ui`，不需要配对码。
4. 小程序：微信扫下面的二维码绑定，之后点「连接」即可拍照录像；要看实时画面点「复制网页地址」。
5. 设置页（右上齿轮）用开关控制「相机服务运行」「开启热点」「开机自动启动服务」。

热点由系统 `LocalOnlyHotspot` 提供，密码随机生成且无法修改（无 root 时无 API 可设）。个别机型会禁用热点，此时让手机和相机连同一个路由器 Wi-Fi 即可。

## 目录

```
app/src/main/java/com/lzzyha/rcam/
├── core/          # 纯 JVM：HTTP 服务器、路由、鉴权、JSON、Range、API、内置网页
├── ble/           # BLE GATT 外设 + 行文本协议（小程序通道）
├── node/          # CameraX 控制、相册仓库、热点、mDNS、全局状态
├── service/       # 前台服务，串起相机 + HTTP + 热点
└── ui/            # 设备屏幕界面（预览页 + 设置页）
app/src/test/      # 假 backend 驱动的接口/协议测试
docs/              # 协议、需求说明、设计说明（中英）
```

`core` 不依赖 Android，因此整条 HTTP 协议可以在普通 JVM 上跑测试；`node`/`service` 才是设备相关部分。

## 已验证

- `assembleDebug` 通过（AGP 8.5.2 / Kotlin 1.9.24 / compileSdk 34）。
- 28 个 JVM 单测通过：鉴权与配对限速、401、相册列表、Range 206/416、删除、设置校验、拍照/录像状态机、MJPEG 多帧、CORS、`?t=` 查询鉴权、内置网页、蓝牙协议。
- 真机（联想 TB322FC / Android 16）：冷启动出画面、网页登录与多选、拍照录像、删除联动系统图库、网页列出整机图库（共 15 项，含原有照片与视频）、远端快门反馈、缩略图进系统图库、开关服务不 ANR。

## 已知限制

- 强制停止进程后，第一次拍照偶尔会等 20 秒超时（HAL 半死），重启 App 即恢复；计划加超时后重建相机会话的兜底。
- 录像期间不提供 MJPEG 预览（部分机型不允许 `VideoCapture` 与 `ImageAnalysis` 并存）。
- 拍照与预览共用相机，录像时拍照返回 409。
- 后台保活受各家 ROM 限制，长期使用建议插电并关闭电池优化。
- 局域网明文 HTTP，请只在可信网络使用；token 与配对码是唯一访问控制。

## 许可证

MIT，见 [LICENSE](LICENSE)。
