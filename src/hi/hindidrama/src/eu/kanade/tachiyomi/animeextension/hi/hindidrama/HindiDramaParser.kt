package eu.kanade.tachiyomi.animeextension.hi.hindidrama

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * Pure parsing layer for hindidrama.net.
 * No network here, so it can be unit-tested with saved HTML.
 */
object HindiDramaParser {

    const val BASE_URL = "https://hindidrama.net"

    val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    fun headers(referer: String = "$BASE_URL/") = mapOf(
        "User-Agent" to UA,
        "Referer" to referer,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9,hi;q=0.8",
    )

    private fun cleanUrl(raw: String): String = raw.replace("\\/", "/").replace("\\u002F", "/").trim()

    private fun resolveUrl(raw: String, base: String = BASE_URL): String? {
        val cleaned = cleanUrl(raw)
        if (cleaned.isBlank()) return null
        return when {
            cleaned.startsWith("https://") || cleaned.startsWith("http://") -> cleaned
            cleaned.startsWith("//") -> "https:$cleaned"
            cleaned.startsWith("/") -> BASE_URL + cleaned
            else -> base.trimEnd('/') + "/" + cleaned
        }
    }

    // ---------------------------------------------------------------- listing

    data class Entry(
        val title: String,
        val url: String,
        val poster: String?,
        val type: String,
        val year: String?,
        val rating: String?,
    )

    /** Two card templates exist: `a.card` (new) and `.course-box` (the /new page). */
    fun parseListing(doc: Document): List<Entry> {
        val out = ArrayList<Entry>()
        for (card in doc.select("a.card")) out += cardToEntry(card)
        for (card in doc.select("div.course-box")) courseBoxToEntry(card)?.let { out += it }
        return out.distinctBy { it.url }
    }

    private fun cardToEntry(card: Element): Entry {
        val href = card.absUrl("href").ifBlank { card.attr("href") }
        val title = card.attr("title").ifBlank {
            card.selectFirst("h3")?.text().orEmpty()
        }.trim()
        return Entry(
            title = title,
            url = href,
            poster = card.selectFirst("img")?.absUrl("src")?.ifBlank { null },
            type = card.selectFirst("span.pill")?.text()?.trim() ?: "Drama",
            year = card.selectFirst("div.info-b span")?.text()?.trim(),
            rating = card.selectFirst("span.rate")?.text()
                ?.replace("★", "")?.trim(),
        )
    }

    private fun courseBoxToEntry(box: Element): Entry? {
        val link = box.selectFirst("h4 a") ?: box.selectFirst("a[href]") ?: return null
        val href = link.absUrl("href").ifBlank { link.attr("href") }
        if (href.isBlank()) return null
        return Entry(
            title = link.text().trim(),
            url = href,
            poster = box.selectFirst("img")?.absUrl("src")?.ifBlank { null },
            type = box.selectFirst("div.badge")?.text()?.trim() ?: "Drama",
            year = null,
            rating = null,
        )
    }

    /** "Page 2 of 11" or a `Next` link. */
    fun hasNextPage(doc: Document): Boolean {
        val marker = doc.selectFirst("div.sec-head small")?.text()
        if (marker != null) {
            val m = Regex("Page (\\d+) of (\\d+)").find(marker)
            if (m != null) return m.groupValues[1].toInt() < m.groupValues[2].toInt()
        }
        return doc.select("nav.pager a").any { it.text().equals("Next", true) }
    }

    /** Total page count when the site exposes it, else null. */
    fun pageCount(doc: Document): Int? = doc.selectFirst("div.sec-head small")?.text()
        ?.let { Regex("Page \\d+ of (\\d+)").find(it)?.groupValues?.get(1)?.toInt() }

    // ---------------------------------------------------------------- details

    data class Details(
        val title: String,
        val poster: String?,
        val description: String,
        val genres: List<String>,
        val status: String,
        val year: String?,
        val type: String,
        val rating: String?,
        val views: String?,
        val episodes: List<Episode>,
    )

    data class Episode(
        val name: String,
        val url: String,
        val number: Float,
        val uploadDate: Long?,
    )

    fun parseDetails(doc: Document, pageUrl: String): Details {
        val h1 = doc.selectFirst("h1")
        val title = (h1?.ownText() ?: doc.title())
            .replace(Regex("\\s*Watch\\s*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s*Hindi Dubbed\\s*", RegexOption.IGNORE_CASE), " ")
            .trim()

        val episodes = parseEpisodes(doc)
        val isMovie = doc.selectFirst("div.fact b:contains(Episodes)") == null ||
            pageUrl.contains("movie", true) ||
            doc.selectFirst("section#player-sec") != null

        val status = when {
            pageUrl.contains("complete", true) -> "Completed"
            isMovie -> "Completed"
            else -> "Ongoing"
        }

        return Details(
            title = title,
            poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
                ?.ifBlank { null }
                ?: doc.selectFirst("img[src*=themoviedb]")?.absUrl("src")?.ifBlank { null },
            description = doc.selectFirst("p.desc")?.text()?.trim().orEmpty(),
            genres = doc.select("span.chip")
                .filterNot { it.hasClass("star") }
                .map { it.text().trim() }
                .filter { it.isNotEmpty() },
            status = status,
            year = factValue(doc, "Year")
                ?: Regex("\\((\\d{4})\\)").find(h1?.text().orEmpty())?.groupValues?.get(1),
            type = if (isMovie) "Movie" else "Drama",
            rating = doc.selectFirst("span.chip.star")?.text()
                ?.replace("★", "")?.trim()
                ?: doc.selectFirst("span.rate")?.text()?.replace("★", "")?.trim(),
            views = factValue(doc, "Views"),
            episodes = episodes,
        )
    }

