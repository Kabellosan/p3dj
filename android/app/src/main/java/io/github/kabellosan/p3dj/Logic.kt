package io.github.kabellosan.p3dj

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import kotlin.math.abs

// The parts of Radio DJ that are plain rules, kept free of Android so they can be unit tested.

/** Where your Spotify was: enough to pick the same song up again at the same spot. */
data class SpotifyPoint(val uri: String, val context: String?, val ms: Long, val lenMs: Long, val name: String)

/** One look at Spotify, taken at [atMs]. */
data class SpotifyLook(val point: SpotifyPoint, val playing: Boolean, val atMs: Long) {
    val leftMs: Long get() = point.lenMs - point.ms
    /** Paused in the middle of a song: a person or a phone call did that, the song didn't just end. */
    val pausedMidSong: Boolean get() = !playing && point.ms > 1000 && leftMs > 3000

    companion object {
        fun from(player: JSONObject?, atMs: Long): SpotifyLook? {
            val item = player?.optJSONObject("item") ?: return null
            val artist = item.optJSONArray("artists")?.optJSONObject(0)?.optString("name").orEmpty()
            return SpotifyLook(
                SpotifyPoint(
                    uri = item.optString("uri"),
                    context = player.optJSONObject("context")?.optString("uri")?.takeIf { it.isNotBlank() && it != "null" },
                    ms = player.optLong("progress_ms"), lenMs = item.optLong("duration_ms"),
                    name = "$artist · ${item.optString("name")}",
                ), player.optBoolean("is_playing"), atMs)
        }
    }
}

/**
 * Spots the car's back button while Spotify plays. Spotify owns the buttons then, so a back press
 * lands there: the song jumps to its start, or Spotify goes to the song before.
 */
class BackPressWatcher {
    private var last: SpotifyLook? = null
    private var songBefore: String? = null

    fun reset() { last = null }

    /** Returns where your song was when back was pressed, or null if nobody pressed it. */
    fun see(cur: SpotifyLook): SpotifyPoint? {
        val prev = last
        if (prev != null && prev.playing && cur.playing) {
            val expect = prev.point.ms + (cur.atMs - prev.atMs)      // where the song should be now
            val midSong = expect < prev.point.lenMs - 4000           // not just ending or repeating
            val sameSong = cur.point.uri == prev.point.uri
            val restarted = sameSong && cur.point.ms < 6000 && expect > cur.point.ms + 8000
            val wentBack = !sameSong && cur.point.uri == songBefore
            if (midSong && (restarted || wentBack)) {
                last = null
                return prev.point.copy(ms = expect.coerceIn(0, maxOf(0, prev.point.lenMs - 2000)))
            }
        }
        if (prev != null && cur.point.uri != prev.point.uri) songBefore = prev.point.uri
        last = cur
        return null
    }
}

/** Turns sound at any rate into 16 kHz by averaging, which is what the speech recogniser takes. */
class Resampler(private val rate: Int) {
    private var sum = 0f
    private var n = 0
    private var phase = 0

    inline fun add(sample: Float, out: (Float) -> Unit) { val s = next(sample); if (!s.isNaN()) out(s) }

    /** The next 16 kHz sample, or NaN when it isn't complete yet. */
    fun next(sample: Float): Float {
        sum += sample; n++; phase += 16_000
        if (phase < rate) return Float.NaN
        phase -= rate
        return (sum / n).also { sum = 0f; n = 0 }
    }
}

/**
 * P3 announces songs late: 43 s after the song began on 2026-12-22, when a skip 12 s into Bublé took his
 * title for the next song. So a song announced this soon after a skip is the one being skipped.
 */
fun isLateTitle(sinceSkipS: Double) = sinceSkipS < 75

/**
 * Decides when the hosts are back, from one "sounds like talking" score per second.
 * First the song has to be heard (8 quiet seconds, or 30 s in all), so talk over the start of a song
 * doesn't count. Then two talking seconds out of three mean the hosts are back.
 * Replayed on three P3 morning shows: 1,008 skips, none back early, usually back within 3 s.
 */
class HostsRule {
    private var seconds = 0
    private var quiet = 0
    private var armed = false
    private val lastTalk = ArrayDeque<Boolean>()

    fun hear(talking: Float): Boolean {
        seconds++
        quiet = if (talking < 0.2f) quiet + 1 else 0
        if (quiet >= 8 || seconds >= 30) armed = true
        lastTalk.addLast(talking > 0.5f)
        if (lastTalk.size > 3) lastTalk.removeFirst()
        return armed && lastTalk.count { it } >= 2
    }
}

/** A P3 song in the Forfra show, in seconds of DR-stream time. No end yet = still playing. */
data class FfSong(val title: String, val start: Double, val end: Double?) {
    val key: String get() = "$title@$start"
    val label: String get() = title.removePrefix("/").trim().replace(" - ", " · ")
}

/** Today's songs, and how far the audio has been checked (0 = only P3's own song info so far). */
data class FfList(val songs: List<FfSong>, val fromAudio: Boolean, val audioUntil: Double)

object SongList {
    private const val ICY_DELAY_S = 6.0     // P3's song info is heard this long after the same audio in DR's stream
    const val UNNAMED = "P3's song"

    private fun ts(s: String) = Instant.parse(s).toEpochMilli() / 1000.0

    /** "P3 said X at time T" turned into songs. [lead] = extra seconds to switch early. */
    fun fromIcy(events: JSONArray, lead: Int): List<FfSong> {
        val out = mutableListOf<FfSong>()
        var cur: FfSong? = null
        for (i in 0 until events.length()) {
            val e = events.getJSONObject(i)
            val title = e.optString("title").trim()
            if (title.isEmpty()) continue                 // blank tells us nothing
            val t = ts(e.getString("t")) - ICY_DELAY_S - lead
            val open = cur
            if (title.startsWith("/")) {
                if (open?.title == title) continue
                if (open != null) out += open.copy(end = t)
                cur = FfSong(title, t, null)
            } else if (open != null) { out += open.copy(end = t); cur = null }
        }
        cur?.let { out += it }
        return out
    }

    /**
     * Songs found in the show's audio (tools/p3hosts.py): exact times, so come back just [lead]
     * seconds before the hosts' first word. Past the point that has been checked, use P3's song info.
     */
    fun fromAudio(found: JSONObject, icy: List<FfSong>, icyLead: Int, lead: Int): FfList {
        val until = if (found.optBoolean("done") || found.isNull("until")) Double.MAX_VALUE else ts(found.getString("until"))
        val arr = found.getJSONArray("songs")
        val songs = (0 until arr.length()).map { i ->
            val x = arr.getJSONObject(i)
            val start = ts(x.getString("start"))
            val end = if (x.isNull("end")) null else ts(x.getString("end"))
            val named = icy.firstOrNull { it.start + icyLead >= start - 30 && it.start + icyLead < (end ?: until) }
            FfSong(named?.title ?: UNNAMED, start, end?.minus(lead))
        }
        return FfList(songs + icy.filter { it.start > until }, true, until)
    }

    fun at(songs: List<FfSong>, t: Double) = songs.firstOrNull { it.start <= t + 0.5 && (it.end == null || t < it.end - 2) }

    /** The same song in a newer list (its times can move a little as more audio is checked). */
    fun again(songs: List<FfSong>, s: FfSong) =
        songs.firstOrNull { it.key == s.key } ?: songs.firstOrNull { abs(it.start - s.start) < 30 }
}
