package com.aiproject.musicplayer.radio

import com.aiproject.musicplayer.playback.Track

enum class RadioCategory { CHILL, HOUSE, BASS, ECLECTIC, WORLD }

/** An internet radio station; [urls] are tried in order. */
data class RadioStation(
    val id: String,
    val name: String,
    val category: RadioCategory,
    val genre: String,
    val brand: String,
    val urls: List<String>,
) {
    fun toTrack() = Track(uri = PREFIX + id, title = name, folder = genre, album = brand)

    companion object {
        private const val PREFIX = "radio:"

        fun idOf(trackUri: String): String? = trackUri.takeIf { it.startsWith(PREFIX) }?.substring(PREFIX.length)
    }
}

/**
 * Independent stations without ads (public, donation or listener funded),
 * played straight from their own servers. The list comes from the
 * technolovers-radio project; each address was checked on 2026-12-25.
 */
object RadioStations {
    val all: List<RadioStation> = buildList {
        soma("Groove Salad", RadioCategory.CHILL, "Downtempo & Chill", "groovesalad")
        soma("Deep Space One", RadioCategory.CHILL, "Deep Ambient", "deepspaceone")
        soma("Drone Zone", RadioCategory.CHILL, "Ambient", "dronezone")
        soma("Lush", RadioCategory.CHILL, "Sensual & Vocal", "lush")
        soma("Secret Agent", RadioCategory.CHILL, "Lounge & Downtempo", "secretagent")
        soma("Space Station Soma", RadioCategory.CHILL, "Spacey Electronica", "spacestation")
        soma("Beat Blender", RadioCategory.HOUSE, "Deep House & Downtempo", "beatblender")
        soma("The Trip", RadioCategory.HOUSE, "Progressive House & Trance", "thetrip")
        soma("Cliqhop", RadioCategory.BASS, "Glitch & IDM", "cliqhop")
        soma("Dub Step Beyond", RadioCategory.BASS, "Dubstep & Dub", "dubstep")

        val eclectic = RadioCategory.ECLECTIC
        station("nts-1", "NTS 1", eclectic, "Eclectic, lots of Electronic", "NTS Radio", "https://stream-relay-geo.ntslive.net/stream")
        station("nts-2", "NTS 2", eclectic, "Eclectic, lots of Electronic", "NTS Radio", "https://stream-relay-geo.ntslive.net/stream2")

        val world = RadioCategory.WORLD
        fun fip(id: String, name: String, genre: String, slug: String) =
            station(id, name, world, "France · $genre", "Radio France", "https://icecast.radiofrance.fr/$slug-midfi.mp3")
        fip("fip", "FIP", "Eclectic", "fip")
        fip("fip-electro", "FIP Electro", "Electro", "fipelectro")
        fip("fip-groove", "FIP Groove", "Groove & Funk", "fipgroove")
        fip("fip-jazz", "FIP Jazz", "Jazz", "fipjazz")
        fip("fip-world", "FIP World", "World Music", "fipworld")
        station("dlf-nova", "DLF Nova", world, "Germany · Pop, Indie & Electronic", "Deutschlandradio", "https://st03.sslstream.dlf.de/dlf/03/128/mp3/stream.mp3")
        // The kexp128.mp3 address of the original list answers 502.
        station("kexp", "KEXP", world, "USA · Indie & Eclectic", "KEXP Seattle", "https://kexp.streamguys1.com/kexp160.aac", "https://kexp.streamguys1.com/kexp64.aac")
        station("radioparadise", "Radio Paradise", world, "USA · Eclectic Rock & Mix", "Radio Paradise", "https://stream.radioparadise.com/mp3-128")
        station("dublab", "dublab", world, "USA · Electronic & Experimental", "dublab Los Angeles", "https://dublab.out.airtime.pro/dublab_a")
        station("raheem", "Radio Raheem", world, "Italy · Eclectic & Underground", "Radio Raheem Milano", "https://radioraheem.out.airtime.pro/radioraheem_a")
        station("kiosk", "Kiosk Radio", world, "Belgium · Electronic & Eclectic", "Kiosk Radio Brussels", "https://kioskradiobxl.out.airtime.pro/kioskradiobxl_b", "https://kioskradiobxl.out.airtime.pro/kioskradiobxl_a")
        station("triple-r", "Triple R", world, "Australia · Indie & Eclectic", "3RRR Melbourne", "https://realtime.rrr.org.au/p1h")
        station("ig-disco", "Intergalactic Disco Fetish", world, "Netherlands · Disco", "Intergalactic FM", "https://radio.intergalactic.fm/2")
        station("ig-dream", "Intergalactic Dream Machine", world, "Netherlands · Electronic", "Intergalactic FM", "https://radio.intergalactic.fm/3")
        station("ig-cyber", "Intergalactic Cybernetic", world, "Netherlands · Electronic", "Intergalactic FM", "https://radio.intergalactic.fm/1")
        station("nrk-p3", "NRK P3", world, "Norway · Pop & Hits", "NRK", "https://lyd.nrk.no/nrk_radio_p3_mp3_h")
        station("nrk-mp3", "NRK mP3", world, "Norway · Music Mix", "NRK", "https://lyd.nrk.no/nrk_radio_mp3_mp3_h")
        station("nrk-jazz", "NRK Jazz", world, "Norway · Jazz", "NRK", "https://lyd.nrk.no/nrk_radio_jazz_mp3_h")
        station("listenmoe-jpop", "LISTEN.moe J-Pop", world, "Japan · J-Pop & Anime", "LISTEN.moe", "https://listen.moe/fallback")
        station("listenmoe-kpop", "LISTEN.moe K-Pop", world, "South Korea · K-Pop", "LISTEN.moe", "https://listen.moe/kpop/fallback")
    }

    private val byId = all.associateBy { it.id }

    fun byId(id: String): RadioStation? = byId[id]

    fun byTrack(trackUri: String): RadioStation? = RadioStation.idOf(trackUri)?.let(::byId)

    private fun MutableList<RadioStation>.soma(name: String, category: RadioCategory, genre: String, slug: String) = station(
        "soma-$slug", name, category, genre, "SomaFM",
        "https://ice1.somafm.com/$slug-128-mp3", "https://ice2.somafm.com/$slug-128-mp3",
    )

    private fun MutableList<RadioStation>.station(
        id: String, name: String, category: RadioCategory, genre: String, brand: String, vararg urls: String,
    ) {
        add(RadioStation(id, name, category, genre, brand, urls.toList()))
    }
}
