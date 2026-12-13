package com.lzzyha.rcam.core

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.File
import java.io.FileInputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.LinkedHashMap
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean

/** Hard limits so a malformed or hostile client cannot exhaust memory. */
object HttpLimits {
    const val MAX_LINE = 8 * 1024
    const val MAX_HEADERS = 64
    const val MAX_BODY = 1024 * 1024
    const val MAX_CONNECTIONS = 24
    const val READ_TIMEOUT_MS = 15_000
}

class HttpRequest(
    val method: String,
    val rawTarget: String,
    val path: String,
    val query: Map<String, String>,
    val headers: Map<String, String>,
    val body: ByteArray,
    val remote: String,
) {
    fun header(name: String): String? = headers[name.lowercase(Locale.US)]

    fun param(name: String): String? = query[name]

    fun paramInt(name: String, fallback: Int): Int = query[name]?.toIntOrNull() ?: fallback

    val bearerToken: String?
        get() {
            header("x-rcam-token")?.trim()?.let { if (it.isNotEmpty()) return it }
            val raw = header("authorization")?.trim() ?: return null
            val parts = raw.split(Regex("\\s+"), limit = 2)
            return if (parts.size == 2 && parts[0].equals("Bearer", ignoreCase = true)) parts[1].trim() else null
        }

    fun bodyText(): String = String(body, StandardCharsets.UTF_8)
}

class HttpResponse(
    val status: Int,
    val headers: MutableMap<String, String> = LinkedHashMap(),
    val body: ByteArray? = null,
    var streamer: ((OutputStream) -> Unit)? = null,
) {
    fun withHeader(name: String, value: String): HttpResponse {
        headers[name] = value
        return this
    }

    companion object {
        fun json(status: Int, payload: String): HttpResponse = HttpResponse(
            status,
            linkedMapOf("Content-Type" to "application/json; charset=utf-8"),
            payload.toByteArray(StandardCharsets.UTF_8),
        )

        fun text(status: Int, payload: String): HttpResponse = HttpResponse(
            status,
            linkedMapOf("Content-Type" to "text/plain; charset=utf-8"),
            payload.toByteArray(StandardCharsets.UTF_8),
        )

        fun empty(status: Int): HttpResponse = HttpResponse(status)

        fun error(status: Int, code: String, message: String): HttpResponse = json(
            status,
            Json.obj(
                "error" to Json.raw(Json.obj("code" to code, "message" to message)),
            ),
        )
    }
}

/**
 * Tiny blocking HTTP/1.1 server.
 *
 * One request per connection (Connection: close) keeps the implementation small,
 * which matters because the same socket is reused for the long-lived MJPEG stream.
 */
