package eu.kanade.tachiyomi.animeextension.hi.hindidrama

import android.util.Base64
import android.util.Log
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.luluextractor.LuluExtractor
import aniyomi.lib.mixdropextractor.MixDropExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.util.asJsoup
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs
import kotlin.math.max

class HindiDrama : AnimeHttpSource() {

    override val name = "HindiDrama"

    override val baseUrl = HindiDramaParser.BASE_URL

    override val lang = "hi"

    override val supportsLatest = true

    override fun headersBuilder(): Headers.Builder = super.headersBuilder().apply {
        HindiDramaParser.headers().forEach { (k, v) -> set(k, v) }
    }

    /** Clean headers for third-party embeds/media (no leaked hindidrama Referer or text/html Accept). */
    private fun mediaHeaders(referer: String, origin: String? = null): Headers = Headers.Builder().apply {
        set("User-Agent", HindiDramaParser.UA)
        set("Accept", "*/*")
        set("Accept-Language", "en-US,en;q=0.9,hi;q=0.8")
        if (referer.isNotBlank()) set("Referer", referer)
        if (!origin.isNullOrBlank()) set("Origin", origin)
    }.build()

    // ============================== Popular ===============================

    override fun popularAnimeRequest(page: Int): Request = GET(HindiDramaParser.popularUrl(page), headers)

    override fun popularAnimeParse(response: Response): AnimesPage {
        val doc = response.asJsoup()
        val entries = HindiDramaParser.parseListing(doc).map { entry ->
            SAnime.create().apply {
                title = entry.title
                url = toRelativeUrl(entry.url)
                thumbnail_url = entry.poster
            }
        }
        return AnimesPage(entries, HindiDramaParser.hasNextPage(doc))
    }

    // =============================== Latest ===============================

