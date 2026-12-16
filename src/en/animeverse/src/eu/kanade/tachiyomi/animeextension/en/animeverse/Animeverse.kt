package eu.kanade.tachiyomi.animeextension.en.animeverse

import android.app.Application
import android.content.SharedPreferences
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.utils.AnimeHttpLegacySource
import keiyoushi.utils.bodyString
import keiyoushi.utils.jsonInstance
import keiyoushi.utils.parseAs
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

class Animeverse :
    AnimeHttpLegacySource(),
    ConfigurableAnimeSource {

    override val name = "Animeverse"
    override val baseUrl = "https://animeverse-web.github.io"
    override val lang = "en"
    override val supportsLatest = true

    override val client: OkHttpClient = network.client.newBuilder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val convertClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    private val preferences: SharedPreferences by lazy {
        Injekt.get<Application>().getSharedPreferences("source_$id", 0x0000)
    }

    override fun headersBuilder() = super.headersBuilder()
        .set("User-Agent", USER_AGENT)
        .set("Referer", "$baseUrl/")

    private data class CatalogRecord(
        val title: String,
        val slug: String,
        val entry: AnimeEntryDto,
        val posterUrl: String,
        val numericRating: Double,
        val ratingLabel: String?,
        val timestamp: Long,
    )

    private data class PlayerConfig(
        val newBaseUrl: String,
        val server1BaseUrl: String,
    )

    private val catalogMutex = Mutex()
    private var cachedCatalog: List<CatalogRecord>? = null
    private var catalogCachedAt: Long = 0L

    private val configMutex = Mutex()
    private var cachedPlayerConfig: PlayerConfig? = null
    private var configCachedAt: Long = 0L

    // ─── Popular / Latest / Search ────────────────────────────────────────────

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val records = getCatalogRecords()
            .sortedWith(
                compareByDescending<CatalogRecord> {
                    it.entry.category.equals("popular", ignoreCase = true) ||
                        it.entry.category.equals("trending", ignoreCase = true)
                }.thenByDescending { it.numericRating }
                    .thenByDescending { it.timestamp },
            )
        return paginateCatalog(records, page)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val records = getCatalogRecords()
            .sortedByDescending { it.timestamp }
        return paginateCatalog(records, page)
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val filterList = if (filters.isEmpty()) getFilterList() else filters
        val catFilter = filterList.filterIsInstance<CategoryFilter>().firstOrNull()?.selectedKey().orEmpty()
        val langFilter = filterList.filterIsInstance<LanguageFilter>().firstOrNull()?.selectedKey().orEmpty()
        val trimmedQuery = query.trim()

        val filtered = getCatalogRecords()
            .filter { record ->
                val matchesQuery = trimmedQuery.isBlank() ||
                    record.title.contains(trimmedQuery, ignoreCase = true) ||
                    record.slug.contains(trimmedQuery.lowercase().replace(' ', '-'))

                val matchesCategory = when (catFilter) {
                    "" -> true
                    "movie" -> record.entry.category.equals("movie", ignoreCase = true) ||
                        record.entry.category.equals("movies", ignoreCase = true)
                    else -> record.entry.category.equals(catFilter, ignoreCase = true)
                }

                val matchesLanguage = langFilter.isBlank() ||
                    record.entry.language.equals(langFilter, ignoreCase = true)

                matchesQuery && matchesCategory && matchesLanguage
            }
            .sortedByDescending { it.timestamp }

        return paginateCatalog(filtered, page)
    }

    override fun popularAnimeRequest(page: Int): Request = throw UnsupportedOperationException()
    override fun popularAnimeParse(response: Response): AnimesPage = throw UnsupportedOperationException()
    override fun latestUpdatesRequest(page: Int): Request = throw UnsupportedOperationException()
    override fun latestUpdatesParse(response: Response): AnimesPage = throw UnsupportedOperationException()
    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request = throw UnsupportedOperationException()
    override fun searchAnimeParse(response: Response): AnimesPage = throw UnsupportedOperationException()

    private fun paginateCatalog(records: List<CatalogRecord>, page: Int): AnimesPage {
        val fromIndex = (page - 1) * PAGE_SIZE
        if (fromIndex >= records.size || page < 1) {
            return AnimesPage(emptyList(), false)
        }
        val toIndex = minOf(fromIndex + PAGE_SIZE, records.size)
        val animes = records.subList(fromIndex, toIndex).map { record ->
            SAnime.create().apply {
                url = "${record.slug}|${record.title}"
                title = record.title
                thumbnail_url = record.posterUrl
            }
        }
        return AnimesPage(animes, toIndex < records.size)
    }

    private suspend fun getCatalogRecords(): List<CatalogRecord> {
        val now = System.currentTimeMillis()
        cachedCatalog?.let { if (now - catalogCachedAt < CACHE_TTL_MS) return it }

        return catalogMutex.withLock {
            val innerNow = System.currentTimeMillis()
            cachedCatalog?.let { if (innerNow - catalogCachedAt < CACHE_TTL_MS) return@withLock it }

            val (allAnime, metaCache) = coroutineScope {
                val allDeferred = async {
                    fetchJsonOrNull<Map<String, AnimeEntryDto>>(firebaseUrl("all_anime")).orEmpty()
                }
                val metaDeferred = async {
                    fetchJsonOrNull<Map<String, MetaCacheEntryDto>>(firebaseUrl("meta_cache")).orEmpty()
                }
                allDeferred.await() to metaDeferred.await()
            }

            val built = allAnime.entries.map { (title, entry) ->
                val slug = slugify(title)
                val sharedMeta = metaCache[metaCacheKey(title)]
                val adminPoster = entry.image
                    ?.takeIf { it.isNotBlank() && "via.placeholder.com" !in it }
                val posterUrl = adminPoster
                    ?: sharedMeta?.p?.takeIf { it.isNotBlank() }
                    ?: "https://placehold.co/500x750/13131a/ff2e43?text=${URLEncoder.encode(title.take(20), "UTF-8")}"

                val rawRating = jsonScalarString(entry.rating) ?: jsonScalarString(sharedMeta?.r)
                val numRating = rawRating?.toDoubleOrNull() ?: 0.0

                CatalogRecord(
                    title = title,
                    slug = slug,
                    entry = entry,
                    posterUrl = posterUrl,
                    numericRating = numRating,
                    ratingLabel = rawRating?.takeIf { it != "N/A" && it != "—" },
                    timestamp = entry.timestamp ?: 0L,
                )
            }

            cachedCatalog = built
            catalogCachedAt = System.currentTimeMillis()
            built
        }
    }

    // ─── Anime details ────────────────────────────────────────────────────────

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val (slug, rawTitle) = parseAnimeKey(anime.url, anime.title)
        val record = getCatalogRecords().firstOrNull { it.slug == slug || it.title == rawTitle }
        val kitsuAttr = fetchKitsuMeta(rawTitle)

        return SAnime.create().apply {
            url = anime.url
            title = record?.title ?: rawTitle
            thumbnail_url = record?.posterUrl
                ?.takeIf { "placehold.co" !in it }
                ?: kitsuAttr?.posterImage?.let { it.large ?: it.original ?: it.medium }
                ?: anime.thumbnail_url
            status = when {
                record?.entry?.category.equals("completed", ignoreCase = true) -> SAnime.COMPLETED
                kitsuAttr?.status.equals("finished", ignoreCase = true) -> SAnime.COMPLETED
                kitsuAttr?.status.equals("current", ignoreCase = true) -> SAnime.ONGOING
                else -> SAnime.UNKNOWN
            }
            genre = buildList {
                record?.entry?.language?.takeIf { it.isNotBlank() }?.let { add(formatLanguage(it)) }
                record?.entry?.category?.takeIf { it.isNotBlank() }?.let { add(it.replaceFirstChar(Char::uppercase)) }
            }.joinToString(", ").ifBlank { null }
            description = buildString {
                val rating = record?.ratingLabel ?: kitsuAttr?.averageRating
                rating?.let { append("⭐ Rating: $it\n") }
                record?.entry?.language?.takeIf { it.isNotBlank() }?.let {
                    append("🗣 Audio: ${formatLanguage(it)}\n")
                }
                val synopsis = (kitsuAttr?.synopsis ?: kitsuAttr?.description)?.trim()
                if (!synopsis.isNullOrBlank()) {
                    append("\n").append(synopsis)
                }
            }.trim().ifBlank { null }
        }
    }

    override fun animeDetailsRequest(anime: SAnime): Request = throw UnsupportedOperationException()
    override fun animeDetailsParse(response: Response): SAnime = throw UnsupportedOperationException()

    // ─── Episode list ─────────────────────────────────────────────────────────

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val (slug, _) = parseAnimeKey(anime.url, anime.title)

        val (srv1Root, srv2Root) = coroutineScope {
            val s1 = async { fetchJsonOrNull<JsonObject>(firebaseUrl("anime_links", slug)) }
            val s2 = async { fetchJsonOrNull<JsonObject>(firebaseUrl("server2_links", slug)) }
            s1.await() to s2.await()
        }

        val seasonEpPairs = linkedMapOf<Int, MutableSet<Int>>()
        collectSeasonEpisodes(srv1Root, seasonEpPairs)
        collectSeasonEpisodes(srv2Root, seasonEpPairs)

        val multiSeason = seasonEpPairs.size > 1
        val episodes = mutableListOf<SEpisode>()

        seasonEpPairs.keys.sortedDescending().forEach { sNum ->
            val sKey = "S$sNum"
            val eps = seasonEpPairs[sNum].orEmpty().sortedDescending()
            eps.forEach { eNum ->
                val eKey = "E$eNum"
                episodes += SEpisode.create().apply {
                    name = if (multiSeason) "Season $sNum · Episode $eNum" else "Episode $eNum"
                    // Store routing tuple directly without URI path stripping
                    url = "$slug|$sKey|$eKey"
                    episode_number = eNum.toFloat()
                    scanlator = "Season $sNum"
                }
            }
        }

        return episodes
    }

    override fun episodeListRequest(anime: SAnime): Request = throw UnsupportedOperationException()
    override fun episodeListParse(response: Response): List<SEpisode> = throw UnsupportedOperationException()

    private fun collectSeasonEpisodes(root: JsonObject?, target: MutableMap<Int, MutableSet<Int>>) {
        if (root == null) return
        root.entries.forEach { (sKey, sVal) ->
            if (!sKey.startsWith("S") || sVal !is JsonObject) return@forEach
            val sNum = sKey.removePrefix("S").toIntOrNull() ?: return@forEach
            val epSet = target.getOrPut(sNum) { mutableSetOf() }
            sVal.entries.forEach { (eKey, eVal) ->
                if (eKey.startsWith("E") && eVal is JsonObject) {
                    eKey.removePrefix("E").toIntOrNull()?.let { epSet.add(it) }
                }
            }
        }
    }

    // ─── Video list ───────────────────────────────────────────────────────────

    override suspend fun getVideoList(episode: SEpisode): List<Video> {
        val parts = episode.url.split("|", limit = 3)
        if (parts.size != 3) return emptyList()
        val (slug, sKey, eKey) = parts

        val (srv2Obj, srv1Obj, audioObj, subsObj, config) = coroutineScope {
            val s2 = async { fetchJsonOrNull<JsonObject>(firebaseUrl("server2_links", slug, sKey, eKey)) }
            val s1 = async { fetchJsonOrNull<JsonObject>(firebaseUrl("anime_links", slug, sKey, eKey)) }
            val aud = async { fetchJsonOrNull<JsonObject>(firebaseUrl("audio_tracks", slug, sKey, eKey)) }
            val sub = async { fetchJsonOrNull<JsonObject>(firebaseUrl("subtitles", slug, sKey, eKey)) }
            val cfg = async { getPlayerConfig() }
            Tuple5(s2.await(), s1.await(), aud.await(), sub.await(), cfg.await())
        }

        val subtitleTracks = parseSubtitleTracks(subsObj)
        val audioByQuality = parseAudioTracksByQuality(audioObj)

        val streamHeaders = Headers.Builder()
            .set("User-Agent", USER_AGENT)
            .set("Referer", "$baseUrl/")
            .build()

        val videos = mutableListOf<Video>()

        // Server 2 (direct CloudFlare Worker MP4 stream)
        srv2Obj?.entries?.forEach { (q, elem) ->
            if (elem !is JsonObject) return@forEach
            val dto = runCatching { jsonInstance.decodeFromJsonElement<QualityLinkDto>(elem) }.getOrNull() ?: return@forEach
            val rawLink = dto.link?.takeIf { it.isNotBlank() } ?: dto.dl_link?.takeIf { it.isNotBlank() } ?: return@forEach
            val finalUrl = rewriteOldBaseUrl(rawLink, config.newBaseUrl)
            videos += Video(
                url = finalUrl,
                quality = "Server 2 - $q",
                videoUrl = finalUrl,
                headers = streamHeaders,
                subtitleTracks = subtitleTracks,
                audioTracks = audioByQuality[q].orEmpty(),
            )
        }

        // Server 1 (origin-rewritten to dynamic worker base + optional link converter)
        val srv1Entries = srv1Obj?.entries?.mapNotNull { (q, elem) ->
            if (elem !is JsonObject) return@mapNotNull null
            val dto = runCatching { jsonInstance.decodeFromJsonElement<QualityLinkDto>(elem) }.getOrNull() ?: return@mapNotNull null
            val rawLink = dto.link?.takeIf { it.isNotBlank() } ?: dto.dl_link?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            q to fixLinkAnyBase(rawLink, config.server1BaseUrl)
        }.orEmpty()

        val convertedMap = if (srv1Entries.isNotEmpty()) {
            convertServer1Links(srv1Entries.map { it.second }, config.newBaseUrl)
        } else {
            emptyMap()
        }

        srv1Entries.forEach { (q, rewrittenUrl) ->
            val finalUrl = convertedMap[rewrittenUrl]?.takeIf { it.isNotBlank() } ?: rewrittenUrl
            videos += Video(
                url = finalUrl,
                quality = "Server 1 - $q",
                videoUrl = finalUrl,
                headers = streamHeaders,
                subtitleTracks = subtitleTracks,
                audioTracks = audioByQuality[q].orEmpty(),
            )
        }

        return videos.distinctBy { it.videoUrl }
    }

    override fun videoListRequest(episode: SEpisode): Request = throw UnsupportedOperationException()
    override fun videoListParse(response: Response): List<Video> = throw UnsupportedOperationException()

    private data class Tuple5<A, B, C, D, E>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D,
        val fifth: E,
    )

    private fun parseSubtitleTracks(subsObj: JsonObject?): List<Track> {
        if (subsObj == null) return emptyList()
        return subsObj.entries.mapNotNull { (key, elem) ->
            if (elem !is JsonObject) return@mapNotNull null
            val dto = runCatching { jsonInstance.decodeFromJsonElement<SubtitleDto>(elem) }.getOrNull() ?: return@mapNotNull null
            val subUrl = dto.url?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val label = dto.label?.takeIf { it.isNotBlank() } ?: dto.lang?.takeIf { it.isNotBlank() } ?: key
            Track(subUrl, label)
        }
    }

    private fun parseAudioTracksByQuality(audioObj: JsonObject?): Map<String, List<Track>> {
        if (audioObj == null) return emptyMap()
        val out = mutableMapOf<String, List<Track>>()
        audioObj.entries.forEach { (q, elem) ->
            if (elem !is JsonObject) return@forEach
            val dto = runCatching { jsonInstance.decodeFromJsonElement<AudioTrackListDto>(elem) }.getOrNull() ?: return@forEach
            val tracks = dto.tracks.orEmpty().mapNotNull { track ->
                val isDefault = when (val d = track.default) {
                    is JsonPrimitive -> d.booleanOrNull == true || d.contentOrNull.equals("true", ignoreCase = true)
                    else -> false
                }
                if (isDefault) return@mapNotNull null
                val link = track.audio_link?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val label = track.name?.takeIf { it.isNotBlank() } ?: track.lang?.takeIf { it.isNotBlank() } ?: "Audio"
                Track(link, label)
            }
            if (tracks.isNotEmpty()) out[q] = tracks
        }
        return out
    }

    private suspend fun getPlayerConfig(): PlayerConfig {
        val now = System.currentTimeMillis()
        cachedPlayerConfig?.let { if (now - configCachedAt < CONFIG_TTL_MS) return it }

        return configMutex.withLock {
            val innerNow = System.currentTimeMillis()
            cachedPlayerConfig?.let { if (innerNow - configCachedAt < CONFIG_TTL_MS) return@withLock it }

            var newBase = DEFAULT_NEW_BASE_URL
            var srv1Base = DEFAULT_SERVER1_BASE_URL

            runCatching {
                val html = client.newCall(GET("$baseUrl/player.html", headers)).awaitSuccess().use { it.bodyString() }
                NEW_BASE_REGEX.find(html)?.groupValues?.getOrNull(1)?.takeIf { it.startsWith("http") }?.let {
                    newBase = it.trimEnd('/')
                }
                SERVER1_BASE_REGEX.find(html)?.groupValues?.getOrNull(1)?.takeIf { it.startsWith("http") }?.let {
                    srv1Base = it.trimEnd('/')
                }
            }

            PlayerConfig(newBase, srv1Base).also {
                cachedPlayerConfig = it
                configCachedAt = System.currentTimeMillis()
            }
        }
    }

    private suspend fun convertServer1Links(urls: List<String>, newBaseUrl: String): Map<String, String> {
        val payload = "{\"urls\":[${urls.joinToString(",") { "\"${it.replace("\"", "\\\"")}\"" }}]}"
        val reqBody = payload.toRequestBody("text/plain;charset=UTF-8".toMediaType())
        for (endpoint in listOf("$newBaseUrl/animeverse/api/convert", "$newBaseUrl/api/convert")) {
            val result = runCatching {
                convertClient.newCall(POST(endpoint, headers, reqBody)).awaitSuccess().parseAs<ConvertResponseDto>()
            }.getOrNull()?.results
            if (!result.isNullOrEmpty()) return result
        }
        return emptyMap()
    }

    private fun rewriteOldBaseUrl(url: String, newBase: String): String = url.replace(OLD_BASE_URL, newBase)

    private fun fixLinkAnyBase(url: String, server1Base: String): String {
        if (!url.startsWith("http", ignoreCase = true)) return url
        if (url == server1Base || url.startsWith("$server1Base/")) return url
        val parsed = url.toHttpUrlOrNull() ?: return url
        val path = parsed.encodedPath
        val query = parsed.encodedQuery?.let { "?$it" }.orEmpty()
        val fragment = parsed.encodedFragment?.let { "#$it" }.orEmpty()
        // Avoid duplicating /animeverse prefix if server1Base already ends with it
        val normalizedPath = if (server1Base.endsWith("/animeverse") && path.startsWith("/animeverse")) {
            path.removePrefix("/animeverse")
        } else {
            path
        }
        return "$server1Base$normalizedPath$query$fragment"
    }

    private suspend fun fetchKitsuMeta(title: String): KitsuAttributesDto? = runCatching {
        val clean = CLEAN_SEARCH_REGEX.replace(title, " ").replace(MULTI_SPACE_REGEX, " ").trim().ifBlank { title }
        val url = "https://kitsu.io/api/edge/anime?filter[text]=${URLEncoder.encode(clean, "UTF-8")}&page[limit]=1"
        client.newCall(GET(url, headers)).awaitSuccess().parseAs<KitsuSearchDto>()
            .data?.firstOrNull()?.attributes
    }.getOrNull()

    private suspend inline fun <reified T> fetchJsonOrNull(url: String): T? = runCatching {
        client.newCall(GET(url, headers)).awaitSuccess().parseAs<T>()
    }.getOrNull()

    private fun firebaseUrl(vararg segments: String): String {
        val builder = FIREBASE_DB.toHttpUrl().newBuilder()
        segments.forEachIndexed { index, seg ->
            val part = if (index == segments.lastIndex) "$seg.json" else seg
            builder.addPathSegment(part)
        }
        return builder.build().toString()
    }

    private fun parseAnimeKey(encodedUrl: String, fallbackTitle: String): Pair<String, String> {
        val parts = encodedUrl.split("|", limit = 2)
        val slug = parts[0].ifBlank { slugify(fallbackTitle) }
        val title = parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: fallbackTitle
        return slug to title
    }

    private fun slugify(title: String): String = title.lowercase()
        .replace(" ", "-")
        .replace(":", "")
        .replace("'", "")

    private fun metaCacheKey(title: String): String = title.lowercase()
        .replace(META_KEY_SANITIZE_REGEX, "_")
        .replace(MULTI_SPACE_REGEX, "-")
        .take(200)

    private fun jsonScalarString(elem: JsonElement?): String? = when (elem) {
        is JsonPrimitive -> elem.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
        else -> null
    }

    private fun formatLanguage(raw: String): String = when (raw.lowercase()) {
        "hindi_dub" -> "Hindi Dub"
        "hindi_sub" -> "Hindi Sub"
        "eng_sub" -> "English Sub"
        "fandub" -> "Fandub"
        else -> raw.replace('_', ' ').replaceFirstChar(Char::uppercase)
    }

    // ─── Filters ──────────────────────────────────────────────────────────────

    override fun getFilterList() = AnimeFilterList(
        CategoryFilter(),
        LanguageFilter(),
    )

    private class CategoryFilter :
        AnimeFilter.Select<String>(
            "Category",
            arrayOf("All", "Latest", "Popular", "Trending", "Completed", "Movies", "Suggestions"),
        ) {
        fun selectedKey() = when (state) {
            1 -> "latest"
            2 -> "popular"
            3 -> "trending"
            4 -> "completed"
            5 -> "movie"
            6 -> "suggestion"
            else -> ""
        }
    }

    private class LanguageFilter :
        AnimeFilter.Select<String>(
            "Language",
            arrayOf("All", "Hindi Dub", "Hindi Sub", "English Sub", "Fandub"),
        ) {
        fun selectedKey() = when (state) {
            1 -> "hindi_dub"
            2 -> "hindi_sub"
            3 -> "eng_sub"
            4 -> "fandub"
            else -> ""
        }
    }

    // ─── Preferences & Sorting ────────────────────────────────────────────────

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred Quality"
            entries = arrayOf("1080p", "720p", "480p")
            entryValues = arrayOf("1080p", "720p", "480p")
            setDefaultValue("1080p")
            summary = "%s"
            setOnPreferenceChangeListener { _, _ -> true }
        }.also(screen::addPreference)
    }

    private val qualityPref get() = preferences.getString(PREF_QUALITY_KEY, "1080p")!!

    override fun List<Video>.sortVideos(): List<Video> = sortedWith(
        compareByDescending<Video> {
            it.videoTitle.contains(qualityPref, ignoreCase = true)
        }.thenByDescending {
            when {
                "1080" in it.videoTitle -> 3
                "720" in it.videoTitle -> 2
                "480" in it.videoTitle -> 1
                else -> 0
            }
        }.thenByDescending {
            it.videoTitle.startsWith("Server 2")
        },
    )

    companion object {
        private const val FIREBASE_DB = "https://animeverse-9eada-default-rtdb.firebaseio.com"
        private const val OLD_BASE_URL = "https://a65234-cb6f.h.onjrnm.link"
        private const val DEFAULT_NEW_BASE_URL = "https://proud-moon-7329.ayushkum099766.workers.dev"
        private const val DEFAULT_SERVER1_BASE_URL = "https://proud-moon-7329.ayushkum099766.workers.dev/animeverse"
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PAGE_SIZE = 24
        private const val CACHE_TTL_MS = 5 * 60 * 1000L
        private const val CONFIG_TTL_MS = 10 * 60 * 1000L
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

        private val NEW_BASE_REGEX = Regex("""const\s+NEW_BASE_URL\s*=\s*['"]([^'"]+)['"]""")
        private val SERVER1_BASE_REGEX = Regex("""const\s+SERVER1_NEW_BASE_URL\s*=\s*['"]([^'"]+)['"]""")
        private val META_KEY_SANITIZE_REGEX = Regex("""[.#$\[\]/]""")
        private val MULTI_SPACE_REGEX = Regex("""\s+""")
        private val CLEAN_SEARCH_REGEX = Regex(
            """[\(\[][^\)\]]*(?:dub|sub|hindi|english|tamil|telugu|multi|uncensored|1080p|720p|480p)[^\)\]]*[\)\]]""",
            RegexOption.IGNORE_CASE,
        )
    }
}
