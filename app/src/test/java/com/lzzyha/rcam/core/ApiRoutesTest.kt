package com.lzzyha.rcam.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files

class ApiRoutesTest {

    private lateinit var tempDir: File
    private lateinit var backend: FakeBackend
    private lateinit var auth: AuthManager
    private lateinit var server: HttpServer
    private var port = 0

    private class FakeBackend(val root: File) : NodeBackend {
        var recording = false
        var settingsValue = NodeSettings()
        // Remote-control state, so the new routes can be exercised without a camera.
        var zoom = 1f
        var zoomMin = 0.6f
        var zoomMax = 8f
        var ev = 0f
        var evMin = -2f
        var evMax = 2f
        var focusLocked = false
        var focusPoint: Pair<Float, Float>? = null
        var grid = false
        var level = false
        var intervalRunning = false
        var intervalSecUsed = 0
        var shots = 0
        var looping = false
        var segments = 0
        private var seq = 0L
        private val frameBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x11, 0x22, 0xFF.toByte(), 0xD9.toByte())
        private val files = LinkedHashMap<String, File>()

        override val appVersion = "1.0.0-test"

        init {
            val photo = File(root, "IMG_0001.jpg").apply { writeBytes("0123456789".toByteArray()) }
            val video = File(root, "VID_0001.mp4").apply { writeBytes("fake-video-bytes".toByteArray()) }
            files["IMG_0001.jpg"] = photo
            files["VID_0001.mp4"] = video
        }

        override fun deviceInfo() = DeviceInfo(
            deviceId = "device-1",
            deviceName = "FakeCam",
            model = "Fake Cam",
            androidVersion = "13",
            appVersion = appVersion,
            port = 8765,
            ip = "192.168.43.1",
            wifiMode = "hotspot",
            ssid = "RCam-A",
        )

        override fun status() = StatusInfo(
            state = if (recording) "recording" else "idle",
            recordingMs = if (recording) 1500 else 0,
            batteryPercent = 80,
            storageFreeBytes = 123456789,
            previewFrames = seq,
            lastError = "",
            loopActive = looping,
            loopSegments = segments,
            loopSec = settingsValue.loopSec,
        )

        override fun zoomRange() = zoomMin to zoomMax
        override fun currentZoom() = zoom
        override fun setZoom(ratio: Float): Boolean {
            zoom = ratio.coerceIn(zoomMin, zoomMax)
            return true
        }

        override fun evRange() = evMin to evMax
        override fun currentEv() = ev
        override fun setEv(value: Float): Boolean {
            ev = value.coerceIn(evMin, evMax)
            return true
        }

        override fun focusAt(x: Float, y: Float, lock: Boolean): Boolean {
            focusPoint = x to y
            focusLocked = lock
            return true
        }

        override fun cancelFocus(): Boolean {
            focusLocked = false
            return true
        }

        override fun focusLocked() = focusLocked
        override fun gridOn() = grid
        override fun setGridOn(on: Boolean) { grid = on }
        override fun levelOn() = level
        override fun setLevelOn(on: Boolean) { level = on }

        override fun startInterval(sec: Int): Boolean {
            if (looping) return false
            intervalRunning = true
            intervalSecUsed = sec
            return true
        }

        override fun stopInterval() { intervalRunning = false }
        override fun intervalActive() = intervalRunning
        override fun intervalCount() = shots

        override fun startLoop(): Boolean {
            if (recording || settingsValue.loopSec <= 0) return false
            looping = true
            intervalRunning = false
            return true
        }

        override fun stopLoop() { looping = false }
        override fun loopActive() = looping
        override fun loopSegments() = segments

        override fun currentFrame(): Frame = Frame(frameBytes, ++seq)

        override fun capturePhoto(): MediaEntry {
            if (recording) throw IllegalStateException("camera busy")
            val file = File(root, "IMG_0002.jpg").apply { writeBytes("new-photo".toByteArray()) }
            files[file.name] = file
            return entry(file)
        }

        override fun startRecording(): Boolean {
            recording = true
            return true
        }

        override fun stopRecording(): MediaEntry? {
            if (!recording) return null
            recording = false
            val file = files["VID_0001.mp4"]!!
            return entry(file).copy(durationMs = 4200)
        }

