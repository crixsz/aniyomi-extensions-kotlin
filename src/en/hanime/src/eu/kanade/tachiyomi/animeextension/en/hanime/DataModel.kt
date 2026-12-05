package eu.kanade.tachiyomi.animeextension.en.hanime

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

data class SearchParameters(
    val includedTags: List<String>,
    val blackListedTags: List<String>,
    val brands: List<String>,
    val tagsMode: String,
    val orderBy: String,
    val ordering: String,
)

/** Wrapper around the v11 search response: `GET {guest_api}/api/v11/search_hvs`. */
@Serializable
data class SearchResponse(
    val data: List<HitsModel> = emptyList(),
)

@Serializable
data class HitsModel(
    val id: Long? = null,
    val name: String = "",
    @SerialName("search_titles")
    val searchTitles: String? = null,
    val slug: String? = null,
    val description: String? = null,
    val views: Long? = null,
    @SerialName("poster_url")
    val posterUrl: String? = null,
    @SerialName("cover_url")
    val coverUrl: String? = null,
    val brand: String? = null,
    @SerialName("brand_id")
    val brandId: Long? = null,
    val likes: Long? = null,
    val dislikes: Long? = null,
    val downloads: Long? = null,
    val tags: List<String> = emptyList(),
    @SerialName("created_at")
    val createdAt: String? = null,
    @SerialName("released_at")
    val releasedAt: String? = null,
    @SerialName("created_at_unix")
    val createdAtUnix: Long? = null,
    @SerialName("released_at_unix")
    val releasedAtUnix: Long? = null,
)

/**
 * Decrypted payload of the `x-token` header returned by
 * `POST /api/v11/handshake`. Source URLs are relative paths that must be
 * resolved against [Hanime.baseUrl].
 */
@Serializable
data class HandshakePayload(
    @SerialName("is_preroll_enabled")
    val isPrerollEnabled: Boolean? = null,
    val probability: Double? = null,
    @SerialName("preroll_url")
    val prerollUrl: String? = null,
    @SerialName("ad_variant")
    val adVariant: String? = null,
    val sources: List<HandshakeSource> = emptyList(),
)

@Serializable
data class HandshakeSource(
    val src: String = "",
    val type: String? = null,
    val height: Int? = null,
    val width: Long? = null,
    val label: String? = null,
    /** "normal" for playable streams, "promotion" for ad/premium placeholders. */
    val kind: String? = null,
)
