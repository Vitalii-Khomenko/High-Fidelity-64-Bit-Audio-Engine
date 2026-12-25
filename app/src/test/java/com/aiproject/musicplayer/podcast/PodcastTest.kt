package com.aiproject.musicplayer.podcast

import com.aiproject.musicplayer.playback.PlayerStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import kotlin.random.Random

class PodcastApiTest {
    @Test
    fun `episodes are read and odd entries skipped`() {
        val json = """{"resultCount":6,"results":[
            {"wrapperType":"track","kind":"podcast","collectionId":77,"collectionName":"The Show","trackId":77},
            {"trackId":1000123456789,"trackName":" First ","collectionId":77,"collectionName":"The Show","episodeUrl":"https://a.example/1.mp3?x=1",
             "trackTimeMillis":1815000,"releaseDate":"2026-12-24T05:00:00Z","artworkUrl600":"https://a.example/600.jpg","description":"About"},
            {"trackId":5,"trackName":"No address","collectionId":77},
            {"trackId":6,"trackName":"Bad address","episodeUrl":"file:///data/x"},
            {"trackId":"../../x","trackName":"Bad id","episodeUrl":"https://a.example/2.mp3"},
            {"trackId":7,"trackName":null,"episodeUrl":"https://a.example/3.mp3"},
            "not an object",
            {"trackId":8,"trackName":"Plain","episodeUrl":"http://a.example/4.mp3","trackTimeMillis":-5,"description":null,"shortDescription":"Short"}
        ]}"""
        val episodes = PodcastApi.episodes(json)
        assertEquals(listOf("1000123456789", "8"), episodes.map { it.id })
        val first = episodes[0]
        assertEquals("First", first.title)
        assertEquals("77", first.showId)
        assertEquals(1_815_000L, first.durationMs)
        assertEquals("2026-12-24", first.date)
        assertEquals("https://a.example/600.jpg", first.artUrl)
        assertEquals(0L, episodes[1].durationMs)
        assertEquals("Short", episodes[1].description)
    }

    @Test
    fun `shows are read once each`() {
        val json = """{"results":[{"collectionId":1,"collectionName":"A","artistName":"X","artworkUrl100":"http://a/1.jpg"},
            {"collectionId":1,"collectionName":"A again"},{"collectionName":"No id"}]}"""
        assertEquals(listOf(Show("1", "A", "X", "http://a/1.jpg")), PodcastApi.shows(json))
        assertEquals(emptyList<Show>(), PodcastApi.shows("""{"errorMessage":"no"}"""))
        assertThrows(org.json.JSONException::class.java) { PodcastApi.shows("<html>") }
    }

    @Test
    fun `stored lists come back unchanged`() {
        val episode = Episode("12", "Title \"q\"", "3", "Show", "https://a/b.mp3", "https://a/c.jpg", 5000, "2026-01-02T03:04:05Z", "Text\nmore")
        assertEquals(listOf(episode), PodcastStore.decodeEpisodes(PodcastStore.encodeEpisodes(listOf(episode))))
        val show = Show("3", "Show", "Author", "https://a/c.jpg")
        assertEquals(listOf(show), PodcastStore.decodeShows(PodcastStore.encodeShows(listOf(show))))
        assertEquals(emptyList<Show>(), PodcastStore.decodeShows("""[{"id":"../x","title":"bad"}, 4]"""))
        assertEquals(emptyList<Show>(), PodcastStore.decodeShows("broken"))
        // The queue keeps the picture.
        assertEquals(listOf(episode.toTrack()), PlayerStore.decodeTracks(PlayerStore.encodeTracks(listOf(episode.toTrack()))))
    }
}

class EpisodeUriTest {
    @Test
    fun `id and address survive`() {
        val uri = EpisodeUri.of("1000", "https://a.example/x:y.mp3?t=1:2")
        assertEquals("1000", EpisodeUri.id(uri))
        assertEquals("https://a.example/x:y.mp3?t=1:2", EpisodeUri.url(uri))
    }

    @Test
    fun `anything else is refused`() {
        assertNull(EpisodeUri.id("https://a.example/x.mp3"))
        assertNull(EpisodeUri.id("podcast:../../etc:https://a"))
        assertNull(EpisodeUri.id("podcast::https://a"))
        assertNull(EpisodeUri.url("podcast:12:file:///data/data/x"))
        assertNull(EpisodeUri.id("podcast:" + "1".repeat(30) + ":https://a"))
    }
}

class RangeSetTest {
    @Test
    fun `gaps are found in order`() {
        val r = RangeSet()
        assertEquals(0L, r.nextGap(0, 100))
        r.add(40, 60)
        assertEquals(60L, r.endFrom(40))
        assertEquals(60L, r.nextGap(50, 100))
        assertEquals(40L, r.nextStart(0, 100))
        r.add(60, 100)
        assertEquals("behind the end: from the front", 0L, r.nextGap(50, 100))
        r.add(0, 40)
        assertNull(r.nextGap(0, 100))
        assertEquals(100L, r.total)
    }

    @Test
    fun `agrees with a plain bitmap`() {
        val random = Random(7)
        repeat(200) {
            val size = 60
            val r = RangeSet()
            val there = BooleanArray(size)
            repeat(12) {
                val from = random.nextInt(size)
                val to = random.nextInt(from, size + 1)
                r.add(from.toLong(), to.toLong())
                for (i in from until to) there[i] = true
                assertEquals(there.count { it }.toLong(), r.total)
                for (at in 0 until size) {
                    val end = (at until size).firstOrNull { !there[it] } ?: size
                    assertEquals(end.toLong(), r.endFrom(at.toLong()))
                    val gap = (at until size).firstOrNull { !there[it] } ?: (0 until size).firstOrNull { !there[it] }
                    assertEquals(gap?.toLong(), r.nextGap(at.toLong(), size.toLong()))
                }
            }
        }
    }
}

class EpisodeCacheRulesTest {
    @Test
    fun `content range must begin where asked`() {
        assertEquals(1000L, EpisodeCache.contentRangeTotal("bytes 100-199/1000", 100))
        assertEquals(-1L, EpisodeCache.contentRangeTotal("bytes 0-199/*", 0))
        assertThrows(java.io.IOException::class.java) { EpisodeCache.contentRangeTotal("bytes 0-199/1000", 100) }
        assertThrows(java.io.IOException::class.java) { EpisodeCache.contentRangeTotal(null, 0) }
        assertThrows(java.io.IOException::class.java) { EpisodeCache.contentRangeTotal("bytes x-y/z", 0) }
    }

    @Test
    fun `https is tried first`() {
        assertEquals(listOf("https://a/b", "http://a/b"), EpisodeCache.candidates("http://a/b"))
        assertEquals(listOf("https://a/b"), EpisodeCache.candidates("https://a/b"))
    }
}
