package io.github.kabellosan.p3dj

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class LogicTest {
    private fun look(uri: String, ms: Long, at: Long, playing: Boolean = true) =
        SpotifyLook(SpotifyPoint(uri, null, ms, 200_000, uri), playing, at)
    private fun t(s: String) = Instant.parse(s).toEpochMilli() / 1000.0

    // ---------- Back button while Spotify plays ----------
    @Test fun normalPlaybackIsNotABackPress() {
        val w = BackPressWatcher()
        for (i in 0..90) assertNull(w.see(look("a", i * 2000L, i * 2000L)))
        assertNull("song ends, next one starts", w.see(look("b", 1000, 201_000)))
    }

    @Test fun songJumpingToItsStartIsABackPress() {
        val w = BackPressWatcher()
        assertNull(w.see(look("a", 60_000, 0)))
        assertEquals(62_000L, w.see(look("a", 500, 2000))!!.ms)
    }

    @Test fun goingToTheSongBeforeIsABackPress() {
        val w = BackPressWatcher()
        w.see(look("a", 100_000, 0))
        assertNull("next pressed", w.see(look("b", 500, 2000)))
        val p = w.see(look("a", 300, 4000))
        assertNotNull(p)
        assertEquals("b", p!!.uri)
    }

    @Test fun pausingIsNotABackPress() {
        val w = BackPressWatcher()
        w.see(look("a", 60_000, 0))
        assertNull(w.see(look("a", 61_000, 2000, playing = false)))
        assertNull(w.see(look("a", 61_000, 60_000, playing = false)))
        assertNull(w.see(look("a", 61_500, 62_000)))
    }

    @Test fun pausedMidSongIsNotTheSameAsEnded() {
        assertTrue(look("a", 60_000, 0, playing = false).pausedMidSong)
        assertFalse(look("a", 199_500, 0, playing = false).pausedMidSong)
        assertFalse(look("a", 0, 0, playing = false).pausedMidSong)
        assertFalse(look("a", 60_000, 0).pausedMidSong)
    }

    @Test fun readsSpotifysAnswer() {
        val l = SpotifyLook.from(JSONObject("""{"is_playing":true,"progress_ms":5,"context":null,
            "item":{"uri":"spotify:track:x","duration_ms":9,"name":"Song","artists":[{"name":"Artist"}]}}"""), 7)!!
        assertEquals("Artist · Song", l.point.name)
        assertNull(l.point.context)
        assertNull(SpotifyLook.from(JSONObject("""{"item":null}"""), 7))
        assertNull(SpotifyLook.from(null, 7))
    }

    // ---------- Hearing the hosts ----------
    private fun heardAt(vararg s: Float): Int { val r = HostsRule(); return s.indexOfFirst { r.hear(it) } }

    @Test fun hostsAreBackAfterTwoTalkingSeconds() {
        val song = FloatArray(60) { 0.02f }
        assertEquals(-1, heardAt(*song))
        assertEquals("one shout in a song doesn't count", -1, heardAt(*song, 0.9f, *song))
        assertEquals(61, heardAt(*song, 0.9f, 0.8f, 0.9f))
        assertEquals("a breath between words is fine", 62, heardAt(*song, 0.9f, 0.1f, 0.9f))
    }

    @Test fun talkOverTheStartOfTheSongDoesNotCount() {
        val intro = FloatArray(10) { 0.9f }; val song = FloatArray(20) { 0.02f }
        assertEquals(-1, heardAt(*intro, *song))
        assertEquals(31, heardAt(*intro, *song, 0.9f, 0.9f))
    }

    @Test fun skippingTheLastSecondsOfASongStillComesBack() {
        assertEquals("talking all along: back after 30 s", 29, heardAt(*FloatArray(60) { 0.9f }))
    }

    @Test fun aTitleSoonAfterTheSkipIsTheSkippedSong() {
        assertTrue("Bublé, 31 s after the skip", isLateTitle(31.0))
        assertFalse(isLateTitle(120.0))
    }

    @Test fun resamplesToSixteenKilohertz() {
        for (rate in listOf(48_000, 44_100, 16_000)) {
            val r = Resampler(rate); var n = 0; var sum = 0f
            repeat(rate) { r.add(0.5f) { n++; sum += it } }
            assertEquals(16_000, n); assertEquals(0.5f, sum / n, 0.001f)
        }
    }

    // ---------- Forfra's song list ----------
    private val icy = JSONArray("""[
        {"t":"2026-12-21T05:05:14Z","title":"/ Artist - One"},
        {"t":"2026-12-21T05:05:20Z","title":""},
        {"t":"2026-12-21T05:05:30Z","title":"/ Artist - One"},
        {"t":"2026-12-21T05:08:10Z","title":"Go' morgen P3"},
        {"t":"2026-12-21T05:20:00Z","title":"/ Artist - Two"}]""")

    @Test fun p3SongInfoBecomesSongs() {
        val s = SongList.fromIcy(icy, 15)
        assertEquals(2, s.size)
        assertEquals(t("2026-12-21T05:04:53Z"), s[0].start, 0.001)
        assertEquals(t("2026-12-21T05:07:49Z"), s[0].end!!, 0.001)
        assertNull(s[1].end)
        assertEquals("Artist · One", s[0].label)
    }

    private fun audio(done: Boolean, lastEnd: String) = JSONObject("""{"version":1,"until":"2026-12-21T05:10:00.000Z","done":$done,"songs":[
        {"start":"2026-12-21T04:54:58.000Z","end":"2026-12-21T05:00:01.360Z"},
        {"start":"2026-12-21T05:04:58.386Z","end":$lastEnd}]}""")

    @Test fun audioTimesComeBackJustBeforeTheHosts() {
        val l = SongList.fromAudio(audio(true, "\"2026-12-21T05:07:49.280Z\""), SongList.fromIcy(icy, 15), 15, 1)
        assertTrue(l.fromAudio)
        assertEquals("the day is done, so only the audio counts", 2, l.songs.size)
        assertEquals(SongList.UNNAMED, l.songs[0].title)
        assertEquals("Artist · One", l.songs[1].label)
        assertEquals(t("2026-12-21T05:07:48.280Z"), l.songs[1].end!!, 0.001)
        assertEquals(l.songs[1], SongList.at(l.songs, t("2026-12-21T05:06:00Z")))
        assertNull(SongList.at(l.songs, t("2026-12-21T05:02:00Z")))
    }

    @Test fun whileTheShowIsOnP3SongInfoFillsTheRest() {
        val l = SongList.fromAudio(audio(false, "null"), SongList.fromIcy(icy, 15), 15, 1)
        assertEquals(3, l.songs.size)
        assertNull(l.songs[1].end)
        assertEquals("Artist · Two", l.songs[2].label)
        assertEquals(t("2026-12-21T05:10:00Z"), l.audioUntil, 0.001)
    }

    @Test fun findsTheSameSongInANewerList() {
        val a = FfSong("x", 1000.0, null)
        assertEquals(1200.0, SongList.again(listOf(FfSong("y", 1004.0, 1200.0)), a)!!.end!!, 0.0)
        assertNull(SongList.again(listOf(FfSong("y", 1100.0, 1200.0)), a))
    }
}
