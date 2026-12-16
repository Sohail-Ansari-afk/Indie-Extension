package eu.kanade.tachiyomi.animeextension.en.animeverse

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
data class AnimeEntryDto(
    val category: String? = null,
    val image: String? = null,
    val language: String? = null,
    val rating: JsonElement? = null,
    val timestamp: Long? = null,
)

@Serializable
data class MetaCacheEntryDto(
    val p: String? = null,
    val b: String? = null,
    val r: JsonElement? = null,
)

@Serializable
data class QualityLinkDto(
    val link: String? = null,
    val dl_link: String? = null,
    val server: JsonElement? = null,
    val time: Long? = null,
)

@Serializable
data class AudioTrackListDto(
    val tracks: List<AudioTrackDto>? = null,
)

@Serializable
data class AudioTrackDto(
    val audio_link: String? = null,
    val default: JsonElement? = null,
    val lang: String? = null,
    val name: String? = null,
)

@Serializable
data class SubtitleDto(
    val url: String? = null,
    val label: String? = null,
    val lang: String? = null,
)

@Serializable
data class ConvertResponseDto(
    val results: Map<String, String>? = null,
)

@Serializable
data class KitsuSearchDto(
    val data: List<KitsuAnimeDto>? = null,
)

@Serializable
data class KitsuAnimeDto(
    val attributes: KitsuAttributesDto? = null,
)

@Serializable
data class KitsuAttributesDto(
    val synopsis: String? = null,
    val description: String? = null,
    val status: String? = null,
    val averageRating: String? = null,
    val posterImage: KitsuPosterDto? = null,
)

@Serializable
data class KitsuPosterDto(
    val large: String? = null,
    val original: String? = null,
    val medium: String? = null,
)
