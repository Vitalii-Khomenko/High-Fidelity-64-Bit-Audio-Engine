package com.aiproject.musicplayer.podcast

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import com.aiproject.musicplayer.NativeStreams
import com.aiproject.musicplayer.diag.ErrorLog
import com.aiproject.musicplayer.library.Playable
import com.aiproject.musicplayer.net.Http
import com.aiproject.musicplayer.net.HttpStatusException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.util.concurrent.ConcurrentHashMap

/**
 * Plays episodes while they download. The file is fetched where the player
 * reads (HTTP ranges), so a resume an hour into an episode starts as fast as
 * the beginning. A completely fetched episode stays in the cache (1 GiB,
 * least recently used first) and is not fetched again.
 */
object EpisodeCache {
    private const val DIR = "podcasts"
    private const val EXT = ".audio"
    private const val PART = ".part"
    private const val MAX_CACHE_BYTES = 1L shl 30
    private const val MAX_EPISODE_BYTES = 2L shl 30
    private const val START_BYTES = 64L * 1024L
    /** A jump ahead of the current download by less than this is waited for. */
    private const val NEAR_BYTES = 256L * 1024L
    private const val GIVE_UP_MS = 60_000L
    private const val STALL_SECONDS = 75
    private const val POLL_MS = 20L
    private const val STREAM_RELEASE_DELAY_MS = 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val streams = ConcurrentHashMap<String, Stream>()

    private class Stream(val id: String, val url: String, val part: File, val target: File) {
        val ranges = RangeSet()
        /** Completed with the size, or -1 when it is unknown (the whole file must come first). */
        val size = CompletableDeferred<Long>()
        val done = CompletableDeferred<Boolean>()
        @Volatile var streamId = 0L
        @Volatile var error: Exception? = null
        @Volatile var connection: HttpURLConnection? = null
        @Volatile var abandoned = false
        lateinit var job: Job
    }

    private fun dir(context: Context) = File(context.cacheDir, DIR)
    private fun cached(context: Context, id: String) = File(dir(context), id + EXT)

    /** What the engine opens for an episode: the downloaded file, the cached one, or one still arriving. */
    suspend fun resolve(context: Context, id: String, url: String, allowStream: Boolean = true): Playable = withContext(Dispatchers.IO) {
        require(EpisodeUri.isValidId(id))
        EpisodeDownloads.file(context, id).takeIf { it.isFile }?.let { return@withContext Playable(Uri.fromFile(it)) }
        val target = cached(context, id)
        if (target.isFile && streams[id] == null) {
            target.setLastModified(System.currentTimeMillis())
            return@withContext Playable(Uri.fromFile(target))
        }
        var stream = streams.computeIfAbsent(id) { start(context, id, url) }
        if (stream.job.isCancelled) {
            stream.done.await()   // left and came back: its last read is still unwinding
            stream = streams.computeIfAbsent(id) { start(context, id, url) }
        }
        val size = stream.size.await()
        // The NDK extractor (M4A) follows a growing file from Android 9 on; MP3 always works.
        if (allowStream && size > 0 && canStream(url)) {
            val enough = minOf(size, START_BYTES)
            while (stream.ranges.endFrom(0L) < enough && !stream.done.isCompleted) delay(POLL_MS)
            if (!stream.done.isCompleted) return@withContext Playable(Uri.fromFile(stream.part), stream.streamId, Uri.fromFile(target))
        }
        if (!stream.done.await()) throw stream.error ?: IOException("the download failed")
        Playable(Uri.fromFile(target))
    }

    private fun canStream(url: String): Boolean {
        val name = url.substringBefore('?').lowercase()
        val mp4 = name.endsWith(".m4a") || name.endsWith(".mp4") || name.endsWith(".m4b")
        return !mp4 || Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
    }

    /** Why the last stream of an episode broke; forgotten when it is opened again. */
    private val errors = ConcurrentHashMap<String, String>()

    /** The decoder also stops when the network fails for good: then this says why. */
    fun lastError(id: String): String? = errors[id]

    /** Stops streams of episodes that are no longer played. */
    fun retainOnly(id: String?) {
        for ((key, stream) in streams) if (key != id && !stream.done.isCompleted) {
            stream.abandoned = true
            stream.job.cancel()
            // An engine that waits for bytes stops waiting now, not when the network call returns.
            if (stream.streamId != 0L) NativeStreams.progress(stream.streamId, stream.ranges.endFrom(0L), 2)
            // Closing a TLS connection writes to the network: not on the caller's (main) thread.
            scope.launch { runCatching { stream.connection?.disconnect() } }
        }
    }

