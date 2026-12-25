package com.aiproject.musicplayer.net

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class HttpTest {
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val base = "http://127.0.0.1:${server.localPort}"
    private val requests = java.util.Collections.synchronizedList(mutableListOf<List<String>>())

    init {
        thread(isDaemon = true) {
            while (true) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                socket.use {
                    val reader = it.getInputStream().bufferedReader()
                    val lines = generateSequence { reader.readLine()?.takeIf(String::isNotEmpty) }.toList()
                    requests += lines
                    val path = lines.first().split(' ')[1]
                    val answer = when {
                        path.startsWith("/hop/") -> {
                            val left = path.removePrefix("/hop/").toInt()
                            "HTTP/1.1 302 Found\r\nLocation: ${if (left > 0) "/hop/${left - 1}" else "/end"}\r\n"
                        }
                        path == "/end" -> "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n"
                        path == "/file" -> "HTTP/1.1 302 Found\r\nLocation: file:///etc/passwd\r\n"
                        else -> "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n"
                    }
                    it.getOutputStream().write((answer + "Connection: close\r\n\r\n" + if (path == "/end") "audio" else "").toByteArray())
                }
            }
        }
    }

    @After fun close() = server.close()

    @Test
    fun `long redirect chains are followed with the headers`() {
        val c = Http.open("$base/hop/12", mapOf("Range" to "bytes=0-"))
        assertEquals(200, c.responseCode)
        assertEquals("$base/end", c.url.toString())
        c.disconnect()
        assertEquals(14, requests.size)
        assertTrue(requests.all { r -> r.any { it == "Range: bytes=0-" } && r.none { it.startsWith("Referer") } })
    }

    @Test
    fun `endless redirects and other schemes are refused`() {
        assertThrows(IOException::class.java) { Http.open("$base/hop/30") }
        assertThrows(IOException::class.java) { Http.open("$base/file") }
        assertThrows(IOException::class.java) { Http.open("file:///etc/passwd") }
    }

    @Test
    fun `bytes are bounded and errors carry the status`() {
        assertArrayEquals("audio".toByteArray(), Http.bytes("$base/end", 5))
        assertThrows(IOException::class.java) { Http.bytes("$base/end", 4) }
        val e = assertThrows(HttpStatusException::class.java) { Http.bytes("$base/none", 10) }
        assertEquals(404, e.code)
        assertTrue(e.isPermanent)
    }
}
