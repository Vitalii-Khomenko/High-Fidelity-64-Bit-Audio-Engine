package com.aiproject.musicplayer.library

import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Reads at most [limit] bytes (InputStream.readNBytes needs API 33), so a
 * wrong or hostile file (a huge picture, an audio file picked as text) is
 * never read whole into memory.
 */
internal fun InputStream.readAtMost(limit: Int): ByteArray {
    val out = ByteArrayOutputStream(minOf(limit, 64 * 1024))
    val buffer = ByteArray(16 * 1024)
    while (out.size() < limit) {
        val n = read(buffer, 0, minOf(buffer.size, limit - out.size()))
        if (n < 0) break
        out.write(buffer, 0, n)
    }
    return out.toByteArray()
}

/** The whole stream if it is at most [limit] bytes, otherwise null (reads at most limit + 1). */
internal fun InputStream.readAllWithin(limit: Int): ByteArray? {
    val bytes = readAtMost(limit + 1)
    return if (bytes.size > limit) null else bytes
}
