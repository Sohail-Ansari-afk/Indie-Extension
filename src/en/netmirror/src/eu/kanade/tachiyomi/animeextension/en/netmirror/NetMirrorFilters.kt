package eu.kanade.tachiyomi.animeextension.en.netmirror

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

object NetMirrorFilters {

    open class UriPartFilter(
        displayName: String,
        val vals: Array<Pair<String, String>>,
    ) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
    }

    class SortFilter : UriPartFilter("Sort by", SORT_OPTIONS)

    class CategoryFilter : UriPartFilter("Category", CATEGORY_OPTIONS)

    fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Note: Filters apply when search query is empty"),
        CategoryFilter(),
        SortFilter(),
    )

    val SORT_OPTIONS: Array<Pair<String, String>> = arrayOf(
        Pair("Popular", "popular"),
        Pair("New / Latest", "new"),
        Pair("Top Rated", "rating"),
    )

    val DEFAULT_CATEGORY_ENTRIES: List<String> = listOf(
        "Landing Page (All)",
        "Hindi Movies",
        "Hindi Web Series",
        "South Movies in Hindi",
        "Hollywood Movies",
        "Hollywood in Hindi",
        "English TV Shows",
        "English Series in Hindi",
        "Korean Dramas",
        "K-Dramas in Hindi",
        "Tamil Movies",
        "Telugu Movies",
        "Malayalam Movies",
        "Anime Series",
        "Anime in Hindi",
        "Anime Movies",
        "Anime Movies in Hindi",
        "Studio Ghibli",
    )

    val DEFAULT_CATEGORY_VALUES: List<String> = listOf(
        "home",
        "hindi-movies",
        "hindi-web-series",
        "south-indian-movies-in-hindi",
        "hollywood-movies",
        "hollywood-movies-in-hindi",
        "english-tv-shows",
        "english-web-series-in-hindi",
        "korean-dramas",
        "korean-dramas-in-hindi",
        "tamil-movies",
        "telugu-movies",
        "malayalam-movies",
        "anime",
        "anime-in-hindi",
        "anime-movies",
        "anime-movies-in-hindi",
        "studio-ghibli-movies",
    )

    val CATEGORY_OPTIONS: Array<Pair<String, String>> = arrayOf(
        Pair("Landing Page (All)", "home"),
        // Anime & Animation
        Pair("Anime Series", "anime"),
        Pair("Anime in Hindi", "anime-in-hindi"),
        Pair("Anime Movies", "anime-movies"),
        Pair("Anime Movies in Hindi", "anime-movies-in-hindi"),
        Pair("Studio Ghibli", "studio-ghibli-movies"),
        Pair("Animated Movies in Hindi", "animated-movies-in-hindi"),
        Pair("Disney & Pixar", "disney-pixar-movies"),
        // Bollywood & Indian
        Pair("Hindi Movies", "hindi-movies"),
        Pair("Hindi Web Series", "hindi-web-series"),
        Pair("Hindi TV Serials", "hindi-tv-serials"),
        Pair("Indian Crime Series", "indian-crime-thriller-series"),
        Pair("Bollywood Action", "bollywood-action-movies"),
        Pair("Bollywood Comedy", "bollywood-comedy-movies"),
        Pair("Bollywood Romance", "bollywood-romantic-movies"),
        Pair("Bollywood Thrillers", "bollywood-thriller-movies"),
        Pair("Bollywood Horror", "bollywood-horror-movies"),
        // Regional & South
        Pair("South Movies in Hindi", "south-indian-movies-in-hindi"),
        Pair("Telugu Movies", "telugu-movies"),
        Pair("Telugu in Hindi", "telugu-movies-in-hindi"),
        Pair("Tamil Movies", "tamil-movies"),
        Pair("Tamil in Hindi", "tamil-movies-in-hindi"),
        Pair("Malayalam Movies", "malayalam-movies"),
        Pair("Malayalam in Hindi", "malayalam-movies-in-hindi"),
        Pair("Kannada Movies", "kannada-movies"),
        Pair("Kannada in Hindi", "kannada-movies-in-hindi"),
        Pair("Punjabi Movies", "punjabi-movies"),
        Pair("Marathi Movies", "marathi-movies"),
        // Hollywood & Global
        Pair("Hollywood Movies", "hollywood-movies"),
        Pair("Hollywood in Hindi", "hollywood-movies-in-hindi"),
        Pair("English TV Shows", "english-tv-shows"),
        Pair("English Series in Hindi", "english-web-series-in-hindi"),
        Pair("Korean Dramas", "korean-dramas"),
        Pair("K-Dramas in Hindi", "korean-dramas-in-hindi"),
        Pair("Korean Movies", "korean-movies"),
        Pair("Korean Movies in Hindi", "korean-movies-in-hindi"),
        Pair("Chinese Dramas", "chinese-dramas"),
        Pair("C-Dramas in Hindi", "chinese-dramas-in-hindi"),
        Pair("Turkish Dramas", "turkish-dramas"),
        // Franchises & Genres (Movies)
        Pair("Marvel Movies", "marvel-movies"),
        Pair("DC Movies", "dc-movies"),
        Pair("Superhero Movies", "superhero-movies"),
        Pair("Action Movies", "action-movies"),
        Pair("Comedy Movies", "comedy-movies"),
        Pair("Horror Movies", "horror-movies"),
        Pair("Thriller Movies", "thriller-movies"),
        Pair("Romantic Movies", "romantic-movies"),
        Pair("Sci-Fi Movies", "sci-fi-movies"),
        Pair("Crime Movies", "crime-movies"),
        Pair("Mystery Movies", "mystery-movies"),
        Pair("War Movies", "war-movies"),
        Pair("Family Movies", "family-movies"),
        Pair("Documentaries", "documentaries"),
        Pair("Zombie Movies", "zombie-movies"),
        Pair("Time Travel Movies", "time-travel-movies"),
        Pair("Heist Movies", "heist-movies"),
        Pair("Serial Killer Movies", "serial-killer-movies"),
        Pair("Space Movies", "space-movies"),
        Pair("Martial Arts Movies", "martial-arts-movies"),
        Pair("Dystopian Movies", "dystopian-movies"),
        Pair("True Story Movies", "true-story-movies"),
        // Genres (Series)
        Pair("Crime TV Shows", "crime-tv-shows"),
        Pair("Sci-Fi & Fantasy TV", "sci-fi-fantasy-series"),
        Pair("Action & Adventure TV", "action-adventure-series"),
        Pair("Comedy TV Shows", "comedy-tv-shows"),
        Pair("Kids TV Shows", "kids-tv-shows"),
    )
}