        override fun listMedia(offset: Int, limit: Int): Pair<Int, List<MediaEntry>> {
            val all = files.values.sortedByDescending { it.name }.map { entry(it) }
            return all.size to all.drop(offset).take(limit)
        }

        override fun mediaEntry(id: String): MediaEntry? = files[id]?.let { entry(it) }

        override fun mediaFile(id: String): File? = files[id]

        override fun mediaThumb(id: String): File? = files[id]

        override fun deleteMedia(id: String): Boolean = files.remove(id) != null

        override fun settings(): NodeSettings = settingsValue

        override fun updateSettings(settings: NodeSettings) {
            settingsValue = settings
        }

        override fun pairingQr(): String = "rcam://pair?h=192.168.43.1&p=8765&c=123456"

        override fun hotspotState() = HotspotState(true, "RCam-A", "secret123", "192.168.43.1", "ok")

        override fun startHotspot() = hotspotState()

        override fun stopHotspot() = HotspotState(false)

        private fun entry(file: File) = MediaEntry(
            id = file.name,
            name = file.name,
            type = if (file.extension == "mp4") "video" else "photo",
            mime = if (file.extension == "mp4") "video/mp4" else "image/jpeg",
            size = file.length(),
            createdAt = 1_700_000_000_000,
        )
    }

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("rcam-test").toFile()
        backend = FakeBackend(tempDir)
        auth = AuthManager(MemoryStore())
        val api = ApiRoutes(backend, auth)
        server = HttpServer(0) { request -> api.handle(request) }
        server.start()
        port = server.boundPort
    }

    @After
    fun tearDown() {
        server.stop()
        tempDir.deleteRecursively()
    }

    private data class Reply(val status: Int, val headers: Map<String, String>, val body: ByteArray) {
        val text: String get() = String(body, Charsets.UTF_8)
    }

    private fun call(
        method: String,
        path: String,
        token: String? = null,
        body: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): Reply {
        val connection = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = 5000
        connection.readTimeout = 5000
        token?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
        headers.forEach { (key, value) -> connection.setRequestProperty(key, value) }
        if (body != null) {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val status = connection.responseCode
        val stream = if (status >= 400) connection.errorStream else runCatching { connection.inputStream }.getOrNull()
        val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
        val responseHeaders = connection.headerFields
            .filterKeys { it != null }
            .mapKeys { it.key.lowercase() }
            .mapValues { it.value.joinToString(", ") }
        connection.disconnect()
        return Reply(status, responseHeaders, bytes)
    }

    private fun pair(): String {
        val reply = call("POST", "/api/v1/pair", body = """{"pin":"${auth.currentPin()}","client":"test"}""")
        assertEquals(200, reply.status)
        val token = Regex("\"token\":\"([0-9a-f]+)\"").find(reply.text)?.groupValues?.get(1)
        assertNotNull(token)
        return token!!
    }

    @Test
    fun healthIsPublic() {
        val reply = call("GET", "/health")
        assertEquals(200, reply.status)
        assertTrue(reply.text.contains("\"status\":\"ok\""))
    }

    @Test
    fun pairingRejectsWrongPinThenAcceptsCorrectOne() {
        val wrong = call("POST", "/api/v1/pair", body = """{"pin":"000000"}""")
        assertEquals(401, wrong.status)
        assertTrue(wrong.text.contains("\"code\":\"invalid_pin\""))
        val token = pair()
        val status = call("GET", "/api/v1/status", token = token)
        assertEquals(200, status.status)
        assertTrue(status.text.contains("\"state\":\"idle\""))
    }

    @Test
    fun protectedEndpointsRequireToken() {
        assertEquals(401, call("GET", "/api/v1/info").status)
        assertEquals(401, call("GET", "/api/v1/media").status)
        assertEquals(401, call("POST", "/api/v1/photo").status)
    }

    @Test
    fun pinRotatesAfterSuccessfulPair() {
        val first = auth.currentPin()
        pair()
        val second = auth.currentPin()
        assertTrue(first != second)
    }

    @Test
    fun mediaListingReportsTotalAndItems() {
        val token = pair()
        val reply = call("GET", "/api/v1/media?offset=0&limit=10", token = token)
        assertEquals(200, reply.status)
        assertTrue(reply.text.contains("\"total\":2"))
        assertTrue(reply.text.contains("IMG_0001.jpg"))
        assertTrue(reply.text.contains("\"thumbUrl\":\"/api/v1/media/IMG_0001.jpg/thumb\""))
    }

    @Test
    fun fileDownloadSupportsRangeRequests() {
        val token = pair()
        val full = call("GET", "/api/v1/media/IMG_0001.jpg/file", token = token)
        assertEquals(200, full.status)
        assertEquals("0123456789", full.text)
        assertEquals("10", full.headers["content-length"])

        val partial = call("GET", "/api/v1/media/IMG_0001.jpg/file", token = token, headers = mapOf("Range" to "bytes=2-5"))
        assertEquals(206, partial.status)
        assertEquals("2345", partial.text)
        assertEquals("bytes 2-5/10", partial.headers["content-range"])
    }

    @Test
    fun invalidRangeReturns416() {
        val token = pair()
        val reply = call("GET", "/api/v1/media/IMG_0001.jpg/file", token = token, headers = mapOf("Range" to "bytes=99-120"))
        assertEquals(416, reply.status)
        assertEquals("bytes */10", reply.headers["content-range"])
    }

    @Test
    fun unknownMediaReturns404() {
        val token = pair()
        assertEquals(404, call("GET", "/api/v1/media/nope.jpg/file", token = token).status)
        assertEquals(404, call("GET", "/api/v1/media/..%2Fsecret/file", token = token).status)
    }

    @Test
    fun photoAndRecordingStateMachine() {
        val token = pair()
        val photo = call("POST", "/api/v1/photo", token = token)
        assertEquals(201, photo.status)
        assertTrue(photo.text.contains("IMG_0002.jpg"))

        val start = call("POST", "/api/v1/record/start", token = token)
        assertEquals(200, start.status)
        assertEquals(409, call("POST", "/api/v1/photo", token = token).status)

        val stop = call("POST", "/api/v1/record/stop", token = token)
        assertEquals(200, stop.status)
        assertTrue(stop.text.contains("\"durationMs\":4200"))
    }

    @Test
    fun deleteRemovesMedia() {
        val token = pair()
        assertEquals(204, call("DELETE", "/api/v1/media/IMG_0001.jpg", token = token).status)
        assertEquals(404, call("GET", "/api/v1/media/IMG_0001.jpg", token = token).status)
    }

    @Test
    fun settingsCanBeUpdated() {
        val token = pair()
        val updated = call("PUT", "/api/v1/settings", token = token, body = """{"photoQuality":88,"previewFps":90,"videoQuality":"HD"}""")
        assertEquals(200, updated.status)
        assertTrue(updated.text.contains("\"photoQuality\":88"))
        assertTrue(updated.text.contains("\"previewFps\":30"))
        assertTrue(updated.text.contains("\"videoQuality\":\"HD\""))
        assertEquals(88, backend.settings().photoQuality)
    }

    @Test
    fun previewJpegEndpointReturnsFrame() {
        val token = pair()
        val reply = call("GET", "/api/v1/preview.jpg", token = token)
        assertEquals(200, reply.status)
        assertEquals("image/jpeg", reply.headers["content-type"])
        assertTrue(reply.body.size == 6)
    }

    @Test
    fun mjpegStreamEmitsMultipartFrames() {
        val token = pair()
        val connection = URL("http://127.0.0.1:$port/api/v1/preview.mjpg?fps=30").openConnection() as HttpURLConnection
        connection.setRequestProperty("Authorization", "Bearer $token")
        connection.connectTimeout = 5000
        connection.readTimeout = 5000
        assertEquals(200, connection.responseCode)
        assertTrue(connection.contentType.startsWith("multipart/x-mixed-replace"))
        val buffer = ByteArray(4096)
        var total = 0
        val deadline = System.currentTimeMillis() + 5000
        val stream = connection.inputStream
        while (total < 400 && System.currentTimeMillis() < deadline) {
            val read = stream.read(buffer, total, buffer.size - total)
            if (read < 0) break
            total += read
        }
        val text = String(buffer, 0, total, Charsets.ISO_8859_1)
        assertTrue(text.contains("--rcamframe"))
        assertTrue(text.contains("Content-Type: image/jpeg"))
        runCatching { stream.close() }
        connection.disconnect()
    }

    @Test
    fun optionsRequestAdvertisesCors() {
        val reply = call("OPTIONS", "/api/v1/media")
        assertEquals(204, reply.status)
        assertEquals("*", reply.headers["access-control-allow-origin"])
    }

    @Test
    fun webUiIsPublicAndSelfContained() {
        val reply = call("GET", "/ui")
        assertEquals(200, reply.status)
        assertTrue(reply.headers["content-type"]!!.startsWith("text/html"))
        assertTrue(reply.text.contains("/api/v1/preview.jpg"))
        assertTrue(reply.text.contains("CLK遥控相机"))
        assertTrue(!reply.text.contains("http://cdn"))
    }

    @Test
    fun rootServesTheSameWebUi() {
        // User request: the link works without /ui. Root must serve the full page,
        // not the old plain-text banner; /ui stays for old bookmarks.
        val root = call("GET", "/")
        val ui = call("GET", "/ui")
        assertEquals(200, root.status)
        assertTrue(root.headers["content-type"]!!.startsWith("text/html"))
        assertEquals(ui.text, root.text)
    }

    // ---- remote controls: zoom / focus / EV / overlays ----

    @Test
    fun cameraEndpointReportsControlState() {
        val token = pair()
        backend.zoom = 0.6f
        backend.ev = 1f
        backend.grid = true
        val reply = call("GET", "/api/v1/camera", token = token)
        assertEquals(200, reply.status)
        assertTrue(reply.text.contains("\"zoomMin\":0.6"))
        assertTrue(reply.text.contains("\"zoomMax\":8.0"))
        assertTrue(reply.text.contains("\"evMin\":-2.0"))
        assertTrue(reply.text.contains("\"grid\":true"))
        assertTrue(reply.text.contains("\"loopActive\":false"))
    }

    @Test
    fun zoomFocusAndEvRoutesDriveBackend() {
        val token = pair()
        val z = call("POST", "/api/v1/zoom", token = token, body = """{"ratio":2}""")
        assertEquals(200, z.status)
        assertEquals(2f, backend.zoom)
        assertEquals(400, call("POST", "/api/v1/zoom", token = token, body = "{}").status)

        val f = call("POST", "/api/v1/focus", token = token, body = """{"x":0.25,"y":0.75,"lock":true}""")
        assertEquals(200, f.status)
        assertTrue(f.text.contains("\"locked\":true"))
        assertEquals(0.25f to 0.75f, backend.focusPoint)
        assertTrue(backend.focusLocked)
        assertEquals(400, call("POST", "/api/v1/focus", token = token, body = """{"x":0.5}""").status)

        val cancel = call("POST", "/api/v1/focus/cancel", token = token)
        assertEquals(200, cancel.status)
        assertTrue(!backend.focusLocked)

        val e = call("POST", "/api/v1/ev", token = token, body = """{"ev":-1.5}""")
        assertEquals(200, e.status)
        assertEquals(-1.5f, backend.ev)
        assertEquals(400, call("POST", "/api/v1/ev", token = token, body = "{}").status)
    }

    @Test
    fun overlayRoutePersistsGridAndLevel() {
        val token = pair()
        val reply = call("POST", "/api/v1/overlay", token = token, body = """{"grid":true,"level":true}""")
        assertEquals(200, reply.status)
        assertTrue(reply.text.contains("\"grid\":true"))
        assertTrue(reply.text.contains("\"level\":true"))
        assertTrue(backend.grid && backend.level)
        call("POST", "/api/v1/overlay", token = token, body = """{"grid":false}""")
        assertTrue(!backend.grid)
        assertTrue("level untouched", backend.level)
    }

    // ---- interval shooting ----

    @Test
    fun intervalStartStopAndStatus() {
        val token = pair()
        val start = call("POST", "/api/v1/interval/start", token = token, body = """{"sec":5}""")
        assertEquals(200, start.status)
        assertTrue(backend.intervalRunning)
        assertEquals(5, backend.intervalSecUsed)
        val status = call("GET", "/api/v1/status", token = token)
        assertTrue(status.text.contains("\"intervalActive\":true"))
        val stop = call("POST", "/api/v1/interval/stop", token = token)
        assertEquals(200, stop.status)
        assertTrue(!backend.intervalRunning)
    }

    @Test
    fun intervalFallsBackToSavedSetting() {
        val token = pair()
        backend.updateSettings(backend.settings().copy(intervalSec = 30))
        call("POST", "/api/v1/interval/start", token = token, body = "{}")
        assertEquals(30, backend.intervalSecUsed)
    }

    // ---- loop recording ----

    @Test
    fun loopRequiresSegmentLength() {
        val token = pair()
        val off = call("POST", "/api/v1/loop/start", token = token)
        assertEquals(400, off.status)
        assertTrue(off.text.contains("\"code\":\"loop_off\""))
    }

    @Test
    fun loopStartStopAndQuotaSettings() {
        val token = pair()
        val put = call("PUT", "/api/v1/settings", token = token, body = """{"loopSec":60,"loopMaxMb":4096}""")
        assertEquals(200, put.status)
        assertTrue(put.text.contains("\"loopSec\":60"))
        assertTrue(put.text.contains("\"loopMaxMb\":4096"))

        val start = call("POST", "/api/v1/loop/start", token = token)
        assertEquals(200, start.status)
        assertTrue(start.text.contains("\"loopActive\":true"))
        assertTrue(backend.looping)

        val status = call("GET", "/api/v1/status", token = token)
        assertTrue(status.text.contains("\"loopActive\":true"))
        assertTrue(status.text.contains("\"loopSec\":60"))
        // Loop owns the camera: interval cannot barge in.
        assertEquals(409, call("POST", "/api/v1/interval/start", token = token, body = """{"sec":5}""").status)

        val stop = call("POST", "/api/v1/loop/stop", token = token)
        assertEquals(200, stop.status)
        assertTrue(!backend.looping)
    }

    @Test
    fun loopRefusesWhileAlreadyRecording() {
        val token = pair()
        call("PUT", "/api/v1/settings", token = token, body = """{"loopSec":60}""")
        call("POST", "/api/v1/record/start", token = token)
        assertEquals(409, call("POST", "/api/v1/loop/start", token = token).status)
    }

    @Test
    fun loopStartStopsIntervalFirst() {
        val token = pair()
        call("PUT", "/api/v1/settings", token = token, body = """{"loopSec":60}""")
        call("POST", "/api/v1/interval/start", token = token, body = """{"sec":2}""")
        assertTrue(backend.intervalRunning)
        assertEquals(200, call("POST", "/api/v1/loop/start", token = token).status)
        assertTrue(!backend.intervalRunning)
        assertTrue(backend.looping)
    }

    @Test
    fun settingsSanitizeLoopBounds() {
        val token = pair()
        val reply = call("PUT", "/api/v1/settings", token = token, body = """{"loopSec":99999,"loopMaxMb":1}""")
        assertEquals(200, reply.status)
        assertTrue(reply.text.contains("\"loopSec\":3600"))
        assertTrue(reply.text.contains("\"loopMaxMb\":256"))
    }

    @Test
    fun newControlRoutesRequireToken() {
        assertEquals(401, call("GET", "/api/v1/camera").status)
        assertEquals(401, call("POST", "/api/v1/zoom").status)
        assertEquals(401, call("POST", "/api/v1/loop/start").status)
        assertEquals(401, call("POST", "/api/v1/interval/start").status)
    }

    @Test
    fun queryTokenWorksForHeaderslessClients() {
        val token = pair()
        assertEquals(200, call("GET", "/api/v1/media?t=$token").status)
        assertEquals(200, call("GET", "/api/v1/media/IMG_0001.jpg/thumb?t=$token").status)
        assertEquals(401, call("GET", "/api/v1/media?t=deadbeef").status)
    }
}