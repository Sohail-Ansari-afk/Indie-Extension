package eu.kanade.tachiyomi.animeextension.hi.hindidrama

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * High-speed loopback HTTP proxy (`127.0.0.1:<port>`) backed by a kept-alive Android WebView.
 *
 * Key optimizations over base64 `JavaBridge`:
 * 1. **Raw binary loopback upload (`POST http://127.0.0.1:<port>/u?id=<id>`)**: Chromium pushes
 *    segment bytes straight over TCP loopback with zero `String.fromCharCode` / `btoa` /
 *    `Base64.decode` / `JavaBridge` bottleneck. Falls back to chunked `JavaBridge` only if
 *    a WebView blocks the loopback POST.
 * 2. **`AbortController` cancellation**: when `mpv` drops an unused probe socket, the in-flight
 *    WebView `fetch()` is aborted immediately.
 * 3. **Bounded lookahead prefetch**: once playback moves past `seg-1`, the next 2 segments are
 *    prefetched in the background into a small RAM cache so `mpv` reads them in < 5 ms.
 */
object HindiDramaUpboltProxy {

    private const val TAG = "HindiDramaProxy"
    private const val START_TIMEOUT_SEC = 20L
    private const val CHUNK_TIMEOUT_SEC = 20L
    private const val MAX_PREFETCH_ENTRIES = 8
    private const val MAX_PREFETCH_BYTES = 24L * 1024 * 1024
    private const val COPY_BUF_SIZE = 65536
    private val EOF_SENTINEL = ByteArray(0)
    private val ERR_SENTINEL = ByteArray(0)

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val workerPool = Executors.newCachedThreadPool()
    private val reqSeq = AtomicInteger(0)
    private val pending = ConcurrentHashMap<Int, StreamSlot>()