    private fun factValue(doc: Document, label: String): String? = doc.selectFirst("div.fact b:contains($label)")?.parent()?.selectFirst("span")?.text()?.trim()

    fun parseEpisodes(doc: Document): List<Episode> {
        val out = ArrayList<Episode>()
        for (a in doc.select("div.eps a[href]")) {
            val url = a.absUrl("href").ifBlank { a.attr("href") }
            if (url.isBlank()) continue
            val label = a.attr("title").ifBlank { a.text() }.trim()
            val num = Regex("-e(\\d+)").find(url)?.groupValues?.get(1)?.toFloatOrNull()
                ?: Regex("Episode\\s*(\\d+)", RegexOption.IGNORE_CASE)
                    .find(label)?.groupValues?.get(1)?.toFloatOrNull()
                ?: (out.size + 1).toFloat()
            out += Episode(label.ifBlank { "Episode ${num.toInt()}" }, url, num, null)
        }
        return out.sortedBy { it.number }
    }

    // ----------------------------------------------------------------- videos

    data class Video(val quality: String, val url: String, val headers: Map<String, String>)

    /** The player page is an iframe target: /embed/tvshow_srv?search=<slug> */
    fun embedUrl(doc: Document, pageUrl: String): String? {
        val html = cleanUrl(doc.outerHtml())

        val direct = Regex("""current\s*=\s*["']([^"']+)["']""")
            .find(html)?.groupValues?.get(1)
        if (!direct.isNullOrBlank()) {
            return resolveUrl(direct)
        }

        val embedPath = Regex("""(/embed/(?:tvshow_srv|movie_srv)\?search=[^"'&\s<>]+)""")
            .find(html)?.groupValues?.get(1)
        if (!embedPath.isNullOrBlank()) {
            return resolveUrl(embedPath)
        }

        val slug = pageUrl.trimEnd('/').substringAfterLast('/')
        return if (slug.isNotBlank()) "$BASE_URL/embed/movie_srv?search=$slug" else null
    }

    /**
     * The embed page holds `var sources = {"1":"https://...", ...}` plus
     * `<button class="srv" data-id="1" title="Lulu">` labels.
     */
    fun parseSources(embedHtml: String, referer: String): List<Video> {
        val labels = HashMap<String, String>()
        val embedDoc = Jsoup.parse(embedHtml)
        for (btn in embedDoc.select("button.srv[data-id]")) {
            val id = btn.attr("data-id").trim()
            val label = btn.attr("title").ifBlank { btn.text() }.trim()
            if (id.isNotEmpty() && label.isNotEmpty()) {
                labels[id] = label
            }
        }

        val block = Regex("""var\s+sources\s*=\s*(\{.*?\})\s*;""", RegexOption.DOT_MATCHES_ALL)
            .find(embedHtml)?.groupValues?.get(1) ?: return emptyList()

        val out = ArrayList<Video>()
        for (m in Regex(""""(\d+)"\s*:\s*"([^"]+)"""").findAll(block)) {
            val id = m.groupValues[1]
            val url = cleanUrl(m.groupValues[2])
            if (!url.startsWith("http")) continue
            val label = labels[id] ?: "Server $id"
            out += Video(label, url, headers(referer))
        }
        return out
    }

    // ------------------------------------------------------------------ urls

    fun popularUrl(page: Int) = "$BASE_URL/trending?page=$page"

    fun latestUrl(page: Int) = "$BASE_URL/new?page=$page"

    fun searchUrl(query: String, page: Int) = "$BASE_URL/search.php?q=${java.net.URLEncoder.encode(query, "UTF-8")}&page=$page"

    fun filterUrl(
        path: String,
        sort: String?,
        genre: String?,
        year: String?,
        page: Int,
    ): String {
        val params = buildList {
            if (!sort.isNullOrBlank()) add("sort=$sort")
            if (!genre.isNullOrBlank()) add("genre=" + java.net.URLEncoder.encode(genre, "UTF-8"))
            if (!year.isNullOrBlank()) add("year=$year")
            add("page=$page")
        }
        return "$BASE_URL/$path?${params.joinToString("&")}"
    }
}
