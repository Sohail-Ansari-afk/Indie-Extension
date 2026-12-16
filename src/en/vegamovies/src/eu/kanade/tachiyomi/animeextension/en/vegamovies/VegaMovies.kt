package eu.kanade.tachiyomi.animeextension.en.vegamovies

import android.app.Application
import android.content.SharedPreferences
import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.cloudflareinterceptor.CloudflareInterceptor
import eu.kanade.tachiyomi.animeextension.en.vegamovies.extractors.GDrivePlayerExtractor
import eu.kanade.tachiyomi.animeextension.en.vegamovies.extractors.HubCloudExtractor
import eu.kanade.tachiyomi.animeextension.en.vegamovies.extractors.StreamHubExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.utils.AnimeHttpLegacySource
import keiyoushi.utils.bodyString
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parseAs
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

class VegaMovies :
    AnimeHttpLegacySource(),
    ConfigurableAnimeSource {

    override val name = "VegaMovies"
    override val baseUrl: String
        get() = preferences.getString(PREF_DOMAIN_KEY, PREF_DOMAIN_DEFAULT)!!.trimEnd('/')
    override val lang = "en"
    override val supportsLatest = true

    override val client: OkHttpClient = network.client.newBuilder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(true)
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .addInterceptor(SafeRedirectAndAdBlockInterceptor())
        .addInterceptor(CloudflareInterceptor(network.client))
        .build()

    private class SafeRedirectAndAdBlockInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            var request = chain.request()
            var response = chain.proceed(request)
            var redirectCount = 0
            val visitedUrls = mutableSetOf(canonicalizeUrl(request.url.toString()))

            while (response.isRedirect && redirectCount < 8) {
                val location = response.header("Location") ?: break
                val targetUrl = request.url.resolve(location) ?: break
                val canonicalTarget = canonicalizeUrl(targetUrl.toString())

                if (!visitedUrls.add(canonicalTarget)) {
                    break
                }

                val host = targetUrl.host.lowercase()
                if (isAdDomain(host)) {
                    break
                }

                response.close()

                request = request.newBuilder()
                    .url(targetUrl)
                    .build()

                response = chain.proceed(request)
                redirectCount++
            }

            return response
        }

        private fun canonicalizeUrl(url: String): String = url.trimEnd('/')

        private fun isAdDomain(host: String): Boolean = host.contains("google.com/search") ||
            host.contains("tinyurl.com") ||
            host.contains("t.me") ||
            host.contains("telegram") ||
            host.contains("doubleclick") ||
            host.contains("adnxs") ||
            host.contains("adsterra") ||
            host.contains("popads") ||
            host.contains("propellerads") ||
            host.contains("exoclick") ||
            host.contains("trafficjunky") ||
            host.contains("onclick") ||
            host.contains("bet365") ||
            host.contains("1xbet")
    }

    private val preferences: SharedPreferences by lazy {
        Injekt.get<Application>().getSharedPreferences("source_$id", 0x0000).also { prefs ->
            val current = prefs.getString(PREF_DOMAIN_KEY, null)
            if (current.isNullOrBlank() || current.contains("vegamoviess.mobi")) {
                prefs.edit().putString(PREF_DOMAIN_KEY, PREF_DOMAIN_DEFAULT).apply()
            }
        }
    }

    private val secureRandom = SecureRandom()

    private val externalHeaders: Headers by lazy {
        Headers.Builder()
            .set("User-Agent", USER_AGENT)
            .set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .set("Accept-Language", "en-US,en;q=0.9")
            .build()
    }

    // ─── Headers ──────────────────────────────────────────────────────────────

    override fun headersBuilder() = super.headersBuilder()
        .set("User-Agent", USER_AGENT)
        .set("Referer", "$baseUrl/")
        .set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.7")
        .set("Accept-Language", "en-US,en;q=0.9")
        .set("Sec-Ch-Ua", "\"Google Chrome\";v=\"137\", \"Chromium\";v=\"137\", \"Not_A Brand\";v=\"24\"")
        .set("Sec-Ch-Ua-Mobile", "?0")
        .set("Sec-Ch-Ua-Platform", "\"Windows\"")
        .set("Sec-Fetch-Dest", "document")
        .set("Sec-Fetch-Mode", "navigate")
        .set("Sec-Fetch-Site", "same-origin")
        .set("Sec-Fetch-User", "?1")
        .set("Upgrade-Insecure-Requests", "1")

    // ─── Popular ──────────────────────────────────────────────────────────────

    override fun popularAnimeRequest(page: Int): Request = GET(if (page == 1) "$baseUrl/" else "$baseUrl/page/$page/", headers)

    override fun popularAnimeParse(response: Response): AnimesPage = parseListingPage(response)

    // ─── Latest ───────────────────────────────────────────────────────────────

    override fun latestUpdatesRequest(page: Int): Request = GET(if (page == 1) "$baseUrl/" else "$baseUrl/page/$page/", headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseListingPage(response)

    // ─── Search ───────────────────────────────────────────────────────────────

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val filterList = if (filters.isEmpty()) getFilterList() else filters
        val categoryFilter = filterList.filterIsInstance<CategoryFilter>().firstOrNull()

        return if (query.isNotBlank()) {
            val encoded = URLEncoder.encode(query.trim(), "UTF-8")
            GET("$baseUrl/index.php?do=search&subaction=search&story=$encoded&search_start=$page", headers)
        } else {
            val category = categoryFilter?.toUriPart()
            if (!category.isNullOrBlank()) {
                GET(if (page == 1) "$baseUrl/$category/" else "$baseUrl/$category/page/$page/", headers)
            } else {
                GET(if (page == 1) "$baseUrl/" else "$baseUrl/page/$page/", headers)
            }
        }
    }

    override fun searchAnimeParse(response: Response): AnimesPage = parseListingPage(response)

    // ─── Listing parser ───────────────────────────────────────────────────────

    private fun parseListingPage(response: Response): AnimesPage {
        val doc = response.asJsoup()
        val articles = doc.select(
            "article.post-item, article.site__col, article, div.post-cards > article, div.shortstory",
        )

        val animes = articles.mapNotNull { el ->
            val anchor = el.selectFirst("a.blog-img, header a[href], h2 a[href], h3 a[href], a[href*='.html']")
                ?: return@mapNotNull null

            val href = anchor.attr("abs:href").ifBlank { anchor.attr("href") }
            if (href.isBlank() || !href.contains(".html")) {
                return@mapNotNull null
            }

            val img = el.selectFirst("img.blog-picture, img")
            val thumb = img?.attr("abs:src")
                ?.takeIf { it.isNotBlank() }
                ?: img?.attr("abs:data-src")?.takeIf { it.isNotBlank() }
                ?: img?.attr("src")?.let { if (it.startsWith("/")) "$baseUrl$it" else it }

            val itemTitle = anchor.attr("title").ifBlank {
                img?.attr("alt")?.ifBlank {
                    el.selectFirst("h2, h3, .entry-title, .post-title")?.text()
                }
            } ?: anchor.text()

            if (itemTitle.isBlank()) return@mapNotNull null

            SAnime.create().apply {
                setUrlWithoutDomain(href)
                title = itemTitle.trim()
                thumbnail_url = thumb
            }
        }.distinctBy { it.url }

        val hasNext = doc.selectFirst(
            "a[href*='/page/'], a[href*='search_start='], a[onclick*='list_submit'], .pagination a, .nav-links a.next, a[rel=next]",
        ) != null

        return AnimesPage(animes, hasNext)
    }

    // ─── Anime details ────────────────────────────────────────────────────────

    override fun animeDetailsRequest(anime: SAnime): Request = GET(baseUrl + anime.url, headers)

    override fun animeDetailsParse(response: Response): SAnime {
        val doc = response.asJsoup()
        val text = doc.text()

        fun extractMeta(pattern: Regex): String? = pattern.find(text)?.groupValues?.get(1)?.trim()?.ifBlank { null }

        val imdbRating = extractMeta(Regex("""(?:IMDb Rating|IMDb)\s*[:\-]?\s*([0-9.]+(?:\s*/\s*[0-9]+)?)""", RegexOption.IGNORE_CASE))
        val releaseYear = extractMeta(Regex("""(?:Release Year|Year)\s*[:\-]?\s*(\d{4})""", RegexOption.IGNORE_CASE))
        val runtime = extractMeta(Regex("""(?:Runtime|Duration)\s*[:\-]?\s*([^\n\r]+?)(?=(?:Language|Quality|Format|Release|IMDb|Director|Cast|Stars|Original|Size|Genre|$))""", RegexOption.IGNORE_CASE))
        val quality = extractMeta(Regex("""(?:Quality)\s*[:\-]?\s*([^\n\r]+?)(?=(?:Language|Format|Release|IMDb|Director|Cast|Stars|Original|Size|Genre|$))""", RegexOption.IGNORE_CASE))
        val language = extractMeta(Regex("""(?:Language|Original language)\s*[:\-]?\s*([^\n\r]+?)(?=(?:Quality|Format|Release|IMDb|Director|Cast|Stars|Original|Size|Genre|$))""", RegexOption.IGNORE_CASE))
        val format = extractMeta(Regex("""(?:Format)\s*[:\-]?\s*([^\n\r]+?)(?=(?:Quality|Language|Release|IMDb|Director|Cast|Stars|Original|Size|Genre|$))""", RegexOption.IGNORE_CASE))
        val cast = extractMeta(Regex("""(?:Cast|Starring|Stars)\s*[:\-]?\s*([^\n\r]+?)(?=(?:Quality|Language|Format|Release|IMDb|Director|Original|Size|Genre|$))""", RegexOption.IGNORE_CASE))
        val director = extractMeta(Regex("""(?:Director)\s*[:\-]?\s*([^\n\r]+?)(?=(?:Quality|Language|Format|Release|IMDb|Cast|Stars|Original|Size|Genre|$))""", RegexOption.IGNORE_CASE))
        val genre = extractMeta(Regex("""(?:Genre)\s*[:\-]?\s*([^\n\r]+?)(?=(?:Quality|Language|Format|Release|IMDb|Director|Cast|Stars|Original|Size|$))""", RegexOption.IGNORE_CASE))
            ?: doc.select(".entry-content a[href*='/action/'], .entry-content a[href*='/drama/'], .entry-content a[href*='/crime/'], .entry-content a[href*='/adventure/'], .entry-content a[href*='/mystery/'], .entry-content a[href*='/comedy/'], .entry-content a[href*='/bollywood-movies/'], .entry-content a[href*='/web-series/']")
                .map { it.text().trim() }
                .filter { it.isNotBlank() && !it.equals("Vegamovies", ignoreCase = true) }
                .distinct()
                .joinToString(", ")
                .ifBlank { null }

        val thumb = doc.selectFirst(
            "img[src*='/uploads/posts/covers/']:not([src*='screenshot']), " +
                ".blog-picture, " +
                ".entry-content img:not([src*='s.w.org']):not([src$='.svg'])",
        )?.let { el ->
            el.attr("abs:src").ifBlank {
                val raw = el.attr("src")
                if (raw.startsWith("/")) "$baseUrl$raw" else raw
            }
        }

        return SAnime.create().apply {
            title = doc.selectFirst("h1.entry-title, h1.post-title, h1")?.text() ?: ""
            thumbnail_url = thumb
            this.genre = genre
            this.author = director
            this.artist = cast
            status = SAnime.COMPLETED
            description = buildString {
                imdbRating?.let { append("⭐ IMDB: $it\n") }
                releaseYear?.let { append("📅 Year: $it\n") }
                runtime?.let { append("⏱ Runtime: $it\n") }
                quality?.let { append("🎞 Quality: $it\n") }
                language?.let { append("🗣 Language: $it\n") }
                format?.let { append("📦 Format: $it\n") }
                append("\n")
                val synopsis = doc.selectFirst(
                    "div.entry-content h3:matches((?i)synopsis|plot|storyline) + p, " +
                        "div.entry-content span:matches((?i)synopsis|plot|storyline) + p, " +
                        "div.entry-content strong:matches((?i)synopsis|plot|storyline) + p, " +
                        "div.entry-content p:has(strong:contains(Storyline)), " +
                        "div.entry-content p:has(strong:contains(Synopsis))",
                )?.text()
                    ?: doc.select("div.entry-content > p").firstOrNull { p ->
                        val t = p.text().trim()
                        t.length > 30 &&
                            !t.startsWith("Download") &&
                            !t.startsWith("Vegamovies") &&
                            !t.contains("Movie Name") &&
                            !t.contains("Web-Series Name") &&
                            !t.contains("Language:") &&
                            !t.contains("Format:") &&
                            !t.startsWith("Thank You", ignoreCase = true)
                    }?.text()
                    ?: doc.selectFirst("meta[property=og:description], meta[name=description]")?.attr("content")
                    ?: doc.selectFirst("div.entry-content p:contains(Download)")?.text()
                synopsis?.let { append(it) }
            }
        }
    }

    // ─── Episode list ─────────────────────────────────────────────────────────

    override fun episodeListRequest(anime: SAnime): Request = GET(baseUrl + anime.url, headers)

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val response = client.newCall(episodeListRequest(anime)).awaitSuccess()
        val doc = response.use { it.asJsoup() }
        return if (isSeriesPost(doc)) {
            parseSeriesEpisodes(doc)
        } else {
            parseMovieAsEpisodes(doc)
        }
    }

    override fun episodeListParse(response: Response): List<SEpisode> {
        val doc = response.asJsoup()
        return parseMovieAsEpisodes(doc)
    }

    private fun isSeriesPost(doc: Document): Boolean {
        val title = doc.selectFirst("h1.entry-title, h1.post-title, h1")?.text().orEmpty()
        return SERIES_TITLE_REGEX.containsMatchIn(title) ||
            doc.selectFirst("h3:matches((?i)season|episode|episodes), strong:matches((?i)s0\\d|ep\\s*\\d|season)") != null
    }

    private fun extractPostAnchorQuality(el: Element): String {
        val btnText = el.text().trim()
        val resMatch = QUALITY_REGEX.find(btnText)
        val sizeMatch = SIZE_REGEX.find(btnText)
        if (resMatch != null) return btnText

        // Walk preceding siblings of the anchor or its block wrapper (<p>/<div>)
        val wrapper = el.parents().firstOrNull { it.tagName() in listOf("p", "div", "li") } ?: el
        val contextText = wrapper.previousElementSibling()?.text().orEmpty()
        val ctxRes = QUALITY_REGEX.find(contextText)?.value
        return listOfNotNull(ctxRes, sizeMatch?.value)
            .joinToString(" ")
            .ifBlank { btnText.ifBlank { "Stream" } }
    }

    private fun parseMovieAsEpisodes(doc: Document): List<SEpisode> {
        val anchors = doc.select(
            "a[href*='nexdrive'], a[href*='fast-dl'], a[href*='hubcloud'], a[href*='vgmlinks'], a[href*='gdrive'], a[href*='pixeldrain'], a[href*='gofile']",
        ).ifEmpty {
            doc.select(".entry-content a:contains(Download), .entry-content a:contains(Click Here)")
        }

        val entries = anchors.mapNotNull { el ->
            val href = el.attr("abs:href").ifBlank { el.attr("href") }.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            if (isIgnoredLink(href)) return@mapNotNull null
            val label = extractPostAnchorQuality(el)
            "$label::$href"
        }.distinct()

        val epUrl = if (entries.isNotEmpty()) entries.joinToString("|") else doc.location()
        return listOf(
            SEpisode.create().apply {
                name = "Movie"
                // Preserve compound "label::url|..." payload without URI host stripping
                url = epUrl
                episode_number = 1f
                date_upload = System.currentTimeMillis()
            },
        )
    }

    private data class ScrapedEpisodeEntry(
        val epNum: Int,
        val epTitle: String,
        val quality: String,
        val linkUrl: String,
    )

    private fun collectSectionEntries(
        container: Element,
        epNum: Int,
        epTitle: String,
        qualityLabel: String,
        out: MutableList<ScrapedEpisodeEntry>,
    ) {
        container.select("div.buttons a[href], a[href]").forEach { linkEl ->
            val href = linkEl.attr("abs:href").ifBlank { linkEl.attr("href") }
            if (href.isNotBlank() && !isIgnoredLink(href)) {
                out += ScrapedEpisodeEntry(epNum, epTitle, qualityLabel, href)
            }
        }
    }

    private fun extractAggregatorEpisodes(ndDoc: Document, qualityLabel: String): List<ScrapedEpisodeEntry> {
        val out = mutableListOf<ScrapedEpisodeEntry>()

        // 1. New NextDrive layout: <section class="episode"><h2 class="ep-title">...</h2><div class="buttons"><a .../></div></section>
        val sections = ndDoc.select("section.episode")
        if (sections.isNotEmpty()) {
            sections.forEachIndexed { idx, section ->
                val epTitle = section.selectFirst("h2.ep-title, h2, h3, h4")?.text()?.trim().orEmpty()
                val epNum = EP_NUM_REGEX.find(epTitle)?.groupValues?.get(1)?.toIntOrNull() ?: (idx + 1)
                collectSectionEntries(section, epNum, epTitle, qualityLabel, out)
            }
            return out
        }

        // 2. Legacy layout: <h4 class="ep-title-h4"> or <h4>-:Episodes: N:-</h4> followed by <div class="ep-buttons-wrap"> or sibling <p>
        val epHeaders = ndDoc.select("h4.ep-title-h4, h4:matches((?i)episode|\\bep\\s*\\d+), h3:matches((?i)episode|\\bep\\s*\\d+)")
        epHeaders.forEachIndexed { idx, header ->
            val epTitle = header.text().trim()
            val epNum = EP_NUM_REGEX.find(epTitle)?.groupValues?.get(1)?.toIntOrNull() ?: (idx + 1)
            val wrap = header.nextElementSibling()?.takeIf { it.hasClass("ep-buttons-wrap") }
                ?: header.parent()?.selectFirst("div.ep-buttons-wrap")
            if (wrap != null) {
                collectSectionEntries(wrap, epNum, epTitle, qualityLabel, out)
            } else {
                var sibling = header.nextElementSibling()
                while (sibling != null && sibling.tagName() !in listOf("h2", "h3", "h4", "hr")) {
                    collectSectionEntries(sibling, epNum, epTitle, qualityLabel, out)
                    sibling = sibling.nextElementSibling()
                }
            }
        }
        return out
    }

    private suspend fun parseSeriesEpisodes(doc: Document): List<SEpisode> {
        val aggregatorAnchors = doc.select("a[href*='nexdrive'], a[href*='/genxfm']")
        if (aggregatorAnchors.isNotEmpty()) {
            val postUrl = doc.location().ifBlank { "$baseUrl/" }
            val scraped = aggregatorAnchors.parallelCatchingFlatMap { anchor ->
                val ndUrl = anchor.attr("abs:href").ifBlank { anchor.attr("href") }
                if (ndUrl.isBlank() || isIgnoredLink(ndUrl)) return@parallelCatchingFlatMap emptyList()

                val anchorLabel = extractPostAnchorQuality(anchor)
                val ndDoc = client.newCall(
                    GET(ndUrl, externalHeaders.newBuilder().set("Referer", postUrl).build()),
                ).awaitSuccess().use { it.asJsoup() }

                val pageHeading = ndDoc.selectFirst("h1.intro, h1, title")?.text().orEmpty()
                val pageQuality = QUALITY_REGEX.find(pageHeading)?.value ?: anchorLabel
                val sizeSuffix = SIZE_REGEX.find(anchorLabel)?.value
                val qualityLabel = listOfNotNull(pageQuality, sizeSuffix).distinct().joinToString(" ").ifBlank { "Stream" }

                extractAggregatorEpisodes(ndDoc, qualityLabel)
            }

            if (scraped.isNotEmpty()) {
                return scraped
                    .groupBy { it.epNum }
                    .entries
                    .sortedBy { it.key }
                    .map { (epNum, entries) ->
                        val encodedUrl = entries
                            .distinctBy { it.linkUrl }
                            .joinToString("|") { "${it.quality}::${it.linkUrl}" }
                        SEpisode.create().apply {
                            name = "Episode $epNum"
                            // Preserve compound "label::url|..." payload without URI host stripping
                            url = encodedUrl
                            episode_number = epNum.toFloat()
                            date_upload = System.currentTimeMillis()
                            scanlator = entries.firstOrNull { it.epTitle.isNotBlank() }?.epTitle
                        }
                    }
            }
        }

        // Fallback: direct post episode links
        val epAnchors = doc.select(
            "a:matches((?i)episode\\s*\\d+|e\\s*pisode\\s*\\d+|ep\\s*\\d+|s0\\d+e\\d+), " +
                ".entry-content a[href*='nexdrive'], " +
                ".entry-content a[href*='fast-dl'], " +
                ".entry-content a[href*='vgmlinks'], " +
                ".entry-content a[href*='hubcloud']",
        )

        if (epAnchors.isNotEmpty()) {
            val grouped = epAnchors.mapIndexedNotNull { idx, el ->
                val href = el.attr("abs:href").ifBlank { el.attr("href") }
                    .takeIf { it.isNotBlank() && !isIgnoredLink(it) } ?: return@mapIndexedNotNull null
                val epText = el.text().trim().ifBlank { "Episode ${idx + 1}" }
                val epNum = EP_NUM_REGEX.find(epText)?.groupValues?.get(1)?.toIntOrNull() ?: (idx + 1)
                ScrapedEpisodeEntry(epNum, epText, extractPostAnchorQuality(el), href)
            }.groupBy { it.epNum }

            if (grouped.isNotEmpty()) {
                return grouped.entries.sortedBy { it.key }.map { (epNum, entries) ->
                    val encodedUrl = entries
                        .distinctBy { it.linkUrl }
                        .joinToString("|") { "${it.quality}::${it.linkUrl}" }
                    SEpisode.create().apply {
                        name = entries.first().epTitle
                        url = encodedUrl
                        episode_number = epNum.toFloat()
                        date_upload = System.currentTimeMillis()
                        scanlator = entries.first().epTitle
                    }
                }
            }
        }

        return listOf(
            SEpisode.create().apply {
                name = "Episode 1"
                url = doc.location()
                episode_number = 1f
                date_upload = System.currentTimeMillis()
            },
        )
    }

    // ─── Video list ───────────────────────────────────────────────────────────

    override fun videoListRequest(episode: SEpisode): Request {
        val firstEntry = episode.url.substringBefore("|")
        val rawUrl = if ("::" in firstEntry) firstEntry.substringAfter("::") else firstEntry
        val fullUrl = if (rawUrl.startsWith("http")) rawUrl else baseUrl + rawUrl
        return GET(fullUrl, headers)
    }

    override suspend fun getVideoList(episode: SEpisode): List<Video> {
        val defaultHint = episode.scanlator?.takeIf { it.isNotBlank() } ?: "Stream"
        val items = episode.url.split("|").mapNotNull { entry ->
            val trimmed = entry.trim()
            if (trimmed.isBlank()) return@mapNotNull null
            val (label, rawUrl) = if ("::" in trimmed) {
                val parts = trimmed.split("::", limit = 2)
                parts[0].ifBlank { defaultHint } to parts[1]
            } else {
                defaultHint to trimmed
            }
            val fullUrl = if (rawUrl.startsWith("http")) rawUrl else baseUrl + rawUrl
            label to fullUrl
        }

        return items.parallelCatchingFlatMap { (label, url) ->
            resolveToVideos(label, url, "$baseUrl/", depth = 0)
        }.distinctBy { it.videoUrl }
    }

    override fun videoListParse(response: Response): List<Video> = emptyList()

    private suspend fun resolveToVideos(
        label: String,
        url: String,
        referer: String,
        depth: Int = 0,
    ): List<Video> {
        if (depth > 2) return emptyList()
        val host = url.toHttpUrlOrNull()?.host?.lowercase() ?: return emptyList()

        return when {
            "fast-dl" in host -> {
                resolveFastDl(url, label, referer)
            }

            "nexdrive" in host || "vgmlinks" in host -> {
                resolveRedirectorUrl(url, label, referer, depth)
            }

            "hubcloud" in host -> {
                HubCloudExtractor(client, externalHeaders).videosFromUrl(url, label)
            }

            "drive.google" in host || "gdrive" in host -> {
                GDrivePlayerExtractor(client, externalHeaders).videosFromUrl(url, label)
            }

            "streamhub" in host -> {
                StreamHubExtractor(client, externalHeaders).videosFromUrl(url, label)
            }

            "pixeldrain" in host -> {
                val directUrl = convertPixeldrainUrl(url)
                listOf(
                    Video(
                        url = directUrl,
                        quality = label,
                        videoUrl = directUrl,
                        headers = externalHeaders,
                    ),
                )
            }

            "gofile" in host -> {
                resolveGofile(url, label)
            }

            ".m3u8" in url.lowercase() || ".mp4" in url.lowercase() || ".mkv" in url.lowercase() -> {
                listOf(
                    Video(
                        url = url,
                        quality = label,
                        videoUrl = url,
                        headers = Headers.Builder().set("User-Agent", USER_AGENT).build(),
                    ),
                )
            }

            host == baseUrl.toHttpUrlOrNull()?.host?.lowercase() -> {
                resolvePostPage(url, label, depth)
            }

            else -> emptyList()
        }
    }

    private suspend fun resolvePostPage(url: String, label: String, depth: Int): List<Video> {
        val doc = client.newCall(GET(url, headers)).awaitSuccess().use { it.asJsoup() }
        val links = doc.select(
            "a[href*='nexdrive'], a[href*='fast-dl'], a[href*='vgmlinks'], a[href*='hubcloud'], a[href*='gdrive'], " +
                "a[href*='streamhub'], a[href*='pixeldrain'], a[href*='gofile']",
        )
        return links.parallelCatchingFlatMap { el ->
            val href = el.attr("abs:href").takeIf { it.isNotBlank() && !isIgnoredLink(it) }
                ?: return@parallelCatchingFlatMap emptyList()
            val btnLabel = extractPostAnchorQuality(el).ifBlank { label }
            resolveToVideos(btnLabel, href, url, depth + 1)
        }
    }

    private suspend fun resolveFastDl(url: String, label: String, referer: String): List<Video> {
        return runCatching {
            val pageDoc = client.newCall(
                GET(url, externalHeaders.newBuilder().set("Referer", referer).build()),
            ).awaitSuccess().use { it.asJsoup() }

            val pageUrl = pageDoc.location().ifBlank { url }
            val btn = pageDoc.selectFirst("#download-button, a[href*='dl.php']")
                ?: return emptyList()
            val dlHref = btn.attr("abs:href").ifBlank { btn.attr("href") }
                .takeIf { it.isNotBlank() } ?: return emptyList()

            val resolvedDlUrl = pageUrl.toHttpUrlOrNull()?.resolve(dlHref)
                ?: dlHref.toHttpUrlOrNull()
                ?: return emptyList()

            val prepareUrl = resolvedDlUrl.newBuilder()
                .setQueryParameter("prepare", "1")
                .setQueryParameter("hash", randomHex(12))
                .setQueryParameter("cfs", randomHex(8))
                .build()
                .toString()

            val prepHeaders = externalHeaders.newBuilder()
                .set("Accept", "application/json")
                .set("Referer", pageUrl)
                .build()

            val prepData = client.newCall(GET(prepareUrl, prepHeaders))
                .awaitSuccess()
                .parseAs<FastDlResponseDto>()

            val streamUrl = prepData.url?.takeIf { prepData.ok && it.isNotBlank() }
                ?: return emptyList()

            // Google Video CDN returns 429 when Referer points to fast-dl.one
            val streamHeaders = Headers.Builder()
                .set("User-Agent", USER_AGENT)
                .build()

            listOf(
                Video(
                    url = streamUrl,
                    quality = "$label · Fast Stream",
                    videoUrl = streamUrl,
                    headers = streamHeaders,
                ),
            )
        }.getOrDefault(emptyList())
    }

    private suspend fun resolveRedirectorUrl(
        url: String,
        label: String,
        referer: String,
        depth: Int,
    ): List<Video> {
        val resp = runCatching {
            client.newCall(
                GET(url, externalHeaders.newBuilder().set("Referer", referer).build()),
            ).awaitSuccess()
        }.getOrNull() ?: return emptyList()

        val html = resp.use { it.bodyString() }
        // Skip Turnstile/CAPTCHA-gated pages (e.g. vgmlinks.live) cleanly
        if ("cf-turnstile" in html || "g-recaptcha" in html) {
            return emptyList()
        }

        val pageDoc = org.jsoup.Jsoup.parse(html, url)
        val directLinks = pageDoc.select("a[href*='googleusercontent']").mapNotNull { el ->
            val href = el.attr("abs:href").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            Video(
                url = href,
                quality = "$label · Fast Stream",
                videoUrl = href,
                headers = Headers.Builder().set("User-Agent", USER_AGENT).build(),
            )
        }
        if (directLinks.isNotEmpty()) return directLinks

        val targetLinks = pageDoc.select("a.download[href], a.download-link[href], a[href]").mapNotNull { el ->
            val href = el.attr("abs:href").takeIf { it.isNotBlank() && !isIgnoredLink(it) }
                ?: return@mapNotNull null
            if (href.trimEnd('/') == url.trimEnd('/')) return@mapNotNull null
            href
        }.distinct()

        return targetLinks.parallelCatchingFlatMap { targetUrl ->
            resolveToVideos(label, targetUrl, url, depth + 1)
        }
    }

    private fun isIgnoredLink(href: String): Boolean {
        val lower = href.lowercase()
        return lower.startsWith("#") ||
            lower.startsWith("javascript:") ||
            "t.me" in lower ||
            "telegram" in lower ||
            "tinyurl.com" in lower ||
            "facebook.com" in lower ||
            "twitter.com" in lower ||
            "/category/" in lower ||
            "/author/" in lower ||
            "imdb.com" in lower
    }

    private fun randomHex(numBytes: Int): String {
        val bytes = ByteArray(numBytes)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun convertPixeldrainUrl(url: String): String {
        val id = url.toHttpUrl().pathSegments.last()
        return "https://pixeldrain.com/api/file/$id?download"
    }

    private suspend fun resolveGofile(url: String, label: String): List<Video> {
        return runCatching {
            val token = url.toHttpUrl().pathSegments.last()
            val guestResponse = client.newCall(
                GET("https://api.gofile.io/accounts", headers),
            ).awaitSuccess()
            val guestToken = guestResponse.parseAs<GofileAccountDto>().data?.token
                ?: return emptyList()

            val contentResponse = client.newCall(
                GET(
                    "https://api.gofile.io/contents/$token?wt=4fd6sg89d7s6&cache=true",
                    headers.newBuilder()
                        .set("Authorization", "Bearer $guestToken")
                        .build(),
                ),
            ).awaitSuccess()

            val content = contentResponse.parseAs<GofileContentDto>().data
                ?: return emptyList()

            content.children?.values?.mapNotNull { child ->
                val directUrl = child.link ?: return@mapNotNull null
                Video(
                    url = directUrl,
                    quality = "$label · ${child.name ?: "Stream"}",
                    videoUrl = directUrl,
                    headers = headers.newBuilder()
                        .set("Cookie", "accountToken=$guestToken")
                        .build(),
                )
            } ?: emptyList()
        }.getOrDefault(emptyList())
    }

    // ─── Filters ──────────────────────────────────────────────────────────────

    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("Search ignores filters"),
        CategoryFilter(),
    )

    private class CategoryFilter :
        AnimeFilter.Select<String>(
            "Category",
            arrayOf(
                "All",
                "Bollywood Movies",
                "Hollywood Movies",
                "Dual Audio Movies",
                "South Indian Movies",
                "TV Shows / Web Series",
                "Web Series (Hindi)",
                "Telugu Movies",
                "Tamil Movies",
            ),
        ) {
        fun toUriPart() = when (state) {
            1 -> "bollywood-movies"
            2 -> "hollywood-movies"
            3 -> "dual-audio-hindi-english-movies"
            4 -> "dual-audio-hindi-english-movies/south-indian-dubbed-movies-download"
            5 -> "tv-shows"
            6 -> "tv-shows/web-series-hindi"
            7 -> "telugu-movies-free-download"
            8 -> "tamil-movies"
            else -> ""
        }
    }

    // ─── Preferences ──────────────────────────────────────────────────────────

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        EditTextPreference(screen.context).apply {
            key = PREF_DOMAIN_KEY
            title = "Override Base URL"
            dialogTitle = "Override Base URL"
            summary = "Set custom base domain (e.g. $PREF_DOMAIN_DEFAULT).\nDefault: $PREF_DOMAIN_DEFAULT\nCurrent: %s"
            setDefaultValue(PREF_DOMAIN_DEFAULT)
            setOnPreferenceChangeListener { _, newValue ->
                val warning = "Base URL changed to $newValue. Please refresh or reopen the source."
                Toast.makeText(screen.context, warning, Toast.LENGTH_LONG).show()
                true
            }
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = QUALITY_PREF
            title = "Preferred Quality"
            entries = arrayOf("1080p", "720p", "480p", "360p")
            entryValues = arrayOf("1080p", "720p", "480p", "360p")
            setDefaultValue("1080p")
            summary = "%s"
            setOnPreferenceChangeListener { _, _ -> true }
        }.also(screen::addPreference)
    }

    private val qualityPref get() = preferences.getString(QUALITY_PREF, "1080p")!!

    override fun List<Video>.sortVideos(): List<Video> = sortedWith(
        compareByDescending<Video> {
            it.videoTitle.contains(qualityPref, ignoreCase = true)
        }.thenByDescending {
            when {
                "2160" in it.videoTitle || "4k" in it.videoTitle.lowercase() -> 5
                "1080" in it.videoTitle -> 4
                "720" in it.videoTitle -> 3
                "480" in it.videoTitle -> 2
                "360" in it.videoTitle -> 1
                else -> 0
            }
        },
    )

    companion object {
        private const val QUALITY_PREF = "quality_pref"
        private const val PREF_DOMAIN_KEY = "preferred_domain"
        private const val PREF_DOMAIN_DEFAULT = "https://vegamovies31.co.in"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

        private val SERIES_TITLE_REGEX = Regex(
            """\b(?:season|series|episodes?|ep[-\s]*\d+|tv[-\s]*show|s\d{1,2})\b""",
            RegexOption.IGNORE_CASE,
        )
        private val QUALITY_REGEX = Regex("""(?:2160p|1080p|720p|480p|360p|4K)""", RegexOption.IGNORE_CASE)
        private val SIZE_REGEX = Regex("""\[[^\]]+]""")
        private val EP_NUM_REGEX = Regex("""(\d+)""")
    }
}
