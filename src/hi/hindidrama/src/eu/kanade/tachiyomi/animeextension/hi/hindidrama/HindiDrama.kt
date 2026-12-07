package eu.kanade.tachiyomi.animeextension.hi.hindidrama

import android.util.Log
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.luluextractor.LuluExtractor
import aniyomi.lib.mixdropextractor.MixDropExtractor
import aniyomi.lib.playlistutils.PlaylistUtils
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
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
import org.json.JSONObject

class HindiDrama : AnimeHttpSource() {

    override val name = "HindiDrama"

    override val baseUrl = HindiDramaParser.BASE_URL

    override val lang = "hi"

    override val supportsLatest = true

    override fun headersBuilder(): Headers.Builder = super.headersBuilder().apply {
        HindiDramaParser.headers().forEach { (k, v) -> set(k, v) }
    }

    // ============================== Popular ===============================

    override fun popularAnimeRequest(page: Int): Request = GET(HindiDramaParser.popularUrl(page), headers)

    override fun popularAnimeParse(response: Response): AnimesPage {
        val doc = response.asJsoup()
        val entries = HindiDramaParser.parseListing(doc).map { entry ->
            SAnime.create().apply {
                title = entry.title
                url = entry.url.removePrefix(baseUrl)
                thumbnail_url = entry.poster
            }
        }
        return AnimesPage(entries, HindiDramaParser.hasNextPage(doc))
    }

    // =============================== Latest ===============================

    override fun latestUpdatesRequest(page: Int): Request = GET(HindiDramaParser.latestUrl(page), headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = popularAnimeParse(response)

    // =============================== Search ===============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request = if (query.isNotBlank()) {
        GET(HindiDramaParser.searchUrl(query.trim(), page), headers)
    } else {
        popularAnimeRequest(page)
    }

    override fun searchAnimeParse(response: Response): AnimesPage = popularAnimeParse(response)

    // =========================== Anime Details ============================

    override fun animeDetailsParse(response: Response): SAnime {
        val doc = response.asJsoup()
        val pageUrl = response.request.url.toString()
        val details = HindiDramaParser.parseDetails(doc, pageUrl)

        return SAnime.create().apply {
            title = details.title
            thumbnail_url = details.poster
            genre = details.genres.joinToString(", ")
            status = if (details.status.equals("Completed", true)) {
                SAnime.COMPLETED
            } else {
                SAnime.ONGOING
            }
            description = buildString {
                if (details.description.isNotBlank()) {
                    append(details.description)
                }
                val meta = buildList {
                    details.type.takeIf { it.isNotBlank() }?.let { add("Type: $it") }
                    details.year?.takeIf { it.isNotBlank() }?.let { add("Year: $it") }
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
                    url = pageUrl.removePrefix(baseUrl)
                    episode_number = 1f
                },
            )
        }

        return details.episodes.map { ep ->
            SEpisode.create().apply {
                name = ep.name
                url = ep.url.removePrefix(baseUrl)
                episode_number = ep.number
            }
        }.reversed()
    }

    // ============================== Seasons ===============================

    override fun seasonListParse(response: Response): List<SAnime> = emptyList()

