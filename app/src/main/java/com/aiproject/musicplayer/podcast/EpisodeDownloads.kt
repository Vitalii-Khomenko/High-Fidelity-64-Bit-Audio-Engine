package com.aiproject.musicplayer.podcast

import android.content.Context
import com.aiproject.musicplayer.diag.ErrorLog
import com.aiproject.musicplayer.net.Http
import com.aiproject.musicplayer.net.HttpStatusException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.util.concurrent.ConcurrentHashMap

sealed interface DownloadState {
    /** Waiting or running; [percent] is -1 while the size is unknown. */
    data class Running(val percent: Int) : DownloadState
    data class Failed(val reason: String) : DownloadState
}

/**
 * Episodes kept on the phone until the user deletes them (files/podcasts).
 * Two at a time; a broken connection continues where it stopped. While any
 * runs, [PodcastDownloadService] keeps the process alive. Android's own
 * DownloadManager is no option: it gives up after 5 redirects.
 */
object EpisodeDownloads {
    private const val DIR = "podcasts"
    private const val MAX_BYTES = 2L shl 30
    private const val MIN_FREE_BYTES = 200L shl 20
    private const val ATTEMPTS = 6

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val slots = Semaphore(2)
    /** Per episode the last thing started (a download or a deletion): the next one waits for it. */
    private val jobs = ConcurrentHashMap<String, Task>()
    /** Sizes of unfinished parts, so a retry continues them. After a restart of the app it begins anew. */
    private val partSizes = ConcurrentHashMap<String, Long>()
    private val _states = MutableStateFlow<Map<String, DownloadState>>(emptyMap())
    val states: StateFlow<Map<String, DownloadState>> = _states.asStateFlow()

    private class Task {
        lateinit var job: Job
        @Volatile var cancelled = false
        @Volatile var connection: HttpURLConnection? = null
    }

    /** Runs [block] after whatever is still going on with the files of [id]. Call from the main thread. */
    private fun enqueue(id: String, block: suspend (Task) -> Unit) {
        val before = jobs[id]
        val task = Task()
        task.job = scope.launch {
            before?.job?.join()
            block(task)
        }
        jobs[id] = task
        task.job.invokeOnCompletion { jobs.remove(id, task) }
    }

    fun file(context: Context, id: String) = File(File(context.filesDir, DIR), "$id.audio")
    private fun part(context: Context, id: String) = File(File(context.filesDir, DIR), "$id.part")

    /** Call from the UI (the foreground service may only start from there). */
    fun start(context: Context, episode: Episode) {
        val app = context.applicationContext
        if (_states.value[episode.id] is DownloadState.Running) return
        set(episode.id, DownloadState.Running(-1))
        enqueue(episode.id) { task ->
            try {
                slots.withPermit { fetch(app, episode, task) }
                PodcastStore.get(app).addDownload(episode)
                set(episode.id, null)
            } catch (e: CancellationException) {
                part(app, episode.id).delete()   // cancel() has already cleared the state
                partSizes.remove(episode.id)
                throw e
            } catch (e: Exception) {
                ErrorLog.warn("podcast", "download of \"${episode.title}\" failed", e)
                set(episode.id, DownloadState.Failed(e.message ?: e.toString()))
            }
        }
        PodcastDownloadService.start(app)
    }

    fun cancel(id: String) {
        set(id, null)
        val task = jobs[id] ?: return
        task.cancelled = true
        task.job.cancel()
        // Closing a TLS connection writes to the network: not on the main thread.
        scope.launch { runCatching { task.connection?.disconnect() } }
    }

    fun delete(context: Context, id: String) {
        val app = context.applicationContext
        PodcastStore.get(app).removeDownload(id)
        enqueue(id) { file(app, id).delete() }   // an episode that plays keeps its open file
    }

    private fun set(id: String, state: DownloadState?) = _states.update { if (state == null) it - id else it + (id to state) }

    /** Only while it is still wanted: a cancelled download may report once more. */
    private fun progress(id: String, percent: Int) =
        _states.update { if (it[id] is DownloadState.Running) it + (id to DownloadState.Running(percent)) else it }

    private suspend fun fetch(context: Context, episode: Episode, task: Task) {
        require(EpisodeUri.isValidId(episode.id))
        val target = file(context, episode.id)
        target.parentFile?.mkdirs()
        if (target.isFile) return
        // Being streamed, or streamed completely before: take that file.
        if (EpisodeCache.handOver(context, episode.id, target)) return
        val part = part(context, episode.id)
        val urls = EpisodeCache.candidates(episode.url)
        var url = urls.first()
        var attempt = 0
        var size = partSizes[episode.id] ?: -1L
        if (size < 0) part.delete()   // nothing to tell whether it still fits
        while (true) {
            currentCoroutineContext().ensureActive()
            val before = part.length()
            try {
                append(url, part, size, task, onSize = { size = it; partSizes[episode.id] = it }) { percent -> progress(episode.id, percent) }
                if (!part.renameTo(target)) throw IOException("cannot store the episode")
                partSizes.remove(episode.id)
                return
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                if (e is RestartException) { part.delete(); size = -1L }
                if (part.length() > before) attempt = 0   // it moved on: keep trying
                if (++attempt >= ATTEMPTS || (e is HttpStatusException && e.isPermanent && url == urls.last())) throw e
                url = urls[attempt % urls.size]
                delay((2_000L * attempt).coerceAtMost(15_000L))
            }
        }
    }

    /** The file on the server is not the one the part came from. */
    private class RestartException : IOException("the server sent a different file")

    /** Continues [part] from its end to the end of the episode. */
    private suspend fun append(url: String, part: File, knownSize: Long, task: Task, onSize: (Long) -> Unit, onPercent: (Int) -> Unit) {
        val from = part.length()
        val headers = buildMap {
            put("Accept-Encoding", "identity")
            if (from > 0) put("Range", "bytes=$from-")
        }
        val http = Http.open(url, headers) {
            task.connection = it
            if (task.cancelled) throw CancellationException("cancelled")
        }
        try {
            val code = http.responseCode
            if (code == 416) throw RestartException()
            val resumed = code == HttpURLConnection.HTTP_PARTIAL && from > 0
            if (!resumed && code != HttpURLConnection.HTTP_OK) throw HttpStatusException(code, url)
            if (http.contentType.orEmpty().startsWith("text/html", ignoreCase = true)) throw IOException("a web page instead of audio")
            val total = if (resumed) EpisodeCache.contentRangeTotal(http.getHeaderField("Content-Range"), from) else http.contentLengthLong
            if (resumed && total != knownSize) throw RestartException()
            onSize(total)
            if (total > MAX_BYTES) throw IOException("the episode is too large")
            if (total > 0 && part.parentFile!!.usableSpace < total - (if (resumed) from else 0L) + MIN_FREE_BYTES) {
                throw IOException("not enough free storage")
            }
            var done = if (resumed) from else 0L
            var shown = -2
            FileOutputStream(part, resumed).use { output ->
                http.inputStream.use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        done += n
                        if (done > MAX_BYTES) throw IOException("the episode is too large")
                        output.write(buffer, 0, n)
                        val percent = if (total > 0) (done * 100 / total).toInt().coerceAtMost(100) else -1
                        if (percent != shown) { shown = percent; onPercent(percent) }
                    }
                }
            }
            if (done == 0L) throw IOException("an empty answer")
            if (total > 0 && done != total) throw IOException("the connection ended early")
        } finally {
            task.connection = null
            http.disconnect()
        }
    }
}
