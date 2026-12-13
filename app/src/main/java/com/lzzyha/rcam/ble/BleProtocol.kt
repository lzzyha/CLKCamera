package com.lzzyha.rcam.ble

import com.lzzyha.rcam.core.AuthManager
import com.lzzyha.rcam.core.Json
import com.lzzyha.rcam.core.MediaEntry
import com.lzzyha.rcam.core.NodeBackend
import com.lzzyha.rcam.core.PairOutcome
import java.util.Locale

/**
 * Text protocol spoken over the BLE characteristics. Pure Kotlin on purpose so it can be
 * unit tested on the JVM without an Android device.
 *
 * Client -> camera (write to the command characteristic, one line each):
 *   HELLO | AUTH <pin> | PING | STATUS | PHOTO
 *   REC START | REC STOP
 *   MEDIA <offset> <limit> | DEL <id>
 *
 * Camera -> client (notifications, newline terminated):
 *   HELLO {...} | AUTH OK <token> | AUTH BAD <left> | PONG
 *   ST {...} | OK PHOTO {...} | OK RECSTART | OK RECSTOP {...}
 *   OK MEDIA <total> then one "MI {...}" per item
 *   OK DEL <id> | ERR <code>
 *
 * Every line is kept short so it fits a single BLE notification on a 23 byte MTU.
 */
class BleProtocol(
    private val backend: NodeBackend,
    private val auth: AuthManager,
) {

    class Session {
        var authorized: Boolean = false
        var failures: Int = 0
    }

    class Result(val lines: List<String>, val close: Boolean = false)

    fun handle(session: Session, payload: String): Result {
        val line = payload.trim()
        if (line.isEmpty()) return Result(emptyList())
        val parts = line.split(WHITESPACE)
        val verb = parts[0].uppercase(Locale.US)
        if (verb == "HELLO") return Result(listOf(hello()))
        if (verb == "AUTH") return authenticate(session, parts.getOrNull(1).orEmpty())
        if (verb == "PING") return Result(listOf("PONG"))
        if (!session.authorized) return Result(listOf("ERR AUTH"))

        return when (verb) {
            "STATUS" -> Result(listOf(status()))
            "PHOTO" -> capture()
            "REC" -> when (parts.getOrNull(1)?.uppercase(Locale.US)) {
                "START" -> startRecording()
                "STOP" -> stopRecording()
                else -> Result(listOf("ERR CMD"))
            }
            "MEDIA" -> media(
                offset = parts.getOrNull(1)?.toIntOrNull() ?: 0,
                limit = parts.getOrNull(2)?.toIntOrNull() ?: 10,
            )
            "DEL" -> delete(parts.getOrNull(1).orEmpty())
            else -> Result(listOf("ERR CMD"))
        }
    }

    private fun hello(): String {
        val info = backend.deviceInfo()
        return "HELLO " + Json.obj(
            "n" to info.deviceName,
            "id" to info.deviceId.takeLast(6),
            "v" to info.appVersion,
            "ip" to info.ip,
            "p" to info.port,
            "m" to "pin",
        )
    }

    private fun authenticate(session: Session, secret: String): Result {
        if (session.authorized) return Result(listOf("AUTH OK"))
        if (secret.isBlank()) return Result(listOf("ERR PIN"))
        // A long secret is a previously issued token, so the mini program only needs the
        // PIN the very first time and can re-authenticate silently after that.
        if (secret.length >= TOKEN_MIN_LENGTH) {
            return if (auth.isTokenValid(secret.trim())) {
                session.authorized = true
                session.failures = 0
                Result(listOf("AUTH OK " + auth.currentToken()))
            } else {
                Result(listOf("AUTH BAD -1"))
            }
        }
        return when (auth.pair(secret)) {
            PairOutcome.OK -> {
                session.authorized = true
                session.failures = 0
                Result(listOf("AUTH OK " + auth.currentToken()))
            }
            PairOutcome.BAD_PIN -> {
                session.failures += 1
                val left = MAX_FAILURES - session.failures
                if (left <= 0) {
                    Result(listOf("AUTH BAD 0"), close = true)
                } else {
                    Result(listOf("AUTH BAD $left"))
                }
            }
            PairOutcome.RATE_LIMITED -> Result(listOf("AUTH WAIT"), close = true)
        }
    }

    private fun status(): String {
        val s = backend.status()
        return "ST " + Json.obj(
            "state" to s.state,
            "ms" to s.recordingMs,
            "bat" to s.batteryPercent,
            "free" to s.storageFreeBytes,
            "err" to s.lastError.take(48),
        )
    }

    private fun capture(): Result = try {
        val entry = backend.capturePhoto()
        Result(listOf("OK PHOTO " + compact(entry)))
    } catch (e: IllegalStateException) {
        Result(listOf("ERR BUSY"))
    } catch (e: Exception) {
        Result(listOf("ERR CAMERA"))
    }

    private fun startRecording(): Result = try {
        if (backend.startRecording()) Result(listOf("OK RECSTART")) else Result(listOf("ERR BUSY"))
    } catch (e: IllegalStateException) {
        Result(listOf("ERR BUSY"))
    } catch (e: Exception) {
        Result(listOf("ERR CAMERA"))
    }

    private fun stopRecording(): Result = try {
        val entry = backend.stopRecording()
        if (entry == null) Result(listOf("ERR NOREC")) else Result(listOf("OK RECSTOP " + compact(entry)))
    } catch (e: Exception) {
        Result(listOf("ERR CAMERA"))
    }

    private fun media(offset: Int, limit: Int): Result {
        val safeOffset = offset.coerceAtLeast(0)
        val safeLimit = limit.coerceIn(1, 20)
        val (total, items) = backend.listMedia(safeOffset, safeLimit)
        val lines = ArrayList<String>(items.size + 1)
        lines.add("OK MEDIA $total")
        items.forEach { lines.add("MI " + compact(it)) }
        return Result(lines)
    }

    private fun delete(id: String): Result {
        if (id.isBlank()) return Result(listOf("ERR ID"))
        return if (backend.deleteMedia(id)) Result(listOf("OK DEL $id")) else Result(listOf("ERR NOTFOUND"))
    }

    private fun compact(entry: MediaEntry): String = Json.obj(
        "i" to entry.id,
        "t" to if (entry.type == "video") "v" else "p",
        "s" to entry.size,
        "c" to entry.createdAt,
        "d" to entry.durationMs,
        "w" to entry.width,
        "h" to entry.height,
    )

    companion object {
        private val WHITESPACE = Regex("\\s+")
        private const val MAX_FAILURES = 3
        private const val TOKEN_MIN_LENGTH = 32

        /** Longest line we ever emit, used by the transport to size its chunks. */
        const val MAX_LINE_BYTES = 220
    }
}