    /** Moves an episode that is (or is just being) fetched completely to [destination]. False when it is not here. */
    suspend fun handOver(context: Context, id: String, destination: File): Boolean = withContext(Dispatchers.IO) {
        streams[id]?.done?.await()
        val file = cached(context, id)
        file.isFile && file.renameTo(destination)   // an open descriptor stays valid
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun start(context: Context, id: String, url: String): Stream {
        val folder = dir(context).apply { mkdirs() }
        errors.remove(id)
        val stream = Stream(id, url, File(folder, id + PART), cached(context, id))
        // ATOMIC: cancelled before it began to run, it must still reach the finally below,
        // or everybody who waits for this stream would wait for ever.
        stream.job = scope.launch(start = CoroutineStart.ATOMIC) {
            var ok = false
            try {
                currentCoroutineContext().ensureActive()
                prune(folder)
                Fetcher(stream).run()
                ok = stream.part.renameTo(stream.target)
                if (!ok) stream.error = IOException("cannot store the episode")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                stream.error = e
                ErrorLog.warn("podcast", "streaming ${url.substringBefore('?')} stopped after ${stream.ranges.total} bytes", e)
            } finally {
                stream.error?.let { errors[id] = it.message ?: it.toString() }
                val streamId = stream.streamId
                if (streamId != 0L) NativeStreams.progress(streamId, stream.ranges.endFrom(0L), if (ok) 1 else 2)
                if (!ok) stream.part.delete()
                streams.remove(id, stream)
                stream.size.complete(-1L)
                stream.done.complete(ok)
                // Decoders hold their own reference; a late open still finds it.
                if (streamId != 0L) scope.launch { delay(STREAM_RELEASE_DELAY_MS); NativeStreams.release(streamId) }
            }
        }
        return stream
    }

    /** Downloads one episode, jumping to wherever the engine waits for data. */
    private class Fetcher(private val stream: Stream) {
        private var url = candidates(stream.url).first()
        /** Where the redirects led: later ranges come from the same copy (each request may get other adverts). */
        private var finalUrl: String? = null
        private var size = -1L
        private var ranged = false

        suspend fun run() {
            RandomAccessFile(stream.part, "rw").use { file ->
                file.setLength(0L)
                var at = 0L
                var attempt = 0
                var restarts = 0
                var lastData = SystemClock.elapsedRealtime()
                val addresses = candidates(stream.url)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    try {
                        val next = fetch(file, at) { lastData = SystemClock.elapsedRealtime(); attempt = 0 } ?: return
                        at = next
                        continue
                    } catch (e: IOException) {
                        currentCoroutineContext().ensureActive()
                        val expired = finalUrl != null
                        finalUrl = null
                        val started = size > 0
                        if (!started && addresses.last() != url) {
                            url = addresses.last()   // https did not answer: as the feed has it
                            continue
                        }
                        if (e is HttpStatusException && e.isPermanent && !expired) throw e
                        if (SystemClock.elapsedRealtime() - lastData > GIVE_UP_MS) throw e
                        if (!started && ++restarts > 3) throw e
                        if (started && !ranged) throw e   // no way to continue where it broke
                        delay((1000L * ++attempt).coerceAtMost(5_000L))
                        if (started) at = stream.ranges.nextGap(at, size) ?: return
                    }
                }
            }
        }

        /** Fetches from [from]; returns where to go on, or null when everything is there. */
        private suspend fun fetch(file: RandomAccessFile, from: Long, onData: () -> Unit): Long? {
            val http = Http.open(finalUrl ?: url, mapOf("Range" to "bytes=$from-", "Accept-Encoding" to "identity")) {
                stream.connection = it
                if (stream.abandoned) throw CancellationException("abandoned")
            }
            try {
                currentCoroutineContext().ensureActive()
                val code = http.responseCode
                if (code != HttpURLConnection.HTTP_PARTIAL && code != HttpURLConnection.HTTP_OK) throw HttpStatusException(code, url)
                val partial = code == HttpURLConnection.HTTP_PARTIAL
                val total = if (partial) contentRangeTotal(http.getHeaderField("Content-Range"), from) else http.contentLengthLong
                if (total > MAX_EPISODE_BYTES) throw IOException("the episode is too large")
                if (size < 0) begin(file, total, partial, http.contentType.orEmpty())
                else if (total != size || !partial) throw ChangedException()
                finalUrl = http.url.toString()
                return receive(file, http, if (partial) from else 0L, onData)
            } finally {
                stream.connection = null
                http.disconnect()
            }
        }

        private fun begin(file: RandomAccessFile, total: Long, partial: Boolean, type: String) {
            if (type.startsWith("text/html", ignoreCase = true)) throw IOException("a web page instead of audio")
            ranged = partial && total > 0
            size = total
            if (total > 0) {
                if (stream.part.parentFile!!.usableSpace < total + MIN_FREE_BYTES) throw IOException("not enough free storage")
                file.setLength(total)   // sparse: takes room only as it fills
                stream.streamId = NativeStreams.create(total)
                NativeStreams.setStallSeconds(stream.streamId, STALL_SECONDS)
                if (stream.abandoned) throw CancellationException("abandoned")   // between the two checks of retainOnly()
            }
            stream.size.complete(total)
        }

        private suspend fun receive(file: RandomAccessFile, http: HttpURLConnection, from: Long, onData: () -> Unit): Long? {
            val buffer = ByteArray(32 * 1024)
            var at = from
            val stop = if (size > 0) stream.ranges.nextStart(at, size) else Long.MAX_VALUE
            http.inputStream.use { input ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) {
                        if (size < 0) return null.also { if (at == 0L) throw IOException("an empty answer") }
                        if (at >= size) return stream.ranges.nextGap(0L, size)
                        throw IOException("the connection ended early")
                    }
                    if (size > 0 && at + n > size) throw IOException("more data than announced")
                    if (at + n > MAX_EPISODE_BYTES) throw IOException("the episode is too large")
                    file.seek(at)
                    file.write(buffer, 0, n)
                    stream.ranges.add(at, at + n)
                    if (stream.streamId != 0L) NativeStreams.addRange(stream.streamId, at, at + n)
                    at += n
                    onData()
                    if (size <= 0) continue
                    // Into a part that is already there: go to the next gap.
                    if (at >= stop) return stream.ranges.nextGap(at, size)
                    if (!ranged) continue
                    // The engine waits elsewhere (a seek, or the index at the end of an M4A): go there.
                    val wanted = NativeStreams.wanted(stream.streamId)
                    if (wanted >= 0 && (wanted < at || wanted > at + NEAR_BYTES)) {
                        val missing = stream.ranges.endFrom(wanted)
                        if (missing < size && (missing < at || missing > at + NEAR_BYTES)) return missing
                    }
                }
            }
        }
    }

    private class ChangedException : IOException("the server sent a different file")

    private const val MIN_FREE_BYTES = 50L shl 20

    /** https first; many feeds still say http although the server has both. */
    fun candidates(url: String): List<String> =
        if (url.startsWith("http://", ignoreCase = true)) listOf("https://" + url.substring(7), url) else listOf(url)

    /** The total in "bytes 100-199/1000"; -1 when unknown. Refuses an answer that starts elsewhere than [from]. */
    fun contentRangeTotal(header: String?, from: Long): Long {
        val match = CONTENT_RANGE.matchEntire(header.orEmpty().trim()) ?: throw IOException("bad Content-Range")
        if (match.groupValues[1].toLongOrNull() != from) throw IOException("the server sent another range")
        return match.groupValues[2].toLongOrNull() ?: -1L
    }

    private val CONTENT_RANGE = Regex("bytes (\\d+)-\\d+/(\\d+|\\*)", RegexOption.IGNORE_CASE)

    /** Parts nobody is writing, and the oldest episodes over the budget. */
    private fun prune(folder: File) {
        val files = folder.listFiles()?.filter { it.isFile } ?: return
        files.filter { it.name.endsWith(PART) && streams[it.name.removeSuffix(PART)] == null }.forEach { it.delete() }
        val episodes = files.filter { it.name.endsWith(EXT) }.sortedBy { it.lastModified() }
        var total = episodes.sumOf { it.length() }
        for (file in episodes) {
            if (total <= MAX_CACHE_BYTES) return
            val bytes = file.length()
            if (file.delete()) total -= bytes
        }
    }
}
