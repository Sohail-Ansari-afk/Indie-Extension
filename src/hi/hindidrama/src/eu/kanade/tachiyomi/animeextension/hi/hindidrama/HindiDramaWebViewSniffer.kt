package eu.kanade.tachiyomi.animeextension.hi.hindidrama

import android.annotation.SuppressLint
import android.app.Application
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import uy.kohesive.injekt.injectLazy
import java.io.ByteArrayInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Resolves JS-heavy / Cloudflare / DDoS-Guard-protected embed players (`upbolt.to`, `vidly.pro`,
 * `embed.vidrift.net`, `bysebuho.com`, `player.abyssplayer.com`, etc.) inside an Android WebView.
 *
 * Captures streams via BOTH:
 * 1. `shouldInterceptRequest` (network-level interception of `master.m3u8` / `.mp4` / subs), AND
 * 2. In-page JS inspection (`HDJS` bridge) reading `jwplayer().getPlaylistItem().file` and inline
 *    `<script>` `.m3u8` URLs + fetching the `#EXTM3U` text inside the WebView context (crucial for
 *    `upbolt.to/dl`, whose JWPlayer uses `autostart: 'viewable'` and skips playback off-screen).
 */
class HindiDramaWebViewSniffer {

    private val context: Application by injectLazy()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    data class SniffResult(
        val mediaUrl: String,
        val headers: Headers,
        val isMasterHls: Boolean,
        val subtitles: List<Pair<String, String>>,
        val playlistBody: String? = null,
    )

