package com.avestv.protocol

import kotlinx.serialization.encodeToString
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight streaming HTTP/1.1 server with zero external dependencies.
 * Reads request headers directly from a [BufferedInputStream] and passes a bounded/dechunked
 * [InputStream] straight into [AlbumStore.savePhoto] so large photos never buffer in RAM.
 */
class StreamingHttpServer(
    private val port: Int,
    private val store: AlbumStore,
    private val onMutation: (() -> Unit)? = null,
    private val staticRoot: File? = null,
    private val usbStatusProvider: (() -> UsbLinkStatus)? = null,
    private val logStore: DebugLogStore? = null,
    private val onActivity: (() -> Unit)? = null,
    private val keepAliveIdleTimeoutMs: Int = 8_000,
    private val staticResourceProvider: ((String) -> ByteArray?)? = null,
) : Closeable {

    private val running = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var executor: ExecutorService? = null
    private val activeConnections = ConcurrentHashMap.newKeySet<Closeable>()

    val boundPort: Int
        get() = serverSocket?.localPort ?: port

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val ss = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(port))
            }
        } catch (e: Exception) {
            running.set(false)
            throw e
        }
        serverSocket = ss
        val pool = ThreadPoolExecutor(
            8,
            8,
            15L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(64),
        ) { r ->
            Thread(r, "avestv-http-worker").apply { isDaemon = true }
        }.apply {
            allowCoreThreadTimeOut(true)
        }
        executor = pool
        acceptThread = Thread({
            while (running.get()) {
                try {
                    val socket = ss.accept()
                    pool.execute { handleClient(socket) }
                } catch (_: SocketException) {
                    break
                } catch (_: IOException) {
                    if (!running.get()) break
                }
            }
        }, "avestv-http-accept").apply {
            isDaemon = true
            start()
        }
    }

    override fun close() {
        closed.set(true)
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        activeConnections.toList().forEach { runCatching { it.close() } }
        activeConnections.clear()
        executor?.shutdownNow()
        executor = null
        acceptThread = null
    }

    fun handleStream(
        inputStream: InputStream,
        outputStream: OutputStream,
        remoteIp: String = "usb-aoa",
        setStreamTimeout: ((Int) -> Unit)? = null,
    ) {
        val rawIn = BufferedInputStream(inputStream, 8_192)
        val lineBuf = ByteArrayOutputStream(128)
        serveConnection(
            input = rawIn,
            output = outputStream,
            remoteIp = remoteIp,
            lineBuf = lineBuf,
            setSocketTimeout = setStreamTimeout,
            keepRunning = { !closed.get() },
        )
    }

    private class RequestLogState {
        var status: Int = 0
        var isStatic: Boolean = false
        var errorDetail: String? = null
    }

    private fun handleClient(socket: Socket) {
        activeConnections.add(socket)
        try {
            socket.use { s ->
                runCatching { s.tcpNoDelay = true }
                val input = BufferedInputStream(s.getInputStream(), 8_192)
                val output = s.getOutputStream()
                val lineBuf = ByteArrayOutputStream(128)
                serveConnection(
                    input = input,
                    output = output,
                    remoteIp = s.inetAddress?.hostAddress ?: "unknown",
                    lineBuf = lineBuf,
                    setSocketTimeout = { ms -> s.soTimeout = ms },
                    keepRunning = { running.get() },
                )
            }
        } finally {
            activeConnections.remove(socket)
        }
    }

    private fun serveConnection(
        input: BufferedInputStream,
        output: OutputStream,
        remoteIp: String,
        lineBuf: ByteArrayOutputStream,
        setSocketTimeout: ((Int) -> Unit)?,
        keepRunning: () -> Boolean,
    ) {
        var isFirstRequest = true
        while (keepRunning()) {
            var startNs = System.nanoTime()
            val logState = RequestLogState()
            var method = ""
            var rawTarget = ""
            var rawPath = ""
            var isPoll = false
            var keepAlive = false
            var responseSent = false
            try {
                setSocketTimeout?.invoke(if (isFirstRequest) 30_000 else keepAliveIdleTimeoutMs)
                val requestLine = try {
                    readAsciiLine(input, lineBuf)
                } catch (_: SocketTimeoutException) {
                    if (!isFirstRequest) return
                    throw SocketTimeoutException("Read timed out")
                } ?: return
                startNs = System.nanoTime()
                isFirstRequest = false
                if (requestLine.isEmpty()) continue

                val parts = requestLine.split(' ')
                if (parts.size < 2) {
                    writeJsonError(output, 400, "Bad Request", logState, keepAlive = false)
                    responseSent = true
                    return
                }
                method = parts[0].uppercase()
                rawTarget = parts[1]
                val version = if (parts.size >= 3) parts[2].uppercase() else "HTTP/1.1"

                val headers = HashMap<String, String>(12)
                while (true) {
                    val line = readAsciiLine(input, lineBuf) ?: break
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        val key = line.substring(0, colon).trim().lowercase()
                        val value = line.substring(colon + 1).trim()
                        headers[key] = value
                    }
                }

                if (headers["expect"]?.equals("100-continue", ignoreCase = true) == true) {
                    output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                    output.flush()
                }

                val connHeader = headers["connection"]
                keepAlive = version == "HTTP/1.1" &&
                    !connHeader.equals("close", ignoreCase = true) &&
                    !headers.containsKey("expect") &&
                    running.get() &&
                    activeConnections.size <= 6

                val qIndex = rawTarget.indexOf('?')
                rawPath = if (qIndex >= 0) rawTarget.substring(0, qIndex) else rawTarget
                val query = if (qIndex >= 0) parseQuery(rawTarget.substring(qIndex + 1)) else emptyMap()
                isPoll = query["poll"] == "1"
                val segments = rawPath.split('/').filter { it.isNotEmpty() }.map { decodePathSegment(it) }

                onActivity?.invoke()
                keepAlive = route(method, segments, query, headers, input, output, logState, keepAlive)
                responseSent = true
            } catch (e: IllegalArgumentException) {
                keepAlive = false
                logState.errorDetail = e.message
                if (!responseSent) {
                    runCatching { writeJsonError(output, 400, e.message ?: "Bad Request", logState, keepAlive = false) }
                }
            } catch (e: Exception) {
                keepAlive = false
                logState.errorDetail = e.message
                if (!responseSent) {
                    runCatching { writeJsonError(output, 500, e.message ?: "Internal Server Error", logState, keepAlive = false) }
                }
            } finally {
                recordRequestLog(method, rawTarget, rawPath, isPoll, remoteIp, startNs, logState)
            }
            if (!keepAlive) return
        }
    }

    private fun recordRequestLog(
        method: String,
        rawTarget: String,
        rawPath: String,
        isPoll: Boolean,
        remoteIp: String,
        startNs: Long,
        state: RequestLogState,
    ) {
        val logger = logStore ?: return
        if (method.isEmpty() || method == "OPTIONS") return
        if (state.isStatic || isPoll) return
        if (rawPath == "/api/v1/logs") return
        val status = state.status
        if ((status == 200 || status == 304) && rawPath.endsWith("/thumb")) return
        val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
        val level = when {
            status >= 500 || status == 0 -> "ERROR"
            status >= 400 -> "WARN"
            else -> "INFO"
        }
        val errSuffix = state.errorDetail?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
        logger.log(level, "HTTP", "$method $rawTarget -> $status (${elapsedMs}ms) from $remoteIp$errSuffix")
    }

    private fun route(
        method: String,
        segments: List<String>,
        query: Map<String, String>,
        headers: Map<String, String>,
        input: BufferedInputStream,
        output: OutputStream,
        logState: RequestLogState,
        keepAlive: Boolean,
    ): Boolean {
        if (method == "OPTIONS") {
            writeBinary(output, 204, "text/plain; charset=utf-8", ByteArray(0), logState, keepAlive = keepAlive)
            return keepAlive
        }
        if (method == "GET" && serveStatic(segments, output, logState, keepAlive)) return keepAlive
        if (method == "GET" && segments.size == 1 && segments[0] == "favicon.ico") {
            logState.isStatic = true
            writeBinary(
                output,
                204,
                "image/x-icon",
                ByteArray(0),
                logState,
                extraHeaders = "Cache-Control: public, max-age=86400\r\n",
                keepAlive = keepAlive,
            )
            return keepAlive
        }

        // /api/v1/...
        if (segments.size < 3 || segments[0] != "api" || segments[1] != "v1") {
            writeJsonError(output, 404, "Not Found", logState, keepAlive = keepAlive)
            return keepAlive
        }

        when {
            // GET /api/v1/info
            segments.size == 3 && segments[2] == "info" -> {
                if (method != "GET") {
                    writeJsonError(output, 405, "Method Not Allowed", logState, keepAlive = keepAlive)
                    return keepAlive
                }
                val info = store.deviceInfo(boundPort)
                writeJson(output, 200, DiscoveryProtocol.json.encodeToString(info), logState, keepAlive = keepAlive)
            }

            // GET /api/v1/usb
            segments.size == 3 && segments[2] == "usb" -> {
                if (method != "GET") {
                    writeJsonError(output, 405, "Method Not Allowed", logState, keepAlive = keepAlive)
                    return keepAlive
                }
                val usbStatus = usbStatusProvider?.invoke() ?: UsbLinkStatus()
                writeJson(output, 200, DiscoveryProtocol.json.encodeToString(usbStatus), logState, keepAlive = keepAlive)
            }

            // GET / DELETE /api/v1/logs
            segments.size == 3 && segments[2] == "logs" -> {
                when (method) {
                    "GET" -> {
                        val limit = query["limit"]?.toIntOrNull() ?: 200
                        val sinceId = query["sinceId"]?.toLongOrNull() ?: 0L
                        val logs = logStore?.entries(limit, sinceId) ?: emptyList()
                        writeJson(output, 200, DiscoveryProtocol.json.encodeToString(logs), logState, keepAlive = keepAlive)
                    }
                    "DELETE" -> {
                        val cleared = logStore?.clear() ?: 0
                        writeJson(output, 200, DiscoveryProtocol.json.encodeToString(DeleteResult(cleared)), logState, keepAlive = keepAlive)
                    }
                    else -> writeJsonError(output, 405, "Method Not Allowed", logState, keepAlive = keepAlive)
                }
            }

            // GET /api/v1/albums
            segments.size == 3 && segments[2] == "albums" -> {
                if (method != "GET") {
                    writeJsonError(output, 405, "Method Not Allowed", logState, keepAlive = keepAlive)
                    return keepAlive
                }
                val albums = store.listAlbums()
                writeJson(output, 200, DiscoveryProtocol.json.encodeToString(albums), logState, keepAlive = keepAlive)
            }

            // DELETE /api/v1/albums/{album}
            segments.size == 4 && segments[2] == "albums" -> {
                if (method != "DELETE") {
                    writeJsonError(output, 405, "Method Not Allowed", logState, keepAlive = keepAlive)
                    return keepAlive
                }
                val album = DiscoveryProtocol.sanitizeAlbumName(segments[3])
                val deleted = store.deleteAlbum(album)
                onMutation?.invoke()
                writeJson(output, 200, DiscoveryProtocol.json.encodeToString(DeleteResult(deleted)), logState, keepAlive = keepAlive)
            }

            // GET /api/v1/albums/{album}/photos
            segments.size == 5 && segments[2] == "albums" && segments[4] == "photos" -> {
                if (method != "GET") {
                    writeJsonError(output, 405, "Method Not Allowed", logState, keepAlive = keepAlive)
                    return keepAlive
                }
                val album = DiscoveryProtocol.sanitizeAlbumName(segments[3])
                val photos = store.listPhotos(album)
                writeJson(output, 200, DiscoveryProtocol.json.encodeToString(photos), logState, keepAlive = keepAlive)
            }

            // POST /api/v1/albums/{album}/upload
            segments.size == 5 && segments[2] == "albums" && segments[4] == "upload" -> {
                if (method != "POST") {
                    writeJsonError(output, 405, "Method Not Allowed", logState, keepAlive = keepAlive)
                    return keepAlive
                }
                val album = DiscoveryProtocol.sanitizeAlbumName(segments[3])
                val rawName = query["name"] ?: headers["x-file-name"]?.let { decodePathSegment(it) }
                val mimeType = (query["mime"] ?: headers["content-type"] ?: "image/jpeg")
                    .substringBefore(';')
                    .trim()
                    .ifEmpty { "image/jpeg" }
                val fallbackExt = when {
                    mimeType.contains("png", ignoreCase = true) -> "png"
                    mimeType.contains("webp", ignoreCase = true) -> "webp"
                    mimeType.contains("heic", ignoreCase = true) -> "heic"
                    mimeType.contains("heif", ignoreCase = true) -> "heif"
                    mimeType.contains("gif", ignoreCase = true) -> "gif"
                    else -> "jpg"
                }
                val fileName = DiscoveryProtocol.sanitizeFileName(rawName, fallbackExt)
                val mode = if (query["mode"]?.equals("replace", ignoreCase = true) == true) {
                    UploadMode.REPLACE
                } else {
                    UploadMode.APPEND
                }
                val takenMs = query["takenMs"]?.toLongOrNull()

                val bodyStream = createBodyStream(headers, input)
                if (bodyStream == null) {
                    writeJsonError(output, 400, "Missing Content-Length or Transfer-Encoding: chunked", logState, keepAlive = false)
                    return false
                }
                val result = store.savePhoto(
                    album = album,
                    fileName = fileName,
                    mimeType = mimeType,
                    takenTimeMs = takenMs,
                    mode = mode,
                    inputStream = bodyStream,
                )
                // Drain any unread bytes cleanly if store returned early
                drainQuietly(bodyStream)
                onMutation?.invoke()
                writeJson(output, 200, DiscoveryProtocol.json.encodeToString(result), logState, keepAlive = keepAlive)
            }

            // GET /api/v1/photos/{id}/thumb
            segments.size == 5 && segments[2] == "photos" && segments[4] == "thumb" -> {
                if (method != "GET") {
                    writeJsonError(output, 405, "Method Not Allowed", logState, keepAlive = keepAlive)
                    return keepAlive
                }
                val etag = "\"thumb-${segments[3]}\""
                val cacheHeaders = "Cache-Control: public, max-age=86400, immutable\r\nETag: $etag\r\n"
                if (headers["if-none-match"]?.trim() == etag) {
                    writeBinary(output, 304, "image/jpeg", ByteArray(0), logState, extraHeaders = cacheHeaders, keepAlive = keepAlive)
                    return keepAlive
                }
                val thumb = store.readThumbnail(segments[3])
                if (thumb == null) {
                    writeJsonError(output, 404, "Thumbnail Not Found", logState, keepAlive = keepAlive)
                    return keepAlive
                }
                writeBinary(output, 200, "image/jpeg", thumb, logState, extraHeaders = cacheHeaders, keepAlive = keepAlive)
            }

            // DELETE /api/v1/photos/{id}
            segments.size == 4 && segments[2] == "photos" -> {
                if (method != "DELETE") {
                    writeJsonError(output, 405, "Method Not Allowed", logState, keepAlive = keepAlive)
                    return keepAlive
                }
                val deleted = store.deletePhoto(segments[3])
                if (!deleted) {
                    writeJsonError(output, 404, "Photo Not Found", logState, keepAlive = keepAlive)
                    return keepAlive
                }
                onMutation?.invoke()
                writeJson(output, 200, DiscoveryProtocol.json.encodeToString(DeleteResult(1)), logState, keepAlive = keepAlive)
            }

            else -> writeJsonError(output, 404, "Not Found", logState, keepAlive = keepAlive)
        }
        return keepAlive
    }

    private fun createBodyStream(headers: Map<String, String>, input: BufferedInputStream): InputStream? {
        val transferEncoding = headers["transfer-encoding"]?.lowercase()
        if (transferEncoding != null && transferEncoding.contains("chunked")) {
            return ChunkedInputStream(input)
        }
        val contentLength = headers["content-length"]?.toLongOrNull() ?: return null
        if (contentLength < 0) return null
        return LimitedInputStream(input, contentLength)
    }

    private fun drainQuietly(stream: InputStream) {
        if (stream is LimitedInputStream && stream.remainingBytes <= 0L) return
        val buf = ByteArray(8192)
        runCatching {
            while (stream.read(buf) > 0) {
                // discard remaining bytes
            }
        }
    }

    private fun writeJsonError(
        output: OutputStream,
        status: Int,
        message: String,
        logState: RequestLogState? = null,
        keepAlive: Boolean = false,
    ) {
        logState?.errorDetail = message
        writeJson(output, status, DiscoveryProtocol.json.encodeToString(ErrorResponse(message)), logState, keepAlive = keepAlive)
    }

    private fun writeJson(
        output: OutputStream,
        status: Int,
        jsonBody: String,
        logState: RequestLogState? = null,
        keepAlive: Boolean = false,
    ) {
        writeBinary(output, status, "application/json; charset=utf-8", jsonBody.toByteArray(StandardCharsets.UTF_8), logState, keepAlive = keepAlive)
    }

    private fun guessMimeType(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "html" -> "text/html; charset=utf-8"
        "css" -> "text/css; charset=utf-8"
        "js" -> "text/javascript; charset=utf-8"
        "svg" -> "image/svg+xml"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        else -> "application/octet-stream"
    }

    private fun serveStatic(
        segments: List<String>,
        output: OutputStream,
        logState: RequestLogState? = null,
        keepAlive: Boolean = false,
    ): Boolean {
        if (segments.any { it == "." || it == ".." || it.contains('\\') || it.contains('\u0000') }) return false
        val rel = if (segments.isEmpty()) "index.html" else segments.joinToString("/")
        val root = staticRoot
        if (root != null) {
            val rootCanon = runCatching { root.canonicalFile }.getOrNull() ?: return false
            val file = runCatching { File(rootCanon, rel).canonicalFile }.getOrNull() ?: return false
            val rootPath = rootCanon.path + File.separator
            if (!file.path.startsWith(rootPath) || !file.isFile) return false
            logState?.isStatic = true
            writeBinary(
                output,
                200,
                guessMimeType(file.name),
                file.readBytes(),
                logState,
                extraHeaders = "Cache-Control: no-cache\r\n",
                keepAlive = keepAlive,
            )
            return true
        }
        val provider = staticResourceProvider ?: return false
        val bytes = provider.invoke(rel) ?: return false
        logState?.isStatic = true
        writeBinary(
            output,
            200,
            guessMimeType(rel),
            bytes,
            logState,
            extraHeaders = "Cache-Control: no-cache\r\n",
            keepAlive = keepAlive,
        )
        return true
    }

    private fun writeBinary(
        output: OutputStream,
        status: Int,
        contentType: String,
        body: ByteArray,
        logState: RequestLogState? = null,
        extraHeaders: String = "",
        keepAlive: Boolean = false,
    ) {
        logState?.status = status
        val reason = when (status) {
            200 -> "OK"
            204 -> "No Content"
            304 -> "Not Modified"
            400 -> "Bad Request"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            else -> "Internal Server Error"
        }
        val headerStr = buildString(256) {
            append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
            if (status != 304 && status != 204) {
                append("Content-Type: ").append(contentType).append("\r\n")
                append("Content-Length: ").append(body.size).append("\r\n")
            }
            if (extraHeaders.isNotEmpty()) {
                append(extraHeaders)
            }
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Methods: GET, POST, DELETE, OPTIONS\r\n")
            append("Access-Control-Allow-Headers: Content-Type, X-File-Name\r\n")
            append("Access-Control-Allow-Private-Network: true\r\n")
            append("Connection: ").append(if (keepAlive) "keep-alive" else "close").append("\r\n")
            append("\r\n")
        }
        val headerBytes = headerStr.toByteArray(StandardCharsets.US_ASCII)
        if (body.isEmpty()) {
            output.write(headerBytes)
        } else if (body.size <= 65_536) {
            val combined = ByteArray(headerBytes.size + body.size)
            System.arraycopy(headerBytes, 0, combined, 0, headerBytes.size)
            System.arraycopy(body, 0, combined, headerBytes.size, body.size)
            output.write(combined)
        } else {
            output.write(headerBytes)
            output.write(body)
        }
        output.flush()
    }

    companion object {
        internal fun readAsciiLine(input: InputStream, scratch: ByteArrayOutputStream = ByteArrayOutputStream(128)): String? {
            scratch.reset()
            var readAny = false
            while (true) {
                val b = input.read()
                if (b == -1) {
                    return if (readAny) scratch.toString(StandardCharsets.UTF_8.name()) else null
                }
                readAny = true
                if (b == '\n'.code) {
                    val raw = scratch.toString(StandardCharsets.UTF_8.name())
                    return if (raw.endsWith("\r")) raw.substring(0, raw.length - 1) else raw
                }
                scratch.write(b)
                if (scratch.size() > 16_384) throw IllegalArgumentException("Header line too long")
            }
        }

        internal fun decodePathSegment(raw: String): String {
            if ('%' !in raw) return raw
            return URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8.name())
        }

        internal fun parseQuery(rawQuery: String): Map<String, String> {
            if (rawQuery.isEmpty()) return emptyMap()
            val map = LinkedHashMap<String, String>()
            for (pair in rawQuery.split('&')) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                if (eq < 0) {
                    val key = if ('%' in pair || '+' in pair) URLDecoder.decode(pair, StandardCharsets.UTF_8.name()) else pair
                    map[key] = ""
                } else {
                    val rawK = pair.substring(0, eq)
                    val rawV = pair.substring(eq + 1)
                    val k = if ('%' in rawK || '+' in rawK) URLDecoder.decode(rawK, StandardCharsets.UTF_8.name()) else rawK
                    val v = if ('%' in rawV || '+' in rawV) URLDecoder.decode(rawV, StandardCharsets.UTF_8.name()) else rawV
                    map[k] = v
                }
            }
            return map
        }
    }

    private class LimitedInputStream(
        private val delegate: InputStream,
        private var remaining: Long,
    ) : InputStream() {
        val remainingBytes: Long
            get() = remaining

        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = delegate.read()
            if (b != -1) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            val count = delegate.read(b, off, toRead)
            if (count > 0) remaining -= count
            return count
        }
    }

    private class ChunkedInputStream(
        private val delegate: InputStream,
    ) : InputStream() {
        private var chunkRemaining = 0L
        private var finished = false
        private val lineScratch = ByteArrayOutputStream(32)

        override fun read(): Int {
            val single = ByteArray(1)
            val n = read(single, 0, 1)
            return if (n == -1) -1 else (single[0].toInt() and 0xFF)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (finished) return -1
            if (len == 0) return 0
            while (chunkRemaining == 0L) {
                val sizeLine = readAsciiLine(delegate, lineScratch) ?: throw EOFException("Unexpected EOF in chunked stream")
                val clean = sizeLine.substringBefore(';').trim()
                val nextSize = clean.toLongOrNull(16) ?: throw IOException("Invalid chunk size: $sizeLine")
                if (nextSize == 0L) {
                    while (true) {
                        val trailer = readAsciiLine(delegate, lineScratch) ?: break
                        if (trailer.isEmpty()) break
                    }
                    finished = true
                    return -1
                }
                chunkRemaining = nextSize
            }
            val toRead = minOf(len.toLong(), chunkRemaining).toInt()
            val count = delegate.read(b, off, toRead)
            if (count == -1) throw EOFException("Unexpected EOF inside chunk")
            chunkRemaining -= count
            if (chunkRemaining == 0L) {
                readAsciiLine(delegate, lineScratch)
            }
            return count
        }
    }
}
