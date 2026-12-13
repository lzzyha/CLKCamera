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

204，无 body。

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