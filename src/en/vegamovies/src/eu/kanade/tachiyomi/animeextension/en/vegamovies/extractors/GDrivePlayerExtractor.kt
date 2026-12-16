package eu.kanade.tachiyomi.animeextension.en.vegamovies.extractors

import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.awaitSuccess
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient

class GDrivePlayerExtractor(
    private val client: OkHttpClient,
    private val headers: Headers,
) {

    companion object {
        private val GDRIVE_PLAYER_HOSTS = listOf(
            "gdriveplayer.me",
            "gdriveplayer.xyz",
            "gdriveplayer.pw",
            "driveplayer.net",
            "stream.gdriveplayer.pw",
        )
    }

    suspend fun videosFromUrl(url: String, quality: String): List<Video> {
        return runCatching {
            val host = url.toHttpUrlOrNull()?.host ?: return emptyList()

            return if ("drive.google" in host) {
                val fileId = extractDriveFileId(url) ?: return emptyList()
                val playerUrl = "https://gdriveplayer.me/embed?id=$fileId"
                extractFromPlayerPage(playerUrl, quality)
            } else if (GDRIVE_PLAYER_HOSTS.any { it in host }) {
                extractFromPlayerPage(url, quality)
            } else {
                emptyList()
            }
        }.getOrDefault(emptyList())
    }

    private suspend fun extractFromPlayerPage(playerUrl: String, quality: String): List<Video> {
        val playerHeaders = headers.newBuilder()
            .set("Referer", playerUrl)
            .set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .build()

        val pageHtml = client.newCall(GET(playerUrl, playerHeaders))
            .awaitSuccess().use { it.body.string() }

        val fileId = Regex("""(?:data-id|file_id|id)\s*[=:]\s*["']([A-Za-z0-9_-]{20,})["']""")
            .find(pageHtml)?.groupValues?.get(1) ?: return emptyList()

        val siteKey = Regex("""site(?:Key|_key)\s*[=:]\s*["']([^"']+)["']""")
            .find(pageHtml)?.groupValues?.get(1) ?: ""

        val parsedPlayer = playerUrl.toHttpUrlOrNull() ?: return emptyList()
        val apiBase = "${parsedPlayer.scheme}://${parsedPlayer.host}/api/source"

        val body = FormBody.Builder()
            .add("d", fileId)
            .apply { if (siteKey.isNotBlank()) add("s", siteKey) }
            .build()

        val apiHeaders = headers.newBuilder()
            .set("Referer", playerUrl)
            .set("Origin", "${parsedPlayer.scheme}://${parsedPlayer.host}")
            .set("X-Requested-With", "XMLHttpRequest")
            .set("Content-Type", "application/x-www-form-urlencoded")
            .build()

        val apiResponse = client.newCall(POST(apiBase, apiHeaders, body))
            .awaitSuccess().use { it.body.string() }

        val sources = Regex("""["']file["']\s*:\s*["']([^"']+)["'][\s\S]*?["']label["']\s*:\s*["']([^"']+)["']""")
            .findAll(apiResponse)

        return sources.map { match ->
            val fileUrl = match.groupValues[1].replace("\\/", "/")
            val label = match.groupValues[2]
            Video(
                url = fileUrl,
                quality = "$quality · $label",
                videoUrl = fileUrl,
                headers = headers.newBuilder()
                    .set("Referer", playerUrl)
                    .build(),
            )
        }.toList().ifEmpty {
            Regex("""https?://[^"'\s]+\.(?:mp4|m3u8)[^"'\s]*""")
                .findAll(apiResponse)
                .mapIndexed { idx, m ->
                    Video(
                        url = m.value,
                        quality = "$quality · Stream ${idx + 1}",
                        videoUrl = m.value,
                        headers = headers.newBuilder().set("Referer", playerUrl).build(),
                    )
                }.toList()
        }
    }

    private fun extractDriveFileId(url: String): String? {
        Regex("""/file/d/([A-Za-z0-9_-]+)""").find(url)?.let { return it.groupValues[1] }
        Regex("""[?&]id=([A-Za-z0-9_-]+)""").find(url)?.let { return it.groupValues[1] }
        return null
    }
}