    // Segment lookahead map: currentSegmentUrl -> next segment URLs (ordered)
    private val nextSegMap = ConcurrentHashMap<String, List<String>>()
    private val prefetchInFlight = ConcurrentHashMap.newKeySet<String>()
    private val prefetchCache = object : LinkedHashMap<String, CachedSegment>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedSegment>): Boolean = size > MAX_PREFETCH_ENTRIES
    }

    @Volatile
    private var prefetchBytes = 0L

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var port: Int = -1

    @Volatile
    private var activeWebView: WebView? = null

    private data class CachedSegment(val contentType: String, val bytes: ByteArray)

    private class BinaryUpload(
        val contentType: String,
        val contentLength: Long,
        val input: InputStream,
        val doneLatch: CountDownLatch = CountDownLatch(1),
    )

    private class StreamSlot(val url: String, val startMs: Long = System.currentTimeMillis()) {
        @Volatile
        var status: Int = 0

        @Volatile
        var contentType: String = ""

        @Volatile
        var errorMsg: String = ""

        val uploadRef = AtomicReference<BinaryUpload?>(null)
        val started = LinkedBlockingQueue<Boolean>(1)
        val chunks = LinkedBlockingQueue<ByteArray>()
        val aborted = AtomicBoolean(false)
    }

    private val jsBridge = object {
        @JavascriptInterface
        fun onStart(id: Int, status: Int, contentType: String) {
            val slot = pending[id] ?: return
            slot.status = status
            slot.contentType = contentType
            slot.started.offer(true)
        }

        @JavascriptInterface
        fun onChunk(id: Int, base64Chunk: String) {
            val slot = pending[id] ?: return
            if (slot.aborted.get() || base64Chunk.isEmpty()) return
            val bytes = runCatching { Base64.decode(base64Chunk, Base64.DEFAULT) }.getOrNull() ?: return
            if (bytes.isNotEmpty()) slot.chunks.offer(bytes)
        }

        @JavascriptInterface
        fun onEnd(id: Int) {
            val slot = pending.remove(id) ?: return
            slot.chunks.offer(EOF_SENTINEL)
        }

        @JavascriptInterface
        fun onError(id: Int, status: Int, message: String) {
            val slot = pending.remove(id) ?: return
            slot.status = if (status in 400..599) status else 502
            slot.errorMsg = message
            slot.started.offer(false)
            slot.chunks.offer(ERR_SENTINEL)
        }
    }

    @SuppressLint("AddJavascriptInterface")
    fun registerBridge(webView: WebView) {
        webView.addJavascriptInterface(jsBridge, "HDPX")
    }

    @Synchronized
    fun attach(webView: WebView) {
        ensureServerStarted()
        val previous = activeWebView
        activeWebView = webView

        clearCache()
        nextSegMap.clear()
        prefetchInFlight.clear()
        pending.entries.toList().forEach { (id, slot) ->
            if (pending.remove(id, slot)) {
                slot.aborted.set(true)
                slot.status = 503
                slot.started.offer(false)
                slot.chunks.offer(ERR_SENTINEL)
            }
        }

        mainHandler.post {
            if (previous != null && previous !== webView) {
                runCatching {
                    previous.stopLoading()
                    previous.loadUrl("about:blank")
                    previous.destroy()
                }
            }
            webView.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): WebResourceResponse? {
                    val lower = request?.url?.toString()?.lowercase().orEmpty()
                    if (isBlocked(lower)) {
                        return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
                    }
                    return super.shouldInterceptRequest(view, request)
                }
            }
            runCatching {
                webView.evaluateJavascript(TEARDOWN_AND_INSTALL_JS, null)
            }
        }
    }

    fun proxyUrl(targetUrl: String): String {
        ensureServerStarted()
        val encoded = URLEncoder.encode(targetUrl, "UTF-8")
        return "http://127.0.0.1:$port/p?u=$encoded"
    }

    fun rewritePlaylist(playlistBody: String, playlistUrl: String): String {
        ensureServerStarted()
        val uriAttrRegex = Regex("""URI="([^"]+)"""")
        val segmentUrls = ArrayList<String>()

        val rewritten = playlistBody.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> line
                trimmed.startsWith("#") -> uriAttrRegex.replace(line) { m ->
                    val abs = resolveUrl(m.groupValues[1], playlistUrl)
                    if (abs != null) """URI="${proxyUrl(abs)}"""" else m.value
                }
                else -> {
                    val abs = resolveUrl(trimmed, playlistUrl)
                    if (abs != null) {
                        if (!abs.substringBefore("?").lowercase().endsWith(".m3u8")) {
                            segmentUrls += abs
                        }
                        proxyUrl(abs)
                    } else {
                        line
                    }
                }
            }
        }

        // Index next 4 segments for fast lookahead prefetch during playback & download.
        for (i in segmentUrls.indices) {
            val next = buildList {
                for (offset in 1..4) {
                    if (i + offset < segmentUrls.size) add(segmentUrls[i + offset])
                }
            }
            if (next.isNotEmpty()) nextSegMap[segmentUrls[i]] = next
        }
        return rewritten
    }

    @Synchronized
    private fun ensureServerStarted() {
        val current = serverSocket
        if (current != null && !current.isClosed) return

        val socket = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        serverSocket = socket
        port = socket.localPort
        Log.d(TAG, "Started Upbolt fast binary proxy on 127.0.0.1:$port")

        Thread({
            while (!socket.isClosed) {
                try {
                    val client = socket.accept()
                    workerPool.execute { handleClient(client) }
                } catch (_: Exception) {
                    if (socket.isClosed) break
                }
            }
        }, "HindiDramaUpboltProxy").apply {
            isDaemon = true
            start()
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            runCatching {
                sock.soTimeout = 30_000
                sock.tcpNoDelay = true
                val input = BufferedInputStream(sock.getInputStream(), COPY_BUF_SIZE)
                val requestLine = readAsciiLine(input) ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0].uppercase()
                val rawPath = parts[1]

                var contentLength = -1L
                while (true) {
                    val line = readAsciiLine(input)
                    if (line.isNullOrEmpty()) break
                    if (line.startsWith("content-length:", ignoreCase = true)) {
                        contentLength = line.substringAfter(":").trim().toLongOrNull() ?: -1L
                    }
                }

                val out = sock.getOutputStream()
                val pathOnly = rawPath.substringBefore("?")

                when {
                    method == "OPTIONS" -> {
                        val header = buildString {
                            append("HTTP/1.1 204 No Content\r\n")
                            append("Access-Control-Allow-Origin: *\r\n")
                            append("Access-Control-Allow-Methods: POST, GET, OPTIONS\r\n")
                            append("Access-Control-Allow-Headers: *\r\n")
                            append("Access-Control-Allow-Private-Network: true\r\n")
                            append("Content-Length: 0\r\n")
                            append("Connection: close\r\n\r\n")
                        }
                        out.write(header.toByteArray(StandardCharsets.US_ASCII))
                        out.flush()
                    }
                    pathOnly == "/u" && method == "POST" -> handleUpload(rawPath, contentLength, input, out)
                    else -> handleProxyGet(rawPath, method == "HEAD", out)
                }
            }.onFailure {
                Log.w(TAG, "Proxy client error: ${it.message}")
            }
        }
    }

    private fun handleUpload(rawPath: String, contentLength: Long, input: InputStream, out: OutputStream) {
        val params = parseQuery(rawPath)
        val id = params["id"]?.toIntOrNull()
        val ct = params["ct"].orEmpty()
        val slot = id?.let { pending[it] }

        if (slot == null || slot.aborted.get()) {
            writeFixedResponse(out, 410, "text/plain", ByteArray(0), headOnly = false, cors = true)
            return
        }

        val upload = BinaryUpload(ct, contentLength, input)
        if (!slot.uploadRef.compareAndSet(null, upload)) {
            writeFixedResponse(out, 409, "text/plain", ByteArray(0), headOnly = false, cors = true)
            return
        }
        slot.status = 200
        slot.contentType = ct
        slot.started.offer(true)

        // Wait until the consumer finishes copying bytes directly out of `input`.
        upload.doneLatch.await(CHUNK_TIMEOUT_SEC, TimeUnit.SECONDS)
        writeFixedResponse(out, 200, "text/plain", ByteArray(0), headOnly = false, cors = true)
    }

    private fun handleProxyGet(rawPath: String, headOnly: Boolean, out: OutputStream) {
        val targetUrl = parseQuery(rawPath)["u"]
        if (targetUrl.isNullOrBlank()) {
            writeFixedResponse(out, 400, "text/plain", "Missing u parameter".toByteArray(), headOnly)
            return
        }

        val isPlaylistUrl = targetUrl.substringBefore("?").lowercase().endsWith(".m3u8")

        // Serve prefetched segment instantaneously from RAM if available.
        if (!isPlaylistUrl) {
            val cached = takeCached(targetUrl)
            if (cached != null) {
                Log.d(TAG, "CACHE HIT ${shortName(targetUrl)} -> ${cached.bytes.size}B")
                writeFixedResponse(out, 200, cached.contentType, cached.bytes, headOnly)
                triggerPrefetchIfPlayback(targetUrl)
                return
            }
        }

        val slot = startWebViewFetch(targetUrl) ?: run {
            writeFixedResponse(out, 503, "text/plain", ByteArray(0), headOnly)
            return
        }
        val id = slot.first
        val stream = slot.second

        try {
            val didStart = stream.started.poll(START_TIMEOUT_SEC, TimeUnit.SECONDS) ?: false
            if (!didStart || stream.status != 200) {
                pending.remove(id)
                abortWebViewFetch(id)
                val code = stream.status.takeIf { it in 400..599 } ?: 502
                Log.w(TAG, "Proxy failed ($code) ${stream.errorMsg} for ${shortName(targetUrl)}")
                writeFixedResponse(out, code, "text/plain", ByteArray(0), headOnly)
                return
            }

            val isPlaylist = isPlaylistUrl || stream.contentType.contains("mpegurl", ignoreCase = true)
            val upload = stream.uploadRef.get()

            if (isPlaylist) {
                val rawBytes = readSlotBytes(upload, stream)
                pending.remove(id)
                val rawText = String(rawBytes, StandardCharsets.UTF_8)
                val rewritten = if (rawText.contains("#EXTM3U")) rewritePlaylist(rawText, targetUrl) else rawText
                val bytes = rewritten.toByteArray(StandardCharsets.UTF_8)
                Log.d(TAG, "Playlist ${shortName(targetUrl)} -> ${bytes.size}B in ${System.currentTimeMillis() - stream.startMs}ms")
                writeFixedResponse(out, 200, "application/vnd.apple.mpegurl", bytes, headOnly)
            } else {
                val ct = when {
                    stream.contentType.isNotBlank() -> stream.contentType
                    targetUrl.substringBefore("?").lowercase().endsWith(".ts") -> "video/mp2t"
                    targetUrl.substringBefore("?").lowercase().endsWith(".vtt") -> "text/vtt"
                    else -> "application/octet-stream"
                }

                if (upload != null) {
                    val total = streamBinaryUpload(upload, ct, headOnly, out)
                    pending.remove(id)
                    Log.d(TAG, "BIN ${shortName(targetUrl)} -> ${total}B in ${System.currentTimeMillis() - stream.startMs}ms")
                } else {
                    val total = streamChunkedFallback(stream, ct, headOnly, out)
                    pending.remove(id)
                    Log.d(TAG, "B64 ${shortName(targetUrl)} -> ${total}B in ${System.currentTimeMillis() - stream.startMs}ms")
                }
                triggerPrefetchIfPlayback(targetUrl)
            }
        } catch (e: Exception) {
            stream.aborted.set(true)
            pending.remove(id)
            abortWebViewFetch(id)
            stream.uploadRef.get()?.doneLatch?.countDown()
            Log.w(TAG, "Aborted/closed ${shortName(targetUrl)}: ${e.message}")
        }
    }

    private fun readSlotBytes(upload: BinaryUpload?, slot: StreamSlot): ByteArray {
        val buf = ByteArrayOutputStream()
        if (upload != null) {
            try {
                copyWithLimit(upload.input, buf, upload.contentLength)
            } finally {
                upload.doneLatch.countDown()
            }
        } else {
            while (true) {
                val chunk = slot.chunks.poll(CHUNK_TIMEOUT_SEC, TimeUnit.SECONDS) ?: break
                if (chunk === EOF_SENTINEL || chunk === ERR_SENTINEL) break
                buf.write(chunk)
            }
        }
        return buf.toByteArray()
    }

    private fun streamBinaryUpload(upload: BinaryUpload, ct: String, headOnly: Boolean, out: OutputStream): Long = try {
        val hasLen = upload.contentLength >= 0
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: $ct\r\n")
            if (hasLen) {
                append("Content-Length: ${upload.contentLength}\r\n")
            } else {
                append("Transfer-Encoding: chunked\r\n")
            }
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(StandardCharsets.US_ASCII))
        if (headOnly) {
            if (!hasLen) out.write("0\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            out.flush()
            0L
        } else if (hasLen) {
            val copied = copyWithLimit(upload.input, out, upload.contentLength)
            out.flush()
            copied
        } else {
            val buffer = ByteArray(COPY_BUF_SIZE)
            var total = 0L
            while (true) {
                val n = upload.input.read(buffer)
                if (n <= 0) break
                out.write("${n.toString(16)}\r\n".toByteArray(StandardCharsets.US_ASCII))
                out.write(buffer, 0, n)
                out.write("\r\n".toByteArray(StandardCharsets.US_ASCII))
                out.flush()
                total += n
            }
            out.write("0\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            out.flush()
            total
        }
    } finally {
        upload.doneLatch.countDown()
    }

    private fun streamChunkedFallback(slot: StreamSlot, ct: String, headOnly: Boolean, out: OutputStream): Long {
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: $ct\r\n")
            append("Transfer-Encoding: chunked\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(StandardCharsets.US_ASCII))
        if (headOnly) {
            out.write("0\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            out.flush()
            return 0L
        }
        var total = 0L
        while (true) {
            val chunk = slot.chunks.poll(CHUNK_TIMEOUT_SEC, TimeUnit.SECONDS) ?: break
            if (chunk === EOF_SENTINEL || chunk === ERR_SENTINEL) break
            out.write("${chunk.size.toString(16)}\r\n".toByteArray(StandardCharsets.US_ASCII))
            out.write(chunk)
            out.write("\r\n".toByteArray(StandardCharsets.US_ASCII))
            out.flush()
            total += chunk.size
        }
        out.write("0\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        out.flush()
        return total
    }

    private fun copyWithLimit(input: InputStream, out: OutputStream, contentLength: Long): Long {
        val buffer = ByteArray(COPY_BUF_SIZE)
        var remaining = if (contentLength >= 0) contentLength else Long.MAX_VALUE
        var total = 0L
        while (remaining > 0) {
            val toRead = minOf(buffer.size.toLong(), remaining).toInt()
            val n = input.read(buffer, 0, toRead)
            if (n <= 0) break
            out.write(buffer, 0, n)
            total += n
            if (contentLength >= 0) remaining -= n
        }
        return total
    }

    private fun startWebViewFetch(targetUrl: String): Pair<Int, StreamSlot>? {
        val wv = activeWebView ?: return null
        val id = reqSeq.incrementAndGet()
        val slot = StreamSlot(targetUrl)
        pending[id] = slot

        val escapedUrl = targetUrl.replace("\\", "\\\\").replace("'", "\\'")
        val js = "$INSTALL_FETCH_HELPER_JS;window.__hdFastFetch($id,'$escapedUrl',$port);"
        mainHandler.post {
            runCatching {
                wv.evaluateJavascript(js, null)
            }.onFailure {
                if (pending.remove(id, slot)) {
                    slot.status = 502
                    slot.errorMsg = it.message.orEmpty()
                    slot.started.offer(false)
                    slot.chunks.offer(ERR_SENTINEL)
                }
            }
        }
        return id to slot
    }

    private fun abortWebViewFetch(id: Int) {
        val wv = activeWebView ?: return
        mainHandler.post {
            runCatching {
                wv.evaluateJavascript("window.__hdAbort && window.__hdAbort($id);", null)
            }
        }
    }

    private fun triggerPrefetchIfPlayback(currentUrl: String) {
        // Skip prefetching during initial `seg-1` multi-variant probing so we don't waste bandwidth.
        if ("seg-1-" in shortName(currentUrl)) return
        val nextUrls = nextSegMap[currentUrl] ?: return
        for (nextUrl in nextUrls) {
            if (containsCached(nextUrl) || !prefetchInFlight.add(nextUrl)) continue
            workerPool.execute {
                try {
                    val started = startWebViewFetch(nextUrl) ?: return@execute
                    val id = started.first
                    val slot = started.second
                    val ok = slot.started.poll(START_TIMEOUT_SEC, TimeUnit.SECONDS) ?: false
                    if (!ok || slot.status != 200) {
                        pending.remove(id)
                        abortWebViewFetch(id)
                        return@execute
                    }
                    val bytes = readSlotBytes(slot.uploadRef.get(), slot)
                    pending.remove(id)
                    if (bytes.isNotEmpty() && bytes.size <= MAX_PREFETCH_BYTES) {
                        val ct = slot.contentType.ifBlank { "video/mp2t" }
                        putCached(nextUrl, CachedSegment(ct, bytes))
                    }
                } catch (_: Exception) {
                } finally {
                    prefetchInFlight.remove(nextUrl)
                }
            }
        }
    }

    private fun putCached(url: String, seg: CachedSegment) {
        synchronized(prefetchCache) {
            while (prefetchBytes + seg.bytes.size > MAX_PREFETCH_BYTES && prefetchCache.isNotEmpty()) {
                val it = prefetchCache.entries.iterator()
                if (it.hasNext()) {
                    val eldest = it.next()
                    prefetchBytes -= eldest.value.bytes.size
                    it.remove()
                }
            }
            prefetchCache.put(url, seg)?.let { prefetchBytes -= it.bytes.size }
            prefetchBytes += seg.bytes.size
        }
    }

    private fun takeCached(url: String): CachedSegment? = synchronized(prefetchCache) {
        prefetchCache.remove(url)?.also { prefetchBytes -= it.bytes.size }
    }

    private fun containsCached(url: String): Boolean = synchronized(prefetchCache) {
        prefetchCache.containsKey(url)
    }

    private fun clearCache() {
        synchronized(prefetchCache) {
            prefetchCache.clear()
            prefetchBytes = 0L
        }
    }

    private fun readAsciiLine(input: InputStream): String? {
        val sb = StringBuilder()
        var b = input.read()
        if (b == -1) return null
        while (b != -1) {
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            b = input.read()
        }
        return sb.toString()
    }

    private fun writeFixedResponse(
        out: OutputStream,
        status: Int,
        contentType: String,
        body: ByteArray,
        headOnly: Boolean,
        cors: Boolean = false,
    ) {
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            409 -> "Conflict"
            410 -> "Gone"
            503 -> "Service Unavailable"
            else -> "Bad Gateway"
        }
        val header = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            if (cors) {
                append("Access-Control-Allow-Origin: *\r\n")
                append("Access-Control-Allow-Private-Network: true\r\n")
            } else {
                append("Access-Control-Allow-Origin: *\r\n")
            }
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(StandardCharsets.US_ASCII))
        if (!headOnly && body.isNotEmpty()) out.write(body)
        out.flush()
    }

    private fun parseQuery(rawPath: String): Map<String, String> {
        val query = rawPath.substringAfter("?", "")
        if (query.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (pair in query.split("&")) {
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = pair.substring(0, eq)
                val v = runCatching { URLDecoder.decode(pair.substring(eq + 1), "UTF-8") }.getOrDefault("")
                out[k] = v
            }
        }
        return out
    }

    private fun resolveUrl(raw: String, base: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return null
        return when {
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
            trimmed.startsWith("//") -> "https:$trimmed"
            else -> runCatching { base.toHttpUrlOrNull()?.resolve(trimmed)?.toString() }.getOrNull()
        }
    }

    private fun shortName(url: String): String = url.substringBefore("?").substringAfterLast('/')

    private fun isBlocked(lower: String): Boolean = "aarems.org" in lower ||
        "directyp.org" in lower ||
        "mamshirt.com" in lower ||
        "doubleclick.net" in lower ||
        "googlesyndication.com" in lower ||
        "google-analytics.com" in lower ||
        "/ad/routes" in lower ||
        "/ad/decision" in lower

    private val INSTALL_FETCH_HELPER_JS = """
        (function(){
            if (window.__hdFastFetch) return;
            window.__hdCtrls = {};
            window.__hdAbort = function(id) {
                var c = window.__hdCtrls[id];
                if (c) {
                    try { c.abort(); } catch(e){}
                    delete window.__hdCtrls[id];
                }
            };
            function fallbackStream(id, r, ct) {
                window.HDPX.onStart(id, 200, ct);
                function sendBytes(uint8) {
                    var CHUNK = 49152;
                    for (var i = 0; i < uint8.length; i += CHUNK) {
                        var slice = uint8.subarray(i, Math.min(i + CHUNK, uint8.length));
                        var bin = '';
                        for (var j = 0; j < slice.length; j += 8192) {
                            bin += String.fromCharCode.apply(null, slice.subarray(j, Math.min(j + 8192, slice.length)));
                        }
                        window.HDPX.onChunk(id, btoa(bin));
                    }
                }
                if (r.body && r.body.getReader) {
                    var reader = r.body.getReader();
                    function pump() {
                        reader.read().then(function(res) {
                            if (res.done) {
                                delete window.__hdCtrls[id];
                                window.HDPX.onEnd(id);
                                return;
                            }
                            if (res.value && res.value.length) sendBytes(res.value);
                            pump();
                        }).catch(function(e) {
                            delete window.__hdCtrls[id];
                            window.HDPX.onError(id, 502, String(e));
                        });
                    }
                    pump();
                } else {
                    r.arrayBuffer().then(function(buf) {
                        sendBytes(new Uint8Array(buf));
                        delete window.__hdCtrls[id];
                        window.HDPX.onEnd(id);
                    }).catch(function(e) {
                        delete window.__hdCtrls[id];
                        window.HDPX.onError(id, 502, String(e));
                    });
                }
            }
            window.__hdFastFetch = function(id, url, port) {
                var ctrl = (typeof AbortController === 'function') ? new AbortController() : null;
                if (ctrl) window.__hdCtrls[id] = ctrl;
                fetch(url, { credentials: 'omit', signal: ctrl ? ctrl.signal : undefined })
                    .then(function(r) {
                        if (!r.ok) {
                            delete window.__hdCtrls[id];
                            window.HDPX.onError(id, r.status, 'HTTP ' + r.status);
                            return;
                        }
                        var ct = r.headers.get('content-type') || '';
                        // Try raw binary loopback POST first (no base64 / JavaBridge bottleneck).
                        return r.arrayBuffer().then(function(buf) {
                            function sendFallback() {
                                var uint8 = new Uint8Array(buf);
                                window.HDPX.onStart(id, 200, ct);
                                var CHUNK = 49152;
                                for (var i = 0; i < uint8.length; i += CHUNK) {
                                    var slice = uint8.subarray(i, Math.min(i + CHUNK, uint8.length));
                                    var bin = '';
                                    for (var j = 0; j < slice.length; j += 8192) {
                                        bin += String.fromCharCode.apply(null, slice.subarray(j, Math.min(j + 8192, slice.length)));
                                    }
                                    window.HDPX.onChunk(id, btoa(bin));
                                }
                                delete window.__hdCtrls[id];
                                window.HDPX.onEnd(id);
                            }
                            return fetch('http://127.0.0.1:' + port + '/u?id=' + id + '&ct=' + encodeURIComponent(ct), {
                                method: 'POST',
                                body: buf,
                                mode: 'cors',
                                signal: ctrl ? ctrl.signal : undefined
                            }).then(function(up) {
                                if (!up.ok) sendFallback();
                                else delete window.__hdCtrls[id];
                            }).catch(function() {
                                if (ctrl && ctrl.signal && ctrl.signal.aborted) {
                                    delete window.__hdCtrls[id];
                                    return;
                                }
                                sendFallback();
                            });
                        });
                    })
                    .catch(function(e) {
                        delete window.__hdCtrls[id];
                        if (ctrl && ctrl.signal && ctrl.signal.aborted) return;
                        window.HDPX.onError(id, 502, String(e));
                    });
            };
        })();
    """.trimIndent()

    private val TEARDOWN_AND_INSTALL_JS = """
        (function(){
            try {
                if (typeof jwplayer === 'function') {
                    try { jwplayer().stop && jwplayer().stop(); } catch(e){}
                    try { jwplayer().remove && jwplayer().remove(); } catch(e){}
                }
                var vids = document.querySelectorAll('video');
                for (var i = 0; i < vids.length; i++) {
                    try { vids[i].pause(); vids[i].src = ''; vids[i].load(); } catch(e){}
                }
            } catch(e){}
        })();
        $INSTALL_FETCH_HELPER_JS
    """.trimIndent()
}
