# RCam 协议 v1

相机端（A，Android）与遥控端（B，iOS/Android）之间的接口约定。两个仓库各存一份，修改时必须同步。

## 1. 传输

- HTTP/1.1，默认端口 `8765`（被占用时依次尝试 8766…8770，实际端口通过二维码 / 设备屏幕 / mDNS 获得）。
- 明文 HTTP，仅用于局域网。每个请求一个连接（`Connection: close`），预览流是长连接。
- 请求/响应 body 均为 UTF-8 JSON，`Content-Type: application/json`。
- 无 cookie、无重定向。

## 2. 发现与配对

1. 相机端启动后开一个仅限本地的热点（LocalOnlyHotspot，SSID/密码显示在屏幕上），或让手机连同一个 Wi-Fi。
2. 相机端屏幕显示二维码，内容为：

```
rcam://pair?h=192.168.43.1&p=8765&d=<deviceId>&c=<6位配对码>&n=<设备名>&s=<热点SSID>&k=<热点密码>&v=1.0.0
```

| 参数 | 含义 |
| --- | --- |
| `h` / `p` | 相机 IP 与端口 |
| `d` | 设备 ID（Android ID） |
| `c` | 6 位配对码，配对成功后自动更换 |
| `n` | 设备名（Build.MODEL） |
| `s` / `k` | 热点 SSID 与密码（可选，用于自动入网） |
| `v` | 相机端版本 |

3. 也可以手动输入 IP + 配对码。
4. 相机端同时通过 mDNS 广播 `_rcam._tcp`，服务名即设备名，端口即 HTTP 端口。
5. `POST /api/v1/pair` 换取长期 token；之后所有请求带 `Authorization: Bearer <token>`（也接受 `X-RCam-Token`）。

配对码失败 8 次 / 60 秒后返回 `429`。token 可通过 `POST /api/v1/auth/rotate` 吊销重发。

## 3. 通用约定

成功响应直接返回资源 JSON。失败统一为：

```json
{"error": {"code": "invalid_pin", "message": "pairing code rejected"}}
```

| 状态码 | 场景 |
| --- | --- |
| 401 | 未带 token / token 失效 / 配对码错误（`invalid_pin`） |
| 404 | 资源不存在 |
| 409 | 相机忙（录像中拍照）或已经在录像 |
| 416 | Range 越界 |
| 429 | 配对尝试过多 |
| 503 | 预览帧尚未就绪 |

所有响应带 `Access-Control-Allow-Origin: *`，`OPTIONS` 返回 204，便于浏览器调试。

## 4. 接口

### GET /health（免鉴权）

```json
{"status":"ok","name":"Pixel_7","version":"1.0.0"}
```

### POST /api/v1/pair（免鉴权）

```json
{"pin":"123456","client":"iPhone"}
```

```json
{"token":"<64位hex>","deviceId":"...","deviceName":"Pixel_7","appVersion":"1.0.0"}
```

### GET /api/v1/info

```json
{
  "deviceId":"...","deviceName":"Pixel_7","model":"Google Pixel 7",
  "androidVersion":"14","appVersion":"1.0.0","port":8765,
  "ip":"192.168.43.1","wifiMode":"hotspot","ssid":"AndroidShare_1234",
  "capabilities":["preview","photo","video","gallery","settings","hotspot","delete"]
}
```

### GET /api/v1/status

```json
{"state":"idle","recordingMs":0,"battery":86,"storageFreeBytes":21474836480,"previewFrames":1234,"lastError":""}
```

`state` 取 `idle` 或 `recording`。

### GET /api/v1/preview.mjpg?fps=10

`multipart/x-mixed-replace; boundary=rcamframe`，每帧：

```
--rcamframe\r\n
Content-Type: image/jpeg\r\n
Content-Length: <n>\r\n
\r\n
<jpeg bytes>\r\n
```

`fps` 范围 1–30，默认取设备设置；`maxMs` 可限制单次流时长（默认 30 分钟）。录像期间不提供预览，返回 `503`。

### GET /api/v1/preview.jpg

单帧 JPEG（`image/jpeg`），用于快速取一张缩略图或调试。

### POST /api/v1/photo

```json
{"media": {"id":"IMG_20261213_101500_123.jpg","name":"IMG_20261213_101500_123.jpg","type":"photo","mime":"image/jpeg","size":3211234,"createdAt":1765588500000,"width":4000,"height":3000,"durationMs":0,"thumbUrl":"/api/v1/media/IMG_.../thumb","fileUrl":"/api/v1/media/IMG_.../file"}}
```

录像中请求返回 `409`。

### POST /api/v1/record/start

```json
{"state":"recording"}
```

### POST /api/v1/record/stop

```json
{"media": {...},"durationMs":8420}
```

### GET /api/v1/media?offset=0&limit=60

```json
{"total":42,"offset":0,"limit":60,"items":[{"id":"...","name":"...","type":"video","mime":"video/mp4","size":123,"createdAt":1765588500000,"width":1920,"height":1080,"durationMs":8420,"thumbUrl":"/api/v1/media/<id>/thumb","fileUrl":"/api/v1/media/<id>/file"}]}
```

按时间倒序。`id` 即文件名，只允许 `[A-Za-z0-9._-]`。

### GET /api/v1/media/{id}

```json
{"media": {...}}
```

### GET /api/v1/media/{id}/thumb

