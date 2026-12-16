package eu.kanade.tachiyomi.animeextension.en.vidbox.extractors

import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animeextension.en.vidbox.SeedDto
import eu.kanade.tachiyomi.animeextension.en.vidbox.SubtitleDto
import eu.kanade.tachiyomi.animeextension.en.vidbox.VideasyDecryptedResult
import eu.kanade.tachiyomi.animeextension.en.vidbox.VideasyDecryptionDto
import eu.kanade.tachiyomi.animeextension.en.vidbox.VideasyServer
import eu.kanade.tachiyomi.animeextension.en.vidbox.VidnestEncryptedDto
import eu.kanade.tachiyomi.animeextension.en.vidbox.VidnestResponseDto
import eu.kanade.tachiyomi.animeextension.en.vidbox.VidnestServer
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.utils.bodyString
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class VidboxExtractor(
    private val client: OkHttpClient,
    private val headers: Headers,
) {

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    private val secureRandom = SecureRandom()

    private fun getOrigin(url: String): String = url.toHttpUrl().run { "$scheme://$host" }

    suspend fun videosFromUrl(
        path: String,
        title: String,
        year: String,
        imdbId: String,
        baseUrl: String,
        enabledServers: Set<String>,
        qualityPref: String = "Auto",
    ): List<Video> {
        val pathParts = path.split("/")
        val isMovie = pathParts.first() == "movie"
        val tmdbId = pathParts[1]
        val seasonId = if (isMovie) "1" else pathParts.getOrElse(2) { "1" }
        val episodeId = if (isMovie) "1" else pathParts.getOrElse(3) { "1" }

        val eligibleVideasy = VIDEASY_SERVERS.filter { server ->
            (!server.movieOnly || isMovie) &&
                (enabledServers.isEmpty() || server.displayName in enabledServers)
        }
        val eligibleVidnest = VIDNEST_SERVERS.filter { server ->
            enabledServers.isEmpty() || server.displayName in enabledServers
        }

        if (eligibleVideasy.isEmpty() && eligibleVidnest.isEmpty()) return emptyList()

        val videoList = coroutineScope {
            val videasyDeferred = async {
                if (eligibleVideasy.isEmpty()) {
                    emptyList()
                } else {
                    extractVideasyVideos(
                        servers = eligibleVideasy,
                        isMovie = isMovie,
                        tmdbId = tmdbId,
                        seasonId = seasonId,
                        episodeId = episodeId,
                        title = title,
                        year = year,
                        imdbId = imdbId,
                        baseUrl = baseUrl,
                    )
                }
            }
            val vidnestDeferred = async {
                if (eligibleVidnest.isEmpty()) {
                    emptyList()
                } else {
                    extractVidnestVideos(
                        servers = eligibleVidnest,
                        isMovie = isMovie,
                        tmdbId = tmdbId,
                        seasonId = seasonId,
                        episodeId = episodeId,
                    )
                }
            }
            videasyDeferred.await() + vidnestDeferred.await()
        }

        return videoList
            .distinctBy { it.videoUrl }
            .sortedWith(
                compareByDescending<Video> {
                    it.videoTitle.contains(qualityPref, ignoreCase = true) ||
                        (qualityPref == "2160" && it.videoTitle.contains("4k", ignoreCase = true))
                }.thenByDescending {
                    extractQualityValue(it.videoTitle)
                },
            )
    }

    private suspend fun extractVideasyVideos(
        servers: List<VideasyServer>,
        isMovie: Boolean,
        tmdbId: String,
        seasonId: String,
        episodeId: String,
        title: String,
        year: String,
        imdbId: String,
        baseUrl: String,
    ): List<Video> {
        val apiOrigin = if (baseUrl.contains("vidy.st", ignoreCase = true)) {
            getOrigin(baseUrl)
        } else {
            VIDY_ORIGIN
        }
        val backendHeaders = headers.newBuilder()
            .set("Referer", "$apiOrigin/")
            .set("Origin", apiOrigin)
            .set("Accept", "*/*")
            .set("Accept-Language", "en-US,en;q=0.9")
            .build()

        val seed = runCatching {
            client.newCall(
                GET("$VIDEASY_API_BASE/seed?mediaId=$tmdbId", backendHeaders),
            ).awaitSuccess().parseAs<SeedDto>().seed
        }.getOrNull() ?: return emptyList()

        return servers.parallelCatchingFlatMap { server ->
            withTimeoutOrNull(SERVER_TIMEOUT_MS) {
                try {
                    val serverUrl = server.apiBase.toHttpUrl().newBuilder().apply {
                        addPathSegments(server.path)
                        addPathSegment("sources")
                        addEncodedQueryParameter("title", doubleEncode(title))
                        addQueryParameter("mediaType", if (isMovie) "movie" else "tv")
                        addQueryParameter("year", year)
                        addQueryParameter("episodeId", episodeId)
                        addQueryParameter("seasonId", seasonId)
                        addQueryParameter("tmdbId", tmdbId)
                        if (imdbId.isNotBlank()) addQueryParameter("imdbId", imdbId)
                        if (server.language != null) addQueryParameter("language", server.language)
                        addQueryParameter("enc", "2")
                        addQueryParameter("seed", seed)
                    }.build()

                    val encryptedText = client.newCall(
                        GET(serverUrl.toString(), backendHeaders),
                    ).awaitSuccess().bodyString()

                    val requestBody = mapOf(
                        "text" to encryptedText,
                        "id" to tmdbId,
                        "seed" to seed,
                    ).toJsonRequestBody()

                    val decrypted = client.newCall(POST(DECRYPTION_API_URL, body = requestBody))
                        .awaitSuccess()
                        .parseAs<VideasyDecryptionDto>()
                        .result
                        ?: return@withTimeoutOrNull emptyList()

                    buildVideos(server, decrypted, apiOrigin)
                } catch (_: Throwable) {
                    emptyList()
                }
            }.orEmpty()
        }
    }

    // ─── Vidnest (promox.vidnest.fun) ─────────────────────────────────────────

    private suspend fun extractVidnestVideos(
        servers: List<VidnestServer>,
        isMovie: Boolean,
        tmdbId: String,
        seasonId: String,
        episodeId: String,
    ): List<Video> {
        val apiHeaders = headers.newBuilder()
            .set("Referer", "$VIDNEST_ORIGIN/")
            .set("Origin", VIDNEST_ORIGIN)
            .set("Accept", "*/*")
            .set("Accept-Language", "en-US,en;q=0.9")
            .build()

        return servers.parallelCatchingFlatMap { server ->
            withTimeoutOrNull(SERVER_TIMEOUT_MS) {
                try {
                    val mediaPath = if (isMovie) {
                        "${server.pathPrefix}/movie/$tmdbId"
                    } else {
                        "${server.pathPrefix}/tv/$tmdbId/$seasonId/$episodeId"
                    }
                    val url = "$VIDNEST_API_BASE/$mediaPath?_n=${generateNonce()}"
                    val body = client.newCall(GET(url, apiHeaders)).awaitSuccess().bodyString()
                    val response = decodeVidnestResponse(body) ?: return@withTimeoutOrNull emptyList()
                    buildVidnestVideos(server, response)
                } catch (_: Throwable) {
                    emptyList()
                }
            }.orEmpty()
        }
    }

    private fun generateNonce(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        return bytes.toByteString().base64Url().trimEnd('=')
    }

    private fun decodeVidnestResponse(body: String): VidnestResponseDto? {
        val envelope = runCatching { body.parseAs<VidnestEncryptedDto>() }.getOrNull()
        val jsonText = if (envelope != null && envelope.v == 2 && !envelope.d.isNullOrBlank() && !envelope.n.isNullOrBlank()) {
            decryptVidnestCipher(envelope.d, envelope.n)
        } else {
            body
        }
        return runCatching { jsonText.parseAs<VidnestResponseDto>() }.getOrNull()
    }

    private fun decryptVidnestCipher(cipherB64Url: String, nonce: String): String {
        val normalized = cipherB64Url
            .replace('-', '+')
            .replace('_', '/')
            .let { s ->
                val pad = (4 - s.length % 4) % 4
                if (pad == 0) s else s + "=".repeat(pad)
            }
        val raw = normalized.decodeBase64()?.toByteArray()
            ?: throw IllegalArgumentException("Invalid base64url payload")
        require(raw.size > 12) { "Ciphertext too short" }

        val keyBytes = MessageDigest.getInstance("SHA-256")
            .digest("$nonce|$VIDNEST_SECRET".toByteArray(Charsets.UTF_8))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(keyBytes, "AES"),
            GCMParameterSpec(128, raw, 0, 12),
        )
        return cipher.doFinal(raw, 12, raw.size - 12).toString(Charsets.UTF_8)
    }

    private fun buildVidnestVideos(
        server: VidnestServer,
        response: VidnestResponseDto,
    ): List<Video> {
        val subtitles = parseSubtitles(response.subtitles)
        val defaultHeaders = mergeStreamHeaders(null, response.headers)

        val streamItems = response.streams.orEmpty().filter { it.url.isNotBlank() }
        if (streamItems.isNotEmpty()) {
            return streamItems
                .distinctBy { it.url }
                .flatMap { stream ->
                    val rawQuality = stream.quality?.takeIf { it.isNotBlank() } ?: "Auto"
                    val audio = stream.language?.takeIf { it.isNotBlank() } ?: server.audioLabel
                    val streamHeaders = mergeStreamHeaders(stream.headers, response.headers)
                    val referer = streamHeaders["Referer"] ?: "$VIDNEST_ORIGIN/"
                    expandOrSingleVideo(
                        url = stream.url,
                        rawQuality = rawQuality,
                        videoHeaders = streamHeaders,
                        subtitles = subtitles,
                        referer = referer,
                        forceHls = stream.type.equals("hls", ignoreCase = true),
                        labelGen = { q ->
                            buildGenericLabel(server.displayName, q, stream.url, audio, subtitles.size)
                        },
                    )
                }
        }

        val singleUrl = response.url?.takeIf { it.isNotBlank() } ?: return emptyList()
        val rawQuality = response.quality?.takeIf { it.isNotBlank() } ?: "Auto"
        val referer = defaultHeaders["Referer"] ?: "$VIDNEST_ORIGIN/"
        return expandOrSingleVideo(
            url = singleUrl,
            rawQuality = rawQuality,
            videoHeaders = defaultHeaders,
            subtitles = subtitles,
            referer = referer,
            forceHls = response.type.equals("hls", ignoreCase = true),
            labelGen = { q ->
                buildGenericLabel(server.displayName, q, singleUrl, server.audioLabel, subtitles.size)
            },
        )
    }

    private fun mergeStreamHeaders(
        primary: Map<String, String>?,
        fallback: Map<String, String>?,
    ): Headers {
        val builder = headers.newBuilder()
        val source = primary?.takeIf { it.isNotEmpty() } ?: fallback
        if (!source.isNullOrEmpty()) {
            for ((k, v) in source) {
                val cleanKey = k.trim()
                val cleanVal = v.trim()
                if (cleanKey.isNotEmpty() && cleanVal.isNotEmpty()) {
                    builder.set(cleanKey, cleanVal)
                }
            }
            if (source.keys.none { it.equals("Referer", ignoreCase = true) }) {
                builder.set("Referer", "$VIDNEST_ORIGIN/")
            }
        } else {
            builder.set("Referer", "$VIDNEST_ORIGIN/")
            builder.set("Origin", VIDNEST_ORIGIN)
        }
        return builder.build()
    }

    // ─── Encoding ────────────────────────────────────────────────────────────

    private fun pctEncode(s: String): String {
        val bytes = s.toByteArray(Charsets.UTF_8)
        val out = StringBuilder(bytes.size * 3)
        for (raw in bytes) {
            val c = raw.toInt() and 0xFF
            val unreserved =
                (c in 0x30..0x39) ||
                    (c in 0x41..0x5A) ||
                    (c in 0x61..0x7A) ||
                    c == 0x2D || c == 0x2E || c == 0x5F || c == 0x7E
            if (unreserved) {
                out.append(c.toChar())
            } else {
                out.append('%')
                out.append(HEX[(c ushr 4) and 0x0F])
                out.append(HEX[c and 0x0F])
            }
        }
        return out.toString()
    }

    private fun doubleEncode(s: String): String = pctEncode(pctEncode(s))

    // ─── Quality helpers ─────────────────────────────────────────────────────

    /**
     * Returns true when the quality string is a real resolution label
     * (e.g. "1080p", "720", "4K", "2160p"). These sources do NOT need
     * HLS expansion — the Videasy server already labelled each variant.
     */
    private fun isRealResolution(quality: String): Boolean = quality.isNotBlank() && (
        qualityRegex.containsMatchIn(quality) ||
            quality.contains("4k", ignoreCase = true) ||
            quality.all { it.isDigit() }
        )

    /**
     * FIX-1 (PRIMARY BUG): Returns true for generic placeholder quality strings
     * that Videasy uses when it returns a master playlist without committing to
     * a specific bitrate. The original code only checked for "auto" — but servers
     * also return "original", "video", "hls", "full video", etc.
     * Without this check those sources skip HLS expansion and are handed to
     * the player as unresolved CDN URLs, which fail silently.
     */
    private fun isGenericQuality(quality: String): Boolean {
        val normalized = quality.trim().lowercase()
        return normalized.isBlank() ||
            normalized in GENERIC_QUALITY_PLACEHOLDERS ||
            GENERIC_QUALITY_REGEX.matches(normalized)
    }

    /**
     * Returns true when the quality label is actually a language name
     * masquerading as a resolution (e.g. "German" from Killjoy, "English"
     * from Vyse, "Hindi" from Fade). These are always HLS master playlists
     * even when the URL has no .m3u8 extension.
     */
    private fun isLanguageQuality(server: VideasyServer, quality: String): Boolean {
        if (isRealResolution(quality)) return false
        return quality.equals(server.audioLabel, ignoreCase = true) ||
            (server.qualityFilter != null && quality.equals(server.qualityFilter, ignoreCase = true))
    }

    private fun extractQualityValue(quality: String): Int {
        val match = qualityRegex.find(quality)
        if (match != null) return match.groupValues[1].toIntOrNull() ?: 0
        if (quality.contains("4k", ignoreCase = true)) return 2160
        return 0
    }

    // ─── Video construction ───────────────────────────────────────────────────

    private fun parseSubtitles(subtitles: List<SubtitleDto>): List<Track> = subtitles.mapNotNull { sub ->
        val u = sub.url?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val l = sub.language?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        Track(u, l)
    }

    private fun expandOrSingleVideo(
        url: String,
        rawQuality: String,
        videoHeaders: Headers,
        subtitles: List<Track>,
        referer: String,
        forceHls: Boolean = false,
        labelGen: (String) -> String,
    ): List<Video> {
        val lower = url.lowercase()
        val isDash = ".mpd" in lower
        val isDirectVideo = ".mp4" in lower || ".mkv" in lower || ".webm" in lower || ".avi" in lower
        val needsExpansion = (!isRealResolution(rawQuality) || forceHls) && !isDash && !isDirectVideo

        if (needsExpansion) {
            val expanded = runCatching {
                playlistUtils.extractFromHls(
                    playlistUrl = url,
                    referer = referer,
                    videoNameGen = labelGen,
                    subtitleList = subtitles,
                    masterHeaders = videoHeaders,
                    videoHeaders = videoHeaders,
                )
            }.getOrDefault(emptyList())

            if (expanded.isNotEmpty()) return expanded
        }

        return listOf(
            Video(
                url = url,
                quality = labelGen(rawQuality),
                videoUrl = url,
                headers = videoHeaders,
                subtitleTracks = subtitles,
            ),
        )
    }

    private fun buildVideos(
        server: VideasyServer,
        decrypted: VideasyDecryptedResult,
        apiOrigin: String,
    ): List<Video> {
        val subtitles = parseSubtitles(decrypted.subtitles)
        val videoHeaders = headers.newBuilder()
            .set("Referer", "$apiOrigin/")
            .set("Origin", apiOrigin)
            .build()

        // When qualityFilter produces zero results (Videasy returned "Auto" or blank
        // instead of the expected language label), fall back to the full list.
        val filteredSources = decrypted.sources?.let { sources ->
            server.qualityFilter?.let { filter ->
                sources
                    .filter { it.quality.equals(filter, ignoreCase = true) }
                    .ifEmpty { sources }
            } ?: sources
        }

        val videos = when {
            !filteredSources.isNullOrEmpty() -> {
                filteredSources
                    .filter { it.url.isNotBlank() }
                    .distinctBy { it.url }
                    .flatMap { source ->
                        val rawQuality = source.quality?.takeIf { it.isNotBlank() } ?: "Auto"
                        expandOrSingleVideo(
                            url = source.url,
                            rawQuality = rawQuality,
                            videoHeaders = videoHeaders,
                            subtitles = subtitles,
                            referer = "$apiOrigin/",
                            labelGen = { q -> buildVideoLabel(server, q, source.url, subtitles.size) },
                        )
                    }
            }

            decrypted.streams != null -> {
                decrypted.streams.map { (quality, url) ->
                    Video(
                        url = url,
                        quality = buildVideoLabel(server, quality, url, subtitles.size),
                        videoUrl = url,
                        headers = videoHeaders,
                        subtitleTracks = subtitles,
                    )
                }
            }

            decrypted.url != null -> {
                expandOrSingleVideo(
                    url = decrypted.url,
                    rawQuality = "Auto",
                    videoHeaders = videoHeaders,
                    subtitles = subtitles,
                    referer = "$apiOrigin/",
                    labelGen = { q -> buildVideoLabel(server, q, decrypted.url, subtitles.size) },
                )
            }

            else -> emptyList()
        }

        return videos.distinctBy { it.videoUrl }
    }

    // ─── Label builder ────────────────────────────────────────────────────────

    private fun buildVideoLabel(
        server: VideasyServer,
        quality: String,
        url: String,
        subCount: Int,
    ): String {
        val cleanedQuality = if (isLanguageQuality(server, quality)) "" else quality
        return buildGenericLabel(
            serverName = server.displayName,
            quality = cleanedQuality,
            url = url,
            audioLabel = server.audioLabel,
            subCount = subCount,
        )
    }

    private fun buildGenericLabel(
        serverName: String,
        quality: String,
        url: String,
        audioLabel: String?,
        subCount: Int,
    ): String {
        val parts = mutableListOf(serverName)

        if (!isGenericQuality(quality) && !quality.equals(audioLabel, ignoreCase = true)) {
            parts += quality
        }

        val lower = url.lowercase()
        val container = when {
            ".m3u8" in lower || ".m3u" in lower -> "HLS"
            ".mpd" in lower -> "DASH"
            ".mkv" in lower -> "MKV"
            ".mp4" in lower -> "MP4"
            else -> null
        }
        container?.let { parts += it }

        audioLabel?.let { parts += "$it audio" }
        if (subCount > 0) parts += "$subCount subs"

        return parts.joinToString(" · ")
    }

    // ─── Companions ───────────────────────────────────────────────────────────

    companion object {
        private const val VIDY_ORIGIN = "https://www.vidy.st"
        private const val VIDEASY_API_BASE = "https://api.wecollege.net"
        private const val DECRYPTION_API_URL = "https://enc-dec.app/api/dec-videasy"

        private const val VIDNEST_ORIGIN = "https://vidnest.fun"
        private const val VIDNEST_API_BASE = "https://promox.vidnest.fun"
        private const val VIDNEST_SECRET = "K3p8vQ2mX9rL5wZ0fN7bG1sH4tJ6dC9_y8S3wM1nQ5pL2"

        private const val HEX = "0123456789ABCDEF"
        private const val SERVER_TIMEOUT_MS = 10_000L

        private val qualityRegex = Regex("""(\d{3,4})[pP]?""")

        private val GENERIC_QUALITY_PLACEHOLDERS = setOf(
            "original",
            "auto",
            "video",
            "full video",
            "watch video",
            "play video",
            "hls",
            "dash",
        )
        private val GENERIC_QUALITY_REGEX = Regex("""^(video|stream|hls|dash)(\s+.*)?$""")

        val VIDEASY_SERVERS = listOf(
            VideasyServer(
                displayName = "Miami",
                apiBase = VIDEASY_API_BASE,
                path = "miami",
                mayHave4K = true,
                audioLabel = "Original",
            ),
            VideasyServer(
                displayName = "Boise",
                apiBase = VIDEASY_API_BASE,
                path = "boise",
                mayHave4K = true,
                audioLabel = "Original",
            ),
            VideasyServer(
                displayName = "Vegas",
                apiBase = VIDEASY_API_BASE,
                path = "vegas",
                audioLabel = "Original",
            ),
            VideasyServer(
                displayName = "Reno",
                apiBase = VIDEASY_API_BASE,
                path = "reno",
                audioLabel = "Original",
            ),
            VideasyServer(
                displayName = "Oakland",
                apiBase = VIDEASY_API_BASE,
                path = "oakland",
                audioLabel = "Original",
            ),
            VideasyServer(
                displayName = "Seattle",
                apiBase = VIDEASY_API_BASE,
                path = "seattle",
                audioLabel = "Original",
            ),
            VideasyServer(
                displayName = "Phoenix",
                apiBase = VIDEASY_API_BASE,
                path = "phoenix",
                audioLabel = "Original",
            ),
            VideasyServer(
                displayName = "Atlanta",
                apiBase = VIDEASY_API_BASE,
                path = "atlanta",
                audioLabel = "Original",
            ),
            VideasyServer(
                displayName = "Portland",
                apiBase = VIDEASY_API_BASE,
                path = "portland",
                audioLabel = "Original",
            ),
            VideasyServer(
                displayName = "Austin",
                apiBase = VIDEASY_API_BASE,
                path = "austin",
                qualityFilter = "English",
                audioLabel = "Original",
            ),
            VideasyServer(
                displayName = "Dallas",
                apiBase = VIDEASY_API_BASE,
                path = "dallas",
                audioLabel = "Original",
            ),
            VideasyServer(
                displayName = "Tampa",
                apiBase = VIDEASY_API_BASE,
                path = "tampa",
                audioLabel = "Original",
            ),
            VideasyServer(
                displayName = "Orlando",
                apiBase = VIDEASY_API_BASE,
                path = "orlando",
                audioLabel = "Original",
            ),
            VideasyServer(
                displayName = "Munich",
                apiBase = VIDEASY_API_BASE,
                path = "munich",
                language = "german",
                audioLabel = "German",
            ),
            VideasyServer(
                displayName = "Berlin",
                apiBase = VIDEASY_API_BASE,
                path = "berlin",
                audioLabel = "German",
            ),
            VideasyServer(
                displayName = "Paris",
                apiBase = VIDEASY_API_BASE,
                path = "paris",
                audioLabel = "French",
            ),
            VideasyServer(
                displayName = "Delhi",
                apiBase = VIDEASY_API_BASE,
                path = "delhi",
                qualityFilter = "Hindi",
                audioLabel = "Hindi",
            ),
            VideasyServer(
                displayName = "Cancun",
                apiBase = VIDEASY_API_BASE,
                path = "cancun",
                audioLabel = "Spanish",
            ),
        )

        val VIDNEST_SERVERS = listOf(
            VidnestServer(displayName = "Catflix", pathPrefix = "yflix", audioLabel = "Original"),
            VidnestServer(displayName = "Filxer", pathPrefix = "rogflix", audioLabel = "Original"),
            VidnestServer(displayName = "Gama", pathPrefix = "vidzee", audioLabel = "Original"),
            VidnestServer(displayName = "Lamda", pathPrefix = "ophim", audioLabel = "Original"),
            VidnestServer(displayName = "Beta", pathPrefix = "flixhq", audioLabel = "Original"),
            VidnestServer(displayName = "Delta", pathPrefix = "allmovies", audioLabel = "Multi"),
        )

        val VIDNEST_SERVER_NAMES: List<String> = VIDNEST_SERVERS.map { it.displayName }

        val SERVER_DISPLAY_NAMES: List<String> =
            VIDEASY_SERVERS.map { it.displayName } + VIDNEST_SERVER_NAMES

        val ALL_SERVER_ENTRIES: List<String> =
            VIDEASY_SERVERS.map { "${it.displayName} (${it.audioLabel ?: "Original"})" } +
                VIDNEST_SERVERS.map { "${it.displayName} (${it.audioLabel ?: "Original"})" }
    }
}
