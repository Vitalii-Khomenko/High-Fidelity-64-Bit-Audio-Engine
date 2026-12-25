package com.aiproject.musicplayer.podcast

import com.aiproject.musicplayer.net.Http
import com.aiproject.musicplayer.playback.Track

/** A podcast (its id is Apple's collection id). */
data class Show(val id: String, val title: String, val author: String, val artUrl: String)

data class Episode(
    val id: String,
    val title: String,
    val showId: String,
    val showTitle: String,
    val url: String,
    val artUrl: String,
    val durationMs: Long,
    /** ISO 8601 as delivered ("2026-12-24T05:00:00Z"): sorts as text. */
    val released: String,
    val description: String,
) {
    /** "2026-12-24" */
    val date: String get() = released.take(10)

    fun toTrack() = Track(
        uri = EpisodeUri.of(id, url), title = title, folder = showTitle, artist = showTitle, durationMs = durationMs, artUrl = artUrl,
    )
}

/**
 * Track URI of an episode: "podcast:<id>:<address>". The id keys progress,
 * downloads and "heard"; the address may change without losing them.
 */
object EpisodeUri {
    private const val PREFIX = "podcast:"

    /** Ids become file names and preference keys: digits only. */
    fun isValidId(id: String): Boolean = id.length in 1..20 && id.all { it in '0'..'9' }

    fun of(id: String, url: String): String = "$PREFIX$id:$url"

    fun id(trackUri: String): String? {
        if (!trackUri.startsWith(PREFIX)) return null
        return trackUri.substring(PREFIX.length).substringBefore(':').takeIf(::isValidId)
    }

    fun url(trackUri: String): String? {
        val id = id(trackUri) ?: return null
        return trackUri.substring(PREFIX.length + id.length).removePrefix(":").takeIf(Http::isWeb)
    }
}

/** How far an episode was heard. */
data class Progress(val positionMs: Long, val durationMs: Long) {
    val fraction: Float get() = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
}
