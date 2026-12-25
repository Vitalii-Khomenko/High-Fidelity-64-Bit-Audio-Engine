package com.aiproject.musicplayer.net

import com.aiproject.musicplayer.BuildConfig
import com.aiproject.musicplayer.library.readAllWithin
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** An answer other than the one asked for. */
class HttpStatusException(val code: Int, url: String) : IOException("HTTP $code from ${url.substringBefore('?')}") {
    /** Asking again will not help (except "too many requests" and time-outs). */
    val isPermanent: Boolean get() = code in 400..499 && code != 408 && code != 429
}

/**
 * GET requests to radio, podcast and picture servers.
 *
 * Redirects are followed here, not by HttpURLConnection: podcast links pass
 * through many counting services (more than its limit of 5) and change between
 * http and https, which it refuses to follow.
 */
object Http {
    private const val MAX_REDIRECTS = 20
    private val USER_AGENT = "HiFiPlayer/${BuildConfig.VERSION_NAME} (Android)"

    fun isWeb(url: String): Boolean =
        url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true)

    /**
     * Opens [url] and returns the connection with its answer read. The caller
     * disconnects it. [onConnection] sees every connection before it blocks, so
     * another thread can abort it.
     */
    fun open(
        url: String,
        headers: Map<String, String> = emptyMap(),
        connectTimeoutMs: Int = 10_000,
        readTimeoutMs: Int = 20_000,
        onConnection: (HttpURLConnection) -> Unit = {},
    ): HttpURLConnection {
        var target = URL(url)
        repeat(MAX_REDIRECTS) {
            if (!isWeb(target.toString())) throw IOException("not a web address")
            val connection = target.openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = connectTimeoutMs
                connection.readTimeout = readTimeoutMs
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.setRequestProperty("User-Agent", USER_AGENT)
                headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
                onConnection(connection)
                val location = if (connection.responseCode in REDIRECTS) connection.getHeaderField("Location") else null
                if (location == null) return connection
                target = URL(target, location)
            } catch (e: Throwable) {
                connection.disconnect()
                throw e
            }
            connection.disconnect()
        }
        throw IOException("too many redirects")
    }

    /** The body of [url], at most [limit] bytes. */
    fun bytes(url: String, limit: Int): ByteArray {
        val connection = open(url)
        try {
            if (connection.responseCode != HttpURLConnection.HTTP_OK) throw HttpStatusException(connection.responseCode, url)
            return connection.inputStream.use { it.readAllWithin(limit) } ?: throw IOException("the answer is too large")
        } finally {
            connection.disconnect()
        }
    }

    private val REDIRECTS = setOf(301, 302, 303, 307, 308)
}
