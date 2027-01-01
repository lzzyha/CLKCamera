package com.lzzyha.rcam.core

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.Locale

/**
 * The complete HTTP API of the camera node (program A).
 *
 * The class is Android free on purpose: it can be exercised from plain JVM unit
 * tests with a fake [NodeBackend], which is how the protocol is verified here.
 */
class ApiRoutes(
    private val backend: NodeBackend,
    private val auth: AuthManager,
) {
    private val router = Router()

    init {
        register()
    }

    fun handle(request: HttpRequest): HttpResponse {
        if (request.method == "OPTIONS") {
            return HttpResponse(204, linkedMapOf(
                "Access-Control-Allow-Origin" to "*",
                "Access-Control-Allow-Methods" to "GET, POST, PUT, DELETE, OPTIONS",
                "Access-Control-Allow-Headers" to "Authorization, Content-Type, X-RCam-Token, Range",
                "Access-Control-Max-Age" to "600",
            ))
        }
        return router.dispatch(request)
    }

    private fun register() {
        // Mobile web UI: no app, no signature, no developer account needed.
        // Served at BOTH "/" (user: the link should work without /ui) and "/ui"
        // (kept so old bookmarks/QR codes keep working).
        val webUi: (HttpRequest, Map<String, String>) -> HttpResponse = { _, _ ->
            WebPresence.mark()
            HttpResponse(
                200,
                linkedMapOf(
                    "Content-Type" to "text/html; charset=utf-8",
                    "Cache-Control" to "no-store",
                    "X-Content-Type-Options" to "nosniff",
                ),
                // Opening the page on the LAN is the login: it ships with the token
                // baked in, so a desktop browser no longer asks for a pairing code.
                WebUiPage.html.replace("__RCAM_TOKEN__", auth.currentToken()).toByteArray(Charsets.UTF_8),
            )
        }
        router.get("/", webUi)
        router.get("/ui", webUi)

        router.get("/health") {
            _, _ -> HttpResponse.json(200, Json.obj(
                "status" to "ok",
                "name" to backend.deviceInfo().deviceName,
                "version" to backend.appVersion,
            ))
        }

        router.get("/api/v1/info") { req, _ ->
            authed(req) {
                val info = backend.deviceInfo()
                HttpResponse.json(200, Json.obj(
                    "deviceId" to info.deviceId,
                    "deviceName" to info.deviceName,
                    "model" to info.model,
                    "androidVersion" to info.androidVersion,
                    "appVersion" to info.appVersion,
                    "port" to info.port,
                    "ip" to info.ip,
                    "wifiMode" to info.wifiMode,
                    "ssid" to info.ssid,
                    "capabilities" to Json.rawArr(listOf("preview", "photo", "video", "gallery", "settings", "hotspot", "delete", "zoom", "focus", "ev", "interval", "loop")),
                ))
            }
        }

        router.post("/api/v1/pair") { req, _ ->
            val body = JsonParse.flatObject(req.bodyText())
            val pin = body["pin"] ?: req.param("pin") ?: ""
            when (auth.pair(pin)) {
                PairOutcome.OK -> {
                    val info = backend.deviceInfo()
                    HttpResponse.json(200, Json.obj(
                        "token" to auth.currentToken(),
                        "deviceId" to info.deviceId,
                        "deviceName" to info.deviceName,
                        "appVersion" to info.appVersion,
                    ))
                }
                PairOutcome.BAD_PIN -> HttpResponse.error(401, "invalid_pin", "pairing code rejected")
                PairOutcome.RATE_LIMITED -> HttpResponse.error(429, "rate_limited", "too many pairing attempts, wait a minute")
            }
        }

        router.post("/api/v1/auth/rotate") { req, _ ->
            authed(req) {
                HttpResponse.json(200, Json.obj("token" to auth.rotateToken()))
            }
        }

        router.get("/api/v1/pairing") { req, _ ->
            authed(req) {
                val hotspot = backend.hotspotState()
                HttpResponse.json(200, Json.obj(
                    "pin" to auth.currentPin(),
                    "qr" to backend.pairingQr(),
                    "hotspot" to hotspot.toJson(),
                    "ip" to backend.deviceInfo().ip,
                    "port" to backend.deviceInfo().port,
                ))
            }
        }

        router.post("/api/v1/pairing/refresh") { req, _ ->
            authed(req) {
                auth.newPinNow()
                HttpResponse.json(200, Json.obj(
                    "pin" to auth.currentPin(),
                    "qr" to backend.pairingQr(),
                ))
            }
        }

        router.get("/api/v1/status") { req, _ ->
            authed(req) {
                WebPresence.mark()
                val s = backend.status()
                HttpResponse.json(200, Json.obj(
                    "state" to s.state,
                    "recordingMs" to s.recordingMs,
                    "battery" to s.batteryPercent,
                    "storageFreeBytes" to s.storageFreeBytes,
                    "previewFrames" to s.previewFrames,
                    "lastError" to s.lastError,
                    "remoteCount" to s.remoteCount,
                    "galleryAvailable" to backend.galleryAvailable(),
                    "loopActive" to s.loopActive,
                    "loopSegments" to s.loopSegments,
                    "loopSec" to s.loopSec,
                    "prerecActive" to s.prerecActive,
                    "intervalActive" to backend.intervalActive(),
                    "intervalCount" to backend.intervalCount(),
                    "previewLive" to s.previewLive,
                ))
            }
        }

        // ---- remote camera controls: zoom / focus / EV / overlays / interval / loop ----

        router.get("/api/v1/camera") { req, _ ->
            authed(req) {
                val (zMin, zMax) = backend.zoomRange()
                val (evMin, evMax) = backend.evRange()
                HttpResponse.json(200, Json.obj(
                    "zoom" to backend.currentZoom(),
                    "zoomMin" to zMin,
                    "zoomMax" to zMax,
                    "ev" to backend.currentEv(),
                    "evMin" to evMin,
                    "evMax" to evMax,
                    "focusLocked" to backend.focusLocked(),
                    "grid" to backend.gridOn(),
                    "level" to backend.levelOn(),
                    "intervalActive" to backend.intervalActive(),
                    "intervalCount" to backend.intervalCount(),
                    "loopActive" to backend.loopActive(),
                    "loopSegments" to backend.loopSegments(),
                ))
            }
        }

        router.post("/api/v1/zoom") { req, _ ->
            authed(req) {
                val body = JsonParse.flatObject(req.bodyText())
                val ratio = (body["ratio"] ?: req.param("ratio"))?.toFloatOrNull()
                    ?: return@authed HttpResponse.error(400, "bad_request", "ratio required")
                if (backend.setZoom(ratio)) {
                    HttpResponse.json(200, Json.obj("zoom" to backend.currentZoom()))
                } else HttpResponse.error(409, "zoom_failed", "camera busy or zoom unavailable")
            }
        }

        router.post("/api/v1/focus") { req, _ ->
            authed(req) {
                val body = JsonParse.flatObject(req.bodyText())
                val x = (body["x"] ?: req.param("x"))?.toFloatOrNull()
                val y = (body["y"] ?: req.param("y"))?.toFloatOrNull()
                if (x == null || y == null) {
                    return@authed HttpResponse.error(400, "bad_request", "x and y (0..1) required")
                }
                val lock = (body["lock"] ?: req.param("lock"))?.toBooleanStrictOrNull() ?: false
                if (backend.focusAt(x, y, lock)) {
                    HttpResponse.json(200, Json.obj("focused" to true, "locked" to backend.focusLocked()))
                } else HttpResponse.error(409, "focus_failed", "camera busy or focus unavailable")
            }
        }

        router.post("/api/v1/focus/cancel") { req, _ ->
            authed(req) {
                backend.cancelFocus()
                HttpResponse.json(200, Json.obj("locked" to false))
            }
        }

        router.post("/api/v1/ev") { req, _ ->
            authed(req) {
                val body = JsonParse.flatObject(req.bodyText())
                val ev = (body["ev"] ?: req.param("ev"))?.toFloatOrNull()
                    ?: return@authed HttpResponse.error(400, "bad_request", "ev required")
                if (backend.setEv(ev)) {
                    HttpResponse.json(200, Json.obj("ev" to backend.currentEv()))
                } else HttpResponse.error(409, "ev_failed", "exposure compensation unavailable")
            }
        }

        router.post("/api/v1/overlay") { req, _ ->
            authed(req) {
                val body = JsonParse.flatObject(req.bodyText())
                body["grid"]?.toBooleanStrictOrNull()?.let { backend.setGridOn(it) }
                body["level"]?.toBooleanStrictOrNull()?.let { backend.setLevelOn(it) }
                HttpResponse.json(200, Json.obj("grid" to backend.gridOn(), "level" to backend.levelOn()))
            }
        }

        router.post("/api/v1/interval/start") { req, _ ->
            authed(req) {
                val body = JsonParse.flatObject(req.bodyText())
                val sec = (body["sec"] ?: req.param("sec"))?.toIntOrNull()
                    ?: backend.settings().intervalSec.takeIf { it > 0 } ?: 5
                if (backend.loopActive()) {
                    return@authed HttpResponse.error(409, "busy", "循环录像进行中")
                }
                if (backend.startInterval(sec)) {
                    HttpResponse.json(200, Json.obj("intervalActive" to true, "sec" to sec.coerceIn(2, 3600)))
                } else HttpResponse.error(409, "busy", "camera unavailable")
            }
        }

        router.post("/api/v1/interval/stop") { req, _ ->
            authed(req) {
                backend.stopInterval()
                HttpResponse.json(200, Json.obj("intervalActive" to false))
            }
        }

        router.post("/api/v1/loop/start") { req, _ ->
            authed(req) {
                if (backend.settings().loopSec <= 0) {
                    return@authed HttpResponse.error(400, "loop_off", "先在设置里把 loopSec 设为分段秒数（如 60）")
                }
                if (backend.status().state == "recording") {
                    return@authed HttpResponse.error(409, "busy", "已在录像中")
                }
                backend.stopInterval()
                if (backend.startLoop()) {
                    HttpResponse.json(200, Json.obj(
                        "loopActive" to true,
                        "loopSec" to backend.settings().loopSec,
                        "loopMaxMb" to backend.settings().loopMaxMb,
                    ))
                } else HttpResponse.error(409, "busy", "camera unavailable")
            }
        }

        router.post("/api/v1/loop/stop") { req, _ ->
            authed(req) {
                backend.stopLoop()
                HttpResponse.json(200, Json.obj("loopActive" to false, "segments" to backend.loopSegments()))
            }
        }

        router.get("/api/v1/preview.mjpg") { req, _ -> preview(req) }

        router.get("/api/v1/preview.jpg") { req, _ ->
            authed(req) {
                val frame = backend.currentFrame()
                    ?: return@authed HttpResponse.error(503, "preview_unavailable", "no frame captured yet")
                HttpResponse(200, linkedMapOf(
                    "Content-Type" to "image/jpeg",
                    "Content-Length" to frame.data.size.toString(),
                ), frame.data)
            }
        }

        router.post("/api/v1/photo") { req, _ ->
            authed(req) {
                try {
                    val entry = backend.capturePhoto()
                    HttpResponse.json(201, Json.obj("media" to Json.raw(entry.toJson())))
                } catch (e: IllegalStateException) {
                    HttpResponse.error(409, "busy", e.message ?: "camera busy")
                } catch (e: Exception) {
                    HttpResponse.error(500, "capture_failed", e.message ?: "capture failed")
                }
            }
        }

        router.post("/api/v1/record/start") { req, _ ->
            authed(req) {
                try {
                    if (!backend.startRecording()) {
                        HttpResponse.error(409, "busy", "already recording or camera unavailable")
                    } else {
                        HttpResponse.json(200, Json.obj("state" to "recording"))
                    }
                } catch (e: IllegalStateException) {
                    HttpResponse.error(409, "busy", e.message ?: "camera busy")
                } catch (e: Exception) {
                    HttpResponse.error(500, "record_failed", e.message ?: "could not start recording")
                }
            }
        }

        router.post("/api/v1/record/stop") { req, _ ->
            authed(req) {
                try {
                    val entry = backend.stopRecording()
                    if (entry == null) {
                        HttpResponse.error(409, "not_recording", "no recording in progress")
                    } else {
                        HttpResponse.json(200, Json.obj(
                            "media" to Json.raw(entry.toJson()),
                            "durationMs" to entry.durationMs,
                        ))
                    }
                } catch (e: Exception) {
                    HttpResponse.error(500, "record_failed", e.message ?: "could not stop recording")
                }
            }
        }

        router.get("/api/v1/media") { req, _ ->
            authed(req) {
                val offset = req.paramInt("offset", 0).coerceAtLeast(0)
                val limit = req.paramInt("limit", 60).coerceIn(1, 200)
                val (total, items) = backend.listMedia(offset, limit)
                HttpResponse.json(200, Json.obj(
                    "total" to total,
                    "offset" to offset,
                    "limit" to limit,
                    "items" to Json.rawArr(items.map { Json.raw(it.toJson()) }),
                ))
            }
        }

        router.get("/api/v1/media/:id") { req, params ->
            authed(req) {
                val entry = backend.mediaEntry(params["id"] ?: "")
                    ?: return@authed HttpResponse.error(404, "not_found", "unknown media id")
                HttpResponse.json(200, Json.obj("media" to Json.raw(entry.toJson())))
            }
        }

        router.get("/api/v1/media/:id/thumb") { req, params ->
            authed(req) {
                val id = params["id"] ?: ""
                val file = backend.mediaThumb(id)
                    ?: return@authed HttpResponse.error(404, "not_found", "no thumbnail for $id")
                val etag = "${file.length()}-${file.lastModified()}"
                if (req.header("if-none-match") == "\"$etag\"") {
                    return@authed HttpResponse(304, linkedMapOf("ETag" to "\"$etag\""))
                }
                HttpServer.fileResponse(file, null, "image/jpeg", etag)
            }
        }

        router.get("/api/v1/media/:id/file") { req, params ->
            authed(req) {
                val id = params["id"] ?: ""
                val entry = backend.mediaEntry(id)
                    ?: return@authed HttpResponse.error(404, "not_found", "unknown media id")
                val length = backend.mediaLength(id)
                    ?: return@authed HttpResponse.error(404, "not_found", "file missing")
                val etag = backend.mediaEtag(id) ?: "${entry.size}-$length"
                val header = req.header("if-none-match")
                if (header == "\"$etag\"" && req.header("range") == null) {
                    return@authed HttpResponse(304, linkedMapOf("ETag" to "\"$etag\""))
                }
                val range = ByteRange.parse(req.header("range"), length)
                if (range == null && req.header("range") != null) {
                    return@authed HttpResponse(416, linkedMapOf("Content-Range" to "bytes */$length"))
                }
                val extra = mapOf("Content-Disposition" to "attachment; filename=\"${entry.name}\"")
                val file = backend.mediaFile(id)
                if (file != null) {
                    HttpServer.fileResponse(
                        file = file,
                        range = range,
                        contentType = entry.mime,
                        etag = etag,
                        extraHeaders = extra,
                    )
                } else {
                    // System gallery item: stream straight out of MediaStore.
                    HttpServer.streamResponse(
                        open = { backend.mediaStream(id) },
                        length = length,
                        range = range,
                        contentType = entry.mime,
                        etag = etag,
                        extraHeaders = extra,
                    )
                }
            }
        }

        // Multi-select download: one zip keeps iOS Safari from blocking a burst of downloads.
        router.get("/api/v1/media.zip") { req, _ ->
            authed(req) {
                val ids = (req.param("ids") ?: "")
                    .split(',')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                if (ids.isEmpty()) return@authed HttpResponse.error(400, "bad_request", "ids required")
                val picks = ids.mapNotNull { id ->
                    backend.mediaEntry(id)?.let { id to it }
                }
                if (picks.isEmpty()) return@authed HttpResponse.error(404, "not_found", "no files")
                val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
                HttpResponse(
                    200,
                    linkedMapOf(
                        "Content-Type" to "application/zip",
                        "Content-Disposition" to "attachment; filename=\"CLK_$stamp.zip\"",
                    ),
                ).apply {
                    streamer = { out ->
                        val buffer = ByteArray(64 * 1024)
                        val zip = java.util.zip.ZipOutputStream(java.io.BufferedOutputStream(out, 64 * 1024))
                        try {
                            for ((id, entry) in picks) {
                                runCatching {
                                    zip.putNextEntry(java.util.zip.ZipEntry(entry.name))
                                    backend.mediaStream(id)?.use { input ->
                                        while (true) {
                                            val read = input.read(buffer)
                                            if (read <= 0) break
                                            zip.write(buffer, 0, read)
                                        }
                                    }
                                    zip.closeEntry()
                                }
                            }
                            zip.finish()
                        } finally {
                            runCatching { zip.flush() }
                        }
                    }
                }
            }
        }

        router.delete("/api/v1/media/:id") { req, params ->
            authed(req) {
                val id = params["id"] ?: ""
                if (backend.deleteMedia(id)) HttpResponse.empty(204)
                else if (backend.isSystemMedia(id)) {
                    HttpResponse.error(409, "read_only", "系统相册里的其他照片需要在手机上删除")
                } else HttpResponse.error(404, "not_found", "unknown media id")
            }
        }
        router.get("/api/v1/settings") { req, _ ->
            authed(req) { HttpResponse.json(200, backend.settings().toJson()) }
        }

        router.put("/api/v1/settings") { req, _ ->
            authed(req) {
                val current = backend.settings()
                val body = JsonParse.flatObject(req.bodyText())
                val updated = current.copy(
                    photoQuality = body["photoQuality"]?.toIntOrNull() ?: current.photoQuality,
                    videoQuality = body["videoQuality"] ?: current.videoQuality,
                    previewFps = body["previewFps"]?.toIntOrNull() ?: current.previewFps,
                    previewWidth = body["previewWidth"]?.toIntOrNull() ?: current.previewWidth,
                    recordAudio = body["recordAudio"]?.toBooleanStrictOrNull() ?: current.recordAudio,
                    videoFps = body["videoFps"]?.toIntOrNull() ?: current.videoFps,
                    stabilization = body["stabilization"]?.toBooleanStrictOrNull() ?: current.stabilization,
                    whiteBalance = body["whiteBalance"] ?: current.whiteBalance,
                    intervalSec = body["intervalSec"]?.toIntOrNull() ?: current.intervalSec,
                    loopSec = body["loopSec"]?.toIntOrNull() ?: current.loopSec,
                    loopMaxMb = body["loopMaxMb"]?.toIntOrNull() ?: current.loopMaxMb,
                    prerecOn = body["prerecOn"]?.toBooleanStrictOrNull() ?: current.prerecOn,
                    prerecSec = body["prerecSec"]?.toIntOrNull() ?: current.prerecSec,
                ).sanitized()
                backend.updateSettings(updated)
                HttpResponse.json(200, updated.toJson())
            }
        }

        router.post("/api/v1/hotspot/start") { req, _ ->
            authed(req) {
                val state = backend.startHotspot()
                HttpResponse.json(if (state.enabled) 200 else 500, state.toJson())
            }
        }

        router.post("/api/v1/hotspot/stop") { req, _ ->
            authed(req) {
                val state = backend.stopHotspot()
                HttpResponse.json(200, state.toJson())
            }
        }

        router.get("/api/v1/hotspot") { req, _ ->
            authed(req) { HttpResponse.json(200, backend.hotspotState().toJson()) }
        }

        registerDebug()
    }

    /**
     * Debug-only 0.6x / SAT probe endpoints. In release builds [DebugProbe.available]
     * is false and every route answers 404, so nothing here is reachable in production.
     */
    private fun registerDebug() {
        val probe = backend.debugProbe()
        fun gated(block: () -> String): HttpResponse =
            if (!probe.available) HttpResponse.error(404, "not_found", "debug probe not available")
            else runCatching { HttpResponse.json(200, block()) }
                .getOrElse { HttpResponse.error(500, "probe_failed", it.message ?: it.javaClass.simpleName) }

        router.get("/api/v1/debug/sat/info") { req, _ -> authed(req) { gated { probe.info() } } }
        router.get("/api/v1/debug/sat/keys") { req, _ -> authed(req) { gated { probe.keys(req.param("filter")) } } }
        router.get("/api/v1/debug/sat/attach") { req, _ -> authed(req) { gated { probe.attach() } } }
        router.post("/api/v1/debug/sat/attach") { req, _ ->
            authed(req) { gated { probe.attachSet(JsonParse.flatObject(req.bodyText())) } }
        }
        router.post("/api/v1/debug/sat/raw") { req, _ ->
            authed(req) { gated { probe.rawRun(JsonParse.flatObject(req.bodyText())) } }
        }
        router.post("/api/v1/debug/sat/raw/close") { req, _ -> authed(req) { gated { probe.rawClose() } } }
        router.get("/api/v1/debug/sat/raw/sample") { req, _ -> authed(req) { gated { probe.rawSample() } } }
    }

    private fun preview(request: HttpRequest): HttpResponse {
        if (!auth.isAuthorized(request)) {
            return HttpResponse.error(401, "unauthorized", "invalid or missing token")
        }
        val settings = backend.settings()
        val fps = request.paramInt("fps", settings.previewFps).coerceIn(1, 30)
        val maxMs = request.paramInt("maxMs", 1_800_000).toLong()
        val boundary = "rcamframe"
        val response = HttpResponse(200, linkedMapOf(
            "Content-Type" to "multipart/x-mixed-replace; boundary=$boundary",
            "Cache-Control" to "no-cache, no-store, must-revalidate",
            "Pragma" to "no-cache",
            "Connection" to "close",
        ))
        response.streamer = { out -> streamFrames(out, boundary, fps, maxMs) }
        return response
    }

    private fun streamFrames(out: OutputStream, boundary: String, fps: Int, maxMs: Long) {
        val frameGapMs = (1000L / fps).coerceAtLeast(20L)
        val deadline = System.currentTimeMillis() + maxMs
        var lastSeq = -1L
        var lastSent = 0L
        try {
            while (System.currentTimeMillis() < deadline && !Thread.currentThread().isInterrupted) {
                val frame = backend.currentFrame()
                if (frame == null) {
                    Thread.sleep(40)
                    continue
                }
                if (frame.seq == lastSeq) {
                    Thread.sleep(10)
                    continue
                }
                val now = System.currentTimeMillis()
                if (now - lastSent < frameGapMs) {
                    Thread.sleep((frameGapMs - (now - lastSent)).coerceAtLeast(1))
                }
                val header = "--$boundary\r\nContent-Type: image/jpeg\r\nContent-Length: ${frame.data.size}\r\n\r\n"
                out.write(header.toByteArray(Charsets.US_ASCII))
                out.write(frame.data)
                out.write("\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
                lastSeq = frame.seq
                lastSent = System.currentTimeMillis()
            }
        } catch (e: IOException) {
            // client closed the stream
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun authed(request: HttpRequest, block: () -> HttpResponse): HttpResponse =
        if (auth.isAuthorized(request)) block() else HttpResponse.error(401, "unauthorized", "invalid or missing token")

    private fun HotspotState.toJson(): String = Json.obj(
        "enabled" to enabled,
        "ssid" to ssid,
        "password" to password,
        "ip" to ip,
        "message" to message,
    )

    companion object {
        fun contentTypeFor(name: String): String = when (name.substringAfterLast('.', "").lowercase(Locale.US)) {
            "jpg", "jpeg" -> "image/jpeg"
            "mp4" -> "video/mp4"
            "png" -> "image/png"
            else -> "application/octet-stream"
        }
    }
}