    @SuppressLint("SetJavaScriptEnabled")
    fun sniff(
        embedUrl: String,
        parentUrl: String = "${HindiDramaParser.BASE_URL}/",
        useIframe: Boolean = false,
        handOffToProxy: Boolean = false,
        timeoutSeconds: Long = DEFAULT_TIMEOUT_SEC,
    ): SniffResult? {
        synchronized(WEB_VIEW_LOCK) {
            return sniffInternal(embedUrl, parentUrl, useIframe, handOffToProxy, timeoutSeconds)
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    private fun sniffInternal(
        embedUrl: String,
        parentUrl: String,
        useIframe: Boolean,
        handOffToProxy: Boolean,
        timeoutSeconds: Long,
    ): SniffResult? {
        val masterRef = AtomicReference<SniffResult?>(null)
        val fallbackRef = AtomicReference<SniffResult?>(null)
        val subtitleUrls = LinkedHashMap<String, String>()
        val masterLatch = CountDownLatch(1)
        val fallbackLatch = CountDownLatch(1)
        var webView: WebView? = null
        var handedOff = false
        var webViewUa = HindiDramaParser.UA
        val embedOrigin = originOf(embedUrl)

        fun buildHeaders(reqUrl: String, ref: String, origin: String, ua: String): Headers {
            val cookie = mergeCookies(reqUrl, embedUrl, ref, "$embedOrigin/")
            return Headers.Builder().apply {
                set("User-Agent", ua)
                set("Accept", "*/*")
                set("Accept-Language", "en-US,en;q=0.9,hi;q=0.8")
                if (ref.isNotBlank()) set("Referer", ref)
                if (origin.isNotBlank()) set("Origin", origin)
                if (cookie.isNotBlank()) set("Cookie", cookie)
            }.build()
        }

        fun recordHit(hit: SniffResult) {
            if (hit.isMasterHls) {
                val existing = masterRef.get()
                if (existing == null || (existing.playlistBody.isNullOrBlank() && !hit.playlistBody.isNullOrBlank())) {
                    masterRef.set(hit)
                    masterLatch.countDown()
                    fallbackLatch.countDown()
                }
            } else {
                if (fallbackRef.compareAndSet(null, hit)) {
                    fallbackLatch.countDown()
                }
            }
        }

        val jsBridge = object {
            @JavascriptInterface
            fun onMedia(mediaUrl: String, pageUrl: String, playlistBody: String) {
                val lower = mediaUrl.lowercase()
                if (!isVideoCandidate(lower)) return
                val isMaster = isMasterPlaylist(lower) || playlistBody.contains("#EXT-X-STREAM-INF:")
                val ref = if (pageUrl.startsWith("http")) pageUrl else "$embedOrigin/"
                val origin = originOf(ref)
                val headers = buildHeaders(mediaUrl, ref, origin, webViewUa)
                val snapSubs = synchronized(subtitleUrls) {
                    subtitleUrls.entries.map { it.value to it.key }
                }
                Log.d(TAG, "JS captured ${if (isMaster) "MASTER" else "MEDIA"} (body=${playlistBody.length}): $mediaUrl")
                recordHit(
                    SniffResult(
                        mediaUrl = mediaUrl,
                        headers = headers,
                        isMasterHls = isMaster,
                        subtitles = snapSubs,
                        playlistBody = playlistBody.takeIf { it.contains("#EXTM3U") },
                    ),
                )
            }

            @JavascriptInterface
            fun onLog(msg: String) {
                Log.d(TAG, "JS: $msg")
            }
        }

        val autoPlayRunnable = object : Runnable {
            var attempts = 0
            override fun run() {
                val view = webView ?: return
                if (masterRef.get()?.playlistBody?.isNotBlank() == true || attempts >= MAX_JS_ATTEMPTS) return
                attempts++
                view.evaluateJavascript(AUTO_TRIGGER_JS, null)
                mainHandler.postDelayed(this, JS_RETRY_DELAY_MS)
            }
        }

        try {
            mainHandler.post {
                runCatching {
                    val wv = WebView(context)
                    webView = wv
                    CookieManager.getInstance().apply {
                        setAcceptCookie(true)
                        setAcceptThirdPartyCookies(wv, true)
                    }
                    with(wv.settings) {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        databaseEnabled = true
                        mediaPlaybackRequiresUserGesture = false
                        mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                        javaScriptCanOpenWindowsAutomatically = false
                        setSupportMultipleWindows(false)
                        loadWithOverviewMode = true
                        useWideViewPort = true
                        cacheMode = WebSettings.LOAD_DEFAULT
                    }
                    webViewUa = wv.settings.userAgentString?.takeIf { it.isNotBlank() } ?: HindiDramaParser.UA
                    // Give the off-screen WebView a real viewport so viewable-gated players initialize.
                    wv.layout(0, 0, 1280, 720)
                    wv.addJavascriptInterface(jsBridge, "HDJS")
                    if (handOffToProxy) {
                        HindiDramaUpboltProxy.registerBridge(wv)
                    }

                    wv.webChromeClient = object : WebChromeClient() {
                        override fun onCreateWindow(
                            view: WebView?,
                            isDialog: Boolean,
                            isUserGesture: Boolean,
                            resultMsg: android.os.Message?,
                        ): Boolean = false
                    }

                    wv.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): Boolean {
                            val target = request?.url?.toString().orEmpty()
                            if (target.isBlank() || isBlockedHost(target.lowercase())) return true
                            val host = target.toHttpUrlOrNull()?.host.orEmpty()
                            val embedHost = embedUrl.toHttpUrlOrNull()?.host.orEmpty()
                            return !(
                                host.equals("hindidrama.net", ignoreCase = true) ||
                                    (embedHost.isNotBlank() && host.endsWith(embedHost, ignoreCase = true)) ||
                                    host.contains("upbolt", ignoreCase = true) ||
                                    host.contains("vidly", ignoreCase = true) ||
                                    host.contains("vidrift", ignoreCase = true) ||
                                    host.contains("byse", ignoreCase = true) ||
                                    host.contains("ahetxy", ignoreCase = true) ||
                                    host.contains("abyss", ignoreCase = true)
                                )
                        }

                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): WebResourceResponse? {
                            val reqUrl = request?.url?.toString() ?: return null
                            val lower = reqUrl.lowercase()

                            if (isBlockedHost(lower)) {
                                return WebResourceResponse(
                                    "text/plain",
                                    "UTF-8",
                                    ByteArrayInputStream(ByteArray(0)),
                                )
                            }

                            if (isSubtitleUrl(lower)) {
                                synchronized(subtitleUrls) {
                                    if (reqUrl !in subtitleUrls) {
                                        subtitleUrls[reqUrl] = inferSubLabel(lower)
                                    }
                                }
                                return super.shouldInterceptRequest(view, request)
                            }

                            if (isVideoCandidate(lower)) {
                                val isMaster = isMasterPlaylist(lower)
                                val reqHeaders = request.requestHeaders ?: emptyMap()
                                val ref = reqHeaders["Referer"]
                                    ?: reqHeaders["referer"]
                                    ?: "$embedOrigin/"
                                val origin = reqHeaders["Origin"]
                                    ?: reqHeaders["origin"]
                                    ?: originOf(ref)
                                val ua = reqHeaders["User-Agent"]
                                    ?: reqHeaders["user-agent"]
                                    ?: webViewUa

                                val snapSubs = synchronized(subtitleUrls) {
                                    subtitleUrls.entries.map { it.value to it.key }
                                }
                                Log.d(TAG, "Net captured ${if (isMaster) "MASTER" else "MEDIA"}: $reqUrl")
                                recordHit(
                                    SniffResult(
                                        mediaUrl = reqUrl,
                                        headers = buildHeaders(reqUrl, ref, origin, ua),
                                        isMasterHls = isMaster,
                                        subtitles = snapSubs,
                                    ),
                                )
                            }
                            return super.shouldInterceptRequest(view, request)
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            super.onPageFinished(view, url)
                            Log.d(TAG, "onPageFinished: $url")
                            // Fail fast if Abyss redirects straight to its empty homepage.
                            if (url != null && url.trimEnd('/').equals("https://abyss.to", ignoreCase = true)) {
                                Log.w(TAG, "Abyss redirected to homepage, aborting early")
                                fallbackLatch.countDown()
                                masterLatch.countDown()
                                return
                            }
                            view?.evaluateJavascript(AUTO_TRIGGER_JS, null)
                        }
                    }

                    if (useIframe) {
                        val escapedEmbed = embedUrl
                            .replace("&", "&amp;")
                            .replace("\"", "&quot;")
                        val wrapperHtml = """
                            <!doctype html>
                            <html>
                            <head><meta name="viewport" content="width=device-width,initial-scale=1"></head>
                            <body style="margin:0;padding:0;background:#000;overflow:hidden">
                            <iframe id="hdframe" src="$escapedEmbed"
                              allow="autoplay; fullscreen; picture-in-picture; encrypted-media"
                              referrerpolicy="origin"
                              style="position:fixed;inset:0;width:100%;height:100%;border:0"></iframe>
                            </body>
                            </html>
                        """.trimIndent()
                        wv.loadDataWithBaseURL(parentUrl, wrapperHtml, "text/html", "UTF-8", null)
                    } else {
                        wv.loadUrl(embedUrl, mapOf("Referer" to parentUrl))
                    }
                    mainHandler.postDelayed(autoPlayRunnable, JS_INITIAL_DELAY_MS)
                }.onFailure {
                    Log.e(TAG, "Failed to initialize WebView for $embedUrl", it)
                    fallbackLatch.countDown()
                    masterLatch.countDown()
                }
            }

            fallbackLatch.await(timeoutSeconds, TimeUnit.SECONDS)
            if (masterRef.get() == null && fallbackRef.get() != null) {
                masterLatch.await(MASTER_GRACE_SEC, TimeUnit.SECONDS)
            }
            // Brief grace for JS `fetch(master.m3u8)` to populate playlistBody when network hit arrived first.
            val currentMaster = masterRef.get()
            if (currentMaster != null && currentMaster.playlistBody.isNullOrBlank() && !useIframe) {
                Thread.sleep(700L)
            }

            val best = masterRef.get() ?: fallbackRef.get()
            if (best == null) {
                Log.w(TAG, "No media captured for $embedUrl within ${timeoutSeconds}s")
                return null
            }
            if (handOffToProxy) {
                webView?.let { wv ->
                    HindiDramaUpboltProxy.attach(wv)
                    handedOff = true
                }
            }
            val finalSubs = synchronized(subtitleUrls) {
                subtitleUrls.entries.map { it.value to it.key }
            }
            return best.copy(subtitles = finalSubs.ifEmpty { best.subtitles })
        } finally {
            mainHandler.removeCallbacks(autoPlayRunnable)
            if (!handedOff) {
                val viewToDestroy = webView
                mainHandler.post {
                    runCatching {
                        viewToDestroy?.stopLoading()
                        viewToDestroy?.loadUrl("about:blank")
                        viewToDestroy?.destroy()
                    }
                }
            }
        }
    }

    private fun mergeCookies(vararg urls: String): String {
        val cm = CookieManager.getInstance()
        val parts = LinkedHashMap<String, String>()
        for (u in urls) {
            if (u.isBlank()) continue
            val raw = runCatching { cm.getCookie(u) }.getOrNull().orEmpty()
            for (pair in raw.split(";")) {
                val kv = pair.trim()
                val eq = kv.indexOf('=')
                if (eq > 0) {
                    parts[kv.substring(0, eq).trim()] = kv.substring(eq + 1).trim()
                }
            }
        }
        return parts.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun originOf(url: String): String = url.toHttpUrlOrNull()?.run { "$scheme://$host" } ?: HindiDramaParser.BASE_URL

    private fun isMasterPlaylist(lower: String): Boolean = ".m3u8" in lower && (
        "master.m3u8" in lower ||
            "urlset/master" in lower ||
            "playlist.m3u8" in lower
        )

    private fun isVideoCandidate(lower: String): Boolean {
        if (lower.startsWith("data:") || lower.startsWith("blob:")) return false
        if (isSubtitleUrl(lower)) return false
        if ("/audio/" in lower || "/thumbs/" in lower || "/thumb" in lower) return false
        if ("_sli.vtt" in lower || "empty.srt" in lower || "blank.mp4" in lower) return false
        val pathOnly = lower.substringBefore("?")
        return ".m3u8" in pathOnly || pathOnly.endsWith(".mp4") || pathOnly.endsWith(".mkv")
    }

    private fun isSubtitleUrl(lower: String): Boolean {
        if ("_sli.vtt" in lower || "thumbs" in lower || "empty.srt" in lower || "sprite" in lower) return false
        val pathOnly = lower.substringBefore("?")
        return pathOnly.endsWith(".vtt") || pathOnly.endsWith(".srt")
    }

    private fun inferSubLabel(lower: String): String = when {
        "/en" in lower || "_eng" in lower || "english" in lower -> "English"
        "/hi" in lower || "_hin" in lower || "hindi" in lower -> "Hindi"
        "/ar" in lower || "arabic" in lower -> "Arabic"
        "/es" in lower || "spanish" in lower -> "Spanish"
        "/fr" in lower || "french" in lower -> "French"
        else -> "Subtitle"
    }

    private fun isBlockedHost(lower: String): Boolean = BLOCKED_PATTERNS.any { it in lower }

    companion object {
        private const val TAG = "HindiDramaWV"
        private const val DEFAULT_TIMEOUT_SEC = 25L
        private const val MASTER_GRACE_SEC = 3L
        private const val JS_INITIAL_DELAY_MS = 1000L
        private const val JS_RETRY_DELAY_MS = 1500L
        private const val MAX_JS_ATTEMPTS = 14
        private val WEB_VIEW_LOCK = Any()

        // NOTE: Intentionally do NOT block `advertisement.js` so Upbolt's anti-adblock check
        // does not trip `embedGuard` and suppress player initialization.
        private val BLOCKED_PATTERNS = listOf(
            "aarems.org",
            "directyp.org",
            "mamshirt.com",
            "gentlywarrant.com",
            "vinnyvower.cfd",
            "aphasicpistilsfatuate",
            "doubleclick.net",
            "googlesyndication.com",
            "googletagmanager.com",
            "google-analytics.com",
            "yandex.ru",
            "popads.net",
            "popcash.net",
            "propellerads",
            "exoclick",
            "adsterra",
            "/ad/routes",
            "/ad/decision",
            "/cdn-cgi/rum",
            "bingr.st",
        )

        // Handles:
        // 1. Upbolt's `#F1` POST /dl form submission
        // 2. Direct extraction of `.m3u8` URLs from `jwplayer()` or inline `<script>` tags
        //    (works even when JWPlayer's `autostart: 'viewable'` refuses to auto-fetch off-screen)
        // 3. Clicking common play buttons / starting `<video>` playback
        private val AUTO_TRIGGER_JS = """
            (function() {
                function reportMedia(url) {
                    if (!url || !window.HDJS) return;
                    if (window.__hdReported && window.__hdReported[url]) return;
                    window.__hdReported = window.__hdReported || {};
                    window.__hdReported[url] = 1;
                    try {
                        fetch(url, { credentials: 'omit' })
                            .then(function(r) { return r.ok ? r.text() : ''; })
                            .then(function(t) { window.HDJS.onMedia(url, location.href, t || ''); })
                            .catch(function() { window.HDJS.onMedia(url, location.href, ''); });
                    } catch (e) {
                        window.HDJS.onMedia(url, location.href, '');
                    }
                }

                try {
                    // 1. Submit Upbolt / XFileSharing embed form
                    var form = document.getElementById('F1');
                    if (form && form.action && form.action.indexOf('/dl') !== -1 && !form.dataset.hdSubmitted) {
                        form.dataset.hdSubmitted = '1';
                        var refInput = form.querySelector('input[name="referer"]');
                        if (refInput && !refInput.value) refInput.value = 'https://hindidrama.net/';
                        if (window.HDJS) window.HDJS.onLog('Submitting F1 on ' + location.href);
                        form.submit();
                        return;
                    }

                    // 2. Check JWPlayer API directly
                    if (typeof jwplayer === 'function') {
                        try {
                            var item = jwplayer().getPlaylistItem && jwplayer().getPlaylistItem();
                            if (item && item.file && item.file.indexOf('http') === 0) {
                                reportMedia(item.file);
                            }
                            if (item && item.sources && item.sources.length) {
                                for (var s = 0; s < item.sources.length; s++) {
                                    if (item.sources[s] && item.sources[s].file && item.sources[s].file.indexOf('http') === 0) {
                                        reportMedia(item.sources[s].file);
                                    }
                                }
                            }
                        } catch (e) {}
                    }

                    // 3. Scan inline <script> tags for signed .m3u8 URLs (e.g. Upbolt /dl page)
                    var scripts = document.scripts || [];
                    for (var i = 0; i < scripts.length; i++) {
                        var txt = scripts[i].textContent || '';
                        if (txt.indexOf('.m3u8') === -1) continue;
                        var clean = txt.replace(/\\\//g, '/').replace(/\\u0026/g, '&');
                        var matches = clean.match(/https?:\/\/[^\s"'<>\\]+\.m3u8[^\s"'<>\\]*/g);
                        if (matches && matches.length) {
                            for (var m = 0; m < matches.length; m++) {
                                if (matches[m].indexOf('/audio/') === -1 && matches[m].indexOf('/subs/') === -1) {
                                    reportMedia(matches[m]);
                                    break;
                                }
                            }
                        }
                    }

                    // 4. Click play buttons / trigger <video> playback as fallback
                    var playBtn = document.querySelector('#vid_play, .jw-display-icon-container, .jw-icon-display, .plyr__control--overlaid, .vjs-big-play-button, button[aria-label*="Play" i]');
                    if (playBtn && !playBtn.dataset.hdClicked) {
                        playBtn.dataset.hdClicked = '1';
                        playBtn.click();
                    }
                    var vids = document.querySelectorAll('video');
                    for (var v = 0; v < vids.length; v++) {
                        var src = vids[v].currentSrc || vids[v].src;
                        if (src && src.indexOf('http') === 0 && src.indexOf('blob:') !== 0) {
                            reportMedia(src);
                        }
                        if (vids[v].paused) {
                            vids[v].muted = true;
                            var p = vids[v].play();
                            if (p && p.catch) p.catch(function(){});
                        }
                    }
                } catch (e) {}
            })();
        """.trimIndent()
    }
}
