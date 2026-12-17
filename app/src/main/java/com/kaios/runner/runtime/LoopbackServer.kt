package com.kaios.runner.runtime

import android.util.Log
import fi.iki.elonen.NanoHTTPD
import java.io.File
import java.io.ByteArrayInputStream
import java.io.FileInputStream
import java.io.SequenceInputStream
import java.util.Collections
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.URLDecoder
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.json.JSONArray
import org.json.JSONObject

class LoopbackServer(
    private val documentRoot: File,
    private val shimScript: String,
    /**
     * Handles a host-bridge request coming from page JavaScript. Receives the raw request JSON
     * (`{ "method": ..., "parameters": {...} }`) and must return the response JSON
     * (`{ "success": ..., "data": ..., "error": ... }`). When null, the bridge endpoint is
     * disabled and page requests are rejected.
     */
    private val bridgeHandler: ((String) -> String)? = null,
    /** Resolves a camera photo filename to the file on disk. */
    private val cameraFileResolver: ((String) -> File?)? = null,
    /** Resolves an audio recording filename to the file on disk. */
    private val audioFileResolver: ((String) -> File?)? = null,
    /** Resolves a storage path ("storageName/path") to the file on disk. */
    private val storageFileResolver: ((storageName: String, path: String) -> File?)? = null
) {
    private var server: FileServer? = null
    private val keyEvents = KeyEventJournal()
    private val systemMessages = ConcurrentLinkedQueue<JSONObject>()
    var port: Int = 0
        private set

    fun start() {
        check(documentRoot.isDirectory) { "Invalid document root: $documentRoot" }
        stop()
        port = findFreePort()
        activeServer = this
        server = FileServer(port, documentRoot.canonicalFile, shimScript, keyEvents, systemMessages, bridgeHandler, cameraFileResolver, audioFileResolver, storageFileResolver).also {
            it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        }
        Log.d(TAG, "Started on port $port, root: $documentRoot")
    }

    fun stop() {
        activeServer = null
        server?.stop()
        server = null
    }

    val baseUrl: String
        get() = "http://127.0.0.1:$port/"

    fun sendKeyEvent(key: String, phase: String, repeat: Boolean = false) {
        keyEvents.publish(JSONObject()
            .put("key", key)
            .put("phase", phase)
            .put("repeat", repeat))
    }

    fun sendSystemMessage(name: String, data: Map<String, Any>? = null) {
        systemMessages.add(JSONObject().apply {
            put("name", name)
            data?.forEach { (k, v) ->
                when (v) {
                    is Map<*, *> -> put(k, JSONObject(v as Map<String, Any>))
                    else -> put(k, v)
                }
            }
        })
    }

    private class FileServer(
        port: Int,
        private val root: File,
        private val shimScript: String,
        private val keyEvents: KeyEventJournal,
        private val systemMessages: ConcurrentLinkedQueue<JSONObject>,
        private val bridgeHandler: ((String) -> String)?,
        private val cameraFileResolver: ((String) -> File?)?,
        private val audioFileResolver: ((String) -> File?)?,
        private val storageFileResolver: ((String, String) -> File?)?
    ) : NanoHTTPD("127.0.0.1", port) {
        override fun serve(session: IHTTPSession): Response {
            val decodedPath = runCatching { URLDecoder.decode(session.uri, Charsets.UTF_8.name()) }
                .getOrDefault(session.uri)
                .removePrefix("/")

            // The host-bridge endpoint accepts POST bodies (device API requests).
            if (decodedPath == BRIDGE_PATH) {
                return handleBridgeRequest(session)
            }

            // Proxy must accept all HTTP methods, so check it before the general gate.
            if (decodedPath == PROXY_PATH) {
                return proxyRequest(session)
            }

            // Serve captured camera photos.
            if (decodedPath.startsWith(CAMERA_PATH)) {
                return serveCameraFile(decodedPath.removePrefix(CAMERA_PATH))
            }

            // Serve captured audio recordings.
            if (decodedPath.startsWith(AUDIO_PATH)) {
                return serveAudioFile(decodedPath.removePrefix(AUDIO_PATH))
            }

            // Serve files from device storage.
            if (decodedPath.startsWith(STORAGE_PATH)) {
                return serveStorageFile(decodedPath.removePrefix(STORAGE_PATH))
            }

            if (session.method != Method.GET && session.method != Method.HEAD) {
                return newFixedLengthResponse(Response.Status.METHOD_NOT_ALLOWED, MIME_PLAINTEXT, "Method not allowed")
            }

            if (decodedPath == SHIM_PATH) {
                // The script tag URL includes ?keyCursor=N so each cursor value is a
                // distinct URL — safe to cache aggressively (immutable per URL).
                return newFixedLengthResponse(
                    Response.Status.OK,
                    "application/javascript; charset=utf-8",
                    shimScript
                ).also {
                    it.addHeader("Access-Control-Allow-Origin", "*")
                    it.addHeader("Cache-Control", "max-age=3600, immutable")
                }
            }
            if (decodedPath == KEY_EVENTS_PATH) {
                val after = session.parameters["since"]?.firstOrNull()?.toLongOrNull()
                val batch = keyEvents.poll(after, KEY_POLL_TIMEOUT_SECONDS, MAX_KEYS_PER_POLL)
                val response = JSONObject(batch.toJson())
                val messagesArray = JSONArray()
                while (true) {
                    val msg = systemMessages.poll() ?: break
                    messagesArray.put(msg)
                }
                response.put("messages", messagesArray)
                return withCommonHeaders(newFixedLengthResponse(
                    Response.Status.OK,
                    "application/json; charset=utf-8",
                    response.toString()
                ))
            }
            if (decodedPath == LOCAL_FILES_PATH) {
                val localDir = File(root, LOCAL_FILES_DIR)
                val files = localDir.listFiles()
                    ?.filter { it.isFile }
                    ?.sortedBy { it.name.lowercase() }
                    ?.map { "$LOCAL_FILES_DIR/${it.name}" }
                    .orEmpty()
                return withCommonHeaders(newFixedLengthResponse(
                    Response.Status.OK,
                    "application/json; charset=utf-8",
                    JSONArray(files).toString()
                ))
            }
            val requested = File(root, decodedPath).canonicalFile
            if (requested != root && !requested.path.startsWith(root.path + File.separator)) {
                return newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "Forbidden")
            }

            val file = when {
                requested.isDirectory -> File(requested, "index.html")
                else -> requested
            }
            if (!file.isFile) {
                return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found")
            }

            val response = if (file.extension.equals("html", ignoreCase = true) ||
                file.extension.equals("htm", ignoreCase = true)) {
                // Read file once as raw bytes; scan only the first 4 KB to locate <head>
                // and splice the shim tag via SequenceInputStream — avoids allocating a
                // second full-file String copy just for the injection.
                val fileBytes = file.readBytes()
                val cursor = keyEvents.currentCursor()
                val tagBytes = "<script src=\"/$SHIM_PATH?keyCursor=$cursor\"></script>"
                    .toByteArray(Charsets.UTF_8)
                val scanSize = minOf(fileBytes.size, 4096)
                val scanStr = String(fileBytes, 0, scanSize, Charsets.UTF_8)
                val head = HEAD_TAG_REGEX.find(scanStr)
                val injectAt: Int = if (head != null) {
                    // Convert char offset back to a byte offset (handles multi-byte chars).
                    scanStr.substring(0, head.range.last + 1)
                        .toByteArray(Charsets.UTF_8).size
                } else 0
                val totalLen = fileBytes.size.toLong() + tagBytes.size
                val stream = SequenceInputStream(
                    Collections.enumeration(listOf(
                        ByteArrayInputStream(fileBytes, 0, injectAt),
                        ByteArrayInputStream(tagBytes),
                        ByteArrayInputStream(fileBytes, injectAt, fileBytes.size - injectAt)
                    ))
                )
                newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8",
                    stream, totalLen)
            } else {
                serveFileWithRange(session, file)
            }
            return withCommonHeaders(response)
        }

        private fun serveFileWithRange(session: IHTTPSession, file: File): Response {
            val rangeHeader = session.headers["range"] ?: session.headers["Range"]
            val contentLength = file.length()
            if (rangeHeader != null && rangeHeader.startsWith("bytes=", ignoreCase = true)) {
                val byteSpec = rangeHeader.substring("bytes=".length).trim()
                    .split(",").firstOrNull()?.trim() ?: ""
                val match = RANGE_REGEX.find(byteSpec)
                if (match != null) {
                    val start = match.groupValues[1].toLongOrNull() ?: 0L
                    val endStr = match.groupValues[2]
                    val realEnd = when {
                        endStr.isNotEmpty() -> minOf(endStr.toLongOrNull() ?: (contentLength - 1), contentLength - 1)
                        else -> contentLength - 1
                    }
                    if (start >= contentLength) {
                        return newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, mimeType(file), "")
                    }
                    val len = realEnd - start + 1
                    val partialStream = FileInputStream(file).apply { skip(start) }
                    val response = newFixedLengthResponse(Response.Status.PARTIAL_CONTENT,
                        mimeType(file), partialStream, len)
                    response.addHeader("Content-Range", "bytes $start-$realEnd/$contentLength")
                    response.addHeader("Accept-Ranges", "bytes")
                    return response
                }
            }
            return newChunkedResponse(Response.Status.OK, mimeType(file), file.inputStream())
        }

        private fun handleBridgeRequest(session: IHTTPSession): Response {
            val handler = bridgeHandler
                ?: return withCommonHeaders(newFixedLengthResponse(
                    Response.Status.NOT_FOUND,
                    "application/json; charset=utf-8",
                    JSONObject().put("success", false).put("error", "Bridge disabled").toString()
                ))
            if (session.method != Method.POST) {
                return newFixedLengthResponse(Response.Status.METHOD_NOT_ALLOWED, MIME_PLAINTEXT, "Method not allowed")
            }
            val body = runCatching {
                val files = HashMap<String, String>()
                session.parseBody(files)
                files["postData"]
            }.getOrNull().orEmpty()

            val responseJson = runCatching { handler(body) }.getOrElse { error ->
                Log.w(TAG, "Bridge handler failed", error)
                JSONObject()
                    .put("success", false)
                    .put("error", error.message ?: "Bridge error")
                    .toString()
            }
            return withCommonHeaders(newFixedLengthResponse(
                Response.Status.OK,
                "application/json; charset=utf-8",
                responseJson
            ))
        }

        private fun serveCameraFile(filename: String): Response {
            val resolver = cameraFileResolver
                ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Camera not available")
            val file = resolver(filename)
                ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Photo not found")
            return withCommonHeaders(newChunkedResponse(Response.Status.OK, mimeType(file), file.inputStream()))
        }

        private fun serveAudioFile(filename: String): Response {
            val resolver = audioFileResolver
                ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Audio capture not available")
            val file = resolver(filename)
                ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Recording not found")
            return withCommonHeaders(newChunkedResponse(Response.Status.OK, mimeType(file), file.inputStream()))
        }

        private fun serveStorageFile(path: String): Response {
            val resolver = storageFileResolver
                ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Storage not available")
            // Path format: storageName/relative/path/to/file
            val separatorIndex = path.indexOf('/')
            if (separatorIndex < 0) {
                return newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "Invalid storage path")
            }
            val storageName = path.substring(0, separatorIndex)
            val filePath = path.substring(separatorIndex + 1)
            val file = resolver(storageName, filePath)
                ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "File not found")
            return withCommonHeaders(newChunkedResponse(Response.Status.OK, mimeType(file), file.inputStream()))
        }

        private fun withCommonHeaders(response: Response): Response {
            response.addHeader("Access-Control-Allow-Origin", "*")
            response.addHeader("Cache-Control", "no-cache")
            return response
        }

        private fun mimeType(file: File): String = when (file.extension.lowercase()) {
            "css" -> "text/css"
            "js", "mjs" -> "application/javascript"
            "json", "map" -> "application/json"
            "webmanifest" -> "application/manifest+json"
            "m3u" -> "audio/x-mpegurl"
            "m3u8" -> "application/vnd.apple.mpegurl"
            "svg" -> "image/svg+xml"
            "wasm" -> "application/wasm"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            "ttf" -> "font/ttf"
            "otf" -> "font/otf"
            else -> getMimeTypeForFile(file.name)
        }

        private fun proxyRequest(session: IHTTPSession): Response {
            val target = session.parameters["url"]?.firstOrNull()
            var uri = runCatching { URI(target ?: "") }.getOrNull()
            if (!isAllowedProxyTarget(uri)) {
                return newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "Proxy target denied")
            }

            // `meta=1` asks only whether the page can be used, not for its content. A
            // browser app needs this before it frames a URL: X-Frame-Options and a CSP
            // frame-ancestors directive are invisible to page JavaScript, so without it the
            // app can only discover a refusal by watching a frame stay blank.
            if (session.parameters["meta"]?.firstOrNull() != null) {
                return proxyMetadata(requireNotNull(uri))
            }

            val httpMethod = session.method.toString()
            // The request body is read once up front: a redirected request has to replay it,
            // and the session's input stream can only be consumed a single time.
            val requestBody = if (httpMethod != "GET" && httpMethod != "HEAD") {
                runCatching {
                    val files = HashMap<String, String>()
                    session.parseBody(files)
                    files["postData"].orEmpty()
                }.getOrDefault("")
            } else {
                ""
            }

            return runCatching {
                var redirects = 0
                while (true) {
                    val connection = requireNotNull(uri).toURL().openConnection() as HttpURLConnection
                    try {
                        // Redirects are followed manually: letting HttpURLConnection chase them
                        // would skip the public-host check on every hop after the first, so a
                        // public URL that 302s to 169.254.169.254 or a LAN address would be
                        // proxied straight back to the page.
                        connection.instanceFollowRedirects = false
                        connection.connectTimeout = 15_000
                        connection.readTimeout = 20_000
                        connection.requestMethod = httpMethod
                        connection.setRequestProperty("Accept", "*/*")
                        connection.setRequestProperty("User-Agent", PROXY_USER_AGENT)

                        if (requestBody.isNotEmpty()) {
                            connection.doOutput = true
                            connection.setRequestProperty(
                                "Content-Type",
                                session.headers["content-type"] ?: "application/x-www-form-urlencoded"
                            )
                            connection.outputStream.use { os ->
                                os.write(requestBody.toByteArray(Charsets.UTF_8))
                            }
                        }

                        val code = connection.responseCode
                        if (code in REDIRECT_CODES) {
                            val location = connection.getHeaderField("Location")
                            redirects++
                            if (redirects > MAX_PROXY_REDIRECTS || location.isNullOrBlank()) {
                                return@runCatching newFixedLengthResponse(
                                    Response.Status.FORBIDDEN, MIME_PLAINTEXT, "Proxy redirect denied"
                                )
                            }
                            val next = runCatching { uri!!.resolve(location) }.getOrNull()
                            if (!isAllowedProxyTarget(next)) {
                                Log.w(TAG, "Blocked proxy redirect to a non-public host")
                                return@runCatching newFixedLengthResponse(
                                    Response.Status.FORBIDDEN, MIME_PLAINTEXT, "Proxy redirect denied"
                                )
                            }
                            uri = next
                            continue
                        }

                        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                        val bodyBytes = stream?.use { it.readBoundedBytes(MAX_PROXY_RESPONSE_BYTES) } ?: ByteArray(0)
                        val mime = connection.contentType?.substringBefore(';') ?: "application/octet-stream"
                        @Suppress("DEPRECATION")
                        val status = Response.Status.lookup(code) ?:
                            if (code in 200..299) Response.Status.OK else Response.Status.INTERNAL_ERROR
                        return@runCatching withCommonHeaders(
                            newFixedLengthResponse(status, mime, bodyBytes.inputStream(), bodyBytes.size.toLong())
                        )
                    } finally {
                        connection.disconnect()
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Proxy request failed")
            }.getOrElse { error ->
                Log.w(TAG, "Proxy request failed: $target", error)
                newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Proxy request failed")
            }
        }

        /**
         * Reports whether [target] can be displayed in a frame, and the headers that decide
         * it. Uses HEAD where the server supports it so a pre-flight costs almost nothing,
         * falling back to GET for the many servers that reject HEAD. Redirects are followed
         * with the same per-hop host validation as a normal proxy request.
         */
        private fun proxyMetadata(target: URI): Response {
            var uri: URI? = target
            var redirects = 0
            var method = "HEAD"

            return runCatching {
                while (true) {
                    val connection = requireNotNull(uri).toURL().openConnection() as HttpURLConnection
                    try {
                        connection.instanceFollowRedirects = false
                        connection.connectTimeout = 15_000
                        connection.readTimeout = 20_000
                        connection.requestMethod = method
                        connection.setRequestProperty("Accept", "*/*")
                        connection.setRequestProperty("User-Agent", PROXY_USER_AGENT)

                        val code = connection.responseCode
                        // Some origins answer HEAD with 405/501; retry those once as GET.
                        if (method == "HEAD" && (code == 405 || code == 501)) {
                            method = "GET"
                            continue
                        }
                        if (code in REDIRECT_CODES) {
                            val location = connection.getHeaderField("Location")
                            redirects++
                            if (redirects > MAX_PROXY_REDIRECTS || location.isNullOrBlank()) break
                            val next = runCatching { uri!!.resolve(location) }.getOrNull()
                            if (!isAllowedProxyTarget(next)) {
                                Log.w(TAG, "Blocked proxy redirect to a non-public host")
                                break
                            }
                            uri = next
                            continue
                        }

                        val frameOptions = connection.getHeaderField("X-Frame-Options").orEmpty()
                        val csp = connection.getHeaderField("Content-Security-Policy").orEmpty()
                        val payload = JSONObject()
                            .put("url", uri.toString())
                            .put("status", code)
                            .put("contentType", connection.contentType.orEmpty())
                            .put("xFrameOptions", frameOptions)
                            .put("contentSecurityPolicy", csp)
                            .put("frameable", isFrameable(frameOptions, csp))
                        return withCommonHeaders(newFixedLengthResponse(
                            Response.Status.OK,
                            "application/json; charset=utf-8",
                            payload.toString()
                        ))
                    } finally {
                        connection.disconnect()
                    }
                }
                newFixedLengthResponse(
                    Response.Status.OK,
                    "application/json; charset=utf-8",
                    JSONObject().put("frameable", false).put("status", 0)
                        .put("error", "Could not resolve the target").toString()
                )
            }.getOrElse { error ->
                Log.w(TAG, "Proxy metadata failed: $target", error)
                withCommonHeaders(newFixedLengthResponse(
                    Response.Status.OK,
                    "application/json; charset=utf-8",
                    JSONObject().put("frameable", false).put("status", 0)
                        .put("error", error.message ?: "Metadata request failed").toString()
                ))
            }
        }

        /** Reads at most [limit] bytes, so a hostile origin cannot exhaust process memory. */
        private fun java.io.InputStream.readBoundedBytes(limit: Int): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var total = 0
            while (total < limit) {
                val read = read(buffer, 0, minOf(buffer.size, limit - total))
                if (read < 0) break
                out.write(buffer, 0, read)
                total += read
            }
            return out.toByteArray()
        }

        private fun isAllowedProxyTarget(uri: URI?): Boolean =
            NetworkTargets.isAllowedTarget(uri)

        private fun isPublicHost(host: String): Boolean =
            NetworkTargets.isPublicHost(host)
    }

    private class KeyEventJournal {
        private data class Entry(val sequence: Long, val payload: String)

        data class Batch(val cursor: Long, val events: List<String>) {
            // Events are already serialised JSON strings; build the response manually
            // to avoid an unnecessary parse-then-serialize round-trip per event.
            fun toJson(): String = buildString {
                append("{\"cursor\":")
                append(cursor)
                append(",\"events\":[")
                events.forEachIndexed { i, event ->
                    if (i > 0) append(',')
                    append(event)
                }
                append("]}")
            }
        }

        private val lock = ReentrantLock()
        private val changed = lock.newCondition()
        private val entries = ArrayDeque<Entry>()
        private var latestSequence = 0L

        fun currentCursor(): Long = lock.withLock { latestSequence }

        fun publish(event: JSONObject) = lock.withLock {
            latestSequence += 1
            // Mutate the caller-owned object directly (callers never reuse it) to avoid
            // a JSONObject(event.toString()) round-trip that serialises then re-parses.
            event.put("sequence", latestSequence)
            val payload = event.toString()
            entries.addLast(Entry(latestSequence, payload))
            while (entries.size > MAX_BUFFERED_KEY_EVENTS) entries.removeFirst()
            changed.signalAll()
        }

        fun poll(after: Long?, timeoutSeconds: Long, limit: Int): Batch = lock.withLock {
            if (after == null) return Batch(latestSequence, emptyList())

            var remainingNanos = TimeUnit.SECONDS.toNanos(timeoutSeconds)
            while (latestSequence <= after && remainingNanos > 0L) {
                remainingNanos = try {
                    changed.awaitNanos(remainingNanos)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    0L
                }
            }

            val available = entries.asSequence()
                .filter { it.sequence > after }
                .take(limit)
                .toList()
            val cursor = available.lastOrNull()?.sequence ?: latestSequence
            Batch(cursor, available.map { it.payload })
        }
    }

    companion object {
        @Volatile
        var activeServer: LoopbackServer? = null

        private const val TAG = "LoopbackServer"
        private const val SHIM_PATH = "__kaios_shim.js"
        private const val PROXY_PATH = "__kaios_proxy"
        private const val KEY_EVENTS_PATH = "__kaios_keys"
        private const val LOCAL_FILES_PATH = "__kaios_local_files"
        private const val BRIDGE_PATH = "__kaios_bridge"
        private const val CAMERA_PATH = "__kaios_camera/"
        private const val AUDIO_PATH = "__kaios_audio/"
        private const val STORAGE_PATH = "__kaios_storage/"
        private const val LOCAL_FILES_DIR = "local-files"
        private const val MAX_KEYS_PER_POLL = 64
        private const val MAX_BUFFERED_KEY_EVENTS = 256
        // 2 s keeps worker threads available for bridge calls; the shim reconnects
        // immediately after each response so key latency is unaffected.
        private const val KEY_POLL_TIMEOUT_SECONDS = 2L
        private const val MAX_PROXY_REDIRECTS = 5
        private const val MAX_PROXY_RESPONSE_BYTES = 16 * 1024 * 1024
        private const val PROXY_USER_AGENT = "KaiRuntime/0.5"
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private val HEAD_TAG_REGEX = Regex("<head(?:\\s[^>]*)?>", RegexOption.IGNORE_CASE)
        private val RANGE_REGEX = """(\d+)-(\d*)""".toRegex()

        fun findFreePort(): Int = ServerSocket(0).use { it.localPort }

        /**
         * Decides whether a page may be embedded in a frame served from the package's
         * loopback origin.
         *
         * A packaged app is always at `http://127.0.0.1:<port>`, so it is cross-origin with
         * every remote site. That makes `SAMEORIGIN` as fatal as `DENY` here, which is the
         * case that trips up browser apps: the frame simply stays blank with nothing
         * readable from page JavaScript to explain why.
         */
        fun isFrameable(xFrameOptions: String?, contentSecurityPolicy: String?): Boolean {
            val xfo = xFrameOptions.orEmpty().trim().lowercase()
            if (xfo.isNotEmpty()) {
                // ALLOW-FROM is obsolete and could only ever name a fixed origin, never a
                // loopback port assigned at launch, so any directive present means no.
                if (xfo.startsWith("deny") || xfo.startsWith("sameorigin") || xfo.startsWith("allow-from")) {
                    return false
                }
            }

            val csp = contentSecurityPolicy.orEmpty().lowercase()
            val directive = csp.split(';')
                .map { it.trim() }
                .firstOrNull { it.startsWith("frame-ancestors") }
                ?: return true

            val sources = directive.removePrefix("frame-ancestors").trim()
            if (sources.isEmpty() || sources.contains("'none'")) return false
            if (sources.split(Regex("\\s+")).any { it == "*" }) return true
            // A site can only permit us deliberately, by naming the loopback host.
            return sources.contains("127.0.0.1") || sources.contains("localhost")
        }
    }
}
