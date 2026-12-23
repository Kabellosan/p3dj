package io.github.kabellosan.p3dj

import android.content.ComponentName
import androidx.media3.common.MediaItem
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaBrowser
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.util.concurrent.ListenableFuture
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/** Does what a car does: connects to the app, walks through its lists, plays and searches. Needs shows-test.sh's podcast server. */
@RunWith(AndroidJUnit4::class)
class CarTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private lateinit var car: MediaBrowser

    private fun <T> main(f: () -> T): T { var r: Result<T>? = null; inst.runOnMainSync { r = runCatching(f) }; return r!!.getOrThrow() }
    private fun <T> ListenableFuture<T>.wait(): T = get(60, TimeUnit.SECONDS)
    private fun until(what: String, seconds: Int = 40, ok: () -> Boolean) {
        repeat(seconds * 4) { if (main(ok)) return; Thread.sleep(250) }
        throw AssertionError("$what didn't happen. Now: " + main { "${car.currentMediaItem?.mediaId} playing=${car.isPlaying} state=${car.playbackState} " +
            "playWhenReady=${car.playWhenReady} heldBack=${car.playbackSuppressionReason} mode=${Dj.state.value.mode}; ${Dj.state.value.log.take(4)}" })
    }
    private fun list(id: String): List<MediaItem> {
        val r = main { car.getChildren(id, 0, 100, null) }.wait()
        assertEquals(id, LibraryResult.RESULT_SUCCESS, r.resultCode)
        return r.value!!
    }
    private fun title(m: MediaItem) = m.mediaMetadata.title.toString()

    @Before fun connect() {
        val c = inst.targetContext
        car = main { MediaBrowser.Builder(c, SessionToken(c, ComponentName(c, PlaybackService::class.java))).buildAsync() }.wait()
    }
    @After fun leave() = main { car.stop(); car.release() }

    @Test fun listsForTheCarsScreen() {
        assertEquals(listOf("Radio", "For you", "Moods", "Shows"), list("root").map(::title))
        assertEquals(listOf("p3", "p1", "p2", "regions:p4", "regions:p5", "p6", "p8"), list("radio").map { it.mediaId })
        assertEquals(10, list("regions:p4").size)
        assertTrue(list("regions:p5").any { title(it) == "P5 Østjylland live" })
        assertTrue(list("foryou").size >= 4)
        assertEquals("Dårlig stemning", title(list("mood:SATIRE").first()))
        assertTrue(list("shows").size > 40)
        val eps = list("feed:prompt")
        assertEquals(3, eps.size)
        assertTrue(eps.all { it.mediaMetadata.isPlayable == true })
    }

    @Test fun playsFromTheListAndCarriesOn() {
        val e = list("feed:prompt")[1]
        main { car.setMediaItem(MediaItem.Builder().setMediaId(e.mediaId).build()); car.prepare(); car.play() }
        until("playing") { car.isPlaying && car.currentMediaItem?.mediaId == e.mediaId }
        main { car.seekTo(200_000) }
        until("the jump") { car.isPlaying && car.currentPosition >= 200_000 }
        main { car.seekToPrevious() }
        until("30 seconds back") { car.isPlaying && car.currentPosition in 165_000..185_000 }
        main { car.pause() }; until("pause") { !car.isPlaying }
        main { car.play() }; until("play again") { car.isPlaying && car.currentMediaItem?.mediaId == e.mediaId }
        // The end of an episode brings another one.
        main { car.seekTo(298_000) }
        until("the next episode") { car.isPlaying && car.currentMediaItem?.mediaId.let { it != e.mediaId && it?.startsWith("show:") == true } }
        val second = main { car.currentMediaItem!!.mediaId }
        main { car.seekToNext() }
        until("something else") { car.isPlaying && car.currentMediaItem?.mediaId.let { it != second && it?.startsWith("show:") == true } }
        assertNotEquals(e.mediaId, main { car.currentMediaItem!!.mediaId })
        // And back to the radio.
        main { car.setMediaItem(MediaItem.Builder().setMediaId("p3").build()); car.prepare(); car.play() }
        until("P3") { car.isPlaying && car.currentMediaItem?.mediaId == "p3" }
        assertEquals(Dj.Mode.P3, main { Dj.state.value.mode })
        // Another channel, which play then remembers.
        main { car.setMediaItem(MediaItem.Builder().setMediaId("p4aarhus").build()); car.prepare(); car.play() }
        until("P4 Østjylland") { car.isPlaying && car.currentMediaItem?.mediaId == "p4aarhus" && Channels.current.id == "p4aarhus" }
        main { car.stop() }; until("stop") { !car.isPlaying }
        main { car.play() }; until("P4 again") { car.isPlaying && car.currentMediaItem?.mediaId == "p4aarhus" }
        main { car.setMediaItem(MediaItem.Builder().setMediaId("p3").build()); car.prepare(); car.play() }
        until("P3 again") { car.isPlaying && Channels.current.id == "p3" }
    }

    /** A car that disconnects and comes straight back must get its sound every time, with the app nowhere on the screen. */
    @Test fun startsEveryTimeAfterAStop() {
        val episode = list("feed:prompt")[1].mediaId
        repeat(15) { n ->
            val id = if (n % 2 == 0) episode else "p3"
            main { car.setMediaItem(MediaItem.Builder().setMediaId(id).build()); car.prepare(); car.play() }
            until("start ${n + 1} ($id)", 15) { car.isPlaying && car.currentMediaItem?.mediaId == id }
            leave()
            connect()
        }
    }

    /** Spotify isn't on the emulator, so this only goes as far as the app deciding to skip. */
    @Test fun aSongSkippedBeforeIsSkippedAgain() {
        fun said(what: String) = Dj.state.value.log.any { what in it }
        main { car.setMediaItem(MediaItem.Builder().setMediaId("p3").build()); car.prepare(); car.play() }
        until("P3") { car.isPlaying && Dj.state.value.mode == Dj.Mode.P3 }
        main { Spotify.setPref("refresh", "made-up"); Skips.add("/ Test Artist - Bad Song") }
        try {
            main { Dj.onTitle("/ Test Artist - Fine Song") }
            until("the fine song") { said("P3 song: Test Artist - Fine Song") }
            assertTrue(main { !said("You've skipped") })
            main { Dj.onTitle("/ TEST ARTIST - Bad song") }
            until("recognising the bad song") { said("You've skipped TEST ARTIST · Bad song before") }
            // Another channel: the pending skip is off, and the list counts there too.
            main { car.setMediaItem(MediaItem.Builder().setMediaId("p5kbh").build()); car.prepare(); car.play() }
            until("P5") { car.isPlaying && said("Channel: P5 København") }
            Thread.sleep(8000)
            assertEquals(Dj.Mode.P3, main { Dj.state.value.mode })
            assertTrue(main { !said("Skipped it for you") && !said("Couldn't wake") })
            main { Dj.onTitle("/ Test Artist - Bad Song") }
            until("the bad song on P5") { said("You've skipped Test Artist · Bad Song before") }
        } finally {
            main { Skips.forget("/ Test Artist - Bad Song"); Spotify.setPref("refresh", null) }
        }
    }

    @Test fun voiceSearchPassedOnByTheCar() {
        val ask = MediaItem.Builder().setRequestMetadata(MediaItem.RequestMetadata.Builder().setSearchQuery("some fun satire").build()).build()
        main { car.setMediaItem(ask); car.prepare(); car.play() }
        until("satire") { car.isPlaying && car.currentMediaItem?.mediaId?.startsWith("show:daarlig-stemning") == true }
    }
}
