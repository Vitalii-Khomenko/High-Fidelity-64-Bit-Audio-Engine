package com.aiproject.musicplayer.podcast

import com.aiproject.musicplayer.net.Http
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Apple's public podcast directory (no key, no account). The search words and
 * podcast ids are all it learns. Blocking: call on an I/O thread.
 */
object PodcastApi {
    private const val BASE = "https://itunes.apple.com/"
    private const val MAX_ANSWER_BYTES = 8 shl 20
    private const val MAX_TEXT = 4_000

    fun searchShows(query: String): List<Show> =
        shows(get("search?media=podcast&limit=25&entity=podcast&term=${encode(query)}"))

    fun searchEpisodes(query: String): List<Episode> =
        episodes(get("search?media=podcast&limit=25&entity=podcastEpisode&term=${encode(query)}"))

    /** The newest episodes of a show, newest first. */
    fun episodesOf(showId: String, limit: Int): List<Episode> {
        require(EpisodeUri.isValidId(showId))
        return episodes(get("lookup?id=$showId&entity=podcastEpisode&limit=$limit")).sortedByDescending { it.released }
    }

    private fun get(path: String): String = String(Http.bytes(BASE + path, MAX_ANSWER_BYTES), Charsets.UTF_8)

    private fun encode(text: String): String = URLEncoder.encode(text.trim().take(200), "UTF-8")

    fun shows(json: String): List<Show> = results(json).mapNotNull { o ->
        val id = o.id("collectionId") ?: return@mapNotNull null
        Show(
            id = id,
            title = o.text("collectionName") ?: return@mapNotNull null,
            author = o.text("artistName").orEmpty(),
            artUrl = o.web("artworkUrl600") ?: o.web("artworkUrl100").orEmpty(),
        )
    }.distinctBy { it.id }

    fun episodes(json: String): List<Episode> = results(json).mapNotNull { o ->
        // A lookup answers with the show itself first: it has no episodeUrl.
        val id = o.id("trackId") ?: return@mapNotNull null
        val url = o.web("episodeUrl") ?: return@mapNotNull null
        Episode(
            id = id,
            title = o.text("trackName") ?: return@mapNotNull null,
            showId = o.id("collectionId").orEmpty(),
            showTitle = o.text("collectionName").orEmpty(),
            url = url,
            artUrl = o.web("artworkUrl600") ?: o.web("artworkUrl160").orEmpty(),
            durationMs = o.optLong("trackTimeMillis", 0L).coerceAtLeast(0L),
            released = o.text("releaseDate").orEmpty(),
            description = o.text("description") ?: o.text("shortDescription").orEmpty(),
        )
    }.distinctBy { it.id }

    /** Throws JSONException when the answer is not JSON; odd entries are skipped. */
    private fun results(json: String): List<JSONObject> {
        val array = JSONObject(json).optJSONArray("results") ?: return emptyList()
        return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
    }

    private fun JSONObject.id(name: String): String? =
        if (isNull(name)) null else optString(name).takeIf(EpisodeUri::isValidId)

    private fun JSONObject.text(name: String): String? =
        if (isNull(name)) null else optString(name).trim().take(MAX_TEXT).ifEmpty { null }

    private fun JSONObject.web(name: String): String? = text(name)?.takeIf(Http::isWeb)
}