    // ============================ Video Links =============================

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }
    private val vidhideExtractor by lazy { VidHideExtractor(client, headers) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val luluExtractor by lazy { LuluExtractor(client, headers) }
    private val streamwishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val mixdropExtractor by lazy { MixDropExtractor(client) }
    private val streamtapeExtractor by lazy { StreamTapeExtractor(client) }
    private val doodExtractor by lazy { DoodExtractor(client) }

    override fun hosterListParse(response: Response): List<Hoster> {
        val doc = response.asJsoup()
        val pageUrl = response.request.url.toString()
        val embedUrl = HindiDramaParser.embedUrl(doc, pageUrl) ?: return emptyList()

        val embedHeaders = headers.newBuilder()
            .set("Referer", pageUrl)
            .build()
        val embedHtml = client.newCall(GET(embedUrl, embedHeaders)).execute().use { it.body.string() }
        return HindiDramaParser.parseSources(embedHtml, embedUrl).map { video ->
            // App Hoster constructor: (hosterUrl, hosterName, videoList, internalData, lazy)
            Hoster(video.url, video.quality, null, "", false)
        }
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        val name = hoster.hosterName.lowercase()

        return runCatching {
            val videos = when {
                // Lulustream and mirrors (lplaygo.com, etc.)
                "lulu" in name || "lulustream" in url || "lplaygo" in url ->
                    luluExtractor.videosFromUrl(url, prefix = "")

                // Byse / Filemoon (bysebuho.com, filemoon, etc.)
                "byse" in name || "byse" in url || "filemoon" in name || "filemoon" in url ->
                    filemoonExtractor.videosFromUrl(url, prefix = "${hoster.hosterName} - ", headers = headers)

                // Vidara (uses /api/stream JSON POST)
                "vidara" in name || "vidara" in url || "oisauh" in url ->
                    extractVidara(hoster.hosterName, url)

                // VidHide / EarnVids / morencius / upbolt
                "earn" in name || "morencius" in url ||
                    "vidhide" in name || "vidhide" in url ||
                    "dhtpre" in url || "peytonepre" in url || "movearnpre" in url ->
                    vidhideExtractor.videosFromUrl(url, videoNameGen = { q -> "${hoster.hosterName} - $q" })

                // StreamWish
                "streamwish" in name || "wish" in url ->
                    streamwishExtractor.videosFromUrl(url, videoNameGen = { "${hoster.hosterName} - $it" })

                // MixDrop
                "mixdrop" in name || "mixdrop" in url ->
                    mixdropExtractor.videosFromUrl(url, prefix = "${hoster.hosterName} - ")

                // StreamTape
                "streamtape" in name || "streamtape" in url ->
                    streamtapeExtractor.videosFromUrl(url, quality = "StreamTape")

                // Dood
                "dood" in name || "dood" in url ->
                    doodExtractor.videosFromUrl(url)

                // VidHD / vidly.pro & generic embed fallback
                else -> resolveHostEmbed(hoster.hosterName, url, "$baseUrl/")
            }
            Log.d("HindiDrama", "Hoster ${hoster.hosterName} ($url) -> ${videos.size} video(s)")
            videos
        }.onFailure {
            Log.e("HindiDrama", "Failed extracting ${hoster.hosterName} ($url)", it)
        }.getOrDefault(emptyList())
    }

    override fun videoListParse(response: Response, hoster: Hoster): List<Video> = emptyList()

    private fun extractVidara(serverLabel: String, embedUrl: String): List<Video> {
        val httpUrl = embedUrl.toHttpUrl()
        val filecode = httpUrl.pathSegments.lastOrNull { it.isNotEmpty() } ?: return emptyList()
        val origin = "${httpUrl.scheme}://${httpUrl.host}"
        val apiHeaders = headers.newBuilder()
            .set("Referer", embedUrl)
            .set("Origin", origin)
            .set("Accept", "*/*")
            .build()
        val payload = """{"filecode":"$filecode","device":"desktop","codecs":["avc1.4d401e","mp4a.40.2"]}"""
            .toRequestBody("application/json".toMediaType())

        val body = client.newCall(POST("$origin/api/stream", apiHeaders, payload)).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            resp.body.string()
        }
        val json = JSONObject(body)
        val streamUrl = json.optString("streaming_url").takeIf { it.startsWith("http") } ?: return emptyList()
        val subsArr = json.optJSONArray("subtitles")
        val subtitles = buildList {
            if (subsArr != null) {
                for (i in 0 until subsArr.length()) {
                    val item = subsArr.optJSONObject(i) ?: continue
                    val filePath = item.optString("file_path").takeIf { it.startsWith("http") } ?: continue
                    val lang = item.optString("language", "Subtitle")
                    add(Track(filePath, lang))
                }
            }
        }
        val streamHeaders = headers.newBuilder()
            .set("Referer", "$origin/")
            .set("Origin", origin)
            .set("Accept", "*/*")
            .build()
        return expandValidHls(streamUrl, serverLabel, streamHeaders, subtitles)
    }

    private fun resolveHostEmbed(
        serverLabel: String,
        embedUrl: String,
        referer: String,
    ): List<Video> {
        val embedHeaders = headers.newBuilder()
            .set("Referer", referer)
            .build()
        val html = client.newCall(GET(embedUrl, embedHeaders)).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            resp.body.string()
        }
        val unpacked = unpackDeanEdwardsIfPresent(html)
        val combined = "$html\n$unpacked"

        // Unescape HTML entities first (e.g. &amp; -> &) so signed URLs are intact
        val unescaped = combined
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")

        val mediaRegex = Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)[^\s"'<>\\]*""")
        val rawMatches = mediaRegex.findAll(unescaped)
            .map { it.value.replace("\\/", "/").replace("\\u002F", "/").replace("&amp;", "&") }
            .filter { url ->
                !url.contains("aarems.org") && !url.contains("cdn.com/ads")
            }
            .distinct()
            .toList()

        // Skip unsigned dash-hls-bridge template URLs when a Policy-signed URL exists
        val hasSignedBridge = rawMatches.any { "dash-hls-bridge" in it && "Policy=" in it }
        val matches = if (hasSignedBridge) {
            rawMatches.filterNot { "dash-hls-bridge" in it && "Policy=" !in it }
        } else {
            rawMatches
        }

        val origin = embedUrl.toHttpUrl().run { "$scheme://$host" }
        val videoHeaders = headers.newBuilder()
            .set("Referer", "$origin/")
            .set("Origin", origin)
            .set("User-Agent", HindiDramaParser.UA)
            .build()

        return matches.flatMapIndexed { idx, streamUrl ->
            if (".m3u8" in streamUrl) {
                expandValidHls(streamUrl, serverLabel, videoHeaders, emptyList())
            } else {
                val label = if (matches.size > 1) "$serverLabel #${idx + 1}" else serverLabel
                listOf(Video(streamUrl, label, streamUrl, headers = videoHeaders))
            }
        }
    }

    private fun expandValidHls(
        playlistUrl: String,
        serverLabel: String,
        streamHeaders: Headers,
        subtitles: List<Track>,
    ): List<Video> {
        val isValid = runCatching {
            client.newCall(GET(playlistUrl, streamHeaders)).execute().use { resp ->
                resp.isSuccessful && resp.body.string().contains("#EXTM3U")
            }
        }.getOrDefault(false)
        if (!isValid) return emptyList()

        val extracted = runCatching {
            playlistUtils.extractFromHls(
                playlistUrl = playlistUrl,
                masterHeaders = streamHeaders,
                videoHeaders = streamHeaders,
                videoNameGen = { q -> "$serverLabel - $q" },
                subtitleList = subtitles,
            )
        }.getOrDefault(emptyList())

        return extracted.ifEmpty {
            listOf(
                Video(
                    url = playlistUrl,
                    quality = serverLabel,
                    videoUrl = playlistUrl,
                    headers = streamHeaders,
                    subtitleTracks = subtitles,
                ),
            )
        }
    }

    private fun unpackDeanEdwardsIfPresent(src: String): String {
        val match = Regex(
            """eval\(function\(p,a,c,k,e,[dr]\)\{.*?\}\('(.*?)',(\d+),(\d+),'(.*?)'\.split\('\|'\)""",
            RegexOption.DOT_MATCHES_ALL,
        ).find(src) ?: return ""

        var payload = match.groupValues[1]
        val radix = match.groupValues[2].toIntOrNull() ?: 36
        val count = match.groupValues[3].toIntOrNull() ?: 0
        val syms = match.groupValues[4].split("|")

        fun encodeBase(num: Int, base: Int): String {
            val chars = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
            if (num == 0) return "0"
            var n = num
            val sb = StringBuilder()
            while (n > 0) {
                sb.append(chars[n % base.coerceAtMost(chars.length)])
                n /= base.coerceAtMost(chars.length)
            }
            return sb.reverse().toString()
        }

        for (i in count - 1 downTo 0) {
            val token = if (radix == 10) i.toString() else encodeBase(i, radix)
            val word = syms.getOrNull(i).orEmpty()
            if (word.isNotEmpty()) {
                payload = payload.replace(Regex("\\b${Regex.escape(token)}\\b"), word)
            }
        }
        return payload
    }
}
