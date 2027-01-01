package eu.kanade.tachiyomi.animeextension.en.netmirror

import kotlinx.serialization.Serializable

// ============================== Catalog / Browse ===============================

@Serializable
class CategoryResponseDto(
    val cards: List<CardDto> = emptyList(),
    val hasMore: Boolean = false,
    val page: Int = 1,
)

@Serializable
class CardDto(
    val id: String = "",
    val type: String = "",
    val title: String = "",
    val year: String? = null,
    val rating: Double? = null,
    val genres: List<String> = emptyList(),
    val poster: String? = null,
    val backdrop: String? = null,
    val dp: String? = null,
    val overview: String? = null,
    val tm: Int? = null,
)

// ============================== Season Episodes ===============================

@Serializable
class SeasonResponseDto(
    val episodes: List<SeasonEpisodeDto> = emptyList(),
)

@Serializable
class SeasonEpisodeDto(
    val ep: Int = 0,
    val name: String = "",
    val overview: String? = null,
    val still: String? = null,
    val runtime: Int? = null,
    val air: String? = null,
)

// ============================== Smart Catalog (Server 0) ===============================

@Serializable
class SmartCatalogDto(
    val ok: Boolean = false,
    val catalogId: String = "",
    val channels: List<SmartChannelDto> = emptyList(),
)

@Serializable
class SmartChannelDto(
    val id: String = "",
    val label: String = "",
    val status: String = "",
    val streams: List<SmartStreamDto> = emptyList(),
)

@Serializable
class SmartStreamDto(
    val id: String = "",
    val language: String = "",
    val quality: String = "",
    val height: Int = 0,
    val format: String = "",
    val container: String? = null,
    val vcodec: String? = null,
    val acodec: String? = null,
)

@Serializable
class SmartGrantRequestDto(
    val catalogId: String,
    val channelId: String,
    val streamId: String,
)

@Serializable
class SmartGrantResponseDto(
    val ok: Boolean = false,
    val playUrl: String? = null,
)

// ============================== DL Links API ===============================

@Serializable
class DlLinksResponseDto(
    val ok: Boolean = false,
    val partial: Boolean = false,
    val links: List<DlLinkDto> = emptyList(),
)

@Serializable
class DlLinkDto(
    val q: String = "",
    val src: String = "",
    val lang: String = "",
    val size: String = "",
    val k: String = "",
)

@Serializable
class DlGoResponseDto(
    val ok: Boolean = false,
    val error: String? = null,
    val url: String? = null,
    val direct: String? = null,
)

// ============================== PlayAPI (Server 8) ===============================

@Serializable
class PlayApiResponseDto(
    val success: Boolean = false,
    val streams: List<PlayApiStreamDto> = emptyList(),
)

@Serializable
class PlayApiStreamDto(
    val name: String = "",
    val title: String = "",
    val url: String = "",
    val quality: String? = null,
    val provider: String? = null,
    val headers: Map<String, String>? = null,
    val subtitles: List<PlayApiSubtitleDto> = emptyList(),
)

@Serializable
class PlayApiSubtitleDto(
    val url: String = "",
    val lang: String = "",
)

// ============================== Aoneroom / Download Info ===============================

@Serializable
class AoneroomResolveDto(
    val ok: Boolean = false,
    val subjectId: String? = null,
    val detailPath: String? = null,
    val dubs: List<AoneroomDubDto> = emptyList(),
)

@Serializable
class AoneroomDubDto(
    val subjectId: String = "",
    val lanName: String = "",
    val lanCode: String = "",
    val detailPath: String = "",
)

@Serializable
class DownloadInfoDto(
    val ok: Boolean = false,
    val qualities: List<DownloadQualityDto> = emptyList(),
    val captions: List<DownloadCaptionDto> = emptyList(),
)

@Serializable
class DownloadQualityDto(
    val res: Int = 0,
    val size: Long = 0L,
    val url: String = "",
    val raw: String = "",
    val codec: String? = null,
)

@Serializable
class DownloadCaptionDto(
    val lang: String = "",
    val name: String = "",
    val url: String = "",
    val raw: String = "",
)
