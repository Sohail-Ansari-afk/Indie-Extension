package eu.kanade.tachiyomi.animeextension.en.vegamovies

import kotlinx.serialization.Serializable

@Serializable
data class GofileAccountDto(
    val data: GofileAccountData? = null,
)

@Serializable
data class GofileAccountData(
    val token: String? = null,
)

@Serializable
data class GofileContentDto(
    val data: GofileContentData? = null,
)

@Serializable
data class GofileContentData(
    val children: Map<String, GofileChild>? = null,
)

@Serializable
data class GofileChild(
    val name: String? = null,
    val link: String? = null,
)

@Serializable
data class FastDlResponseDto(
    val ok: Boolean = false,
    val url: String? = null,
    val error: String? = null,
)
