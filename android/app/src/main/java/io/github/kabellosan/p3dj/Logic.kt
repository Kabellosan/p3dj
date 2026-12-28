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

/**
 * P3 songs you've skipped, newest first. P3 writes "/ Artist - Title", not always the same way twice, so
 * songs are compared without capitals, punctuation and featured guests. A title without a song name isn't
 * kept: that would skip everything by the artist.
 */
class SkipList(json: String?) {
    data class Entry(val title: String) { val label: String get() = label(title) }

    private val byKey = LinkedHashMap<String, Entry>()

    init {
        val saved = runCatching { JSONArray(json ?: "[]") }.getOrDefault(JSONArray())
        for (i in 0 until saved.length()) add(saved.optString(i))
    }

    val songs: List<Entry> get() = byKey.values.reversed()

    operator fun contains(title: String) = key(title)?.let { it in byKey } == true

    /** Returns false if it was there already, or isn't a song. */
    fun add(title: String): Boolean {
        val k = key(title) ?: return false
        if (k in byKey) return false
        byKey[k] = Entry(title)
        return true
    }

    fun remove(title: String): Boolean = key(title)?.let { byKey.remove(it) } != null

    fun toJson(): String = JSONArray(byKey.values.map { it.title }).toString()

    companion object {
        private val guests = Regex("""\s*[(\[]\s*(feat|ft|featuring)\b[^)\]]*[)\]]|\s+(feat|ft|featuring)\b.*$""")

        fun label(title: String) = title.trim().removePrefix("/").trim().replaceFirst(" - ", " · ")

        fun key(title: String): String? {
            val s = title.trim()
            if (!s.startsWith("/")) return null
            val parts = s.removePrefix("/").trim().split(" - ", limit = 2).map { plain(it) }
            return if (parts.size == 2 && parts.none { it.isEmpty() }) parts.joinToString("|") else null
        }

        private fun plain(s: String) = s.lowercase().replace(guests, "").filter { it.isLetterOrDigit() }
    }
}

/**
 * Works out which song a live skip was about, and whether to remember it.
 * P3's titles come late, so the song is only settled once a late title can't come any more. If you go
 * back to P3 yourself before that, the skip was a mistake: nothing is remembered, and a song that was
 * skipped by itself is forgotten.
 */
class SkipJudge {
    private var title: String? = null
    private var undecided = false

    /** This skip came from the list, not from you. */
    var again = false
        private set

    /** [title] is null when it isn't certain what P3 is playing. */
    fun skipped(title: String?, again: Boolean) { this.title = title; this.again = again; undecided = !again }

    /** P3's song info caught up: this is what you're skipping. */
    fun lateTitle(title: String) { this.title = title }

    /** The song to remember, once. [over] = the hosts are back, so no other title is coming. */
    fun remember(sinceSkipS: Double, over: Boolean = false): String? {
        if (!undecided || (!over && isLateTitle(sinceSkipS))) return null
        undecided = false
        return title
    }

    /** You went back to P3 yourself. Returns the song to forget, if it was skipped by itself just now. */
    fun wentBack(sinceSkipS: Double): String? {
        undecided = false
        return if (again && isLateTitle(sinceSkipS)) title else null
    }

    fun reset() { title = null; undecided = false; again = false }
}

/**
 * Chooses which of your songs comes next, so that every skip gives you something else: songs you haven't
 * heard yet first, then the ones you heard longest ago, and not an artist you just had.
 * [saved] is what an earlier run of the app remembered.
 */
class SmartShuffle(saved: String?) {
    private val heard = LinkedHashSet(saved.orEmpty().split('\n').filter { it.isNotBlank() })   // the latest is last

    /** This song is on. Returns false when that was already the last thing noted. */
    fun heard(uri: String): Boolean {
        if (uri.isBlank() || heard.lastOrNull() == uri) return false
        heard.remove(uri); heard.add(uri)
        if (heard.size > REMEMBER) heard.remove(heard.first())
        return true
    }

    fun justHeard(uri: String) = uri in heard.toList().takeLast(JUST)

    fun save() = heard.joinToString("\n")

    fun pick(songs: List<Spotify.Track>): Spotify.Track? = order(songs, 1).firstOrNull()

