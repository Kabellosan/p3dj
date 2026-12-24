package io.github.kabellosan.p3dj

import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes

/** One of DR's radio channels. [id] is also its id in the car's list. */
data class Channel(val id: String, val name: String, val code: String) {
    /** The sound, as AAC at 96 kbit/s. Starts right away, but has no song titles. */
    val url get() = "https://drliveradio2.akamaized.net/hls/live/2118698/${if (regional) family + Channels.REGION_NAMES.getValue(id.drop(2)) else id}/playlist-96000.m3u8"
    /** DR's mp3 stream, slow to answer, but it says what's playing (see Titles). */
    val titlesUrl get() = "https://live-icy.dr.dk/A/$code.mp3"
    /** "P4" and "P5" have regions, which the lists keep together. */
    val family get() = id.take(2)
    val regional get() = family in Channels.REGIONAL

    fun item(): MediaItem = MediaItem.Builder()
        .setMediaId(id)
        .setUri(url)
        .setMimeType(MimeTypes.APPLICATION_M3U8)
        // Never play faster or slower to stay at the same distance from live: that would bend the music.
        .setLiveConfiguration(MediaItem.LiveConfiguration.Builder().setMinPlaybackSpeed(1f).setMaxPlaybackSpeed(1f).build())
        .setMediaMetadata(
            MediaMetadata.Builder().setTitle("$name live").setArtist("Radio DJ")
                .setIsPlayable(true).setIsBrowsable(false)
                .setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION).build()
        ).build()
}

/** DR's channels for Live. The web app's config.js has the same list. Forfra is always P3. */
object Channels {
    val REGIONAL = listOf("p4", "p5")
    /** What the regions are called in DR's stream addresses. */
    val REGION_NAMES = mapOf("kbh" to "kobenhavn", "sjaelland" to "sjaelland", "fyn" to "fyn", "aarhus" to "ostjylland", "vest" to "midtvest",
        "nord" to "nordjylland", "trekanten" to "trekanten", "syd" to "syd", "esbjerg" to "esbjerg", "bornholm" to "bornholm")

    private fun regions(family: String, vararg r: Triple<String, String, String>) =
        r.map { (id, name, code) -> Channel(family + id, "${family.uppercase()} $name", code) }

    val all: List<Channel> = listOf(
        Channel("p3", "P3", "A05H"),
        Channel("p1", "P1", "A03H"),
        Channel("p2", "P2", "A04H"),
    ) + regions("p4",
        Triple("kbh", "København", "A08H"), Triple("sjaelland", "Sjælland", "A11H"), Triple("fyn", "Fyn", "A07H"),
        Triple("aarhus", "Østjylland", "A14H"), Triple("vest", "Midt & Vest", "A09H"), Triple("nord", "Nordjylland", "A10H"),
        Triple("trekanten", "Trekanten", "A13H"), Triple("syd", "Syd", "A12H"), Triple("esbjerg", "Esbjerg", "A15H"),
        Triple("bornholm", "Bornholm", "A06H"),
    ) + regions("p5",
        Triple("kbh", "København", "A28H"), Triple("sjaelland", "Sjælland", "A19H"), Triple("fyn", "Fyn", "A02H"),
        Triple("aarhus", "Østjylland", "A24H"), Triple("vest", "Midt & Vest", "A17H"), Triple("nord", "Nordjylland", "A18H"),
        Triple("trekanten", "Trekanten", "A23H"), Triple("syd", "Syd", "A20H"), Triple("esbjerg", "Esbjerg", "A26H"),
        Triple("bornholm", "Bornholm", "A30H"),
    ) + listOf(
        Channel("p6", "P6 Beat", "A29H"),
        Channel("p8", "P8 Jazz", "A22H"),
    )

    fun byId(id: String?): Channel? = all.firstOrNull { it.id == id }
    fun inFamily(family: String): List<Channel> = all.filter { it.family == family }

    /** The channel Live plays, remembered for next time. */
    var current: Channel
        get() = byId(Spotify.pref("channel")) ?: all.first()
        set(c) {
            Spotify.setPref("channel", c.id)
            if (c.regional) Spotify.setPref("region", c.id.drop(2))
        }

    /** What you asked for by voice: "p4" alone means P4 in the region you last heard, null the channel you last had. */
    fun asked(id: String?): Channel = when (id) {
        null -> current
        in REGIONAL -> byId(id + Spotify.pref("region")) ?: inFamily(id!!).first()
        else -> byId(id) ?: current
    }

    private val PLACES = mapOf(
        "københavn" to "kbh", "copenhagen" to "kbh", "sjælland" to "sjaelland", "fyn" to "fyn", "østjylland" to "aarhus",
        "aarhus" to "aarhus", "århus" to "aarhus", "midt" to "vest", "vest" to "vest", "midtvest" to "vest", "midt-vest" to "vest",
        "nordjylland" to "nord", "aalborg" to "nord", "trekanten" to "trekanten", "syd" to "syd", "esbjerg" to "esbjerg", "bornholm" to "bornholm",
    )

    /** The channel named in what you said: an id, only "p4" or "p5" when no region was named, or null. */
    fun named(said: List<String>): String? {
        val p = said.firstOrNull { w -> all.any { it.family == w } } ?: return null
        return if (p in REGIONAL) p + (said.firstNotNullOfOrNull { PLACES[it] } ?: "") else p
    }
}
