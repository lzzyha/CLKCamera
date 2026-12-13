package com.lzzyha.rcam.ble

import com.lzzyha.rcam.core.AuthManager
import com.lzzyha.rcam.core.DeviceInfo
import com.lzzyha.rcam.core.Frame
import com.lzzyha.rcam.core.HotspotState
import com.lzzyha.rcam.core.MediaEntry
import com.lzzyha.rcam.core.MemoryStore
import com.lzzyha.rcam.core.NodeBackend
import com.lzzyha.rcam.core.NodeSettings
import com.lzzyha.rcam.core.StatusInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BleProtocolTest {

    private val auth = AuthManager(MemoryStore())
    private val backend = FakeNode()
    private val protocol = BleProtocol(backend, auth)

    private class FakeNode : NodeBackend {
        var recording = false
        var photos = 0

        override val appVersion = "1.0.0-test"
        override fun deviceInfo() = DeviceInfo(
            deviceId = "abcdef123456",
            deviceName = "OPPO_Find_N2_Flip",
            model = "OPPO Find N2 Flip",
            androidVersion = "13",
            appVersion = appVersion,
            port = 8765,
            ip = "192.168.43.1",
            wifiMode = "hotspot",
            ssid = "CLK-RCAM",
        )

        override fun status() = StatusInfo(
            state = if (recording) "recording" else "idle",
            recordingMs = if (recording) 2400 else 0,
            batteryPercent = 76,
            storageFreeBytes = 8_589_934_592,
        )

        override fun currentFrame(): Frame? = null
        override fun capturePhoto(): MediaEntry {
            if (recording) throw IllegalStateException("busy")
            photos += 1
            return entry("IMG_00${photos}.jpg", "photo")
        }

        override fun startRecording(): Boolean {
            if (recording) return false
            recording = true
            return true
        }

        override fun stopRecording(): MediaEntry? {
            if (!recording) return null
            recording = false
            return entry("VID_0001.mp4", "video").copy(durationMs = 6200)
        }

        override fun listMedia(offset: Int, limit: Int): Pair<Int, List<MediaEntry>> {
            val all = listOf(entry("IMG_0001.jpg", "photo"), entry("VID_0001.mp4", "video"))
            return all.size to all.drop(offset).take(limit)
        }

        override fun mediaEntry(id: String): MediaEntry? = null
        override fun mediaFile(id: String): File? = null
        override fun mediaThumb(id: String): File? = null
        override fun deleteMedia(id: String): Boolean = id == "IMG_0001.jpg"
        override fun settings() = NodeSettings()
        override fun updateSettings(settings: NodeSettings) = Unit
        override fun pairingQr(): String = "rcam://pair"
        override fun hotspotState() = HotspotState(true, "CLK-RCAM", "pw12345678", "192.168.43.1")
        override fun startHotspot() = hotspotState()
        override fun stopHotspot() = HotspotState(false)

        private fun entry(id: String, type: String) = MediaEntry(
            id = id,
            name = id,
            type = type,
            mime = if (type == "video") "video/mp4" else "image/jpeg",
            size = 1024,
            createdAt = 1_700_000_000_000,
        )
    }

    @Test
    fun helloIsPublicAndCarriesAddress() {
        val result = protocol.handle(BleProtocol.Session(), "HELLO")
        assertEquals(1, result.lines.size)
        val line = result.lines[0]
        assertTrue(line.startsWith("HELLO "))
        assertTrue(line.contains("\"ip\":\"192.168.43.1\""))
        assertTrue(line.contains("\"p\":8765"))
        assertTrue(line.length <= BleProtocol.MAX_LINE_BYTES)
    }

    @Test
    fun commandsAreRejectedBeforeAuth() {
        val session = BleProtocol.Session()
        assertEquals(listOf("ERR AUTH"), protocol.handle(session, "STATUS").lines)
        assertEquals(listOf("ERR AUTH"), protocol.handle(session, "PHOTO").lines)
        assertEquals(listOf("ERR AUTH"), protocol.handle(session, "MEDIA 0 5").lines)
    }

    @Test
    fun pinUnlocksSessionAndRotates() {
        val session = BleProtocol.Session()
        val pin = auth.currentPin()
        val ok = protocol.handle(session, "AUTH $pin")
        assertTrue(session.authorized)
        assertTrue(ok.lines[0].startsWith("AUTH OK "))
        assertEquals(auth.currentToken(), ok.lines[0].removePrefix("AUTH OK ").trim())
        // the pin is single use
        val second = protocol.handle(BleProtocol.Session(), "AUTH $pin")
        assertTrue(second.lines[0].startsWith("AUTH BAD"))
    }

    @Test
    fun threeWrongPinsCloseTheConnection() {
        val session = BleProtocol.Session()
        val bad = auth.currentPin().let { if (it == "000000") "111111" else "000000" }
        val first = protocol.handle(session, "AUTH $bad")
        assertEquals(listOf("AUTH BAD 2"), first.lines)
        assertFalse(first.close)
        protocol.handle(session, "AUTH $bad")
        val third = protocol.handle(session, "AUTH $bad")
        assertEquals(listOf("AUTH BAD 0"), third.lines)
        assertTrue(third.close)
        assertFalse(session.authorized)
    }

    @Test
    fun statusPhotoAndRecording() {
        val session = BleProtocol.Session()
        protocol.handle(session, "AUTH ${auth.currentPin()}")

        val status = protocol.handle(session, "STATUS").lines[0]
        assertTrue(status.startsWith("ST "))
        assertTrue(status.contains("\"state\":\"idle\""))
        assertTrue(status.contains("\"bat\":76"))

        val photo = protocol.handle(session, "PHOTO").lines[0]
        assertTrue(photo.startsWith("OK PHOTO "))
        assertTrue(photo.contains("IMG_001.jpg"))

        assertEquals(listOf("OK RECSTART"), protocol.handle(session, "REC START").lines)
        assertEquals(listOf("ERR BUSY"), protocol.handle(session, "REC START").lines)
        assertEquals(listOf("ERR BUSY"), protocol.handle(session, "PHOTO").lines)
        assertTrue(protocol.handle(session, "STATUS").lines[0].contains("recording"))

        val stop = protocol.handle(session, "REC STOP").lines[0]
        assertTrue(stop.startsWith("OK RECSTOP "))
        assertTrue(stop.contains("\"d\":6200"))
        assertEquals(listOf("ERR NOREC"), protocol.handle(session, "REC STOP").lines)
    }

    @Test
    fun mediaListingIsStreamedOneLinePerItem() {
        val session = BleProtocol.Session()
        protocol.handle(session, "AUTH ${auth.currentPin()}")
        val lines = protocol.handle(session, "MEDIA 0 10").lines
        assertEquals("OK MEDIA 2", lines[0])
        assertTrue(lines[1].startsWith("MI "))
        assertTrue(lines[2].startsWith("MI "))
        assertTrue(lines[1].contains("\"t\":\"v\"") || lines[1].contains("\"t\":\"p\""))
        lines.forEach { assertTrue("line too long: $it", it.length <= BleProtocol.MAX_LINE_BYTES) }
    }

    @Test
    fun unknownAndDeleteCommands() {
        val session = BleProtocol.Session()
        protocol.handle(session, "AUTH ${auth.currentPin()}")
        assertEquals(listOf("ERR CMD"), protocol.handle(session, "WHATEVER").lines)
        assertEquals(listOf("OK DEL IMG_0001.jpg"), protocol.handle(session, "DEL IMG_0001.jpg").lines)
        assertEquals(listOf("ERR NOTFOUND"), protocol.handle(session, "DEL nope.jpg").lines)
    }
}