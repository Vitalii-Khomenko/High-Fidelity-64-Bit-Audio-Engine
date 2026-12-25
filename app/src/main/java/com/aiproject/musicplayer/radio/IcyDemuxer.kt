package com.aiproject.musicplayer.radio

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

/**
 * Takes the song titles out of a SHOUTcast / Icecast stream. After every
 * [interval] audio bytes the server inserts one length byte (in units of 16)
 * and that much text: `StreamTitle='Artist - Song';`. Left in, it would be
 * heard as a click. [interval] 0 means the stream has none.
 */
class IcyDemuxer(private val interval: Int, private val onTitle: (String) -> Unit) {
    private var audioLeft = interval
    private var metadataLeft = -1          // -1: audio, 0: the length byte comes next, > 0: text bytes missing
    private val metadata = java.io.ByteArrayOutputStream()

    /**
     * Moves the audio bytes of [data] (its first [length]) to its front and
     * returns how many there are.
     */
    fun process(data: ByteArray, length: Int): Int {
        if (interval <= 0) return length
        var read = 0
        var written = 0
        while (read < length) {
            when {
                metadataLeft < 0 -> {
                    val n = minOf(audioLeft, length - read)
                    if (read != written) System.arraycopy(data, read, data, written, n)
                    read += n
                    written += n
                    audioLeft -= n
                    if (audioLeft == 0) metadataLeft = 0
                }
                metadataLeft == 0 -> {
                    metadataLeft = (data[read++].toInt() and 0xFF) * 16
                    if (metadataLeft == 0) endMetadata()
                }
                else -> {
                    val n = minOf(metadataLeft, length - read)
                    metadata.write(data, read, n)
                    read += n
                    metadataLeft -= n
                    if (metadataLeft == 0) {
                        title(metadata.toByteArray())?.let(onTitle)
                        endMetadata()
                    }
                }
            }
        }
        return written
    }

    private fun endMetadata() {
        metadata.reset()
        metadataLeft = -1
        audioLeft = interval
    }

    companion object {
        private const val KEY = "StreamTitle='"
        private const val MAX_TITLE = 300

        /** The title in a metadata block; "" when the station sends an empty one, null when it has none. */
        fun title(block: ByteArray): String? {
            val end = block.indexOf(0.toByte()).let { if (it < 0) block.size else it }
            val text = decode(block.copyOf(end))
            val from = text.indexOf(KEY).takeIf { it >= 0 }?.plus(KEY.length) ?: return null
            // Titles contain apostrophes: the value ends at "';", or at the last quote.
            val to = text.indexOf("';", from).takeIf { it >= 0 } ?: text.lastIndexOf('\'').takeIf { it >= from } ?: text.length
            return text.substring(from, to).filterNot { it.isISOControl() }.trim().take(MAX_TITLE)
        }

        /** UTF-8 when it is valid, else Latin-1 (older stations). */
        private fun decode(bytes: ByteArray): String = try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            String(bytes, Charsets.ISO_8859_1)
        }
    }
}