    /** The next [n] different songs. */
    fun order(songs: List<Spotify.Track>, n: Int): List<Spotify.Track> {
        val left = songs.distinctBy { it.uri }.toMutableList()
        val artistOf = left.associate { it.uri to it.artist }
        val lastHeard = heard.withIndex().associate { (i, uri) -> uri to i }
        val artists = heard.toList().takeLast(ARTIST_GAP).mapNotNull { artistOf[it] }.toMutableList()
        val out = mutableListOf<Spotify.Track>()
        while (out.size < n && left.isNotEmpty()) {
            val some = left.filter { it.uri !in lastHeard }
                .ifEmpty { left.sortedBy { lastHeard.getValue(it.uri) }.take((left.size + 1) / 2) }
            val avoid = artists.takeLast(ARTIST_GAP).filter { it.isNotBlank() }
            val pick = some.filter { it.artist !in avoid }.ifEmpty { some }.random()
            out += pick; left -= pick; artists += pick.artist
        }
        return out
    }

    private companion object {
        const val REMEMBER = 1000
        const val JUST = 20
        const val ARTIST_GAP = 3
    }
}

/** Hears when a song has really begun, so skipping it by itself never cuts off hosts who talk over its start. */
class MusicRule {
    private var quiet = 0
    fun hear(talking: Float): Boolean { quiet = if (talking < 0.2f) quiet + 1 else 0; return quiet >= 3 }
}

/**
 * A P3 song in the Forfra show, in seconds of DR-stream time. No end yet = still playing.
 * [sure] = the title belongs to all of it, not to one of several songs P3 played in a row.
 */
data class FfSong(val title: String, val start: Double, val end: Double?, val sure: Boolean = true) {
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
            val named = icy.filter { it.start + icyLead >= start - 30 && it.start + icyLead < (end ?: until) }
            FfSong(named.firstOrNull()?.title ?: UNNAMED, start, end?.minus(lead), sure = named.distinctBy { it.title }.size == 1)
        }
        return FfList(songs + icy.filter { it.start > until }, true, until)
    }

    fun at(songs: List<FfSong>, t: Double) = songs.firstOrNull { it.start <= t + 0.5 && (it.end == null || t < it.end - 2) }

    /** The same song in a newer list (its times can move a little as more audio is checked). */
    fun again(songs: List<FfSong>, s: FfSong) =
        songs.firstOrNull { it.key == s.key } ?: songs.firstOrNull { abs(it.start - s.start) < 30 }
}

/** A song title, and when the sound it belongs to went out, on the clock of DR's HLS stream. [began] = it came up while we were reading. */
data class TimedTitle(val title: String, val atMs: Long, val began: Boolean)

/**
 * Reads the titles out of DR's mp3 stream. There's one after every [every] bytes of sound, or a zero if nothing changed.
 * The first byte is 5 s behind the clock of DR's HLS stream (measured 5.0 to 5.7 s on P1, P3 and P4 on 2026-12-24 by
 * comparing the sound), and from there the bytes count the time.
 */
class IcyTitles(from: java.io.InputStream, private val every: Int, private val kbps: Int, private val startedMs: Long) {
    companion object { const val LAG_MS = 5200L }
    private val data = java.io.DataInputStream(from)
    private var bytes = 0L

    /** The next title, or null when the stream has ended. */
    fun next(): TimedTitle? {
        val sound = ByteArray(every)
        try {
            while (true) {
                data.readFully(sound)
                bytes += every
                val n = data.readUnsignedByte() * 16
                if (n == 0) continue
                val raw = ByteArray(n).also(data::readFully).let { it.copyOf(it.indexOf(0).let { end -> if (end < 0) n else end }) }
                val text = raw.toString(Charsets.UTF_8).let { if ('\uFFFD' in it) raw.toString(Charsets.ISO_8859_1) else it }
                val title = Regex("StreamTitle='(.*?)';", RegexOption.DOT_MATCHES_ALL).find(text)?.groupValues?.get(1) ?: continue
                // Whatever is said about the very first block was already true when it started.
                val began = bytes > every
                return TimedTitle(title, startedMs - LAG_MS + if (began) bytes * 8 / kbps else 0, began)
            }
        } catch (_: java.io.EOFException) { return null }
    }
}
