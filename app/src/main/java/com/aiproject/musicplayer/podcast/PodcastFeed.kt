package com.aiproject.musicplayer.podcast

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** Episode lists of shows, kept in memory for ten minutes. */
object PodcastFeed {
    private const val FRESH_MS = 10 * 60_000L
    private const val LATEST_PER_SHOW = 8
    private const val LATEST_TOTAL = 40
    private const val SHOW_EPISODES = 200

    private class Entry(val episodes: List<Episode>, val limit: Int, val at: Long)

    private val cache = java.util.concurrent.ConcurrentHashMap<String, Entry>()
    private val requests = Semaphore(4)

    /** All (up to 200) episodes of a show. Throws when the directory does not answer. */
    suspend fun episodes(showId: String): List<Episode> = load(showId, SHOW_EPISODES, force = false)

    /** The newest episodes across [shows]; shows that cannot be loaded are left out. Null when none could. */
    suspend fun latest(shows: List<Show>, force: Boolean): List<Episode>? = coroutineScope {
        val lists = shows.map { show ->
            async {
                try {
                    load(show.id, LATEST_PER_SHOW, force)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    cache[show.id]?.episodes   // an older list is better than none
                }
            }
        }.awaitAll()
        if (shows.isNotEmpty() && lists.all { it == null }) return@coroutineScope null
        lists.filterNotNull().flatMap { it.take(LATEST_PER_SHOW) }.sortedByDescending { it.released }.take(LATEST_TOTAL)
    }

    private suspend fun load(showId: String, limit: Int, force: Boolean): List<Episode> {
        cache[showId]?.let {
            if (!force && it.limit >= limit && SystemClock.elapsedRealtime() - it.at < FRESH_MS) return it.episodes
        }
        val episodes = requests.withPermit { withContext(Dispatchers.IO) { PodcastApi.episodesOf(showId, limit) } }
        cache[showId] = Entry(episodes, limit, SystemClock.elapsedRealtime())
        return episodes
    }
}
