# CLKCamera · 安卓相机端「CLK相机」

把一台废旧折叠手机变成一台能远程控制的相机：开机自动起服务、直接把取景器拉到外屏，自建 Wi-Fi 热点（或与手机同连一个路由器），跑一个 HTTP 服务，供网页、微信小程序、iOS App 预览画面、拍照、录像、浏览和下载相册。

当前主力设备是 **vivo X Flip 改装机**（V2256A / PD2256，Android 15，拆内屏只用 682×422 外屏）。设备专项、换机部署与全部已证伪路线见 [docs/交接.md](docs/交接.md)。

相机端没有任何"某个遥控端专属"的逻辑：任何能发 HTTP 请求的客户端都能接入（协议见 [docs/PROTOCOL.md](docs/PROTOCOL.md)），微信小程序则通过蓝牙 GATT 控制。

## 文档

- 需求与取舍：[docs/需求说明.md](docs/需求说明.md) · [English](docs/REQUIREMENTS.en.md)
- 架构与实现：[docs/设计说明.md](docs/设计说明.md) · [English](docs/DESIGN.en.md)
- 接口与蓝牙协议：[docs/PROTOCOL.md](docs/PROTOCOL.md)
- **接手/换机/设备专项：[docs/交接.md](docs/交接.md)（唯一交接入口）**

## 功能

- **开机即用**：App 启动即拉起前台服务；重启手机、被系统杀掉后重新打开都能自恢复（`BootReceiver` 三次重试兜住开机早期的权限/通道未就绪），并直接把取景器拉到外屏，不用手动点。
- **取景**：CameraX `ImageAnalysis` → JPEG → `multipart/x-mixed-replace`（MJPEG），默认 10fps / 960 宽，可调。
- **拍照 / 录像**：`ImageCapture` / `VideoCapture`（默认 FHD，可切 HD/UHD）。停止录像走独立 `rcam-video` 线程，停止到可再按约 0.2–0.4 秒。照片最大 4032×3024。
- **0.6x 超广角**：竖排变焦胶囊 0.6x / 1x 两档。选 4K 时自动切主摄（1x 起，0.6x 暂不可用），切回 FHD 自动恢复。
- **延时拍摄 / 循环录像**：延时 2/5/10/30s；循环定长分段（1/3/5 分钟）+ 存满覆盖最旧（1/2/4/8 GB 预算）。两者互斥，徽章点按即停。
- **点按对焦 / 测光 + EV**：点按对焦，长按锁定 AE/AF，对焦框上方玻璃 EV 滑条（按 HAL 真实范围）。
- **远端快门也有反馈**：任何来源的快门都会让相机屏幕白光一闪、快门键回弹、文案变「已拍照」。
- **相册**：列表、缩略图、原文件下载（支持 Range）、删除。网页端列的是**整机图库**（手机里原有的照片、截图、下载的图片和视频都在），不只是本程序拍的；删除只对本程序拍的开放，其他条目提示到手机上删。照片/视频同时发布到系统相册「CLK相机」。
- **网页控制台**：`http://IP:8765/`（根路径直接就是控制页，`/ui` 保留兼容），浏览器打开即用，不需要配对码；多选打包下载 zip、批量删除、查看器左右滑动切换并预加载，还能远程调画质/帧率/防抖/白平衡/变焦/对焦/EV、起停延时与循环。
- **蓝牙控制**：内置 BLE GATT 外设（Service `7A1C0001-…`），微信小程序可配对、拍照、录像、拉相册元数据；图片和视频仍走相机 HTTP 服务。
- **配对**：扫一次二维码即绑定，换长期 token（可轮换、可吊销）；配对码错误限速。
- **状态可见**：预览页左上三枚状态灯（服务 / 遥控器 / 网页端），亮色=在线、灰色=离线，下方一行 `IP:端口`；整块灯区可点，打开信息/二维码卡片。左下角四格电池 + 百分比，充电时格子流动。
- **运动相机模式（kiosk）**：把自己设为默认 HOME，开机直达取景器、不返回桌面；由 KernelSU 看门狗持续重申（vivo 桌面会抢外屏）。可一键退出恢复系统桌面。
- **网络**：`LocalOnlyHotspot` 自建热点，或与手机同连一个路由器；mDNS 广播 `_rcam._tcp`。
- **常驻**：前台服务 + `PARTIAL_WAKE_LOCK`，锁屏继续工作；通知栏显示地址。

## 构建

需要 JDK 17 与 Android SDK 34（platform 34 + build-tools 34.0.0）：

```bash
export JAVA_HOME=/path/to/jdk17
export ANDROID_HOME=/path/to/android-sdk
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest     # 40 个 JVM 单测，不需要设备
```

