package eu.kanade.tachiyomi.animeextension.en.vegamovies.extractors

import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient

class HubCloudExtractor(
    private val client: OkHttpClient,
    private val headers: Headers,
) {

    suspend fun videosFromUrl(url: String, quality: String): List<Video> {
        return runCatching {
            val refHeaders = headers.newBuilder()
                .set("Referer", url)
                .set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .build()

            val doc = client.newCall(GET(url, refHeaders)).awaitSuccess()
                .use { it.body.string() }

            val resolvedUrl = extractHubCloudUrl(doc) ?: return emptyList()

            if (".m3u8" in resolvedUrl.lowercase()) {
                val origin = runCatching {
                    url.toHttpUrlOrNull()?.let { "${it.scheme}://${it.host}" }
                }.getOrNull() ?: ""

                val streamHeaders = headers.newBuilder().apply {
                    set("Referer", url)
                    if (origin.isNotBlank()) set("Origin", origin)
                }.build()

                listOf(
                    Video(
                        url = resolvedUrl,
                        quality = quality,
                        videoUrl = resolvedUrl,
                        headers = streamHeaders,
                    ),
                )
            } else {
                listOf(
                    Video(
                        url = resolvedUrl,
                        quality = quality,
                        videoUrl = resolvedUrl,
                        headers = headers.newBuilder()
                            .set("Referer", url)
                            .build(),
                    ),
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun extractHubCloudUrl(html: String): String? {
        // Pattern 1: meta refresh
        Regex("""content=["']0;url=([^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }

        // Pattern 2: window.location.href / window.location =
        Regex("""window\.location(?:\.href)?\s*=\s*["']([^"']+)["']""")
            .find(html)?.groupValues?.get(1)
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }

        // Pattern 3: var url = "..." inside script
        Regex("""(?:var|let|const)\s+(?:url|link|src)\s*=\s*["']([^"']+)["']""")
            .find(html)?.groupValues?.get(1)
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }

        // Pattern 4: direct download anchor
        Regex("""<a[^>]+href=["']([^"']*workers\.dev[^"']+)["']""")
            .find(html)?.groupValues?.get(1)
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }

        // Pattern 5: any workers.dev URL in the page
        Regex("""https://[^"'\s]+\.workers\.dev[^"'\s]*""")
            .find(html)?.value
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }

        return null
    }
}
