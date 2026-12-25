package com.aiproject.musicplayer.radio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream

class IcyDemuxerTest {
    private fun block(text: String, charset: java.nio.charset.Charset = Charsets.UTF_8): ByteArray {
        val bytes = text.toByteArray(charset)
        val units = (bytes.size + 15) / 16
        return byteArrayOf(units.toByte()) + bytes.copyOf(units * 16)
    }

    /** Audio 0, 1, 2, … with a metadata block after every [interval] bytes. */
    private fun stream(interval: Int, vararg blocks: ByteArray): Pair<ByteArray, ByteArray> {
        val audio = ByteArray(interval * (blocks.size + 1)) { it.toByte() }
        val out = ByteArrayOutputStream()
        blocks.forEachIndexed { i, b ->
            out.write(audio, i * interval, interval)
            out.write(b)
        }
        out.write(audio, blocks.size * interval, interval)
        return out.toByteArray() to audio
    }

    @Test
    fun `audio comes out untouched however the network cuts it`() {
        val (bytes, audio) = stream(100, block("StreamTitle='One - A';"), byteArrayOf(0), block("StreamTitle='Two';StreamUrl='http://x/';"))
        for (chunk in listOf(1, 7, 99, 100, 101, 4096)) {
            val titles = mutableListOf<String>()
            val demuxer = IcyDemuxer(100) { titles += it }
            val out = ByteArrayOutputStream()
            for (from in bytes.indices step chunk) {
                val part = bytes.copyOfRange(from, minOf(from + chunk, bytes.size))
                out.write(part, 0, demuxer.process(part, part.size))
            }
            assertArrayEquals("chunk $chunk", audio, out.toByteArray())
            assertEquals(listOf("One - A", "Two"), titles)
        }
    }

    @Test
    fun `a stream without metadata passes through`() {
        val data = ByteArray(500) { it.toByte() }
        assertEquals(500, IcyDemuxer(0) { throw AssertionError() }.process(data, 500))
    }

    @Test
    fun `titles keep apostrophes and old encodings`() {
        fun title(text: String, charset: java.nio.charset.Charset = Charsets.UTF_8) = IcyDemuxer.title(block(text, charset).drop(1).toByteArray())
        assertEquals("Guns N' Roses - Don't Cry", title("StreamTitle='Guns N' Roses - Don't Cry';StreamUrl='';"))
        assertEquals("Björk - Jóga", title("StreamTitle='Björk - Jóga';", Charsets.ISO_8859_1))
        assertEquals("Мумий Тролль", title("StreamTitle='Мумий Тролль';"))
        assertEquals("cut off", title("StreamTitle='cut off"))
        assertEquals("", title("StreamTitle='';"))
        assertNull(title("StreamUrl='http://x/';"))
        assertNull(title(""))
    }
}

class RadioStationsTest {
    @Test
    fun `stations are complete and unique`() {
        val all = RadioStations.all
        assertEquals(32, all.size)
        assertEquals(all.size, all.map { it.id }.toSet().size)
        assertEquals(all.size, all.map { it.name }.toSet().size)
        for (s in all) {
            assertEquals(s, RadioStations.byTrack(s.toTrack().uri))
            assert(s.urls.isNotEmpty() && s.urls.all { it.startsWith("https://") }) { s.name }
        }
        assertNull(RadioStations.byTrack("radio:gone"))
        assertNull(RadioStations.byTrack("file:///x.mp3"))
        assertEquals(RadioCategory.entries.toSet(), all.map { it.category }.toSet())
    }
}