    override fun latestUpdatesRequest(page: Int): Request = GET(HindiDramaParser.latestUrl(page), headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = popularAnimeParse(response)

    // =============================== Search ===============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val normalizedQuery = query.trim().replace(Regex("""\s+"""), " ")

        var category = ""
        var trendingRange = "week"
        var country = ""
        var sort = ""
        var genre = ""
        var year = ""

        filters.forEach { filter ->
            when (filter) {
                is CategoryFilter -> category = filter.selectedValue()
                is TrendingRangeFilter -> trendingRange = filter.selectedValue()
                is CountryFilter -> country = filter.selectedValue()
                is SortFilter -> sort = filter.selectedValue()
                is GenreFilter -> genre = filter.selectedValue()
                is YearFilter -> year = filter.selectedValue()
                else -> Unit
            }
        }

        if (normalizedQuery.isNotBlank()) {
            val searchUrl = HindiDramaParser.searchUrl(
                query = normalizedQuery,
                page = page,
                type = country.takeIf { it.isNotBlank() },
                sort = sort.takeIf { it.isNotBlank() },
            )
            return GET(searchUrl, headers)
        }

        // If browsing without query and user picked a Country filter while category is All Drama,
        // route directly to that country listing (Indian redirects externally, so skip it here).
        val effectiveCategory = if (category.isEmpty() && country.isNotBlank() && country != "Indian") {
            country
        } else {
            category
        }

        val url = HindiDramaParser.filterUrl(
            path = effectiveCategory,
            sort = sort.takeIf { it.isNotBlank() },
            genre = genre.takeIf { it.isNotBlank() },
            year = year.takeIf { it.isNotBlank() },
            range = trendingRange,
            page = page,
        )
        return GET(url, headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage {
        val doc = response.asJsoup()
        val isSearchPage = response.request.url.encodedPath.contains("search.php")
        val rawEntries = if (isSearchPage) {
            HindiDramaParser.parseSearchListing(doc)
        } else {
            HindiDramaParser.parseListing(doc)
        }
        val entries = rawEntries.map { entry ->
            SAnime.create().apply {
                title = entry.title
                url = toRelativeUrl(entry.url)
                thumbnail_url = entry.poster
            }
        }
        return AnimesPage(entries, entries.isNotEmpty() && HindiDramaParser.hasNextPage(doc))
    }

    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("Browse Filters (used when search bar is empty)"),
        CategoryFilter(),
        TrendingRangeFilter(),
        GenreFilter(),
        YearFilter(),
        AnimeFilter.Separator(),
        AnimeFilter.Header("Search & Browse Options"),
        CountryFilter(),
        SortFilter(),
    )

    private open class PairSelectFilter(
        name: String,
        private val pairs: Array<Pair<String, String>>,
    ) : AnimeFilter.Select<String>(name, pairs.map { it.first }.toTypedArray()) {
        fun selectedValue(): String = pairs.getOrNull(state)?.second.orEmpty()
    }

    private class CategoryFilter : PairSelectFilter("Category", HindiDramaParser.CATEGORIES)
    private class TrendingRangeFilter : PairSelectFilter("Trending Range", HindiDramaParser.TRENDING_RANGES)
    private class CountryFilter : PairSelectFilter("Country / Type", HindiDramaParser.COUNTRIES)
    private class SortFilter : PairSelectFilter("Sort By", HindiDramaParser.SORTS)
    private class GenreFilter : PairSelectFilter("Genre (Browse)", HindiDramaParser.GENRES)
    private class YearFilter : PairSelectFilter("Year (Browse)", HindiDramaParser.YEARS)

    // =========================== Anime Details ============================

    override fun animeDetailsParse(response: Response): SAnime {
        val doc = response.asJsoup()
        val pageUrl = response.request.url.toString()
        val details = HindiDramaParser.parseDetails(doc, pageUrl)

        return SAnime.create().apply {
            title = details.title
            thumbnail_url = details.poster
            genre = details.genres.joinToString(", ")
            status = when {
                details.status.equals("Completed", true) -> SAnime.COMPLETED
                details.status.equals("Ongoing", true) -> SAnime.ONGOING
                else -> SAnime.UNKNOWN
            }
            description = buildString {
                if (details.description.isNotBlank()) {
                    append(details.description)
                }
                val meta = buildList {
                    details.type.takeIf { it.isNotBlank() }?.let { add("Type: $it") }
                    details.country?.takeIf { it.isNotBlank() }?.let { add("Country: $it") }
                    details.year?.takeIf { it.isNotBlank() }?.let { add("Year: $it") }
                    details.language?.takeIf { it.isNotBlank() }?.let { add("Language: $it") }
                    details.duration?.takeIf { it.isNotBlank() }?.let { add("Duration: $it") }
                    details.episodeCount?.takeIf { it.isNotBlank() }?.let { add("Episodes: $it") }
                    details.rating?.takeIf { it.isNotBlank() }?.let { add("Rating: ★ $it") }
                    details.views?.takeIf { it.isNotBlank() }?.let { add("Views: $it") }
                }
                if (meta.isNotEmpty()) {
                    if (isNotEmpty()) append("\n\n")
                    append(meta.joinToString(" • "))
                }
            }
        }
    }

    // ============================== Episodes ==============================

    override fun episodeListParse(response: Response): List<SEpisode> {
        val doc = response.asJsoup()
        val pageUrl = response.request.url.toString()
        val details = HindiDramaParser.parseDetails(doc, pageUrl)

        if (details.episodes.isEmpty()) {
            return listOf(
                SEpisode.create().apply {
                    name = "Movie"
                    url = toRelativeUrl(pageUrl)
                    episode_number = 1f
                },
            )
        }

        return details.episodes.map { ep ->
            SEpisode.create().apply {
                name = ep.name
                url = toRelativeUrl(ep.url)
                episode_number = ep.number
            }
        }.reversed()
    }

    // ============================== Seasons ===============================

    override fun seasonListParse(response: Response): List<SAnime> = emptyList()

    // ============================ Video Links =============================

    private val cleanBaseHeaders by lazy { mediaHeaders("") }
    private val vidhideExtractor by lazy { VidHideExtractor(client, cleanBaseHeaders) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val luluExtractor by lazy { LuluExtractor(client, cleanBaseHeaders) }
    private val streamwishExtractor by lazy { StreamWishExtractor(client, cleanBaseHeaders) }
    private val mixdropExtractor by lazy { MixDropExtractor(client) }
    private val streamtapeExtractor by lazy { StreamTapeExtractor(client) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val webViewSniffer by lazy { HindiDramaWebViewSniffer() }

    override fun hosterListParse(response: Response): List<Hoster> {
        val doc = response.asJsoup()
        val pageUrl = response.request.url.toString()
        val embedUrls = HindiDramaParser.embedUrls(doc, pageUrl)

        val hosters = ArrayList<Hoster>()
        val seenKeys = HashSet<String>()

        fun addHoster(url: String, label: String, internalData: String = "") {
            val key = dedupeKey(url)
            if (seenKeys.add(key)) {
                hosters += Hoster(url, label, null, internalData, false)
            }
        }

        val embedHeaders = headers.newBuilder()
            .set("Referer", pageUrl)
            .build()

        for (embedUrl in embedUrls) {
            val embedHtml = runCatching {
                client.newCall(GET(embedUrl, embedHeaders)).execute().use { resp ->
                    if (resp.isSuccessful) resp.body.string() else ""
                }
            }.getOrDefault("")
            if (embedHtml.isBlank()) continue
            for (source in HindiDramaParser.parseSources(embedHtml, embedUrl)) {
                addHoster(source.url, source.quality)
            }
        }

        // Also inspect `/download/tvshow_srv?search=...` for direct download links or extra hosters
        // not already exposed in the embed server list.
        HindiDramaParser.downloadPageUrl(doc)?.let { dlPageUrl ->
            val dlHtml = runCatching {
                client.newCall(GET(dlPageUrl, embedHeaders)).execute().use { resp ->
                    if (resp.isSuccessful) resp.body.string() else ""
                }
            }.getOrDefault("")
            if (dlHtml.isNotBlank()) {
                for (link in HindiDramaParser.parseDownloadLinks(dlHtml)) {
                    val tag = if (link.isDirect) "Direct - ${link.label}" else link.label
                    addHoster(link.url, tag, if (link.isDirect) "direct" else "")
                }
            }
        }

        return hosters.sortedByDescending(::hosterSpeedPriority)
    }

    private fun hosterSpeedPriority(hoster: Hoster): Int {
        if (hoster.internalData == "direct") return 5
        val name = hoster.hosterName.lowercase()
        val url = hoster.hosterUrl.lowercase()
        return when {
            "upbolt" in name || "upbolt" in url -> 0
            "vidly" in url || "vidrift" in url || "vidhd" in name || "abyss" in name || "abyssplayer" in url -> 2
            "byse" in name || "byse" in url || "filemoon" in name || "filemoon" in url -> 3
            "vidara" in name || "vidara" in url || "oisauh" in url ||
                "lulu" in name || "lulustream" in url || "lplaygo" in url || "luluvdo" in url || "luluvid" in url ||
                "streamwish" in name || "wish" in url ||
                "mixdrop" in name || "mixdrop" in url ||
                "streamtape" in name || "streamtape" in url ||
                "dood" in name || "dood" in url -> 4
            else -> 1
        }
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        val name = hoster.hosterName.lowercase()

        return runCatching {
            val videos = when {
                // Direct media URL (e.g., from /download/ primary links)
                hoster.internalData == "direct" && isDirectMediaUrl(url) ->
                    extractDirectOrHls(url, hoster.hosterName, mediaHeaders(originOf(url)))

                // Upbolt (DDoS-Guard + Cloudflare + nginx blocks non-browser clients on s010.upbolt.to)
                // Keep the resolved WebView alive behind a loopback HTTP proxy so mpv/downloader work.
                "upbolt" in name || "upbolt" in url ->
                    extractUpboltViaProxy(hoster.hosterName, url)

                // VidHD (vidly.pro) & VidHD2 (embed.vidrift.net) — enforce iframe context / CF WAF
                "vidly" in url || "vidrift" in url || "vidhd" in name ->
                    extractViaWebView(hoster.hosterName, url, useIframe = true)

                // Abyss (player.abyssplayer.com) — encrypted `datas` blob decoded in JS
                "abyss" in name || "abyssplayer" in url ->
                    extractViaWebView(hoster.hosterName, url, useIframe = false)

                // Lulustream and mirrors (lulustream.com, lplaygo.com, luluvdo.com, /d/ links)
                "lulu" in name || "lulustream" in url || "lplaygo" in url || "luluvdo" in url || "luluvid" in url ->
                    extractLulu(hoster.hosterName, url)
                        .ifEmpty { extractViaWebView(hoster.hosterName, url, useIframe = false) }

                // Byse / Filemoon (bysebuho.com, filemoon, /download/ links)
                "byse" in name || "byse" in url || "filemoon" in name || "filemoon" in url ->
                    extractByse(hoster.hosterName, url)

                // Vidara (uses /api/stream JSON POST with separate audio tracks)
                "vidara" in name || "vidara" in url || "oisauh" in url ->
                    extractVidara(hoster.hosterName, url)
                        .ifEmpty { extractViaWebView(hoster.hosterName, url, useIframe = false) }

                // VidHide / EarnVids / morencius
                "earn" in name || "morencius" in url ||
                    "vidhide" in name || "vidhide" in url ||
                    "dhtpre" in url || "peytonepre" in url || "movearnpre" in url ->
                    extractVidHideOrEarn(hoster.hosterName, url)

                // StreamWish
                "streamwish" in name || "wish" in url ->
                    streamwishExtractor.videosFromUrl(url, videoNameGen = { "${hoster.hosterName} - $it" })
                        .ifEmpty { extractViaWebView(hoster.hosterName, url, useIframe = true) }

                // MixDrop
                "mixdrop" in name || "mixdrop" in url ->
                    mixdropExtractor.videosFromUrl(url, prefix = "${hoster.hosterName} - ")
                        .ifEmpty { extractViaWebView(hoster.hosterName, url, useIframe = true) }

                // StreamTape
                "streamtape" in name || "streamtape" in url ->
                    streamtapeExtractor.videosFromUrl(url, quality = "StreamTape")
                        .ifEmpty { extractViaWebView(hoster.hosterName, url, useIframe = true) }

                // Dood
                "dood" in name || "dood" in url ->
                    doodExtractor.videosFromUrl(url)
                        .ifEmpty { extractViaWebView(hoster.hosterName, url, useIframe = true) }

                // Generic embed / direct fallback
                else -> resolveHostEmbed(hoster.hosterName, url, "$baseUrl/")
                    .ifEmpty { extractViaWebView(hoster.hosterName, url, useIframe = true) }
            }
            Log.d("HindiDrama", "Hoster ${hoster.hosterName} ($url) -> ${videos.size} video(s)")
            rankVideos(videos)
        }.onFailure {
            Log.e("HindiDrama", "Failed extracting ${hoster.hosterName} ($url)", it)
        }.getOrDefault(emptyList())
    }

    override fun videoListParse(response: Response, hoster: Hoster): List<Video> = emptyList()

    // ============================= Extractors =============================

    private fun extractVidara(serverLabel: String, embedUrl: String): List<Video> {
        val httpUrl = embedUrl.toHttpUrl()
        val filecode = httpUrl.pathSegments.lastOrNull { it.isNotEmpty() } ?: return emptyList()
        val origin = "${httpUrl.scheme}://${httpUrl.host}"
        val apiHeaders = mediaHeaders(referer = embedUrl, origin = origin)
        val payload = """{"filecode":"$filecode","device":"desktop","codecs":["avc1.4d401e","mp4a.40.2"]}"""
            .toRequestBody("application/json".toMediaType())

        val body = client.newCall(POST("$origin/api/stream", apiHeaders, payload)).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            resp.body.string()
        }
        val json = JSONObject(body)
        val streamUrl = json.optString("streaming_url").takeIf { it.startsWith("http") } ?: return emptyList()
        val subtitles = parseSubtitlesArray(json.optJSONArray("subtitles"))
        val streamHeaders = mediaHeaders(referer = "$origin/", origin = origin)

        // Vidara serves separate `#EXT-X-MEDIA:TYPE=AUDIO` tracks (e.g. Hindi/Korean) alongside
        // video-only sub-playlists. Always include the master playlist so downloaders that do not
        // separately mux audio tracks still produce audio+video output.
        val extracted = extractHlsSingleFetch(
            playlistUrl = streamUrl,
            serverLabel = serverLabel,
            streamHeaders = streamHeaders,
            subtitles = subtitles,
            includeMasterWhenAudioSeparated = true,
        )
        return extracted
    }

    private fun extractLulu(serverLabel: String, rawUrl: String): List<Video> {
        // Convert `/d/<code>_h` download links to embed URL `/e/<code>` when possible.
        val embedUrl = if ("/d/" in rawUrl) {
            val httpUrl = rawUrl.toHttpUrl()
            val code = httpUrl.pathSegments.lastOrNull()?.substringBefore("_").orEmpty()
            if (code.isNotBlank()) "${httpUrl.scheme}://${httpUrl.host}/e/$code" else rawUrl
        } else {
            rawUrl
        }

        val origin = originOf(embedUrl)
        val reqHeaders = mediaHeaders(referer = "$origin/", origin = origin)

        val html = runCatching {
            client.newCall(GET(embedUrl, reqHeaders)).execute().use { resp ->
                if (resp.isSuccessful) resp.body.string() else ""
            }
        }.getOrDefault("")

        if (html.isNotBlank()) {
            val unpacked = unpackDeanEdwardsAll(html)
            val combined = "$html\n$unpacked"
            val m3u8 = Regex("""sources\s*:\s*\[\s*\{\s*file\s*:\s*["'](https?://[^"']+)["']""")
                .find(combined)?.groupValues?.get(1)
                ?: Regex("""https?://[^\s"'<>\\]+\.m3u8[^\s"'<>\\]*""")
                    .find(combined)?.value
            if (!m3u8.isNullOrBlank()) {
                val fixed = fixLuluM3u8(m3u8.replace("\\/", "/").replace("&amp;", "&"))
                val videos = extractHlsSingleFetch(fixed, serverLabel, reqHeaders, emptyList())
                if (videos.isNotEmpty()) return videos
            }
        }

        // Fallback to shared LuluExtractor with clean base headers (avoids duplicate Referer).
        return runCatching {
            luluExtractor.videosFromUrl(embedUrl, prefix = "")
        }.getOrDefault(emptyList())
    }

    private fun fixLuluM3u8(link: String): String {
        val paramOrder = listOf("t", "s", "e", "f")
        val paramDict = mutableMapOf<String, String>()
        val extraParams = mutableMapOf<String, String>()

        Regex("""[?&]([^=]*)=([^&]*)""").findAll(link).forEachIndexed { index, m ->
            val key = m.groupValues[1]
            val value = m.groupValues[2]
            if (key.isEmpty()) {
                if (index < paramOrder.size) paramDict[paramOrder[index]] = value
            } else {
                extraParams[key] = value
            }
        }
        extraParams["i"] = "0.3"
        extraParams["sp"] = "0"

        val base = link.substringBefore("?")
        val builder = runCatching { base.toHttpUrl().newBuilder() }.getOrNull() ?: return link
        paramOrder.filter { it in paramDict }.forEach { builder.addQueryParameter(it, paramDict[it]) }
        extraParams.forEach { (k, v) -> builder.addQueryParameter(k, v) }
        return builder.build().toString()
    }

    private fun extractByse(serverLabel: String, rawUrl: String): List<Video> {
        val httpUrl = rawUrl.toHttpUrl()
        val mediaId = extractByseMediaId(httpUrl) ?: return emptyList()
        val host = httpUrl.host
        val reqHeaders = mediaHeaders(referer = rawUrl)

        // Step 1: Fetch embed details to obtain both `embed_frame_url` AND `direct_base_url`.
        val detailsBody = runCatching {
            client.newCall(GET("https://$host/api/videos/$mediaId/embed/details", reqHeaders)).execute().use { resp ->
                if (resp.isSuccessful) resp.body.string() else ""
            }
        }.getOrDefault("")

        if (detailsBody.isNotBlank()) {
            val detailsJson = runCatching { JSONObject(detailsBody) }.getOrNull()
            val embedFrameUrl = detailsJson?.optString("embed_frame_url")?.takeIf { it.startsWith("http") }
            val directBaseUrl = detailsJson?.optString("direct_base_url")?.trimEnd('/')?.takeIf { it.startsWith("http") }

            if (embedFrameUrl != null) {
                val embedOrigin = originOf(embedFrameUrl)
                val apiBase = directBaseUrl ?: embedOrigin
                val directVideos = runCatching {
                    runByseChallengeFlow(serverLabel, rawUrl, mediaId, embedFrameUrl, embedOrigin, apiBase)
                }.getOrDefault(emptyList())
                if (directVideos.isNotEmpty()) return directVideos
            }
        }

        // Fallback to shared FilemoonExtractor with clean headers, then WebView sniffer.
        val fm = runCatching {
            filemoonExtractor.videosFromUrl(rawUrl, prefix = "$serverLabel - ", headers = cleanBaseHeaders)
        }.getOrDefault(emptyList())
        if (fm.isNotEmpty()) return fm

        return extractViaWebView(serverLabel, rawUrl, useIframe = true)
    }

    private fun extractUpboltViaProxy(
        serverLabel: String,
        embedUrl: String,
    ): List<Video> {
        val sniffed = webViewSniffer.sniff(
            embedUrl = embedUrl,
            parentUrl = "$baseUrl/",
            useIframe = false,
            handOffToProxy = true,
        ) ?: return emptyList()

        val proxiedMaster = HindiDramaUpboltProxy.proxyUrl(sniffed.mediaUrl)
        val playlistBody = sniffed.playlistBody.orEmpty()
        val topRes = Regex("""RESOLUTION=\d+x(\d+)""").findAll(playlistBody)
            .mapNotNull { it.groupValues[1].toIntOrNull() }
            .maxOrNull()
            ?.let(::standardQuality)

        val masterTitle = if (topRes != null) {
            "$serverLabel - $topRes (Master)"
        } else {
            "$serverLabel - Auto (HLS)"
        }

        val out = ArrayList<Video>()
        out += Video(
            videoUrl = proxiedMaster,
            videoTitle = masterTitle,
        )

        // Also expose individual qualities proxied through the same WebView session.
        if (playlistBody.contains("#EXT-X-STREAM-INF:")) {
            val variants = playlistBody
                .substringAfter("#EXT-X-STREAM-INF:")
                .split("#EXT-X-STREAM-INF:")
                .mapNotNull { block ->
                    val codecs = Regex("""CODECS="([^"]+)"""").find(block)?.groupValues?.get(1)
                    if (!codecs.isNullOrBlank() && codecs.split(",").all { it.trim().startsWith("mp4a") }) {
                        return@mapNotNull null
                    }
                    val resolution = Regex("""RESOLUTION=(\d+x\d+)""").find(block)?.groupValues?.get(1)
                    val stdQ = resolution?.substringAfter("x")?.toIntOrNull()?.let(::standardQuality)
                    val bw = Regex("""BANDWIDTH=(\d+)""").find(block)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                    val streamLine = block.lineSequence()
                        .drop(1)
                        .map { it.trim() }
                        .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                        ?: return@mapNotNull null
                    val absUrl = resolvePlaylistUri(streamLine, sniffed.mediaUrl) ?: return@mapNotNull null
                    val title = if (stdQ != null) "$serverLabel - $stdQ ($resolution)" else "$serverLabel - Video"
                    bw to Video(
                        videoUrl = HindiDramaUpboltProxy.proxyUrl(absUrl),
                        videoTitle = title,
                    )
                }
                .sortedByDescending { it.first }
                .map { it.second }
            out += variants
        }

        return out.distinctBy { it.videoUrl }
    }

    private fun extractViaWebView(
        serverLabel: String,
        embedUrl: String,
        useIframe: Boolean,
    ): List<Video> {
        val sniffed = webViewSniffer.sniff(
            embedUrl = embedUrl,
            parentUrl = "$baseUrl/",
            useIframe = useIframe,
        ) ?: return emptyList()

        val subs = sniffed.subtitles.map { (lang, subUrl) -> Track(subUrl, lang) }
        val isHls = ".m3u8" in sniffed.mediaUrl.lowercase()

        if (isHls) {
            val extracted = extractHlsSingleFetch(
                playlistUrl = sniffed.mediaUrl,
                serverLabel = serverLabel,
                streamHeaders = sniffed.headers,
                subtitles = subs,
                includeMasterWhenAudioSeparated = true,
                prefetchedBody = sniffed.playlistBody,
            )
            if (extracted.isNotEmpty()) return extracted
        }

        // If OkHttp could not fetch the playlist (e.g. strict CDN TLS check), still hand back the
        // sniffed URL with captured WebView headers + cookies so mpv/ExoPlayer can play it directly.
        return listOf(
            Video(
                videoUrl = sniffed.mediaUrl,
                videoTitle = if (isHls) "$serverLabel - Auto (HLS)" else serverLabel,
                headers = sniffed.headers,
                subtitleTracks = subs,
            ),
        )
    }

    private fun runByseChallengeFlow(
        serverLabel: String,
        pageUrl: String,
        mediaId: String,
        embedFrameUrl: String,
        embedOrigin: String,
        apiBase: String,
    ): List<Video> {
        val jsonType = "application/json".toMediaType()
        val apiHeaders = mediaHeaders(referer = embedFrameUrl, origin = embedOrigin)

        // Challenge
        val chJson = client.newCall(
            POST("$apiBase/api/videos/access/challenge", apiHeaders, "{}".toRequestBody(jsonType)),
        ).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            JSONObject(resp.body.string())
        }
        val challengeId = chJson.optString("challenge_id").takeIf { it.isNotBlank() } ?: return emptyList()
        val nonce = chJson.optString("nonce").takeIf { it.isNotBlank() } ?: return emptyList()

        // Attest
        val (privateKey, publicJwk) = generateByseEcKeyPair()
        val sig = Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update(nonce.toByteArray(StandardCharsets.UTF_8))
            encodeBase64Url(sign())
        }
        val attestPayload = JSONObject().apply {
            put("viewer_id", "")
            put("device_id", "")
            put("challenge_id", challengeId)
            put("nonce", nonce)
            put("signature", sig)
            put("public_key", publicJwk)
            put("client", buildByseFingerprint())
            put("storage", JSONObject())
            put("attributes", JSONObject().put("entropy", "low"))
        }
        val attJson = client.newCall(
            POST("$apiBase/api/videos/access/attest", apiHeaders, attestPayload.toString().toRequestBody(jsonType)),
        ).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            JSONObject(resp.body.string())
        }
        val viewerId = attJson.optString("viewer_id")
        val deviceId = attJson.optString("device_id")
        val fpObj = JSONObject().apply {
            put("token", attJson.optString("token"))
            put("viewer_id", viewerId)
            put("device_id", deviceId)
            put("confidence", attJson.optDouble("confidence", 0.0))
        }
        val fpBody = JSONObject().put("fingerprint", fpObj).toString().toRequestBody(jsonType)

        val embedHost = embedFrameUrl.toHttpUrl().host
        val gateHeaders = apiHeaders.newBuilder()
            .set("X-Embed-Origin", embedHost)
            .set("X-Embed-Referer", "$embedOrigin/")
            .set("X-Embed-Parent", pageUrl)
            .set("Cookie", "byse_viewer_id=$viewerId; byse_device_id=$deviceId")
            .build()

        // Captcha
        val capJson = client.newCall(
            POST("$apiBase/api/videos/$mediaId/embed/captcha", gateHeaders, fpBody),
        ).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            JSONObject(resp.body.string())
        }
        val solution = solveBysePow(capJson.getString("pow_nonce"), capJson.getInt("pow_difficulty"))
            ?: return emptyList()

