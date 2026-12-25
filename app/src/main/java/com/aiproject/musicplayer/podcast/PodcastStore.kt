package com.aiproject.musicplayer.podcast

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * What the app remembers about podcasts: subscriptions, downloaded episodes,
 * how far each episode was heard and which are finished. Only on the phone.
 */
class PodcastStore private constructor(context: Context) {
    private val prefs = context.getSharedPreferences("podcasts", Context.MODE_PRIVATE)
    private val progressPrefs = context.getSharedPreferences("podcast_progress", Context.MODE_PRIVATE)

    private val _subscriptions = MutableStateFlow(decodeShows(prefs.getString(KEY_SUBSCRIPTIONS, null)))
    val subscriptions: StateFlow<List<Show>> = _subscriptions.asStateFlow()

    private val _downloads = MutableStateFlow(decodeEpisodes(prefs.getString(KEY_DOWNLOADS, null)))
    /** Downloaded episodes, newest download first. */
    val downloads: StateFlow<List<Episode>> = _downloads.asStateFlow()

    private val _heard = MutableStateFlow(prefs.getStringSet(KEY_HEARD, emptySet()).orEmpty().toSet())
    val heard: StateFlow<Set<String>> = _heard.asStateFlow()

    private val _progress = MutableStateFlow(loadProgress())
    val progress: StateFlow<Map<String, Progress>> = _progress.asStateFlow()

    private val _seen = MutableStateFlow(loadSeen())
    /** Per show: the date up to which its episodes were looked at; later ones are "new". */
    val seen: StateFlow<Map<String, String>> = _seen.asStateFlow()

    fun isSubscribed(showId: String): Boolean = _subscriptions.value.any { it.id == showId }

    fun setSubscribed(show: Show, subscribed: Boolean) {
        val others = _subscriptions.value.filter { it.id != show.id }
        val now = if (subscribed) (others + show).sortedBy { it.title.lowercase() } else others
        _subscriptions.value = now
        prefs.edit().putString(KEY_SUBSCRIPTIONS, encodeShows(now)).apply()
    }

    /** The user opened the show: nothing up to [released] is new any more. */
    fun markSeen(showId: String, released: String) {
        if (released.isEmpty() || released <= _seen.value[showId].orEmpty()) return
        _seen.value += showId to released
        prefs.edit().putString(KEY_SEEN + showId, released).apply()
    }

    /** Two downloads can finish at once, on their own threads, while the user deletes a third. */
    @Synchronized
    fun addDownload(episode: Episode) = saveDownloads(listOf(episode) + _downloads.value.filter { it.id != episode.id })

    @Synchronized
    fun removeDownload(id: String) = saveDownloads(_downloads.value.filter { it.id != id })

    private fun saveDownloads(episodes: List<Episode>) {
        _downloads.value = episodes
        prefs.edit().putString(KEY_DOWNLOADS, encodeEpisodes(episodes)).apply()
    }

    fun saveProgress(id: String, progress: Progress) {
        _progress.value += id to progress
        progressPrefs.edit().putString(id, "${progress.positionMs}/${progress.durationMs}").apply()
    }

    fun setHeard(id: String, heard: Boolean) {
        val now = if (heard) _heard.value + id else _heard.value - id
        if (heard) {
            _progress.value -= id
            progressPrefs.edit().remove(id).apply()
        }
        if (now == _heard.value) return
        _heard.value = now
        prefs.edit().putStringSet(KEY_HEARD, HashSet(now)).apply()
    }

    private fun loadProgress(): Map<String, Progress> = progressPrefs.all.mapNotNull { (id, value) ->
        val parts = (value as? String)?.split('/') ?: return@mapNotNull null
        val position = parts.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null
        id to Progress(position, parts.getOrNull(1)?.toLongOrNull() ?: 0L)
    }.toMap()

    private fun loadSeen(): Map<String, String> = prefs.all
        .filterKeys { it.startsWith(KEY_SEEN) }
        .mapNotNull { (key, value) -> (value as? String)?.let { key.removePrefix(KEY_SEEN) to it } }.toMap()

    companion object {
        private const val KEY_SUBSCRIPTIONS = "subscriptions"
        private const val KEY_DOWNLOADS = "downloads"
        private const val KEY_HEARD = "heard"
        private const val KEY_SEEN = "seen_"

        @Volatile private var instance: PodcastStore? = null

        fun get(context: Context): PodcastStore =
            instance ?: synchronized(this) { instance ?: PodcastStore(context.applicationContext).also { instance = it } }

        fun encodeShows(shows: List<Show>): String = JSONArray().apply {
            shows.forEach { put(JSONObject().put("id", it.id).put("title", it.title).put("author", it.author).put("art", it.artUrl)) }
        }.toString()

        fun decodeShows(json: String?): List<Show> = objects(json).mapNotNull { o ->
            val id = o.optString("id").takeIf(EpisodeUri::isValidId) ?: return@mapNotNull null
            Show(id, o.optString("title"), o.optString("author"), o.optString("art"))
        }

        fun encodeEpisodes(episodes: List<Episode>): String = JSONArray().apply {
            episodes.forEach {
                put(
                    JSONObject().put("id", it.id).put("title", it.title).put("showId", it.showId).put("show", it.showTitle)
                        .put("url", it.url).put("art", it.artUrl).put("durationMs", it.durationMs).put("released", it.released)
                        .put("description", it.description),
                )
            }
        }.toString()

        fun decodeEpisodes(json: String?): List<Episode> = objects(json).mapNotNull { o ->
            val id = o.optString("id").takeIf(EpisodeUri::isValidId) ?: return@mapNotNull null
            Episode(
                id, o.optString("title"), o.optString("showId"), o.optString("show"), o.optString("url"), o.optString("art"),
                o.optLong("durationMs", 0L), o.optString("released"), o.optString("description"),
            )
        }

        private fun objects(json: String?): List<JSONObject> {
            if (json.isNullOrBlank()) return emptyList()
            return try {
                val array = JSONArray(json)
                (0 until array.length()).mapNotNull { array.optJSONObject(it) }
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
}
