package fr.groggy.racecontrol.tv.f1tv

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass

/**
 * A Tiled Media (TME) manifest: the endpoint that the `player_tm` PLAY answer
 * points to does not return a media manifest, it returns this catalog of
 * self-signed feed manifests. Each feed is one channel (commentary, cam, data,
 * car cam, ...); the main feeds have no `optionality`, the optional overlay
 * feeds use `optional-on-stream-failure`.
 */
@JsonClass(generateAdapter = true)
data class F1TvTmeManifest(
    @param:Json(name = "metadata") val metadata: Metadata? = null,
    @param:Json(name = "feeds") val feeds: List<Feed>? = null
) {
    @JsonClass(generateAdapter = true)
    data class Metadata(
        @param:Json(name = "content_id") val contentId: Long? = null
    )

    @JsonClass(generateAdapter = true)
    data class Feed(
        @param:Json(name = "url") val url: String? = null,
        @param:Json(name = "optionality") val optionality: String? = null,
        @param:Json(name = "metadata") val metadata: FeedMetadata? = null
    ) {
        @JsonClass(generateAdapter = true)
        data class FeedMetadata(
            @param:Json(name = "channel_id") val channelId: Long? = null
        )
    }
}