        // Verify
        val verifyPayload = JSONObject().apply {
            put("pow_token", capJson.getString("pow_token"))
            put("solution", solution)
            put("fingerprint", fpObj)
        }
        val verJson = client.newCall(
            POST("$apiBase/api/videos/$mediaId/embed/captcha/verify", gateHeaders, verifyPayload.toString().toRequestBody(jsonType)),
        ).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            JSONObject(resp.body.string())
        }
        if (verJson.optString("status") != "ok") return emptyList()
        val captchaToken = verJson.optString("token").takeIf { it.isNotBlank() } ?: return emptyList()

        // Playback
        val pbHeaders = gateHeaders.newBuilder().set("X-Captcha-Token", captchaToken).build()
        val pbJson = client.newCall(
            POST("$apiBase/api/videos/$mediaId/embed/playback", pbHeaders, fpBody),
        ).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            JSONObject(resp.body.string())
        }

        val decryptedJson = when {
            pbJson.has("sources") -> pbJson
            pbJson.has("playback") -> JSONObject(decryptBysePlayback(pbJson.getJSONObject("playback")))
            else -> return emptyList()
        }

        val subtitles = parseSubtitlesArray(decryptedJson.optJSONArray("tracks"))
        val sources = decryptedJson.optJSONArray("sources") ?: return emptyList()
        val videoHeaders = mediaHeaders(referer = "$embedOrigin/", origin = embedOrigin)

        return buildList {
            for (i in 0 until sources.length()) {
                val src = sources.optJSONObject(i) ?: continue
                val streamUrl = src.optString("url").ifBlank { src.optString("file") }
                    .replace("\\u0026", "&")
                    .takeIf { it.startsWith("http") } ?: continue
                val label = src.optString("label").ifBlank { "Video" }
                addAll(
                    extractHlsSingleFetch(
                        playlistUrl = streamUrl,
                        serverLabel = if (label != "Video") "$serverLabel ($label)" else serverLabel,
                        streamHeaders = videoHeaders,
                        subtitles = subtitles,
                        includeMasterWhenAudioSeparated = true,
                    ),
                )
            }
        }
    }

    private suspend fun extractVidHideOrEarn(serverLabel: String, rawUrl: String): List<Video> {
        val embedUrl = if ("/download/" in rawUrl) {
            rawUrl.replace("/download/", "/embed/")
        } else {
            rawUrl
        }

        // First try direct fetch + unpack (handles both `e,d` and `e,r` packers and mp4 links).
        val direct = runCatching { resolveHostEmbed(serverLabel, embedUrl, "$baseUrl/") }.getOrDefault(emptyList())
        if (direct.isNotEmpty()) return direct

        // Fallback to shared VidHideExtractor, then WebView sniffer.
        val vh = runCatching {
            vidhideExtractor.videosFromUrl(embedUrl, videoNameGen = { q -> "$serverLabel - $q" })
        }.getOrDefault(emptyList())
        if (vh.isNotEmpty()) return vh

        return extractViaWebView(serverLabel, embedUrl, useIframe = false)
    }

    private fun resolveHostEmbed(
        serverLabel: String,
        embedUrl: String,
        referer: String,
    ): List<Video> {
        val origin = originOf(embedUrl)
        val embedHeaders = mediaHeaders(referer = referer)
        val html = client.newCall(GET(embedUrl, embedHeaders)).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            resp.body.string()
        }
        val unpacked = unpackDeanEdwardsAll(html)
        val combined = "$html\n$unpacked"

        val unescaped = combined
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("\\/", "/")
            .replace("\\u002F", "/")
            .replace("\\u002f", "/")
            .replace("\\u0026", "&")

        val mediaRegex = Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4|mkv)(?:\?[^\s"'<>\\]*)?""")
        val rawMatches = mediaRegex.findAll(unescaped)
            .map { it.value }
            .filterNot { isAdUrl(it) }
            .distinct()
            .toList()

        // Skip unsigned dash-hls-bridge template URLs when a Policy-signed URL exists.
        val hasSignedBridge = rawMatches.any { "dash-hls-bridge" in it && "Policy=" in it }
        val matches = if (hasSignedBridge) {
            rawMatches.filterNot { "dash-hls-bridge" in it && "Policy=" !in it }
        } else {
            rawMatches
        }

        val videoHeaders = mediaHeaders(referer = "$origin/", origin = origin)
        return matches.flatMapIndexed { idx, streamUrl ->
            val label = if (matches.size > 1) "$serverLabel #${idx + 1}" else serverLabel
            extractDirectOrHls(streamUrl, label, videoHeaders)
        }
    }

    private fun extractDirectOrHls(
        streamUrl: String,
        serverLabel: String,
        streamHeaders: Headers,
    ): List<Video> = if (".m3u8" in streamUrl.lowercase()) {
        extractHlsSingleFetch(streamUrl, serverLabel, streamHeaders, emptyList())
    } else {
        listOf(Video(videoUrl = streamUrl, videoTitle = serverLabel, headers = streamHeaders))
    }

    /**
     * Fetches the HLS master playlist ONCE (avoiding the double-fetch bug in the old code),
     * validates `#EXTM3U`, normalizes double slashes in audio/subtitle URIs, extracts variant
     * streams, and optionally appends a Master entry when `#EXT-X-MEDIA:TYPE=AUDIO` is present
     * (crucial for reliable muxed downloads on hosts like Vidara).
     */
    private fun extractHlsSingleFetch(
        playlistUrl: String,
        serverLabel: String,
        streamHeaders: Headers,
        subtitles: List<Track>,
        includeMasterWhenAudioSeparated: Boolean = false,
        prefetchedBody: String? = null,
    ): List<Video> {
        val masterPlaylist = prefetchedBody?.takeIf { it.contains("#EXTM3U") }
            ?: runCatching {
                client.newCall(GET(playlistUrl, streamHeaders)).execute().use { resp ->
                    if (!resp.isSuccessful) return emptyList()
                    resp.body.string()
                }
            }.getOrDefault("")
        if (!masterPlaylist.contains("#EXTM3U")) return emptyList()

        val hasSeparateAudio = masterPlaylist.contains("#EXT-X-MEDIA:TYPE=AUDIO")
        val parsedSubs = subtitles + Regex("""#EXT-X-MEDIA:TYPE=SUBTITLES.*?NAME="([^"]*)".*?URI="([^"]*)"""")
            .findAll(masterPlaylist)
            .mapNotNull { m ->
                val subUrl = resolvePlaylistUri(m.groupValues[2], playlistUrl) ?: return@mapNotNull null
                Track(subUrl, m.groupValues[1].ifBlank { "Subtitle" })
            }.toList()

        val audioTracks = Regex("""#EXT-X-MEDIA:TYPE=AUDIO.*?NAME="([^"]*)".*?URI="([^"]*)"""")
            .findAll(masterPlaylist)
            .mapNotNull { m ->
                val audioUrl = resolvePlaylistUri(m.groupValues[2], playlistUrl) ?: return@mapNotNull null
                Track(audioUrl, m.groupValues[1].ifBlank { "Audio" })
            }.toList()

        val out = ArrayList<Video>()

        if (masterPlaylist.contains("#EXT-X-STREAM-INF:")) {
            val variants = masterPlaylist
                .substringAfter("#EXT-X-STREAM-INF:")
                .split("#EXT-X-STREAM-INF:")
                .mapNotNull { block ->
                    val codecs = Regex("""CODECS="([^"]+)"""").find(block)?.groupValues?.get(1)
                    if (!codecs.isNullOrBlank() && codecs.split(",").all { it.trim().startsWith("mp4a") }) {
                        return@mapNotNull null
                    }
                    val resolution = Regex("""RESOLUTION=(\d+x\d+)""").find(block)?.groupValues?.get(1)
                    val height = resolution?.substringAfter("x")?.toIntOrNull()
                    val stdQ = height?.let(::standardQuality)
                    val bandwidth = Regex("""BANDWIDTH=(\d+)""").find(block)?.groupValues?.get(1)?.toLongOrNull()

                    val streamLine = block.lineSequence()
                        .drop(1)
                        .map { it.trim() }
                        .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                        ?: return@mapNotNull null
                    val variantUrl = resolvePlaylistUri(streamLine, playlistUrl) ?: return@mapNotNull null

                    val qualityLabel = when {
                        stdQ != null -> "$serverLabel - $stdQ ($resolution)"
                        else -> "$serverLabel - Video"
                    }
                    (bandwidth ?: 0L) to Video(
                        videoUrl = variantUrl,
                        videoTitle = qualityLabel,
                        headers = streamHeaders,
                        subtitleTracks = parsedSubs,
                        audioTracks = audioTracks,
                    )
                }
                .sortedByDescending { it.first }
                .map { it.second }

            // Put master playlist first when audio is separated so non-muxing downloaders
            // get a self-contained HLS URL with audio included.
            if (includeMasterWhenAudioSeparated && hasSeparateAudio) {
                val topRes = Regex("""RESOLUTION=\d+x(\d+)""").findAll(masterPlaylist)
                    .mapNotNull { it.groupValues[1].toIntOrNull() }
                    .maxOrNull()
                    ?.let(::standardQuality)
                val masterLabel = if (topRes != null) {
                    "$serverLabel - $topRes (Master)"
                } else {
                    "$serverLabel - Auto (Master)"
                }
                out += Video(
                    videoUrl = playlistUrl,
                    videoTitle = masterLabel,
                    headers = streamHeaders,
                    subtitleTracks = parsedSubs,
                )
            }
            out += variants
        }

        if (out.isEmpty()) {
            out += Video(
                videoUrl = playlistUrl,
                videoTitle = serverLabel,
                headers = streamHeaders,
                subtitleTracks = parsedSubs,
                audioTracks = audioTracks,
            )
        }
        return out.distinctBy { it.videoUrl }
    }

    // ============================== Helpers ===============================

    private fun toRelativeUrl(url: String): String = url.removePrefix(baseUrl).ifBlank { "/" }

    private fun originOf(url: String): String = runCatching {
        url.toHttpUrl().run { "$scheme://$host" }
    }.getOrDefault(baseUrl)

    private fun isDirectMediaUrl(url: String): Boolean {
        val path = url.substringBefore("?").lowercase()
        return path.endsWith(".mp4") || path.endsWith(".mkv") || path.endsWith(".webm") || path.endsWith(".m3u8")
    }

    private fun isAdUrl(url: String): Boolean = url.contains("aarems.org") ||
        url.contains("cdn.com/ads") ||
        url.contains("directyp.org") ||
        url.contains("mamshirt.com")

    private fun resolvePlaylistUri(raw: String, playlistUrl: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return null
        val resolved = when {
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
            trimmed.startsWith("//") -> "https:$trimmed"
            else -> runCatching { playlistUrl.toHttpUrl().resolve(trimmed)?.toString() }.getOrNull()
        } ?: return null
        // Collapse accidental double slashes in path (e.g., Vidara's `host//audio/...`)
        return resolved.replace(Regex("""^(https?://[^/]+)/{2,}"""), "$1/")
    }

    private fun standardQuality(height: Int): String {
        val standard = listOf(144, 240, 360, 480, 720, 1080, 1440, 2160)
        return "${standard.minByOrNull { abs(it - height) } ?: height}p"
    }

    private fun dedupeKey(url: String): String = runCatching {
        val u = url.toHttpUrl()
        val host = u.host.removePrefix("www.")
        val code = u.pathSegments.lastOrNull()?.substringBefore("_").orEmpty()
        if (host.contains("byse") || host.contains("lulu") || host.contains("morencius")) {
            "${host.substringBefore(".")}:$code"
        } else {
            url
        }
    }.getOrDefault(url)

    private fun rankVideos(videos: List<Video>): List<Video> {
        fun score(v: Video): Int {
            val q = v.videoTitle.lowercase()
            val resScore = when {
                "2160" in q -> 2160
                "1440" in q -> 1440
                "1080" in q -> 1080
                "720" in q -> 720
                "480" in q -> 480
                "360" in q -> 360
                else -> 0
            }
            val bonus = when {
                "direct" in q -> 100
                ".mp4" in v.videoUrl.lowercase() || ".mkv" in v.videoUrl.lowercase() -> 80
                "master" in q -> 30
                else -> 0
            }
            return resScore + bonus
        }
        return videos.sortedByDescending(::score)
    }

    private fun parseSubtitlesArray(arr: JSONArray?): List<Track> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val filePath = item.optString("file_path")
                    .ifBlank { item.optString("file") }
                    .ifBlank { item.optString("url") }
                    .takeIf { it.startsWith("http") } ?: continue
                val lang = item.optString("language")
                    .ifBlank { item.optString("label") }
                    .ifBlank { "Subtitle" }
                add(Track(filePath, lang))
            }
        }
    }

    private fun unpackDeanEdwardsAll(src: String): String {
        val pattern = Regex(
            """eval\(function\(p,a,c,k,e,[dr]\)\{.*?\}\('(.*?)',(\d+),(\d+),'(.*?)'\.split\('\|'\)""",
            RegexOption.DOT_MATCHES_ALL,
        )
        val out = StringBuilder()
        for (match in pattern.findAll(src)) {
            var payload = match.groupValues[1]
            val radix = match.groupValues[2].toIntOrNull() ?: 36
            val count = match.groupValues[3].toIntOrNull() ?: 0
            val syms = match.groupValues[4].split("|")

            for (i in count - 1 downTo 0) {
                val token = if (radix == 10) i.toString() else encodeBase(i, radix)
                val word = syms.getOrNull(i).orEmpty()
                if (word.isNotEmpty()) {
                    payload = payload.replace(Regex("""\b${Regex.escape(token)}\b"""), Regex.escapeReplacement(word))
                }
            }
            out.append(payload).append('\n')
        }
        return out.toString()
    }

    private fun encodeBase(num: Int, base: Int): String {
        val chars = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        if (num == 0) return "0"
        val effectiveBase = base.coerceAtMost(chars.length)
        var n = num
        val sb = StringBuilder()
        while (n > 0) {
            sb.append(chars[n % effectiveBase])
            n /= effectiveBase
        }
        return sb.reverse().toString()
    }

    // ========================== Byse Crypto Helpers =======================

    private fun extractByseMediaId(httpUrl: okhttp3.HttpUrl): String? {
        val segments = httpUrl.pathSegments
        if (segments.size > 1 && (segments[0] == "e" || segments[0] == "eyi" || segments[0] == "d" || segments[0] == "download" || segments[0].startsWith("j"))) {
            return segments[1].takeIf { it.isNotBlank() }
        }
        return segments.lastOrNull { it.isNotBlank() }
    }

    private fun encodeBase64Url(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun decodeBase64Url(input: String): ByteArray {
        val base64 = input.replace('-', '+').replace('_', '/')
        val padding = when (base64.length % 4) {
            2 -> "=="
            3 -> "="
            else -> ""
        }
        return Base64.decode(base64 + padding, Base64.DEFAULT)
    }

    private fun generateByseEcKeyPair(): Pair<java.security.PrivateKey, JSONObject> {
        val keyPair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        }.generateKeyPair()
        val pub = keyPair.public as ECPublicKey
        fun pad32(v: ByteArray): ByteArray = when {
            v.size < 32 -> ByteArray(32 - v.size) + v
            v.size > 32 -> v.copyOfRange(max(0, v.size - 32), v.size)
            else -> v
        }
        val jwk = JSONObject().apply {
            put("alg", "ES256")
            put("crv", "P-256")
            put("ext", true)
            put("key_ops", JSONArray().put("verify"))
            put("kty", "EC")
            put("x", encodeBase64Url(pad32(pub.w.affineX.toByteArray())))
            put("y", encodeBase64Url(pad32(pub.w.affineY.toByteArray())))
        }
        return keyPair.private to jwk
    }

    private fun buildByseFingerprint(): JSONObject {
        val random = SecureRandom()
        fun randHash(): String = encodeBase64Url(ByteArray(32).also(random::nextBytes))
        return JSONObject().apply {
            put("user_agent", HindiDramaParser.UA)
            put("pixel_ratio", 1)
            put("screen_width", 1920)
            put("screen_height", 1080)
            put("color_depth", 24)
            put("languages", JSONArray().put("en-US").put("en"))
            put("timezone", "America/New_York")
            put("hardware_concurrency", 8)
            put("touch_points", 0)
            put("webgl_vendor", "Google Inc. (Intel)")
            put("webgl_renderer", "ANGLE (Intel, Intel(R) UHD Graphics 630, OpenGL 4.5)")
            put("canvas_hash", randHash())
            put("audio_hash", randHash())
            put("webgl_params_hash", randHash())
            put("fonts_hash", randHash())
            put("codecs_hash", randHash())
            put("media_devices", "ai0ao0vi0")
            put("pointer_type", "fine,hover")
            put("extra", JSONObject().put("vendor", "").put("appVersion", "5.0 (X11)"))
        }
    }

    private fun decryptBysePlayback(input: JSONObject): String {
        val partsArr = input.getJSONArray("key_parts")
        val parts = (0 until partsArr.length()).map { partsArr.getString(it) }
        val version = input.optString("version").toIntOrNull()
        val selected = if (version != null && version in 1..parts.size) {
            listOf(parts[version - 1], parts[parts.size - version])
        } else {
            parts
        }
        val keyBytes = selected.map(::decodeBase64Url).fold(ByteArray(0)) { acc, b -> acc + b }
        val ivBytes = decodeBase64Url(input.getString("iv"))
        val payloadBytes = decodeBase64Url(input.getString("payload"))
        if (payloadBytes.size < 16) return ""

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, ivBytes))
        return String(cipher.doFinal(payloadBytes), StandardCharsets.UTF_8)
    }

    private fun solveBysePow(nonce: String, difficulty: Int, maxIterations: Int = 200_000): String? {
        val prefix = "$nonce:".toByteArray(Charsets.ISO_8859_1)
        val bufferSize = 512
        val bufferMask = 511
        val initConst = 2654435761L
        val finalConst = 2246822519L
        val mask32 = 0xFFFFFFFFL
        fun rotl(v: Long, s: Int): Long = ((v shl s) or (v ushr (32 - s))) and mask32

        val buf = LongArray(bufferSize)
        for (counter in 0..maxIterations) {
            val input = prefix + counter.toString().toByteArray(Charsets.ISO_8859_1)
            var s0 = 1779033703L
            var s1 = 3144134277L
            var s2 = 1013904242L
            var s3 = 2773480762L

            fun mix() {
                s0 = (s0 + s1) and mask32
                s3 = rotl(s3 xor s0, 16)
                s2 = (s2 + s3) and mask32
                s1 = rotl(s1 xor s2, 12)
                s0 = (s0 + s1) and mask32
                s3 = rotl(s3 xor s0, 8)
                s2 = (s2 + s3) and mask32
                s1 = rotl(s1 xor s2, 7)
            }

            for (b in input) {
                s0 = (s0 + (b.toInt() and 0xFF)) and mask32
                s0 = rotl(s0, 7)
                mix()
            }
            repeat(8) { mix() }
            for (i in 0 until bufferSize) {
                mix()
                buf[i] = (s0 xor s2) and mask32
            }
            repeat(2) {
                for (si in 0 until bufferSize) {
                    val a = (buf[si] and bufferMask.toLong()).toInt()
                    var c = (buf[si] + buf[a]) and mask32
                    c = rotl(c, 13)
                    c = (c xor ((buf[(si + 1) and bufferMask] * initConst) and mask32)) and mask32
                    buf[si] = c
                    s0 = (s0 xor c) and mask32
                    mix()
                }
            }
            mix()
            var outVal = s0
            for (ci in 0 until 64) {
                val d = buf[ci]
                outVal = (outVal + d) and mask32
                outVal = rotl(outVal, 5)
                outVal = (outVal xor ((d * finalConst) and mask32)) and mask32
            }
            outVal = (outVal xor s2) and mask32
            if (outVal.toInt().countLeadingZeroBits() >= difficulty) return counter.toString()
        }
        return null
    }
}
