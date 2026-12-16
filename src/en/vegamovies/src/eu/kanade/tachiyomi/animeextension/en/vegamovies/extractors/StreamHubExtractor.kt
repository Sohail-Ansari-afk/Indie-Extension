package eu.kanade.tachiyomi.animeextension.en.vegamovies.extractors

import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.awaitSuccess
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient

class StreamHubExtractor(
    private val client: OkHttpClient,
    private val headers: Headers,
) {

    suspend fun videosFromUrl(url: String, quality: String): List<Video> {
        return runCatching {
            val refHeaders = headers.newBuilder()
                .set("Referer", url)
                .build()

            client.newCall(GET(url, refHeaders))
                .awaitSuccess().use { it.body.string() }

            val parsedUrl = url.toHttpUrlOrNull() ?: return emptyList()
            val embedId = parsedUrl.pathSegments.lastOrNull { it.isNotBlank() }
                ?: Regex("""embed[=/]([A-Za-z0-9]+)""").find(url)?.groupValues?.get(1)
                ?: return emptyList()

            val apiUrl = "${parsedUrl.scheme}://${parsedUrl.host}/api/source/$embedId"
            val body = FormBody.Builder()
                .add("r", "https://vegamovies.foo/")
                .add("d", parsedUrl.host)
                .build()

            val apiHeaders = headers.newBuilder()
                .set("Referer", url)
                .set("Origin", "${parsedUrl.scheme}://${parsedUrl.host}")
                .set("X-Requested-With", "XMLHttpRequest")
                .build()

            val apiResponse = client.newCall(POST(apiUrl, apiHeaders, body))
                .awaitSuccess().use { it.body.string() }

            Regex("""["']file["']\s*:\s*["']([^"']+)["'][\s\S]*?["']label["']\s*:\s*["']([^"']+)["']""")
                .findAll(apiResponse)
                .map { match ->
                    val fileUrl = match.groupValues[1].replace("\\/", "/")
                    val label = match.groupValues[2]
                    Video(
                        url = fileUrl,
                        quality = "$quality · $label",
                        videoUrl = fileUrl,
                        headers = headers.newBuilder()
                            .set("Referer", url)
                            .build(),
                    )
                }.toList()
        }.getOrDefault(emptyList())
    }
}
