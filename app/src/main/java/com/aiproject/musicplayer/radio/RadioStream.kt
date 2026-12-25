package com.aiproject.musicplayer.radio

import android.os.SystemClock
import com.aiproject.musicplayer.NativeStreams
import com.aiproject.musicplayer.diag.ErrorLog
import com.aiproject.musicplayer.net.Http
import com.aiproject.musicplayer.net.HttpStatusException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.HttpURLConnection

/**
 * One listening session of a station: receives the stream and pushes it to the
 * engine's live buffer ([streamId]). After the first sound a lost connection is
 * re-established into the same buffer, so a short gap in the network is not
 * heard at all and a longer one is only silence.
 */
class RadioStream(
    private val station: RadioStation,
    private val urls: List<String>,
    private val onWorkingUrl: (String) -> Unit,
) {
    val streamId: Long = NativeStreams.liveCreate(PREBUFFER_BYTES)

    private val _title = MutableStateFlow("")
    /** What the station says it is playing ("" when it does not). */
    val title: StateFlow<String> = _title.asStateFlow()

    /** Why the stream ended for good, null while it is running. */
    @Volatile var failure: String? = null
        private set

    private val ready = CompletableDeferred<Boolean>()
    @Volatile private var closed = false
    @Volatile private var connection: HttpURLConnection? = null

    private val job = scope.launch {
        try {
            run()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = e.message ?: e.toString()
        } finally {
            ready.complete(false)
            // What is buffered still plays; then the engine reports the end.
            NativeStreams.liveClose(streamId, closed)
        }
    }

    /** True once enough is buffered to start; false when the station could not be reached. */
    suspend fun awaitReady(): Boolean = ready.await()

    /** Stops receiving and unblocks the engine. Callable from any thread, more than once. */
    fun close() {
        if (closed) return
        closed = true
        job.cancel()
        // Closing a TLS connection writes to the network: not on the caller's (main) thread.
        scope.launch {
            NativeStreams.liveClose(streamId, true)
            runCatching { connection?.disconnect() }
        }
    }

    private suspend fun run() {
        var error: Exception? = null
        var started = false
        // First contact: every address, three rounds.
        for (round in 0..FIRST_RETRIES) {
            for (url in urls) {
                try {
                    receive(url) { started = true; onWorkingUrl(url) }
                } catch (e: IOException) {
                    currentCoroutineContext().ensureActive()
                    error = e
                }
                if (started) {
                    keepReceiving(url)
                    return
                }
            }
            if (round < FIRST_RETRIES) delay(FIRST_RETRY_MS)
        }
        failure = error?.message ?: "no audio received"
        ErrorLog.warn("radio", "${station.name}: cannot connect", error)
    }

    /** Reconnects after the stream broke, until it is closed or nothing came for [GIVE_UP_MS]. */
    private suspend fun keepReceiving(workingUrl: String) {
        var url = workingUrl
        var attempt = 0
        var lastData = SystemClock.elapsedRealtime()
        while (true) {
            delay((1000L * ++attempt).coerceAtMost(MAX_BACKOFF_MS))
            try {
                receive(url) { attempt = 0 }
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                if (attempt == 1) ErrorLog.warn("radio", "${station.name}: ${e.message ?: e}, reconnecting")
            }
            val now = SystemClock.elapsedRealtime()
            if (attempt == 0) {
                lastData = now
            } else {
                if (now - lastData > GIVE_UP_MS) {
                    failure = "the connection was lost"
                    return
                }
                url = urls[(urls.indexOf(url) + 1) % urls.size]
            }
        }
    }

    /** Receives [url] until it ends or fails. [onAudio] runs once, when enough audio for a start has come. */
    private suspend fun receive(url: String, onAudio: () -> Unit) {
        val http = Http.open(
            url, mapOf("Icy-MetaData" to "1", "Accept" to "*/*"),
            connectTimeoutMs = CONNECT_TIMEOUT_MS, readTimeoutMs = READ_TIMEOUT_MS,
        ) {
            connection = it
            if (closed) throw CancellationException("closed")
        }
        try {
            currentCoroutineContext().ensureActive()
            if (http.responseCode != HttpURLConnection.HTTP_OK) throw HttpStatusException(http.responseCode, url)
            val type = http.contentType.orEmpty().lowercase()
            if (type.startsWith("text/") || "json" in type || "mpegurl" in type) throw IOException("not an audio stream ($type)")
            val demuxer = IcyDemuxer(http.getHeaderFieldInt("icy-metaint", 0)) { _title.value = it }
            val buffer = ByteArray(8 * 1024)
            var received = 0L
            http.inputStream.use { input ->
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) throw IOException("the server closed the stream")
                    push(buffer, demuxer.process(buffer, n))
                    val before = received
                    received += n
                    if (before < PREBUFFER_BYTES && received >= PREBUFFER_BYTES) {
                        onAudio()
                        ready.complete(true)
                    }
                }
            }
        } finally {
            connection = null
            http.disconnect()
        }
    }

    private suspend fun push(data: ByteArray, length: Int) {
        var done = 0
        while (done < length) {
            currentCoroutineContext().ensureActive()
            val n = NativeStreams.livePush(streamId, data, done, length - done, PUSH_WAIT_MS)
            if (n < 0) throw CancellationException("closed")
            done += n
        }
    }

    companion object {
        /** About 2 s at 128 kbit/s; also what the decoder wants to see to recognise the format. */
        private const val PREBUFFER_BYTES = 32 * 1024
        private const val CONNECT_TIMEOUT_MS = 8_000
        /** A live stream that stands still this long is dead. */
        private const val READ_TIMEOUT_MS = 12_000
        private const val FIRST_RETRIES = 2
        private const val FIRST_RETRY_MS = 1_000L
        private const val MAX_BACKOFF_MS = 5_000L
        private const val GIVE_UP_MS = 10 * 60_000L
        private const val PUSH_WAIT_MS = 500

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