class HttpServer(
    private val requestedPort: Int,
    private val handler: (HttpRequest) -> HttpResponse,
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val clients: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "rcam-http-client").apply { isDaemon = true }
    }
    private val permits = Semaphore(HttpLimits.MAX_CONNECTIONS)

    @Volatile
    var logger: ((String) -> Unit)? = null

    var boundPort: Int = requestedPort
        private set

    val isRunning: Boolean
        get() = running.get()

    @Throws(IOException::class)
    fun start() {
        if (running.get()) return
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(requestedPort))
        serverSocket = ss
        boundPort = ss.localPort
        running.set(true)
        acceptThread = Thread({ acceptLoop(ss) }, "rcam-http-accept").apply {
            isDaemon = true
            start()
        }
        log("listening on 0.0.0.0:$boundPort")
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        closeQuietly(serverSocket)
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        clients.shutdownNow()
        log("stopped")
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get()) {
            val socket = try {
                ss.accept()
            } catch (e: IOException) {
                if (running.get()) log("accept failed: ${e.message}")
                break
            }
            if (!permits.tryAcquire()) {
                closeQuietly(socket)
                continue
            }
            clients.execute {
                try {
                    serve(socket)
                } catch (e: Throwable) {
                    log("client error: ${e.javaClass.simpleName}: ${e.message}")
                } finally {
                    closeQuietly(socket)
                    permits.release()
                }
            }
        }
    }

    private fun serve(socket: Socket) {
        socket.tcpNoDelay = true
        socket.soTimeout = HttpLimits.READ_TIMEOUT_MS
        val input = BufferedInputStream(socket.getInputStream())
        val output = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)
        val request = try {
            readRequest(input, socket)
        } catch (e: IOException) {
            return
        } ?: return
        val response = try {
            handler(request)
        } catch (e: Exception) {
            log("handler failed for ${request.method} ${request.path}: ${e.message}")
            HttpResponse.error(500, "internal_error", e.message ?: "unexpected handler failure")
        }
        try {
            writeResponse(output, request, response)
        } catch (e: IOException) {
            // client went away (normal for a closed preview stream)
        }
    }

    private fun readRequest(input: InputStream, socket: Socket): HttpRequest? {
        var line = readLine(input, HttpLimits.MAX_LINE) ?: return null
        var guard = 0
        while (line.isEmpty() && guard++ < 8) {
            line = readLine(input, HttpLimits.MAX_LINE) ?: return null
        }
        if (line.isEmpty()) return null
        val parts = line.split(' ')
        if (parts.size < 2) return null
        val method = parts[0].uppercase(Locale.US)
        val target = parts[1]

        val headers = LinkedHashMap<String, String>()
        var headerCount = 0
        while (true) {
            val h = readLine(input, HttpLimits.MAX_LINE) ?: break
            if (h.isEmpty()) break
            if (++headerCount > HttpLimits.MAX_HEADERS) return null
            val idx = h.indexOf(':')
            if (idx <= 0) continue
            val name = h.substring(0, idx).trim().lowercase(Locale.US)
            val value = h.substring(idx + 1).trim()
            headers[name] = if (headers.containsKey(name)) headers[name] + ", " + value else value
        }

        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
        val body = if (contentLength > 0) {
            if (contentLength > HttpLimits.MAX_BODY) return null
            val buffer = ByteArray(contentLength)
            var read = 0
            while (read < contentLength) {
                val n = input.read(buffer, read, contentLength - read)
                if (n < 0) break
                read += n
            }
            if (read < contentLength) buffer.copyOf(read) else buffer
        } else {
            ByteArray(0)
        }

        val qIndex = target.indexOf('?')
        val rawPath = if (qIndex >= 0) target.substring(0, qIndex) else target
        val queryString = if (qIndex >= 0) target.substring(qIndex + 1) else ""
        val query = LinkedHashMap<String, String>()
        if (queryString.isNotEmpty()) {
            for (pair in queryString.split('&')) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                val key = if (eq >= 0) pair.substring(0, eq) else pair
                val value = if (eq >= 0) pair.substring(eq + 1) else ""
                query[decodeUrl(key)] = decodeUrl(value)
            }
        }
        return HttpRequest(
            method = method,
            rawTarget = target,
            path = decodeUrl(rawPath),
            query = query,
            headers = headers,
            body = body,
            remote = socket.inetAddress?.hostAddress ?: "unknown",
        )
    }

    private fun writeResponse(output: OutputStream, request: HttpRequest, response: HttpResponse) {
        val head = StringBuilder(256)
        head.append("HTTP/1.1 ").append(response.status).append(' ').append(reasonPhrase(response.status)).append("\r\n")
        val headers = LinkedHashMap(response.headers)
        if (response.body != null && !headers.containsKey("Content-Length")) {
            headers["Content-Length"] = response.body.size.toString()
        }
        headers["Connection"] = "close"
        headers["Server"] = "RmtCameraX"
        if (!headers.containsKey("Cache-Control")) headers["Cache-Control"] = "no-store"
        if (!headers.containsKey("Access-Control-Allow-Origin")) headers["Access-Control-Allow-Origin"] = "*"
        for ((k, v) in headers) head.append(k).append(": ").append(v).append("\r\n")
        head.append("\r\n")
        output.write(head.toString().toByteArray(StandardCharsets.ISO_8859_1))

        if (request.method != "HEAD") {
            response.body?.let { output.write(it) }
            response.streamer?.invoke(output)
        }
        output.flush()
    }

    private fun readLine(input: InputStream, max: Int): String? {
        val buffer = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b < 0) return if (buffer.size() == 0) null else String(buffer.toByteArray(), StandardCharsets.ISO_8859_1)
            if (b == '\n'.code) {
                val bytes = buffer.toByteArray()
                val len = if (bytes.isNotEmpty() && bytes[bytes.size - 1] == '\r'.code.toByte()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, StandardCharsets.ISO_8859_1)
            }
            buffer.write(b)
            if (buffer.size() > max) return null
        }
    }

    private fun decodeUrl(value: String): String = try {
        URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8.name())
    } catch (e: Exception) {
        value
    }

    private fun reasonPhrase(status: Int): String = when (status) {
        200 -> "OK"
        201 -> "Created"
        204 -> "No Content"
        206 -> "Partial Content"
        304 -> "Not Modified"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        409 -> "Conflict"
        416 -> "Range Not Satisfiable"
        422 -> "Unprocessable Entity"
        429 -> "Too Many Requests"
        500 -> "Internal Server Error"
        503 -> "Service Unavailable"
        else -> "Status"
    }

    private fun log(message: String) {
        logger?.invoke(message)
    }

    private fun closeQuietly(closeable: java.io.Closeable?) {
        try {
            closeable?.close()
        } catch (ignored: IOException) {
        }
    }

    companion object {
        /** Serves a file slice without loading it into memory. */
        fun fileResponse(
            file: File,
            range: ByteRange?,
            contentType: String,
            etag: String?,
            extraHeaders: Map<String, String> = emptyMap(),
        ): HttpResponse {
            val length = file.length()
            val resp: HttpResponse
            if (range == null) {
                resp = HttpResponse(
                    200,
                    linkedMapOf(
                        "Content-Type" to contentType,
                        "Content-Length" to length.toString(),
                        "Accept-Ranges" to "bytes",
                    ),
                )
                resp.streamer = { out -> copyFile(file, 0, length, out) }
            } else {
                resp = HttpResponse(
                    206,
                    linkedMapOf(
                        "Content-Type" to contentType,
                        "Content-Length" to range.length.toString(),
                        "Content-Range" to "bytes ${range.start}-${range.endInclusive}/$length",
                        "Accept-Ranges" to "bytes",
                    ),
                )
                resp.streamer = { out -> copyFile(file, range.start, range.length, out) }
            }
            if (etag != null) resp.headers["ETag"] = "\"$etag\""
            for ((k, v) in extraHeaders) resp.headers[k] = v
            return resp
        }

        /**
         * Same shape as [fileResponse], but the bytes come from a stream supplier — used for
         * MediaStore items, where there is no file path to hand around.
         */
        fun streamResponse(
            open: () -> java.io.InputStream?,
            length: Long,
            range: ByteRange?,
            contentType: String,
            etag: String?,
            extraHeaders: Map<String, String> = emptyMap(),
        ): HttpResponse {
            val resp: HttpResponse = if (range == null) {
                HttpResponse(
                    200,
                    linkedMapOf(
                        "Content-Type" to contentType,
                        "Content-Length" to length.toString(),
                        "Accept-Ranges" to "bytes",
                    ),
                ).apply { streamer = { out -> copyStream(open(), 0, length, out) } }
            } else {
                HttpResponse(
                    206,
                    linkedMapOf(
                        "Content-Type" to contentType,
                        "Content-Length" to range.length.toString(),
                        "Content-Range" to "bytes ${range.start}-${range.endInclusive}/$length",
                        "Accept-Ranges" to "bytes",
                    ),
                ).apply { streamer = { out -> copyStream(open(), range.start, range.length, out) } }
            }
            if (etag != null) resp.headers["ETag"] = "\"$etag\""
            for ((k, v) in extraHeaders) resp.headers[k] = v
            return resp
        }

        private fun copyStream(input: java.io.InputStream?, start: Long, length: Long, out: OutputStream) {
            if (input == null || length <= 0) return
            input.use { stream ->
                var skipped = 0L
                while (skipped < start) {
                    val s = stream.skip(start - skipped)
                    if (s <= 0) break
                    skipped += s
                }
                val buffer = ByteArray(64 * 1024)
                var remaining = length
                while (remaining > 0) {
                    val want = minOf(buffer.size.toLong(), remaining).toInt()
                    val n = stream.read(buffer, 0, want)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    remaining -= n
                }
            }
            out.flush()
        }

        private fun copyFile(file: File, start: Long, length: Long, out: OutputStream) {
            if (length <= 0) return
            FileInputStream(file).use { fis ->
                var skipped = 0L
                while (skipped < start) {
                    val s = fis.skip(start - skipped)
                    if (s <= 0) break
                    skipped += s
                }
                val buffer = ByteArray(64 * 1024)
                var remaining = length
                while (remaining > 0) {
                    val want = minOf(buffer.size.toLong(), remaining).toInt()
                    val n = fis.read(buffer, 0, want)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    remaining -= n
                }
            }
            out.flush()
        }
    }
}

/** Single `bytes=` range as used by HTTP media downloads. */
data class ByteRange(val start: Long, val endInclusive: Long) {
    val length: Long get() = endInclusive - start + 1

    companion object {
        fun parse(header: String?, size: Long): ByteRange? {
            if (header.isNullOrBlank() || size <= 0) return null
            val raw = header.trim()
            if (!raw.startsWith("bytes=", ignoreCase = true)) return null
            val spec = raw.substring(6).split(',')[0].trim()
            if (spec.isEmpty()) return null
            val dash = spec.indexOf('-')
            if (dash < 0) return null
            val startText = spec.substring(0, dash).trim()
            val endText = spec.substring(dash + 1).trim()
            return if (startText.isEmpty()) {
                val suffix = endText.toLongOrNull() ?: return null
                if (suffix <= 0) return null
                val start = (size - suffix).coerceAtLeast(0)
                ByteRange(start, size - 1)
            } else {
                val start = startText.toLongOrNull() ?: return null
                if (start >= size) return null
                val end = if (endText.isEmpty()) size - 1 else (endText.toLongOrNull() ?: return null)
                if (end < start) return null
                ByteRange(start, minOf(end, size - 1))
            }
        }
    }
}