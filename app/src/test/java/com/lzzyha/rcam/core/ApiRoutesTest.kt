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
        )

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
        assertTrue(reply.text.contains("/api/v1/preview.mjpg"))
        assertTrue(reply.text.contains("CLK遥控相机"))
        assertTrue(!reply.text.contains("http://cdn"))
    }

    @Test
    fun queryTokenWorksForHeaderslessClients() {
        val token = pair()
        assertEquals(200, call("GET", "/api/v1/media?t=$token").status)
        assertEquals(200, call("GET", "/api/v1/media/IMG_0001.jpg/thumb?t=$token").status)
        assertEquals(401, call("GET", "/api/v1/media?t=deadbeef").status)
    }
}