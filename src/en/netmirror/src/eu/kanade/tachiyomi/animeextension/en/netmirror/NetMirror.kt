package eu.kanade.tachiyomi.animeextension.en.netmirror

import android.content.SharedPreferences
import android.text.InputType
import android.util.Base64
import androidx.preference.PreferenceScreen
import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.utils.AnimeHttpLegacySource
import keiyoushi.utils.addEditTextPreference
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSetPreference
import keiyoushi.utils.addSwitchPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parallelCatchingMapNotNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import keiyoushi.utils.tryParse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class NetMirror :
    AnimeHttpLegacySource(),
    ConfigurableAnimeSource {

    override val name = "NetMirror"

    private val preferences: SharedPreferences by getPreferencesLazy {
        if (!getBoolean(PREF_HOME_MIGRATED_KEY, false)) {
            edit()
                .putString(PREF_DEFAULT_CATEGORY_KEY, DEFAULT_CATEGORY)
                .putBoolean(PREF_HOME_MIGRATED_KEY, true)
                .apply()
        }
    }

    override val baseUrl: String
        get() = preferences.getString(PREF_BASE_URL_KEY, DEFAULT_BASE_URL)
            ?.trim()
            ?.trimEnd('/')
            ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            ?: DEFAULT_BASE_URL

    override val lang = "en"
    override val supportsLatest = true

    override val client: OkHttpClient = network.client.newBuilder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val apiClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    private val playApiClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    private val noRedirectClient: OkHttpClient by lazy {
        client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    private val probeClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    private val watchTargetCache = ConcurrentHashMap<String, WatchTarget>()
    private val popularSeenIds = ConcurrentHashMap.newKeySet<String>()
    private val latestSeenIds = ConcurrentHashMap.newKeySet<String>()

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")
        .add("Accept-Language", "en-US,en;q=0.9")

    private val defaultCategory: String
        get() = preferences.getString(PREF_DEFAULT_CATEGORY_KEY, DEFAULT_CATEGORY)
            ?.takeIf { it.isNotBlank() }
            ?: DEFAULT_CATEGORY

    private fun apiHeaders(): Headers = headersBuilder()
        .set("Accept", "application/json, */*")
        .set("Referer", "$baseUrl/")
        .build()

    // ============================== Popular ===============================

    override fun popularAnimeRequest(page: Int): Request {
        val cat = defaultCategory
        if (cat == HOME_SLUG) {
            return landingFeedRequest(page, isLatest = false)
        }
        return categoryRequest(cat, page, "popular")
    }

    override fun popularAnimeParse(response: Response): AnimesPage {
        val path = response.request.url.encodedPath
        if (path.startsWith("/x/cat")) {
            return parseCategoryResponse(response)
        }
        val page = response.request.url.queryParameter("nm_p")?.toIntOrNull() ?: 1
        return parseHtmlCardsPage(response, page, isLatest = false)
    }

    // =============================== Latest ===============================

    override fun latestUpdatesRequest(page: Int): Request {
        val cat = defaultCategory
        if (cat == HOME_SLUG) {
            return landingFeedRequest(page, isLatest = true)
        }
        return categoryRequest(cat, page, "new")
    }

    override fun latestUpdatesParse(response: Response): AnimesPage {
        val path = response.request.url.encodedPath
        if (path.startsWith("/x/cat")) {
            return parseCategoryResponse(response)
        }
        val page = response.request.url.queryParameter("nm_p")?.toIntOrNull() ?: 1
        return parseHtmlCardsPage(response, page, isLatest = true)
    }

    private fun landingFeedRequest(page: Int, isLatest: Boolean): Request {
        if (!isLatest) {
            return when (page) {
                1 -> GET("$baseUrl/?nm_p=1", headers)
                2 -> GET("$baseUrl/explore/movies?nm_p=2", headers)
                3 -> GET("$baseUrl/explore/series?nm_p=3", headers)
                else -> {
                    val idx = (page - 4) % MIXED_CATEGORIES.size
                    val catPage = ((page - 4) / MIXED_CATEGORIES.size) + 1
                    categoryRequest(MIXED_CATEGORIES[idx], catPage, "popular")
                }
            }
        }
        return when (page) {
            1 -> GET("$baseUrl/explore/new?nm_p=1", headers)
            else -> {
                val idx = (page - 2) % MIXED_CATEGORIES.size
                val catPage = ((page - 2) / MIXED_CATEGORIES.size) + 1
                categoryRequest(MIXED_CATEGORIES[idx], catPage, "new")
            }
        }
    }

    // =============================== Search ===============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val trimmed = query.trim()
        if (trimmed.isNotEmpty()) {
            val url = "$baseUrl/search".toHttpUrl().newBuilder()
                .addQueryParameter("q", trimmed)
                .build()
            return GET(url, headers)
        }

        var category = defaultCategory
        var sort = "popular"
        filters.forEach { filter ->
            when (filter) {
                is NetMirrorFilters.CategoryFilter -> category = filter.toUriPart()
                is NetMirrorFilters.SortFilter -> sort = filter.toUriPart()
                else -> {}
            }
        }
        if (category == HOME_SLUG) {
            return landingFeedRequest(page, isLatest = sort == "new")
        }
        return categoryRequest(category, page, sort)
    }

    override fun searchAnimeParse(response: Response): AnimesPage {
        val path = response.request.url.encodedPath
        if (path.startsWith("/x/cat")) {
            return parseCategoryResponse(response)
        }
        if (path == "/" || path.startsWith("/explore/")) {
            val page = response.request.url.queryParameter("nm_p")?.toIntOrNull() ?: 1
            return parseHtmlCardsPage(response, page, isLatest = path.startsWith("/explore/new"))
        }

        val items = extractHtmlCards(response.asJsoup())
        return AnimesPage(items, hasNextPage = false)
    }

    override fun getFilterList(): AnimeFilterList = NetMirrorFilters.getFilterList()

    private fun categoryRequest(slug: String, page: Int, sort: String): Request {
        val url = "$baseUrl/x/cat".toHttpUrl().newBuilder()
            .addQueryParameter("slug", slug)
            .addQueryParameter("page", page.toString())
            .apply {
                if (sort != "popular") {
                    addQueryParameter("sort", sort)
                }
            }
            .build()
        return GET(url, apiHeaders())
    }

    private fun parseHtmlCardsPage(response: Response, page: Int, isLatest: Boolean): AnimesPage {
        val seenSet = if (isLatest) latestSeenIds else popularSeenIds
        if (page == 1) seenSet.clear()

        val allItems = extractHtmlCards(response.asJsoup())
        val freshItems = allItems.filter { anime ->
            val id = TITLE_ID_REGEX.find(anime.url)?.groupValues?.get(1) ?: anime.url
            seenSet.add(id)
        }
        return AnimesPage(freshItems.ifEmpty { allItems }, hasNextPage = true)
    }

    private fun extractHtmlCards(document: org.jsoup.nodes.Document): List<SAnime> {
        val seen = HashSet<String>()
        return document.select("a.js-card").mapNotNull { el ->
            val href = el.absUrl("href").ifBlank { el.attr("href") }
            if (href.isBlank()) return@mapNotNull null

            val id = el.attr("data-id").trim()
                .ifBlank { TITLE_ID_REGEX.find(href)?.groupValues?.get(1).orEmpty() }
            if (id.isNotBlank() && !seen.add(id)) return@mapNotNull null

            val title = el.attr("data-title").trim()
                .ifBlank { el.attr("aria-label").trim().removePrefix("#").replace(LEADING_RANK_REGEX, "") }
            if (title.isBlank()) return@mapNotNull null

            val poster = el.attr("data-poster").trim()
                .ifBlank { el.selectFirst("img.bg")?.let { it.absUrl("src").ifBlank { it.attr("data-src") } }.orEmpty() }
            val dp = href.toHttpUrlOrNull()?.queryParameter("dp").orEmpty()

            SAnime.create().apply {
                this.title = title
                if (id.isNotBlank() && dp.isNotBlank()) {
                    url = buildTitlePath(id, dp)
                } else {
                    setUrlWithoutDomain(href)
                }
                thumbnail_url = poster.ifBlank { null }
                status = SAnime.UNKNOWN
            }
        }
    }

    private fun parseCategoryResponse(response: Response): AnimesPage {
        val data = response.parseAs<CategoryResponseDto>()
        val items = data.cards.mapNotNull { card ->
            if (card.id.isBlank() || card.title.isBlank()) return@mapNotNull null
            SAnime.create().apply {
                title = card.title
                url = buildTitlePath(card.id, card.dp.orEmpty())
                thumbnail_url = card.poster?.takeIf { it.isNotBlank() }
                    ?: card.backdrop?.takeIf { it.isNotBlank() }
                description = card.overview?.takeIf { it.isNotBlank() }
                genre = card.genres.takeIf { it.isNotEmpty() }?.joinToString(", ")
                status = SAnime.UNKNOWN
            }
        }
        return AnimesPage(items, hasNextPage = data.hasMore && items.isNotEmpty())
    }

    private fun buildTitlePath(id: String, dp: String): String = if (dp.isNotBlank()) {
        "/title/$id".toHttpUrlOrNull()
            ?.newBuilder()
            ?.addQueryParameter("dp", dp)
            ?.build()
            ?.let { url ->
                buildString {
                    append(url.encodedPath)
                    url.encodedQuery?.let { append("?").append(it) }
                }
            }
            ?: "/title/$id?dp=$dp"
    } else {
        "/title/$id"
    }

    // =========================== Anime Details ============================

    override fun animeDetailsParse(response: Response): SAnime {
        val document = response.asJsoup()
        val anime = SAnime.create()

        anime.title = document.selectFirst("h1")?.text()?.trim().orEmpty()
        val bgImg = document.selectFirst(".tp-hero img.bg")?.absUrl("src")?.takeIf { it.isNotBlank() }
        if (bgImg != null) {
            anime.thumbnail_url = bgImg
        }

        val metaText = document.select(".tp-meta span")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
            .joinToString(" · ")

        val overview = document.selectFirst(".tp-desc")?.text()?.trim().orEmpty()

        var audioText = ""
        var directorText = ""
        var castText = ""
        var genresText = ""

        document.select(".tp-tag").forEach { tagEl ->
            val labelEl = tagEl.selectFirst("span")?.text().orEmpty()
            val label = labelEl.trim().lowercase(Locale.ROOT)
            val value = tagEl.text().removePrefix(labelEl).trim()
                .removeSuffix(", more")
                .trim()
            if (value.isBlank()) return@forEach
            when {
                label.startsWith("genre") -> genresText = value
                label.startsWith("audio") -> audioText = value
                label.startsWith("director") -> directorText = value
                label.startsWith("cast") -> if (value.length >= castText.length) castText = value
            }
        }

        anime.genre = genresText.ifBlank { null }
        anime.author = directorText.ifBlank { castText.ifBlank { null } }
        anime.status = SAnime.UNKNOWN
        anime.description = buildString {
            if (metaText.isNotBlank()) appendLine(metaText)
            if (overview.isNotBlank()) {
                if (isNotEmpty()) appendLine()
                appendLine(overview)
            }
            if (audioText.isNotBlank()) {
                if (isNotEmpty()) appendLine()
                appendLine("Audio: $audioText")
            }
            if (castText.isNotBlank() && directorText.isNotBlank()) {
                appendLine("Cast: $castText")
            }
        }.trim().ifBlank { null }

        return anime
    }

    // ============================== Episodes ==============================

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val response = client.newCall(animeDetailsRequest(anime)).awaitSuccess()
        val document = response.asJsoup()
        val pageUrl = response.request.url
        val subjectId = TITLE_ID_REGEX.find(pageUrl.encodedPath)?.groupValues?.get(1).orEmpty()
        val dp = pageUrl.queryParameter("dp").orEmpty()
        val title = document.selectFirst("h1")?.text()?.trim().orEmpty().ifBlank { anime.title }

        val seasonOptions = document.select("select.js-season option")
        if (seasonOptions.isNotEmpty() && subjectId.isNotBlank()) {
            val seasons = seasonOptions.mapNotNull { opt ->
                val se = opt.attr("value").toIntOrNull() ?: return@mapNotNull null
                val expectedCount = opt.attr("data-eps").toIntOrNull() ?: 0
                se to expectedCount
            }

            val episodes = seasons.parallelCatchingFlatMap { (se, expectedCount) ->
                val seasonUrl = "$baseUrl/x/season".toHttpUrl().newBuilder()
                    .addQueryParameter("id", subjectId)
                    .addQueryParameter("se", se.toString())
                    .build()
                val dto = apiClient.newCall(GET(seasonUrl, apiHeaders())).awaitSuccess()
                    .parseAs<SeasonResponseDto>()

                val dtoByEp = dto.episodes.associateBy { it.ep }
                val total = maxOf(expectedCount, dto.episodes.maxOfOrNull { it.ep } ?: 0)
                if (total <= 0) return@parallelCatchingFlatMap emptyList()
                val airDateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)

                (1..total).map { epNum ->
                    val epDto = dtoByEp[epNum]
                    val epTitle = epDto?.name?.takeIf { it.isNotBlank() } ?: "Episode $epNum"
                    SEpisode.create().apply {
                        name = "S${se.toString().padStart(2, '0')}E${epNum.toString().padStart(2, '0')} - $epTitle"
                        url = buildPlayPath(subjectId, dp, title, se, epNum)
                        episode_number = epNum.toFloat()
                        scanlator = "Season $se"
                        date_upload = airDateFormat.tryParse(epDto?.air)
                    }
                }
            }
            return episodes.sortedWith(
                compareByDescending<SEpisode> {
                    it.scanlator?.removePrefix("Season ")?.toIntOrNull() ?: 0
                }.thenByDescending { it.episode_number },
            )
        }

        // Single-season series (e.g., Naruto lists all episodes directly as a.ep links)
        val epLinks = document.select("a.ep[href*=\"/play/\"]")
        if (epLinks.isNotEmpty()) {
            val episodes = epLinks.mapNotNull { el ->
                val href = el.attr("href").trim()
                val playUrl = el.absUrl("href").toHttpUrlOrNull() ?: return@mapNotNull null
                val se = playUrl.queryParameter("se")?.toIntOrNull() ?: 1
                val epNum = playUrl.queryParameter("ep")?.toIntOrNull()
                    ?: el.selectFirst(".ep-n")?.text()?.trim()?.toIntOrNull()
                    ?: return@mapNotNull null
                val epTitle = el.selectFirst(".ep-t span")?.text()?.trim().orEmpty()
                    .ifBlank { "Episode $epNum" }

                SEpisode.create().apply {
                    name = "Ep. $epNum - $epTitle"
                    url = href
                    episode_number = epNum.toFloat()
                    scanlator = "Season $se"
                }
            }
            if (episodes.isNotEmpty()) return episodes.reversed()
        }

        // Movie fallback
        val moviePlayHref = document.selectFirst(".tp-btns a.btn-play[href*=\"/play/\"]")
            ?.attr("href")
            ?.takeIf { it.isNotBlank() }
            ?: buildPlayPath(subjectId, dp, title, null, null)

        return listOf(
            SEpisode.create().apply {
                name = "Movie"
                url = moviePlayHref
                episode_number = 1f
            },
        )
    }

    override fun episodeListParse(response: Response): List<SEpisode> = emptyList()

    private fun buildPlayPath(
        id: String,
        dp: String,
        title: String,
        se: Int?,
        ep: Int?,
    ): String {
        val url = "$baseUrl/play/$id".toHttpUrl().newBuilder().apply {
            if (dp.isNotBlank()) addQueryParameter("dp", dp)
            if (title.isNotBlank()) addQueryParameter("t", title)
            if (se != null && ep != null) {
                addQueryParameter("se", se.toString())
                addQueryParameter("ep", ep.toString())
            }
        }.build()
        return buildString {
            append(url.encodedPath)
            url.encodedQuery?.let { append("?").append(it) }
        }
    }

    // ============================== Video List ============================

    private enum class ProbeStatus {
        OK,
        RATE_LIMITED,
        DEAD,
        UNKNOWN,
    }

    private class WatchTarget(
        val tmdbId: String,
        val mediaType: String,
        val season: Int,
        val episode: Int,
        val subjectId: String,
        val dp: String,
        val title: String,
    )

    private class CandidateVideo(
        var video: Video,
        val serverName: String,
        val audioLabel: String,
        val qualityRank: Int,
        val needsProbe: Boolean,
        var probeStatus: ProbeStatus = ProbeStatus.UNKNOWN,
    )

    override suspend fun getVideoList(episode: SEpisode): List<Video> {
        val target = resolveWatchTarget(episode.url)
            ?: throw Exception("Could not resolve TMDB ID for this title.")
        val enabledServers = preferences.getStringSet(PREF_SERVERS_KEY, DEFAULT_SERVERS) ?: DEFAULT_SERVERS
        val verifyEnabled = preferences.getBoolean(PREF_VERIFY_STREAMS_KEY, true)
        val audioPref = preferences.getString(PREF_AUDIO_KEY, "all") ?: "all"
        val qualityPref = preferences.getString(PREF_QUALITY_KEY, "auto") ?: "auto"

        val baseDownloadInfo = withTimeoutOrNull(4_500L) {
            runCatching {
                fetchDownloadInfo(target.subjectId, target.dp, target)
            }.getOrNull()
        }

        val subtitleTracks = baseDownloadInfo?.captions.orEmpty().mapNotNull { cap ->
            val subUrl = cap.raw.takeIf { it.startsWith("http") }
                ?: cap.url.takeIf { it.isNotBlank() }?.let {
                    if (it.startsWith("http")) it else "$baseUrl$it"
                }
                ?: return@mapNotNull null
            val label = cap.name.ifBlank { cap.lang.uppercase(Locale.ROOT) }
            Track(subUrl, label)
        }

        val candidates = coroutineScope {
            val smartDeferred = async {
                if (SERVER_SMART in enabledServers) {
                    runCatching { extractSmartCatalog(target, subtitleTracks, verifyEnabled) }.getOrDefault(emptyList())
                } else {
                    emptyList()
                }
            }
            val dlDeferred = async {
                if (SERVER_DL_LINKS in enabledServers) {
                    runCatching { extractDlLinks(target, subtitleTracks) }.getOrDefault(emptyList())
                } else {
                    emptyList()
                }
            }
            val playApiDeferred = async {
                if (SERVER_PLAYAPI in enabledServers) {
                    runCatching { extractPlayApi(target, subtitleTracks) }.getOrDefault(emptyList())
                } else {
                    emptyList()
                }
            }
            val aoneroomDeferred = async {
                if (SERVER_AONEROOM in enabledServers) {
                    runCatching { extractAoneroom(target, baseDownloadInfo, subtitleTracks, audioPref, verifyEnabled) }.getOrDefault(emptyList())
                } else {
                    emptyList()
                }
            }

            smartDeferred.await() + dlDeferred.await() + playApiDeferred.await() + aoneroomDeferred.await()
        }

        val deduped = candidates.distinctBy { it.video.videoUrl }
        if (deduped.isEmpty()) {
            throw Exception("No playable stream found for this title right now. Try again later or choose another title.")
        }

        var rateLimitedCount = 0
        val finalCandidates = if (verifyEnabled) {
            deduped.parallelCatchingMapNotNull { cand ->
                val status = when {
                    cand.probeStatus != ProbeStatus.UNKNOWN -> cand.probeStatus
                    !cand.needsProbe -> ProbeStatus.OK
                    else -> probeAndFixHeaders(cand)
                }
                cand.probeStatus = status
                when (status) {
                    ProbeStatus.OK -> cand
                    ProbeStatus.RATE_LIMITED -> {
                        rateLimitedCount++
                        null
                    }
                    ProbeStatus.DEAD -> null
                    ProbeStatus.UNKNOWN -> null
                }
            }
        } else {
            deduped
        }

        if (finalCandidates.isEmpty()) {
            val msg = if (rateLimitedCount > 0) {
                "NetMirror's video CDN returned HTTP 429 (Too Many Requests) and no backup server had this title ready. Please try again later."
            } else {
                "No working video links were reachable for this title right now. Please try another title or disable 'Verify stream reachability' in extension settings."
            }
            throw Exception(msg)
        }

        return sortCandidates(finalCandidates, audioPref, qualityPref).map { it.video }
    }

    override fun videoListParse(response: Response): List<Video> = emptyList()

    private suspend fun resolveWatchTarget(episodeUrl: String): WatchTarget? {
        watchTargetCache[episodeUrl]?.let { return it }

        val fullUrl = if (episodeUrl.startsWith("http")) episodeUrl else "$baseUrl$episodeUrl"
        val epHttpUrl = fullUrl.toHttpUrlOrNull() ?: return null

        val subjectId = PLAY_ID_REGEX.find(epHttpUrl.encodedPath)?.groupValues?.get(1).orEmpty()
        val dp = epHttpUrl.queryParameter("dp").orEmpty()
        val title = epHttpUrl.queryParameter("t").orEmpty()
        val epSe = epHttpUrl.queryParameter("se")?.toIntOrNull() ?: 0
        val epEp = epHttpUrl.queryParameter("ep")?.toIntOrNull() ?: 0

        val location = withContext(Dispatchers.IO) {
            runCatching {
                noRedirectClient.newCall(GET(epHttpUrl, headers)).execute().use { resp ->
                    resp.header("Location").orEmpty()
                }
            }.getOrDefault("")
        }

        if (location.isBlank()) return null
        val watchUrl = epHttpUrl.resolve(location) ?: return null
        val tmdbId = WATCH_TMDB_REGEX.find(watchUrl.encodedPath)?.groupValues?.get(1) ?: return null
        val mediaType = watchUrl.queryParameter("type")?.lowercase(Locale.ROOT)
            ?.takeIf { it == "tv" || it == "movie" }
            ?: if (epSe > 0 && epEp > 0) "tv" else "movie"
        val se = watchUrl.queryParameter("se")?.toIntOrNull() ?: epSe
        val ep = watchUrl.queryParameter("ep")?.toIntOrNull() ?: epEp

        return WatchTarget(
            tmdbId = tmdbId,
            mediaType = mediaType,
            season = se,
            episode = ep,
            subjectId = subjectId,
            dp = dp,
            title = title,
        ).also { watchTargetCache[episodeUrl] = it }
    }

    // ==================== Provider 1: Smart Catalog (Server 0) ====================

    private suspend fun extractSmartCatalog(
        target: WatchTarget,
        subtitles: List<Track>,
        verifyEnabled: Boolean,
    ): List<CandidateVideo> {
        val url = "$baseUrl/smart/api/v1/catalog".toHttpUrl().newBuilder()
            .addQueryParameter("tmdb", target.tmdbId)
            .addQueryParameter("type", target.mediaType)
            .apply {
                if (target.mediaType == "tv") {
                    addQueryParameter("season", target.season.toString())
                    addQueryParameter("episode", target.episode.toString())
                }
            }
            .build()

        val catalog = withTimeoutOrNull(6_000L) {
            apiClient.newCall(GET(url, apiHeaders())).awaitSuccess().parseAs<SmartCatalogDto>()
        } ?: return emptyList()

        if (!catalog.ok || catalog.catalogId.isBlank()) return emptyList()

        val videoHeaders = headersBuilder()
            .set("Referer", "$baseUrl/")
            .build()

        val activeChannels = catalog.channels.filter {
            (it.status.equals("online", ignoreCase = true) || it.status.isBlank()) && it.streams.isNotEmpty()
        }

        // Probe one stream per channel first so a rate-limited channel (e.g. Channel A returning 429) is skipped immediately.
        return activeChannels.parallelCatchingFlatMap { channel ->
            val firstStream = channel.streams.first()
            val firstCand = grantSmartStream(catalog.catalogId, channel, firstStream, videoHeaders, subtitles)
                ?: return@parallelCatchingFlatMap emptyList()

            if (verifyEnabled) {
                val status = probeStream(firstCand.video)
                firstCand.probeStatus = status
                if (status == ProbeStatus.RATE_LIMITED || status == ProbeStatus.DEAD) {
                    return@parallelCatchingFlatMap emptyList()
                }
            }

            val rest = channel.streams.drop(1).take(6).parallelCatchingMapNotNull { stream ->
                grantSmartStream(catalog.catalogId, channel, stream, videoHeaders, subtitles)
            }
            listOf(firstCand) + rest
        }
    }

    private suspend fun grantSmartStream(
        catalogId: String,
        channel: SmartChannelDto,
        stream: SmartStreamDto,
        videoHeaders: Headers,
        subtitles: List<Track>,
    ): CandidateVideo? {
        val reqBody = SmartGrantRequestDto(
            catalogId = catalogId,
            channelId = channel.id,
            streamId = stream.id,
        ).toJsonRequestBody()

        val grant = withTimeoutOrNull(5_000L) {
            apiClient.newCall(POST("$baseUrl/smart/api/v1/grant", apiHeaders(), reqBody))
                .awaitSuccess().parseAs<SmartGrantResponseDto>()
        } ?: return null

        val playUrl = grant.playUrl?.takeIf { it.isNotBlank() }?.let {
            if (it.startsWith("http")) it else "$baseUrl$it"
        } ?: return null

        val qualityLabel = stream.quality.ifBlank {
            if (stream.height > 100) "${stream.height}p" else "Auto"
        }
        val langLabel = stream.language.ifBlank { "Original" }
        val ext = stream.container?.uppercase(Locale.ROOT)?.let { " [$it]" } ?: ""
        val label = "$qualityLabel · Smart (${channel.label} · $langLabel)$ext"

        return CandidateVideo(
            video = Video(
                url = playUrl,
                quality = label,
                videoUrl = playUrl,
                headers = videoHeaders,
                subtitleTracks = subtitles,
            ),
            serverName = SERVER_SMART,
            audioLabel = langLabel,
            qualityRank = parseQualityRank(qualityLabel, stream.height),
            needsProbe = true,
        )
    }

    // ==================== Provider 2: DL Links (Direct MKV/MP4) ====================

    private suspend fun extractDlLinks(
        target: WatchTarget,
        subtitles: List<Track>,
    ): List<CandidateVideo> {
        val baseDlUrl = "$baseUrl/api/dl-links".toHttpUrl().newBuilder()
            .addQueryParameter("type", target.mediaType)
            .addQueryParameter("id", target.tmdbId)
            .apply {
                if (target.mediaType == "tv") {
                    addQueryParameter("se", target.season.toString())
                    addQueryParameter("ep", target.episode.toString())
                }
            }

        var resp = withTimeoutOrNull(6_000L) {
            apiClient.newCall(GET(baseDlUrl.build(), apiHeaders())).awaitSuccess().parseAs<DlLinksResponseDto>()
        } ?: return emptyList()

        if (!resp.ok && resp.links.isEmpty()) {
            delay(500L)
            resp = withTimeoutOrNull(6_000L) {
                val freshUrl = baseDlUrl.addQueryParameter("fresh", "1").build()
                apiClient.newCall(GET(freshUrl, apiHeaders())).awaitSuccess().parseAs<DlLinksResponseDto>()
            } ?: return emptyList()
        }

        if (!resp.ok || resp.links.isEmpty()) return emptyList()

        val prioritizedLinks = resp.links
            .sortedBy { if (it.src.equals("Beacon", ignoreCase = true)) 1 else 0 }
            .take(8)

        return prioritizedLinks.parallelCatchingMapNotNull { link ->
            val key = link.k.trim()
            if (key.isBlank()) return@parallelCatchingMapNotNull null

            val directUrl = if (key.startsWith("dc.")) {
                decodeUrlSafeBase64(key.removePrefix("dc."))
            } else {
                val goUrl = "$baseUrl/api/dl-links".toHttpUrl().newBuilder()
                    .addQueryParameter("go", key)
                    .build()
                val go = withTimeoutOrNull(5_000L) {
                    apiClient.newCall(GET(goUrl, apiHeaders())).awaitSuccess().parseAs<DlGoResponseDto>()
                } ?: return@parallelCatchingMapNotNull null
                go.url?.takeIf { it.startsWith("http") }
                    ?: go.direct?.takeIf { it.startsWith("http") }
            } ?: return@parallelCatchingMapNotNull null

            val qText = link.q.ifBlank { "Auto" }
            val srcText = link.src.ifBlank { "Direct" }
            val langText = link.lang.ifBlank { "Multi" }
            val sizeText = link.size.takeIf { it.isNotBlank() }?.let { " [$it]" } ?: ""
            val label = "$qText · $srcText ($langText)$sizeText"

            CandidateVideo(
                video = Video(
                    url = directUrl,
                    quality = label,
                    videoUrl = directUrl,
                    headers = Headers.Builder()
                        .add("Accept", "*/*")
                        .build(),
                    subtitleTracks = subtitles,
                ),
                serverName = SERVER_DL_LINKS,
                audioLabel = langText,
                qualityRank = parseQualityRank(qText, 0),
                needsProbe = true,
            )
        }
    }

    // ==================== Provider 3: PlayAPI (HLS / Direct) ====================

    private suspend fun extractPlayApi(
        target: WatchTarget,
        subtitles: List<Track>,
    ): List<CandidateVideo> {
        val path = if (target.mediaType == "tv") {
            "https://playapi.cyou/api/streams/series/${target.tmdbId}"
        } else {
            "https://playapi.cyou/api/streams/movie/${target.tmdbId}"
        }
        val url = path.toHttpUrl().newBuilder().apply {
            if (target.mediaType == "tv") {
                addQueryParameter("season", target.season.toString())
                addQueryParameter("episode", target.episode.toString())
            }
        }.build()

        val playHeaders = headersBuilder()
            .set("Referer", "https://playapi.cyou/")
            .set("Accept", "application/json, */*")
            .build()

        // Tight timeout: PlayAPI's upstream sometimes waits 8s+ on slow providers
        val data = withTimeoutOrNull(5_500L) {
            playApiClient.newCall(GET(url, playHeaders)).awaitSuccess().parseAs<PlayApiResponseDto>()
        } ?: return emptyList()

        if (!data.success || data.streams.isEmpty()) return emptyList()

        return data.streams.parallelCatchingFlatMap { stream ->
            val streamUrl = stream.url.trim()
            if (!streamUrl.startsWith("http")) return@parallelCatchingFlatMap emptyList()

            val host = streamUrl.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT).orEmpty()
            val stripReferer = host.contains("hitv.") || host.contains("akm-cdn-play") || host.contains("cdnvideo")

            val customHeadersBuilder = Headers.Builder().add("Accept", "*/*")
            stream.headers?.forEach { (k, v) ->
                if (stripReferer && (k.equals("Referer", true) || k.equals("Origin", true))) {
                    return@forEach
                }
                customHeadersBuilder.set(k, v)
            }
            val streamHeaders = customHeadersBuilder.build()
            val referer = if (stripReferer) "" else stream.headers?.get("Referer").orEmpty()
            val providerName = stream.name.ifBlank { stream.provider.orEmpty() }.ifBlank { "PlayAPI" }

            val extraSubs = stream.subtitles.mapNotNull { sub ->
                if (!sub.url.startsWith("http")) return@mapNotNull null
                Track(sub.url, sub.lang.ifBlank { "Subtitle" })
            }
            val mergedSubs = (subtitles + extraSubs).distinctBy { it.url }

            if (streamUrl.contains(".m3u8", ignoreCase = true)) {
                val hlsVideos = runCatching {
                    playlistUtils.extractFromHls(
                        playlistUrl = streamUrl,
                        referer = referer,
                        masterHeaders = streamHeaders,
                        videoHeaders = streamHeaders,
                        videoNameGen = { q -> "$q · PlayAPI ($providerName)" },
                        subtitleList = mergedSubs,
                    )
                }.getOrDefault(emptyList())

                if (hlsVideos.isNotEmpty()) {
                    hlsVideos.map { v ->
                        CandidateVideo(
                            video = v,
                            serverName = SERVER_PLAYAPI,
                            audioLabel = "Auto",
                            qualityRank = parseQualityRank(v.videoTitle, 0),
                            needsProbe = false,
                            probeStatus = ProbeStatus.OK,
                        )
                    }
                } else {
                    // Retry without Referer/Origin in case the CDN rejects the upstream referer with 403
                    val bareHeaders = Headers.Builder().add("Accept", "*/*").build()
                    val bareVideos = if (streamHeaders.get("Referer") != null || streamHeaders.get("Origin") != null) {
                        runCatching {
                            playlistUtils.extractFromHls(
                                playlistUrl = streamUrl,
                                referer = "",
                                masterHeaders = bareHeaders,
                                videoHeaders = bareHeaders,
                                videoNameGen = { q -> "$q · PlayAPI ($providerName)" },
                                subtitleList = mergedSubs,
                            )
                        }.getOrDefault(emptyList())
                    } else {
                        emptyList()
                    }
                    if (bareVideos.isNotEmpty()) {
                        bareVideos.map { v ->
                            CandidateVideo(
                                video = v,
                                serverName = SERVER_PLAYAPI,
                                audioLabel = "Auto",
                                qualityRank = parseQualityRank(v.videoTitle, 0),
                                needsProbe = false,
                                probeStatus = ProbeStatus.OK,
                            )
                        }
                    } else {
                        listOf(
                            CandidateVideo(
                                video = Video(
                                    url = streamUrl,
                                    quality = "Auto · PlayAPI ($providerName) [HLS]",
                                    videoUrl = streamUrl,
                                    headers = bareHeaders,
                                    subtitleTracks = mergedSubs,
                                ),
                                serverName = SERVER_PLAYAPI,
                                audioLabel = "Auto",
                                qualityRank = 720,
                                needsProbe = true,
                            ),
                        )
                    }
                }
            } else {
                val qLabel = stream.quality?.takeIf { it.isNotBlank() }?.let {
                    if (it.endsWith("p", ignoreCase = true)) it else "${it}p"
                } ?: "Auto"
                listOf(
                    CandidateVideo(
                        video = Video(
                            url = streamUrl,
                            quality = "$qLabel · PlayAPI ($providerName)",
                            videoUrl = streamUrl,
                            headers = streamHeaders,
                            subtitleTracks = mergedSubs,
                        ),
                        serverName = SERVER_PLAYAPI,
                        audioLabel = "Auto",
                        qualityRank = parseQualityRank(qLabel, 0),
                        needsProbe = true,
                    ),
                )
            }
        }
    }

    // ==================== Provider 4: Aoneroom / MovieBox ====================

    private suspend fun fetchDownloadInfo(
        subjectId: String,
        dp: String,
        target: WatchTarget,
    ): DownloadInfoDto? {
        if (subjectId.isBlank() || dp.isBlank()) return null
        val isTv = target.mediaType == "tv"
        val url = "$baseUrl/api/download-info".toHttpUrl().newBuilder()
            .addQueryParameter("subjectId", subjectId)
            .addQueryParameter("dp", dp)
            .addQueryParameter("se", if (isTv) target.season.toString() else "0")
            .addQueryParameter("ep", if (isTv) target.episode.toString() else "0")
            .addQueryParameter("type", if (isTv) "2" else "1")
            .build()

        return apiClient.newCall(GET(url, apiHeaders())).awaitSuccess().parseAs<DownloadInfoDto>()
    }

    private suspend fun extractAoneroom(
        target: WatchTarget,
        baseInfo: DownloadInfoDto?,
        subtitles: List<Track>,
        audioPref: String,
        verifyEnabled: Boolean,
    ): List<CandidateVideo> {
        val baseQuals = baseInfo?.qualities.orEmpty()
        if (baseQuals.isEmpty()) return emptyList()

        val videoHeaders = headersBuilder().set("Referer", "$baseUrl/").build()
        val firstMp4 = baseQuals.first().let { it.raw.ifBlank { it.url } }
        if (verifyEnabled && firstMp4.startsWith("http")) {
            val probe = probeStream(Video(firstMp4, "check", firstMp4, headers = videoHeaders))
            // If bcdnw/hakunaymatata is rate-limiting with HTTP 429, skip all extra dub requests immediately.
            if (probe == ProbeStatus.RATE_LIMITED || probe == ProbeStatus.DEAD) {
                return emptyList()
            }
        }

        val result = mutableListOf<CandidateVideo>()
        baseQuals.forEach { q ->
            val mp4 = q.raw.ifBlank { q.url }
            if (!mp4.startsWith("http")) return@forEach
            val resLabel = if (q.res > 0) "${q.res}p" else "Auto"
            val sizeText = formatBytes(q.size)
            result += CandidateVideo(
                video = Video(
                    url = mp4,
                    quality = "$resLabel · NetMirror Direct (Original)$sizeText",
                    videoUrl = mp4,
                    headers = videoHeaders,
                    subtitleTracks = subtitles,
                ),
                serverName = SERVER_AONEROOM,
                audioLabel = "Original",
                qualityRank = q.res,
                needsProbe = false,
                probeStatus = if (verifyEnabled) ProbeStatus.OK else ProbeStatus.UNKNOWN,
            )
        }

        if (target.title.isNotBlank()) {
            val resolveUrl = "$baseUrl/api/aoneroom/resolve".toHttpUrl().newBuilder()
                .addQueryParameter("type", target.mediaType)
                .addQueryParameter("title", target.title)
                .build()
            val resolved = withTimeoutOrNull(4_000L) {
                runCatching {
                    apiClient.newCall(GET(resolveUrl, apiHeaders())).awaitSuccess().parseAs<AoneroomResolveDto>()
                }.getOrNull()
            }

            val preferredCodes = listOf("hi", "en", "ja", "ta", "te", "bn", "ml", "kn")
            val extraDubs = resolved?.dubs.orEmpty()
                .filter { it.subjectId != target.subjectId && it.detailPath.isNotBlank() }
                .sortedWith(
                    compareByDescending<AoneroomDubDto> { dub ->
                        audioPref != "all" && (
                            dub.lanName.contains(audioPref, ignoreCase = true) ||
                                dub.lanCode.equals(audioPref, ignoreCase = true)
                            )
                    }.thenBy { dub ->
                        val idx = preferredCodes.indexOf(dub.lanCode.lowercase(Locale.ROOT))
                        if (idx >= 0) idx else preferredCodes.size
                    },
                )
                .take(4)

            val dubCandidates = extraDubs.parallelCatchingFlatMap { dub ->
                val info = fetchDownloadInfo(dub.subjectId, dub.detailPath, target)
                    ?: return@parallelCatchingFlatMap emptyList()
                val dubName = dub.lanName.ifBlank { dub.lanCode.uppercase(Locale.ROOT) }
                info.qualities.mapNotNull { q ->
                    val mp4 = q.raw.ifBlank { q.url }
                    if (!mp4.startsWith("http")) return@mapNotNull null
                    val resLabel = if (q.res > 0) "${q.res}p" else "Auto"
                    val sizeText = formatBytes(q.size)
                    CandidateVideo(
                        video = Video(
                            url = mp4,
                            quality = "$resLabel · NetMirror Direct ($dubName)$sizeText",
                            videoUrl = mp4,
                            headers = videoHeaders,
                            subtitleTracks = subtitles,
                        ),
                        serverName = SERVER_AONEROOM,
                        audioLabel = dubName,
                        qualityRank = q.res,
                        needsProbe = true,
                    )
                }
            }
            result += dubCandidates
        }

        return result
    }

    // ============================== Helpers ===============================

    private fun probeAndFixHeaders(cand: CandidateVideo): ProbeStatus {
        val initial = probeStream(cand.video)
        if (initial != ProbeStatus.DEAD) return initial

        val oldHeaders = cand.video.headers ?: return initial
        if (oldHeaders.get("Referer") == null && oldHeaders.get("Origin") == null) {
            return initial
        }

        // Some CDNs (e.g. hitv/loklok) reject any Referer/Origin header with HTTP 403.
        val stripped = oldHeaders.newBuilder()
            .removeAll("Referer")
            .removeAll("Origin")
            .build()
        val retryVideo = Video(
            url = cand.video.videoUrl,
            quality = cand.video.videoTitle,
            videoUrl = cand.video.videoUrl,
            headers = stripped,
            subtitleTracks = cand.video.subtitleTracks,
            audioTracks = cand.video.audioTracks,
        )
        val retryStatus = probeStream(retryVideo)
        if (retryStatus == ProbeStatus.OK) {
            cand.video = retryVideo
        }
        return retryStatus
    }

    private fun probeStream(video: Video): ProbeStatus = runCatching {
        val reqHeaders = (video.headers?.newBuilder() ?: Headers.Builder())
            .set("Range", "bytes=0-0")
            .build()
        val req = Request.Builder()
            .url(video.videoUrl)
            .headers(reqHeaders)
            .get()
            .build()

        probeClient.newCall(req).execute().use { resp ->
            when {
                resp.code == 429 -> ProbeStatus.RATE_LIMITED
                resp.code == 401 || resp.code == 403 || resp.code == 404 || resp.code == 410 -> ProbeStatus.DEAD
                !resp.isSuccessful && resp.code != 206 -> ProbeStatus.DEAD
                else -> {
                    val ct = resp.header("Content-Type").orEmpty().lowercase(Locale.ROOT)
                    if (ct.contains("text/html") || ct.contains("application/xml") || ct.contains("application/json")) {
                        ProbeStatus.DEAD
                    } else {
                        ProbeStatus.OK
                    }
                }
            }
        }
    }.getOrDefault(ProbeStatus.UNKNOWN)

    private fun sortCandidates(
        list: List<CandidateVideo>,
        audioPref: String,
        qualityPref: String,
    ): List<CandidateVideo> {
        val targetQ = qualityPref.toIntOrNull()
        return list.sortedWith(
            compareByDescending<CandidateVideo> { it.probeStatus == ProbeStatus.OK }
                .thenByDescending { cand ->
                    audioPref != "all" && cand.audioLabel.contains(audioPref, ignoreCase = true)
                }
                .thenByDescending { cand ->
                    if (targetQ != null) cand.qualityRank == targetQ else false
                }
                .thenByDescending { it.qualityRank }
                .thenBy { cand ->
                    when (cand.serverName) {
                        SERVER_DL_LINKS -> 0
                        SERVER_SMART -> 1
                        SERVER_PLAYAPI -> 2
                        else -> 3
                    }
                },
        )
    }

    private fun parseQualityRank(label: String, heightHint: Int): Int {
        if (heightHint >= 100) return heightHint
        val lower = label.lowercase(Locale.ROOT)
        if ("4k" in lower || "2160" in lower) return 2160
        if ("1440" in lower) return 1440
        if ("1080" in lower) return 1080
        if ("720" in lower) return 720
        if ("540" in lower) return 540
        if ("480" in lower) return 480
        if ("360" in lower) return 360
        return QUALITY_NUM_REGEX.find(lower)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }

    private fun decodeUrlSafeBase64(value: String): String? = runCatching {
        val bytes = Base64.decode(value, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        String(bytes, Charsets.UTF_8).takeIf { it.startsWith("http") }
    }.getOrNull()

    private fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return ""
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024.0) {
            " [${String.format(Locale.US, "%.1f GB", mb / 1024.0)}]"
        } else {
            " [${mb.toInt()} MB]"
        }
    }

    // ============================== Preferences ===========================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addEditTextPreference(
            key = PREF_BASE_URL_KEY,
            title = "Base URL / Domain",
            summary = "Default: $DEFAULT_BASE_URL. Update if NetMirror moves domains.",
            getSummary = { "Default: $DEFAULT_BASE_URL. Current: $it" },
            default = DEFAULT_BASE_URL,
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            restartRequired = true,
        )

        screen.addListPreference(
            key = PREF_DEFAULT_CATEGORY_KEY,
            title = "Default Home Category",
            entries = NetMirrorFilters.DEFAULT_CATEGORY_ENTRIES,
            entryValues = NetMirrorFilters.DEFAULT_CATEGORY_VALUES,
            default = DEFAULT_CATEGORY,
            summary = "%s",
        )

        screen.addListPreference(
            key = PREF_AUDIO_KEY,
            title = "Preferred Audio Language",
            entries = listOf("All", "Original", "Hindi", "English", "Japanese", "Tamil", "Telugu", "Bengali", "Malayalam", "Kannada"),
            entryValues = listOf("all", "original", "hindi", "english", "japanese", "tamil", "telugu", "bengali", "malayalam", "kannada"),
            default = "all",
            summary = "%s",
        )

        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred Quality",
            entries = listOf("Auto (Highest)", "4K (2160p)", "1080p", "720p", "540p", "480p", "360p"),
            entryValues = listOf("auto", "2160", "1080", "720", "540", "480", "360"),
            default = "auto",
            summary = "%s",
        )

        screen.addSetPreference(
            key = PREF_SERVERS_KEY,
            title = "Enabled Video Servers",
            entries = ALL_SERVER_ENTRIES,
            entryValues = ALL_SERVER_VALUES,
            default = DEFAULT_SERVERS,
            summary = "Select which NetMirror backends to query",
        )

        screen.addSwitchPreference(
            key = PREF_VERIFY_STREAMS_KEY,
            title = "Verify stream reachability",
            summary = "Automatically filters out dead or HTTP 429 rate-limited links",
            default = true,
        )
    }

    companion object {
        private const val PREF_BASE_URL_KEY = "override_base_url"
        private const val DEFAULT_BASE_URL = "https://netmirror.ltd"

        private const val PREF_DEFAULT_CATEGORY_KEY = "default_category"
        private const val PREF_HOME_MIGRATED_KEY = "migrated_home_feed_v2"
        private const val HOME_SLUG = "home"
        private const val DEFAULT_CATEGORY = HOME_SLUG

        private const val PREF_AUDIO_KEY = "preferred_audio"
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_SERVERS_KEY = "enabled_servers"
        private const val PREF_VERIFY_STREAMS_KEY = "verify_streams"

        private const val SERVER_SMART = "smart"
        private const val SERVER_DL_LINKS = "dl_links"
        private const val SERVER_PLAYAPI = "playapi"
        private const val SERVER_AONEROOM = "aoneroom"

        private val MIXED_CATEGORIES = listOf(
            "hindi-movies",
            "hindi-web-series",
            "south-indian-movies-in-hindi",
            "hollywood-movies-in-hindi",
            "korean-dramas",
            "english-tv-shows",
            "anime",
        )

        private val ALL_SERVER_ENTRIES = listOf(
            "DL Links (Direct MKV / 4K)",
            "Smart Catalog (Direct MP4/MKV)",
            "PlayAPI (HLS)",
            "Aoneroom / MovieBox (Direct MP4 + Dubs)",
        )
        private val ALL_SERVER_VALUES = listOf(
            SERVER_DL_LINKS,
            SERVER_SMART,
            SERVER_PLAYAPI,
            SERVER_AONEROOM,
        )
        private val DEFAULT_SERVERS = ALL_SERVER_VALUES.toSet()

        private val TITLE_ID_REGEX = Regex("""/title/(\d+)""")
        private val PLAY_ID_REGEX = Regex("""/play/(\d+)""")
        private val WATCH_TMDB_REGEX = Regex("""/watch-tmdb/(\d+)""")
        private val QUALITY_NUM_REGEX = Regex("""(\d{3,4})p""")
        private val LEADING_RANK_REGEX = Regex("""^\d+\s+""")
    }
}