JPEG 缩略图（长边 420px），带 `ETag`，支持 `If-None-Match` → 304。

### GET /api/v1/media/{id}/file

原始文件，`Accept-Ranges: bytes`，支持单区间 `Range: bytes=start-end` 与后缀区间 `bytes=-n`，成功返回 206 + `Content-Range`；越界返回 416 + `Content-Range: bytes */<size>`。带 `Content-Disposition: attachment`。

### DELETE /api/v1/media/{id}

204，无 body。同时会删掉发布到系统相册的同名副本（`Pictures/CLK相机`、`Movies/CLK相机` 下的 MediaStore 记录），避免留下孤儿文件。

### GET /api/v1/media.zip?ids=a,b,c

按 `ids` 逐个把原始文件流式打进一个 zip，返回 `Content-Type: application/zip` + `Content-Disposition: attachment; filename="CLK_<时间戳>.zip"`。服务端不落临时文件，因此响应没有 `Content-Length`，靠 `Connection: close` 结束。`ids` 用英文逗号分隔，token 可走 `?t=`。

### GET / PUT /api/v1/settings

```json
{"photoQuality":92,"videoQuality":"FHD","previewFps":10,"previewWidth":960,"recordAudio":false}
```

PUT 传部分字段即可，服务端做范围校验（quality 50–100，fps 1–30，width 480–1920，videoQuality ∈ HD/FHD/UHD/SD）。

### 热点

- `GET /api/v1/hotspot`
- `POST /api/v1/hotspot/start`
- `POST /api/v1/hotspot/stop`

```json
{"enabled":true,"ssid":"AndroidShare_1234","password":"abcd1234","ip":"192.168.43.1","message":"热点已开启"}
```

### 配对信息

- `GET /api/v1/pairing` → `{"pin","qr","hotspot","ip","port"}`
- `POST /api/v1/pairing/refresh` → 重新生成配对码与二维码内容

## 5. 兼容性

- 所有字段只增不改；客户端忽略未知字段。
- 版本号在 `info.appVersion`，二维码里也有 `v`。
- 1.x 内保持端口与路径不变。
## 6. 蓝牙控制通道（BLE GATT）

给微信小程序等无法访问自定义域名的客户端使用。BLE 只传指令和元数据（约 1 KB/s），照片、视频、实时预览仍走上面的 HTTP 接口。

### 6.1 服务与特征

| 用途 | UUID |
| --- | --- |
| Service | `7A1C0001-5B6E-4D2A-9F10-2C8A1B3D4E5F` |
| Command（写） | `7A1C0002-5B6E-4D2A-9F10-2C8A1B3D4E5F` |
| Event（Notify/Read） | `7A1C0003-5B6E-4D2A-9F10-2C8A1B3D4E5F` |

广播包含 Service UUID，扫描响应里带设备名。小程序用 `wx.startBluetoothDevicesDiscovery({services:[...]})` 过滤。

### 6.2 报文

命令和事件都是 **UTF-8 文本 + `\n` 结尾**，一行一条；事件超过 120 字节时按序拆成多个 notification，客户端按 `\n` 拼接。

命令（写 Command 特征）：

| 命令 | 说明 |
| --- | --- |
| `HELLO` | 拿到设备名、IP、端口（不需要鉴权） |
| `AUTH <6位配对码>` | 鉴权，成功后同一连接内不再需要口令 |
| `PING` | 心跳 |
| `STATUS` | 查询状态 |
| `PHOTO` | 拍照 |
| `REC START` / `REC STOP` | 开始 / 停止录像 |
| `MEDIA <offset> <limit>` | 拉相册列表，limit 上限 20 |
| `DEL <id>` | 删除一个文件 |

事件（Notify Event 特征）：

```text
HELLO {"n":"OPPO_Find_N2_Flip","id":"123456","v":"1.0.0","ip":"192.168.43.1","p":8765,"m":"pin"}
AUTH OK <token>
AUTH BAD <剩余次数>        // 连续 3 次错误后断开
AUTH WAIT                  // 触发限速，断开
ST {"state":"idle","ms":0,"bat":76,"free":8589934592,"err":""}
OK PHOTO {"i":"IMG_20261213_170726_123.jpg","t":"p","s":1843200,"c":1765616846000,"d":0,"w":4000,"h":3000}
OK RECSTART
OK RECSTOP {"i":"VID_...mp4","t":"v","s":52428800,"c":...,"d":6200,"w":1920,"h":1080}
OK MEDIA <总数>
MI {…}                     // 每个文件一行，字段与 OK PHOTO 一致
OK DEL <id>
ERR AUTH | BUSY | CAMERA | NOREC | NOTFOUND | PIN | CMD | INTERNAL
```

`AUTH OK` 返回的 token 就是 HTTP 的 Bearer token，可以直接拼在图片地址上：`http://<ip>:<port>/api/v1/media/<id>/thumb?t=<token>`。`?t=` 是专门给 `<image>`、`<video>` 这类不能自定义请求头的标签用的。

### 6.3 设计取舍

- 不通过蓝牙传图片：MTU 23~185 字节、有效速率约 1 KB/s，一张 2 MB 照片要半小时。缩略图也只适合 1 KB 级别的"拍到没有"提示，实用价值低于直接走 Wi-Fi。
- 录像状态由相机端自行维护，小程序断连、切后台都不影响录制，重连后 `STATUS` 就能拿到已录时长。
