package eu.kanade.tachiyomi.animeextension.en.vidbox.extractors

import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animeextension.en.vidbox.HdmoviesItemDto
import eu.kanade.tachiyomi.animeextension.en.vidbox.HdmoviesSeasonDto
import eu.kanade.tachiyomi.animeextension.en.vidbox.SeedDto
import eu.kanade.tachiyomi.animeextension.en.vidbox.SubtitleDto
import eu.kanade.tachiyomi.animeextension.en.vidbox.VideasyDecryptedResult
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
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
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
        val hdmoviesEnabled = imdbId.isNotBlank() &&
            (enabledServers.isEmpty() || HDMOVIES_SERVER_NAME in enabledServers)

        if (eligibleVideasy.isEmpty() && eligibleVidnest.isEmpty() && !hdmoviesEnabled) return emptyList()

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
            val hdmoviesDeferred = async {
                if (!hdmoviesEnabled) {
                    emptyList()
                } else {
                    extractHdmoviesVideos(
                        isMovie = isMovie,
                        imdbId = imdbId,
                        seasonId = seasonId,
                        episodeId = episodeId,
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
            videasyDeferred.await() + hdmoviesDeferred.await() + vidnestDeferred.await()
        }

        return videoList
            .distinctBy { it.videoUrl }
            .sortedWith(
                compareByDescending<Video> {
                    it.videoTitle.contains(qualityPref, ignoreCase = true) ||
                        (qualityPref == "2160" && it.videoTitle.contains("4k", ignoreCase = true))
                }.thenByDescending {
                    extractQualityValue(it.videoTitle)
                }.thenByDescending {
                    streamSpeedPriority(it.videoUrl)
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
            .set("Sec-Ch-Ua", "\"Chromium\";v=\"137\", \"Not/A)Brand\";v=\"24\"")
            .set("Sec-Ch-Ua-Mobile", "?0")
            .set("Sec-Ch-Ua-Platform", "\"Windows\"")
            .set("Sec-Fetch-Dest", "empty")
            .set("Sec-Fetch-Mode", "cors")
            .set("Sec-Fetch-Site", "cross-site")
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
                        addQueryParameter("seed", seed)
                    }.build()

                    val encryptedText = client.newCall(
                        GET(serverUrl.toString(), backendHeaders),
                    ).awaitSuccess().bodyString()

                    val decryptedJson = decryptVideasyPayload(
                        encB64 = encryptedText,
                        seed = seed,
                        mediaId = tmdbId,
                    )
                    val decrypted = decryptedJson.parseAs<VideasyDecryptedResult>()

                    buildVideos(server, decrypted, apiOrigin)
                } catch (_: Throwable) {
                    emptyList()
                }
            }.orEmpty()
        }
    }

    // ─── Hdmovies (vidbox.ac/api/hdmovies/embed) ────────────────────────────

    private suspend fun extractHdmoviesVideos(
        isMovie: Boolean,
        imdbId: String,
        seasonId: String,
        episodeId: String,
        baseUrl: String,
    ): List<Video> = withTimeoutOrNull(SERVER_TIMEOUT_MS) {
        try {
            val vidboxOrigin = getOrigin(baseUrl)
            val embedHeaders = headers.newBuilder()
                .set("Referer", "$vidboxOrigin/")
                .build()
            val mediaType = if (isMovie) "movie" else "tv"
            val embedHtml = client.newCall(
                GET("$vidboxOrigin/api/hdmovies/embed?type=$mediaType&id=$imdbId", embedHeaders),
            ).awaitSuccess().bodyString()

            val iframeUrl = hdmoviesIframeRegex.find(embedHtml)?.groupValues?.get(1)
                ?.takeIf { it.isNotBlank() } ?: return@withTimeoutOrNull emptyList()
            val playerOrigin = getOrigin(iframeUrl)

            val playerHtml = client.newCall(
                GET(iframeUrl, embedHeaders),
            ).awaitSuccess().bodyString()

            val filePath = hdmoviesFileRegex.find(playerHtml)?.groupValues?.get(1)?.replace("\\/", "/")
                ?: return@withTimeoutOrNull emptyList()
            val csrfKey = hdmoviesKeyRegex.find(playerHtml)?.groupValues?.get(1)?.replace("\\/", "/")
                ?: return@withTimeoutOrNull emptyList()
            val playlistHost = hdmoviesHrefRegex.find(playerHtml)?.groupValues?.get(1)?.replace("\\/", "/")
                ?.takeIf { it.isNotBlank() }

            val playlistUrl = if (filePath.startsWith("http")) {
                filePath
            } else {
                "$playerOrigin${if (filePath.startsWith("/")) "" else "/"}$filePath"
            }
            val streamHostOrigin = playlistHost?.let {
                if (it.startsWith("http")) getOrigin(it) else "https://$it"
            } ?: getOrigin(playlistUrl)

            val postHeaders = headers.newBuilder()
                .set("Referer", "$playerOrigin/")
                .set("Origin", playerOrigin)
                .set("x-csrf-token", csrfKey)
                .build()
            val emptyBody = ByteArray(0).toRequestBody(null)

            val itemsJson = client.newCall(POST(playlistUrl, postHeaders, emptyBody))
                .awaitSuccess().bodyString()

            val audioItems: List<HdmoviesItemDto> = if (isMovie) {
                runCatching { itemsJson.parseAs<List<HdmoviesItemDto>>() }.getOrDefault(emptyList())
            } else {
                val seasons = runCatching { itemsJson.parseAs<List<HdmoviesSeasonDto>>() }.getOrDefault(emptyList())
                val season = seasons.firstOrNull {
                    it.id == seasonId || it.title?.contains(seasonId) == true
                } ?: seasons.firstOrNull()
                val ep = season?.folder?.firstOrNull {
                    it.episode == episodeId || it.id?.endsWith("-$episodeId") == true
                }
                ep?.folder.orEmpty()
            }

            if (audioItems.isEmpty()) return@withTimeoutOrNull emptyList()

            val videoHeaders = headers.newBuilder()
                .set("Referer", "$playerOrigin/")
                .set("Origin", playerOrigin)
                .build()

            audioItems
                .filter { !it.file.isNullOrBlank() }
                .parallelCatchingFlatMap { item ->
                    val fileId = item.file!!
                    val itemUrl = if (fileId.startsWith("http")) {
                        fileId
                    } else {
                        "$streamHostOrigin/playlist/$fileId.txt"
                    }
                    val streamUrl = runCatching {
                        client.newCall(POST(itemUrl, postHeaders, emptyBody))
                            .awaitSuccess().bodyString().trim()
                    }.getOrNull()?.takeIf { it.startsWith("http") } ?: return@parallelCatchingFlatMap emptyList()

                    val audioName = item.title?.takeIf { it.isNotBlank() } ?: "Original"
                    expandOrSingleVideo(
                        url = streamUrl,
                        rawQuality = "Auto",
                        videoHeaders = videoHeaders,
                        subtitles = emptyList(),
                        referer = "$playerOrigin/",
                        forceHls = true,
                        labelGen = { q ->
                            buildGenericLabel(HDMOVIES_SERVER_NAME, q, streamUrl, audioName, 0)
                        },
                    )
                }
        } catch (_: Throwable) {
            emptyList()
        }
    }.orEmpty()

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
            withTimeoutOrNull(VIDNEST_TIMEOUT_MS) {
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

    private fun streamSpeedPriority(url: String): Int {
        val lower = url.lowercase()
        if ("luixa456deb.com" in lower) return 0
        if (".mp4" in lower || ".mkv" in lower || "/mp4/" in lower) return 4
        if ("goldenkite.top" in lower || "limesail.top" in lower) return 3
        if ("warmsquare.top" in lower) return 1
        return 2
    }

    // ─── Local Videasy decryption (ported from vidy.st) ───────────────────────

    private fun mix32(v: Long): Long {
        var e = v and 0xFFFFFFFFL
        e = (e xor (e ushr 16)) and 0xFFFFFFFFL
        e = (e * 2246822507L) and 0xFFFFFFFFL
        e = (e xor (e ushr 13)) and 0xFFFFFFFFL
        e = (e * 3266489909L) and 0xFFFFFFFFL
        e = (e xor (e ushr 16)) and 0xFFFFFFFFL
        return e
    }

    private fun rotl32(v: Long, shift: Int): Long {
        val e = v and 0xFFFFFFFFL
        val t = shift and 31
        if (t == 0) return e
        return ((e shl t) or (e ushr (32 - t))) and 0xFFFFFFFFL
    }

    private fun decryptVideasyPayload(encB64: String, seed: String, mediaId: String): String {
        val normalized = encB64.trim()
            .replace('-', '+')
            .replace('_', '/')
            .let { s ->
                val pad = (4 - s.length % 4) % 4
                if (pad == 0) s else s + "=".repeat(pad)
            }
        val payload = normalized.decodeBase64()?.toByteArray()
            ?: throw IllegalArgumentException("Invalid Videasy base64 payload")

        val state: LongArray
        val initialized: BooleanArray
        var acc: Long

        if (((seed.length * (seed.length + 1)) and 1) == 1) {
            state = LongArray(256) { it.toLong() }
            initialized = BooleanArray(256) { true }
            var a = 0
            for (s in 0 until 256) {
                a = (a + state[s].toInt() + seed[s % seed.length].code) and 255
                val tmp = state[s]
                state[s] = state[a]
                state[a] = tmp
            }
            var h = 1732584193L
            for (idx in seed.indices) {
                val prod = (seed[idx].code.toLong() * VIDEASY_PRIMES[idx and 15]) and 0xFFFFFFFFL
                h = rotl32((h xor prod) and 0xFFFFFFFFL, 5)
            }
            acc = mix32(h)
        } else {
            state = LongArray(61)
            initialized = BooleanArray(61)
            var h = 2166136261L
            for (ch in seed) {
                h = ((h xor ch.code.toLong()) * 16777619L) and 0xFFFFFFFFL
            }
            val idNum = (mediaId.toLongOrNull() ?: 0L) and 0xFFFFFFFFL
            var sVal = mix32(mix32(h) xor mix32(idNum xor 2654435769L))
            for (e in 0 until 8) {
                if (((e * (e + 1)) and 1) == 0) {
                    val idx = (sVal % 61L).toInt()
                    sVal = rotl32((sVal + 2654435769L) and 0xFFFFFFFFL, 7 + (e and 7))
                    state[idx] = (sVal xor mix32(sVal)) and 0xFFFFFFFFL
                    initialized[idx] = true
                    sVal = mix32((sVal + idx.toLong()) and 0xFFFFFFFFL)
                } else {
                    state[e] = VIDEASY_PRIMES[e and 15]
                    initialized[e] = true
                }
            }
            acc = mix32(2779096485L xor sVal)
        }

        var n = 0L
        var i = 0
        while (i < payload.size) {
            val d = (acc % 61L).toInt()
            val r = if (initialized[d]) 0xFFFFFFFFL else 0L
            val iVal = if (initialized[d]) state[d] else 0L
            val sv = (iVal xor ((2654435769L * (n + 1L)) and 0xFFFFFFFFL)) and 0xFFFFFFFFL
            var lv = ((acc xor sv) or (acc and sv and r)) and 0xFFFFFFFFL
            val rot2 = ((d.toLong() * 7L) and 31L).toInt()
            lv = (rotl32((lv + acc) and 0xFFFFFFFFL, d and 31) xor rotl32(acc, rot2)) and 0xFFFFFFFFL
            acc = mix32((lv + 2654435769L) and 0xFFFFFFFFL)
            state[d] = acc
            initialized[d] = true
            val t = acc
            n++
            payload[i] = (payload[i].toInt() xor (t and 0xFFL).toInt()).toByte()
            i++
            if (i < payload.size) {
                payload[i] = (payload[i].toInt() xor ((t ushr 8) and 0xFFL).toInt()).toByte()
                i++
            }
            if (i < payload.size) {
                payload[i] = (payload[i].toInt() xor ((t ushr 16) and 0xFFL).toInt()).toByte()
                i++
            }
            if (i < payload.size) {
                payload[i] = (payload[i].toInt() xor ((t ushr 24) and 0xFFL).toInt()).toByte()
                i++
            }
        }

        require(
            payload.size >= 4 &&
                payload[0] == 109.toByte() &&
                payload[1] == 118.toByte() &&
                payload[2] == 109.toByte() &&
                payload[3] == 49.toByte(),
        ) { "Decrypt failed: bad seed or tampered payload" }

        return String(payload, 4, payload.size - 4, Charsets.UTF_8)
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

            val isPlayable = runCatching {
                client.newCall(GET(url, videoHeaders)).execute().use { resp ->
                    if (!resp.isSuccessful) return@use false
                    val body = resp.body.string()
                    body.contains("#EXTM3U")
                }
            }.getOrDefault(false)
            if (!isPlayable) return emptyList()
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
        private const val VIDNEST_TIMEOUT_MS = 4_000L

        private val VIDEASY_PRIMES = longArrayOf(
            1116352408L, 1899447441L, 3049323471L, 3921009573L,
            961987163L, 1508970993L, 2453635748L, 2870763221L,
            3624381080L, 310598401L, 607225278L, 1426881987L,
            1925078388L, 2162078206L, 2614888103L, 3248222580L,
        )

        private const val HDMOVIES_SERVER_NAME = "Hdmovies"
        private val hdmoviesIframeRegex = Regex("""<iframe[^>]+src=["']([^"']+)["']""")
        private val hdmoviesFileRegex = Regex(""""file"\s*:\s*"([^"]+)"""")
        private val hdmoviesKeyRegex = Regex(""""key"\s*:\s*"([^"]+)"""")
        private val hdmoviesHrefRegex = Regex(""""href"\s*:\s*"([^"]+)"""")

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
                displayName = "Nashville",
                apiBase = VIDEASY_API_BASE,
                path = "nashville",
                mayHave4K = true,
                audioLabel = "Original",
            ),
            VideasyServer(
                displayName = "Chicago",
                apiBase = VIDEASY_API_BASE,
                path = "chicago",
                audioLabel = "Original",
            ),
            VideasyServer(
                displayName = "Detroit",
                apiBase = VIDEASY_API_BASE,
                path = "detroit",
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
                displayName = "Mumbai",
                apiBase = VIDEASY_API_BASE,
                path = "mumbai",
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

        val NEW_V2_SERVER_NAMES: List<String> = listOf(
            "Nashville",
            "Chicago",
            "Detroit",
            "Mumbai",
            HDMOVIES_SERVER_NAME,
        )

        val SERVER_DISPLAY_NAMES: List<String> =
            VIDEASY_SERVERS.map { it.displayName } +
                listOf(HDMOVIES_SERVER_NAME) +
                VIDNEST_SERVER_NAMES

        val ALL_SERVER_ENTRIES: List<String> =
            VIDEASY_SERVERS.map { "${it.displayName} (${it.audioLabel ?: "Original"})" } +
                listOf("$HDMOVIES_SERVER_NAME (Hindi / Multi)") +
                VIDNEST_SERVERS.map { "${it.displayName} (${it.audioLabel ?: "Original"})" }
    }
}
