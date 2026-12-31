package eu.kanade.tachiyomi.animeextension.hi.hindidrama

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * Pure parsing layer for hindidrama.net.
 * No network here, so it can be unit-tested with saved HTML.
 */
object HindiDramaParser {

    const val BASE_URL = "https://hindidrama.net"

    const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    fun headers(referer: String = "$BASE_URL/") = mapOf(
        "User-Agent" to UA,
        "Referer" to referer,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9,hi;q=0.8",
    )

    private fun cleanUrl(raw: String): String = raw
        .replace("\\/", "/")
        .replace("\\u002F", "/")
        .replace("\\u002f", "/")
        .replace("\\u0026", "&")
        .replace("&amp;", "&")
        .trim()

    fun resolveUrl(raw: String, base: String = BASE_URL): String? {
        val cleaned = cleanUrl(raw)
        if (cleaned.isBlank()) return null
        return when {
            cleaned.startsWith("https://") || cleaned.startsWith("http://") -> cleaned
            cleaned.startsWith("//") -> "https:$cleaned"
            cleaned.startsWith("/") -> BASE_URL + cleaned
            else -> base.trimEnd('/') + "/" + cleaned
        }
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    // ---------------------------------------------------------------- listing

    data class Entry(
        val title: String,
        val url: String,
        val poster: String?,
        val type: String,
        val year: String?,
        val rating: String?,
    )

    /**
     * Parses listing pages:
     * - Modern grid: `a.card` (homepage, /trending, /Korean, /Chinese, /Japanese, /search.php)
     * - Legacy grid: `div.course-box` (/new, /latest, /movies, /year/<Y>, /genre/<G>)
     */
    fun parseListing(doc: Document): List<Entry> {
        val out = ArrayList<Entry>()
        for (card in doc.select("a.card")) {
            cardToEntry(card)?.let { out += it }
        }
        for (box in doc.select("div.course-box")) {
            courseBoxToEntry(box)?.let { out += it }
        }
        return out.distinctBy { it.url }
    }

    /**
     * Parses `/search.php` results while ignoring the "Maybe you will like" recommendation grid
     * that the site renders when a query has zero matches (`div.nores`).
     */
    fun parseSearchListing(doc: Document): List<Entry> {
        if (doc.selectFirst("div.nores") != null) return emptyList()

        val out = ArrayList<Entry>()
        for (card in doc.select("a.card")) {
            val sectionHeading = card.parents()
                .firstOrNull { it.tagName() == "section" }
                ?.selectFirst("div.sec-head h2, h2")
                ?.text()
                .orEmpty()
            if (sectionHeading.contains("Maybe you will like", ignoreCase = true)) continue
            cardToEntry(card)?.let { out += it }
        }
        return out.distinctBy { it.url }
    }

    private fun cardToEntry(card: Element): Entry? {
        val href = card.absUrl("href").ifBlank { card.attr("href") }.let { resolveUrl(it) }
            ?: return null
        // Prefer <h3> text (clean title) over `title` attr (which appends " Hindi Dubbed").
        val title = card.selectFirst("h3")?.text()?.trim()
            .takeIf { !it.isNullOrBlank() }
            ?: card.attr("title")
                .replace(Regex("""\s+(?:Hindi|Chinese|Korean|Japanese)\s+Dubbed\s*$""", RegexOption.IGNORE_CASE), "")
                .trim()
        if (title.isBlank()) return null

        val img = card.selectFirst("img")
        val poster = img?.absUrl("src")?.ifBlank { null }
            ?: img?.attr("data-src")?.let { resolveUrl(it) }
            ?: img?.attr("src")?.let { resolveUrl(it) }

        val infoSpans = card.select("div.info-b span")
        val year = infoSpans.map { it.text().trim() }
            .firstOrNull { Regex("""^\d{4}$""").matches(it) }

        return Entry(
            title = title,
            url = href,
            poster = poster,
            type = card.selectFirst("span.pill")?.text()?.trim()?.ifBlank { null } ?: "Drama",
            year = year,
            rating = card.selectFirst("span.rate")?.text()
                ?.replace("★", "")?.trim()?.ifBlank { null },
        )
    }

    private fun courseBoxToEntry(box: Element): Entry? {
        val link = box.selectFirst("h4 a[href]")
            ?: box.select("a[href]").firstOrNull { it.text().isNotBlank() }
            ?: return null
        val href = link.absUrl("href").ifBlank { link.attr("href") }.let { resolveUrl(it) }
            ?: return null
        val title = link.text().trim()
        if (title.isBlank()) return null

        val img = box.selectFirst("img")
        val poster = img?.absUrl("src")?.ifBlank { null }
            ?: img?.attr("data-src")?.let { resolveUrl(it) }
            ?: img?.attr("src")?.let { resolveUrl(it) }

        return Entry(
            title = title,
            url = href,
            poster = poster,
            type = box.selectFirst("div.badge")?.text()?.trim()?.ifBlank { null } ?: "Drama",
            year = Regex("""\((\d{4})\)""").find(title)?.groupValues?.get(1),
            rating = null,
        )
    }

    /** "Page 2 of 11" or a `Next` link in `nav.pager`. */
    fun hasNextPage(doc: Document): Boolean {
        val marker = doc.selectFirst("div.sec-head small")?.text()
        if (marker != null) {
            val m = Regex("""Page\s+(\d+)\s+of\s+(\d+)""", RegexOption.IGNORE_CASE).find(marker)
            if (m != null) {
                val cur = m.groupValues[1].toIntOrNull() ?: 1
                val total = m.groupValues[2].toIntOrNull() ?: 1
                return cur < total
            }
        }
        val pager = doc.selectFirst("nav.pager") ?: return false
        if (pager.select("a").any { it.text().trim().equals("Next", ignoreCase = true) || it.attr("rel").equals("next", true) }) {
            return true
        }
        val current = pager.selectFirst("span.cur")?.text()?.trim()?.toIntOrNull() ?: return false
        val maxPage = pager.select("a[href]")
            .mapNotNull { Regex("""[?&]page=(\d+)""").find(it.attr("href"))?.groupValues?.get(1)?.toIntOrNull() }
            .maxOrNull() ?: return false
        return current < maxPage
    }

    /** Total page count when the site exposes it, else null. */
    fun pageCount(doc: Document): Int? = doc.selectFirst("div.sec-head small")?.text()
        ?.let { Regex("""Page\s+\d+\s+of\s+(\d+)""", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1)?.toIntOrNull() }

    // ---------------------------------------------------------------- details

    data class Details(
        val title: String,
        val poster: String?,
        val description: String,
        val genres: List<String>,
        val status: String,
        val year: String?,
        val country: String?,
        val language: String?,
        val duration: String?,
        val episodeCount: String?,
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
        val rawTitle = h1?.ownText()?.takeIf { it.isNotBlank() } ?: h1?.text() ?: doc.title()
        val title = rawTitle
            .replace(Regex("""^\s*Watch\s+""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*[–-]\s*Episode\s+\d+.*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*(?:Hindi|Chinese|Korean|Japanese)\s+Dubbed.*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*\(\d{4}\)\s*$"""), "")
            .replace(Regex("""\s*\|\s*HindiDrama.*$""", RegexOption.IGNORE_CASE), "")
            .trim()

        val episodes = parseEpisodes(doc)
        val hasEpisodesFact = factValue(doc, "Episodes") != null
        val isMovie = episodes.isEmpty() && (!hasEpisodesFact || doc.selectFirst("section#player-sec") != null)

        val statusFact = factValue(doc, "Status")
        val status = when {
            statusFact != null && statusFact.contains("complete", ignoreCase = true) -> "Completed"
            statusFact != null && statusFact.contains("ongoing", ignoreCase = true) -> "Ongoing"
            isMovie -> "Completed"
            pageUrl.contains("complete", ignoreCase = true) -> "Completed"
            else -> "Ongoing"
        }

        val description = doc.selectFirst("p.desc")?.text()?.trim()?.ifBlank { null }
            ?: doc.select("div.about p").firstOrNull { !it.text().contains("HindiDrama.net", ignoreCase = true) }?.text()?.trim()
                .orEmpty()

        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.let { resolveUrl(it) }
            ?: doc.selectFirst("aside img")?.absUrl("src")?.ifBlank { null }
            ?: doc.selectFirst("img[src*=themoviedb], img[src*=tmdb.org]")?.absUrl("src")?.ifBlank { null }

        val year = factValue(doc, "Year")
            ?: Regex("""\((\d{4})\)""").find(h1?.text().orEmpty())?.groupValues?.get(1)
            ?: doc.select("span.chip").map { it.text().trim() }.firstOrNull { Regex("""^\d{4}$""").matches(it) }

        val views = factValue(doc, "Views")
            ?: doc.select("span.chip").map { it.text().trim() }
                .firstOrNull { it.contains("views", ignoreCase = true) }
                ?.replace(Regex("""\s*views\s*""", RegexOption.IGNORE_CASE), "")
                ?.trim()

        val genres = doc.select("span.chip")
            .filterNot { it.hasClass("star") }
            .map { it.text().trim() }
            .filter {
                it.isNotEmpty() &&
                    !Regex("""^\d{4}$""").matches(it) &&
                    !it.contains("views", ignoreCase = true) &&
                    !Regex("""^\d+\s*(?:h|hr|min|m)(?:\s+\d+\s*(?:min|m))?$""", RegexOption.IGNORE_CASE).matches(it)
            }
            .distinct()

        return Details(
            title = title,
            poster = poster,
            description = description,
            genres = genres,
            status = status,
            year = year,
            country = factValue(doc, "Country"),
            language = factValue(doc, "Language"),
            duration = factValue(doc, "Duration"),
            episodeCount = factValue(doc, "Episodes"),
            type = if (isMovie) "Movie" else "Drama",
            rating = doc.selectFirst("span.chip.star")?.text()
                ?.replace("★", "")?.trim()?.ifBlank { null }
                ?: doc.selectFirst("span.rate")?.text()?.replace("★", "")?.trim()?.ifBlank { null },
            views = views,
            episodes = episodes,
        )
    }

    private fun factValue(doc: Document, label: String): String? = doc.select("div.fact")
        .firstOrNull { it.selectFirst("b")?.text()?.trim().equals(label, ignoreCase = true) }
        ?.selectFirst("span")?.text()?.trim()?.ifBlank { null }

    fun parseEpisodes(doc: Document): List<Episode> {
        val out = ArrayList<Episode>()
        val seen = HashSet<String>()
        for (a in doc.select("div.eps a[href]")) {
            val url = a.absUrl("href").ifBlank { a.attr("href") }.let { resolveUrl(it) } ?: continue
            if (!seen.add(url)) continue
            val rawLabel = a.attr("title").ifBlank { a.text() }.trim()
            val label = rawLabel
                .substringAfterLast("–", rawLabel)
                .trim()
                .ifBlank { a.text().trim() }
            val num = Regex("""-e(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
                .find(url)?.groupValues?.get(1)?.toFloatOrNull()
                ?: Regex("""Episode\s*(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
                    .find(rawLabel)?.groupValues?.get(1)?.toFloatOrNull()
                ?: (out.size + 1).toFloat()
            out += Episode(
                name = label.ifBlank { "Episode ${num.toInt()}" },
                url = url,
                number = num,
                uploadDate = null,
            )
        }
        return out.sortedBy { it.number }
    }

    // ----------------------------------------------------------------- videos

    data class Video(val quality: String, val url: String, val headers: Map<String, String>)

    data class DownloadLink(val label: String, val url: String, val isDirect: Boolean)

    /**
     * Collects all player embed URLs from an episode or movie page:
     * - JS `current = "/embed/..."`
     * - `#servers .srv[data-src]` buttons
     * - Any `/embed/(tvshow_srv|movie_srv)?search=...` path in scripts/HTML
     */
    fun embedUrls(doc: Document, pageUrl: String): List<String> {
        val out = LinkedHashSet<String>()
        val scriptsText = doc.select("script").joinToString("\n") { cleanUrl(it.data()) }

        // 1. #servers buttons
        for (btn in doc.select("#servers .srv[data-src]")) {
            resolveUrl(btn.attr("data-src"))?.let { out += it }
        }

        // 2. JS `var current = "..."`
        for (m in Regex("""current\s*=\s*["']([^"']+)["']""").findAll(scriptsText)) {
            resolveUrl(m.groupValues[1])?.let { out += it }
        }

        // 3. Inline `/embed/(tvshow_srv|movie_srv)?search=...`
        for (m in Regex("""(/embed/(?:tvshow_srv|movie_srv)\?search=[^"'&\s<>]+)""").findAll(scriptsText)) {
            resolveUrl(m.groupValues[1])?.let { out += it }
        }

        if (out.isEmpty()) {
            val html = cleanUrl(doc.outerHtml())
            Regex("""(/embed/(?:tvshow_srv|movie_srv)\?search=[^"'&\s<>]+)""")
                .findAll(html)
                .forEach { resolveUrl(it.groupValues[1])?.let { u -> out += u } }
        }

        if (out.isEmpty()) {
            val slug = pageUrl.trimEnd('/').substringAfterLast('/').substringBefore('?')
            if (slug.isNotBlank()) {
                val endpoint = if (pageUrl.contains("/hindi-dubbed/")) "tvshow_srv" else "movie_srv"
                out += "$BASE_URL/embed/$endpoint?search=$slug"
            }
        }
        return out.toList()
    }

    /** Convenience wrapper returning the primary embed URL. */
    fun embedUrl(doc: Document, pageUrl: String): String? = embedUrls(doc, pageUrl).firstOrNull()

    /** Returns the `/download/tvshow_srv?search=...` link if the page exposes one. */
    fun downloadPageUrl(doc: Document): String? = doc.selectFirst("a.dl[href*=/download/]")
        ?.attr("href")
        ?.let { resolveUrl(it) }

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
        return out.distinctBy { it.url }
    }

    /**
     * Parses `/download/tvshow_srv?search=...` pages:
     * - `.dllist:not(.alts) a[href]` -> primary / direct download links
     * - `.dllist.alts a[href]` -> alternate hoster download pages
     */
    fun parseDownloadLinks(downloadHtml: String): List<DownloadLink> {
        val doc = Jsoup.parse(downloadHtml)
        val out = ArrayList<DownloadLink>()
        val seen = HashSet<String>()

        doc.select("div.dllist:not(.alts) a[href]").forEachIndexed { idx, a ->
            val url = resolveUrl(a.attr("href")) ?: return@forEachIndexed
            if (!url.startsWith("http") || !seen.add(url)) return@forEachIndexed
            val label = a.text().trim().ifBlank { "Direct DL ${idx + 1}" }
            out += DownloadLink(label, url, isDirect = true)
        }

        doc.select("div.dllist.alts a[href]").forEachIndexed { idx, a ->
            val url = resolveUrl(a.attr("href")) ?: return@forEachIndexed
            if (!url.startsWith("http") || !seen.add(url)) return@forEachIndexed
            val label = a.text().trim().ifBlank { "Download ${idx + 1}" }
            out += DownloadLink(label, url, isDirect = false)
        }
        return out
    }

    // ------------------------------------------------------------------ urls

    fun popularUrl(page: Int) = "$BASE_URL/trending?range=week&page=$page"

    fun latestUrl(page: Int) = "$BASE_URL/?page=$page"

    fun searchUrl(
        query: String,
        page: Int,
        type: String? = null,
        sort: String? = null,
    ): String {
        val params = buildList {
            add("q=${encode(query)}")
            if (!type.isNullOrBlank()) add("type=${encode(type)}")
            if (!sort.isNullOrBlank()) add("sort=${encode(sort)}")
            if (page > 1) add("page=$page")
        }
        return "$BASE_URL/search.php?${params.joinToString("&")}"
    }

    fun filterUrl(
        path: String,
        sort: String? = null,
        genre: String? = null,
        year: String? = null,
        range: String? = null,
        page: Int = 1,
    ): String {
        val cleanPath = path.trim('/')
        // Homepage `/` ignores genre/year query params; route to dedicated legacy pages when set.
        if (cleanPath.isEmpty()) {
            if (!genre.isNullOrBlank()) return "$BASE_URL/genre/${encode(genre)}"
            if (!year.isNullOrBlank()) return "$BASE_URL/year/${encode(year)}"
        }
        if (cleanPath.equals("trending", ignoreCase = true)) {
            val r = range?.takeIf { it.isNotBlank() } ?: "week"
            return "$BASE_URL/trending?range=${encode(r)}"
        }
        if (cleanPath.equals("movies", ignoreCase = true) ||
            cleanPath.equals("latest", ignoreCase = true) ||
            cleanPath.equals("new", ignoreCase = true)
        ) {
            return "$BASE_URL/$cleanPath"
        }

        val params = buildList {
            if (!sort.isNullOrBlank()) add("sort=${encode(sort)}")
            if (!genre.isNullOrBlank()) add("genre=${encode(genre)}")
            if (!year.isNullOrBlank()) add("year=${encode(year)}")
            if (page > 1) add("page=$page")
        }
        val base = if (cleanPath.isEmpty()) "$BASE_URL/" else "$BASE_URL/$cleanPath"
        return if (params.isEmpty()) base else "$base?${params.joinToString("&")}"
    }

    val CATEGORIES = arrayOf(
        "All Drama" to "",
        "Trending" to "trending",
        "Korean" to "Korean",
        "Chinese" to "Chinese",
        "Japanese" to "Japanese",
        "Movies" to "movies",
        "Latest Uploads" to "latest",
    )

    val TRENDING_RANGES = arrayOf(
        "This Week" to "week",
        "Today" to "day",
        "This Month" to "month",
        "All Time" to "all",
    )

    val COUNTRIES = arrayOf(
        "All" to "",
        "Korean" to "Korean",
        "Chinese" to "Chinese",
        "Japanese" to "Japanese",
        "Indian" to "Indian",
    )

    val SORTS = arrayOf(
        "Default / Most Relevant" to "",
        "Latest Added" to "latest",
        "Newest Year" to "year",
        "Best Rated" to "best",
        "Most Viewed" to "views",
        "Name A-Z" to "name",
    )

    val GENRES = arrayOf(
        "All" to "",
        "Action" to "Action",
        "Adventure" to "Adventure",
        "Biography" to "Biography",
        "Business" to "Business",
        "Comedy" to "Comedy",
        "Crime" to "Crime",
        "Drama" to "Drama",
        "Family" to "Family",
        "Fantasy" to "Fantasy",
        "Food" to "Food",
        "Game-Show" to "Game-Show",
        "Historical" to "Historical",
        "History" to "History",
        "Horror" to "Horror",
        "Law" to "Law",
        "Life" to "Life",
        "Martial Arts" to "Martial Arts",
        "Mature" to "Mature",
        "Medical" to "Medical",
        "Melodrama" to "Melodrama",
        "Military" to "Military",
        "Music" to "Music",
        "Mystery" to "Mystery",
        "Political" to "Political",
        "Psychological" to "Psychological",
        "Reality" to "Reality",
        "Romance" to "Romance",
        "Sci-Fi" to "Sci-Fi",
        "Sport" to "Sport",
        "Sports" to "Sports",
        "Supernatural" to "Supernatural",
        "Thriller" to "Thriller",
        "War" to "War",
        "Wuxia" to "Wuxia",
        "Youth" to "Youth",
    )

    val YEARS = arrayOf(
        "All" to "",
        "2026" to "2026",
        "2025" to "2025",
        "2024" to "2024",
        "2023" to "2023",
        "2022" to "2022",
        "2021" to "2021",
        "2020" to "2020",
        "2019" to "2019",
        "2018" to "2018",
        "2017" to "2017",
        "2016" to "2016",
        "2015" to "2015",
        "2014" to "2014",
        "2013" to "2013",
        "2012" to "2012",
        "2009" to "2009",
    )
}