产物 `app/build/outputs/apk/spoofpd/debug/app-spoofpd-debug.apk`。

**★ 出厂身份是 `com.vivo.camera2pd`（`spoofpd` flavor，默认且唯一启用）。**
vivo 相机 HAL 按调用方包名放行超广角物理流：`com.lzzyha.rcam` 下 0.6x 恒为纯黑帧，
换成 HAL 白名单里的 `com.vivo.camera2pd` 即正常出图，代码零改动（证据见 [docs/交接.md](docs/交接.md) §8）。
Kotlin 命名空间仍是 `com.lzzyha.rcam`，所以主 Activity 全名是
`com.vivo.camera2pd/com.lzzyha.rcam.ui.MainActivity`。

`plain`（`com.lzzyha.rcam`）只作 A/B 对照，默认不构建，需要时显式开启：

```bash
./gradlew :app:assemblePlainDebug -PclkAbFlavors=true
```

安装（vivo 的普通 `adb install` 会卡在人工确认框）：

```bash
# 有 root：直接静默安装
adb push app/build/outputs/apk/spoofpd/debug/app-spoofpd-debug.apk /data/local/tmp/clk.apk
adb shell "su -c 'pm install -r -g /data/local/tmp/clk.apk'"
# 无 root：脚本自动点掉 vivo 安装确认框
python tools/vivo_install.py
```

Debug 包使用默认调试签名，可直接安装；对外分发请自备 release 签名。

## 使用

1. 首次打开授予相机、通知、"附近设备"权限（Android 13+ 建热点需要）。
2. 服务会自动启动。屏幕左上显示三枚状态灯与 `IP:端口`；**点灯区**打开信息卡片，里面两个二维码横排（左：微信扫码绑定小程序；右：扫码连热点）。
3. 网页：手机/电脑连上相机热点（或同一 Wi-Fi）后直接打开 `http://IP:8765/`，不需要配对码。
4. 小程序：微信扫左边的二维码绑定，之后点「连接」即可拍照录像；要看实时画面点「复制网页地址」。
5. 右上「调校」开拍摄参数面板；信息卡片里有「相机服务运行」「开启热点」「开机自动启动服务」三个开关，以及进入/退出运动相机模式的按钮。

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

- `assembleDebug` 通过（AGP 8.5.2 / Kotlin 1.9.24 / compileSdk 34），产物包名 `com.vivo.camera2pd`。
- **40 个 JVM 单测**通过（`ApiRoutesTest` 28 + `BleProtocolTest` 7 + `OrientationMathTest` 5）：鉴权与配对限速、401、相册列表、Range 206/416、删除、设置校验、拍照/录像状态机、MJPEG 多帧、CORS、`?t=` 查询鉴权、内置网页、蓝牙协议、方向换算。
- 真机（vivo X Flip 改装机 / Android 15 / 682×422 外屏）：冷启动出画面、0.6x 超广角实景（avgY≈97–133）、拍照 4032×3024、4K 录像与停后回 idle、循环 10s×2 段、延时 2s×3 张、网页登录与多选、删除联动系统图库、整机图库列出、远端快门反馈、开关服务不 ANR、重启后开机直达外屏。
- 早期还曾在联想 TB322FC / Android 16 上验证过协议与相册链路。

## 已知限制

- 强制停止进程后第一次拍照可能挂到 20 秒超时（HAL 半死）。**已加兜底**：首次失败即强制重建会话并只重试一次。
- **录像期间远程 MJPEG 预览必然冻结**（本机 HAL 限制）。`/status` 的 `previewLive=false` 会让网页显示「录像中 · 预览暂停」，不假装直播。
- **60fps 拿不到**：两颗逻辑相机的标准 `aeAvailableTargetFpsRanges` 上限都是 30，60fps 走 vivo 私有 EIS 通道。选项保留但诚实降档并提示。
- **4K 与 0.6x 不可兼得**：超广角所在逻辑相机只到 FHD，选 4K 自动切主摄。
- 照片**不写 GPS Exif**（未实现定位写入，`ACCESS_FINE_LOCATION` 仅用于 Android 12 及以下的 Wi-Fi/热点）。
- 拍照与预览共用相机，录像时拍照返回 409。
- 后台保活受各家 ROM 限制，长期使用建议插电并关闭电池优化。
- 局域网明文 HTTP，请只在可信网络使用；token 与配对码是唯一访问控制。
- 预录（滚动缓冲）功能**已移除**，维护成本高于收益，不再实现。

## 许可证

MIT，见 [LICENSE](LICENSE)。
