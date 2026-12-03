package io.github.kabellosan.p3dj

import android.content.Context
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/**
 * P3 DJ Forfra: this morning's show from the start, with every P3 song swapped for your Spotify.
 *
 * DR's own P3 stream (HLS) keeps many hours of past audio in 6.83 s segments. A GitHub job
 * logs when P3 announces each song (songlog branch). We play the show from a chosen time,
 * and at each logged song we mute the show and play one of your songs to the end, then
 * jump to where P3's song ended. The show keeps streaming muted underneath, which keeps the
 * app running with the screen locked.
 */
object Forfra {
    private const val BASE = "https://drliveradio2.akamaized.net/hls/live/2118698/p3/"
    private const val SEG = 1024.0 * 320 / 48000
    private const val LOG = "https://raw.githubusercontent.com/Kabellosan/p3dj/songlog/songlog/"
    private const val ICY_DELAY_S = 6.0
    private val CPH: ZoneId = ZoneId.of("Europe/Copenhagen")

    enum class Mode { OFF, SHOW, SPOTIFY }
    data class Song(val title: String, val start: Double, val end: Double?) {
        val label: String get() = title.removePrefix("/").trim().replace(" - ", " · ")
    }
    data class State(val mode: Mode = Mode.OFF, val text: String = "", val song: Song? = null,
                     val returnAt: Double = 0.0, val songsToday: Int = -1)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state
    val active get() = _state.value.mode != Mode.OFF

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val http = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).build()
    private lateinit var app: Context
    private var player: ExoPlayer? = null
    private var anchorT = 0.0
    private var anchorSeq = 0L
    private var baseT = 0.0
    private var playlistEnd = 0.0
    private var songs: List<Song> = emptyList()
    private var logLoadedAt = 0L
    private val handled = mutableSetOf<String>()
    private var loop: Job? = null
    private var busy = false
    private var spotifyName: String? = null
    private val attrs = AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build()

    fun attach(context: Context, exo: ExoPlayer) { app = context.applicationContext; player = exo }

    private fun now() = System.currentTimeMillis() / 1000.0
    private fun liveEdge() = now() - 20
    fun lead(): Int = Spotify.pref("ffLead")?.toIntOrNull() ?: 4
    fun startAt(): String = Spotify.pref("ffStartAt") ?: "06:00"
    fun fit(): Boolean = Spotify.pref("ffFit") != "0"
    private fun key(s: Song) = s.title + s.start

    // ---------- DR's stream ----------
    private suspend fun get(url: String): Pair<Int, String> = withContext(Dispatchers.IO) {
        http.newCall(Request.Builder().url(url).header("Cache-Control", "no-cache").build()).execute().use { it.code to (it.body?.string() ?: "") }
    }
    private suspend fun loadAnchor() {
        val pl = get(BASE + "playlist-96000.m3u8").second
        val m = Regex("""#EXT-X-PROGRAM-DATE-TIME:(\S+)\s*\n(?:#[^\n]*\n)*?[^#\n]*seg_96000-0*(\d+)\.ts""").findAll(pl).lastOrNull()
            ?: throw Exception("Couldn't read DR's stream.")
        anchorT = Instant.parse(m.groupValues[1].let { if (it.endsWith("Z") || it.contains("+")) it else it + "Z" }).toEpochMilli() / 1000.0
        anchorSeq = m.groupValues[2].toLong()
    }
    private fun segAt(t: Double) = anchorSeq + Math.floor((t - anchorT) / SEG).toLong()
    private fun segTime(s: Long) = anchorT + (s - anchorSeq) * SEG
    private fun segUrl(s: Long) = "$BASE%05d/seg_96000-%08d.ts".format(s / 2000 + 1, s)
    private fun showTime(): Double = baseT + (player?.currentPosition ?: 0) / 1000.0

    /** Plays the show from time t: a playlist file from t up to almost live, like a recording. */
    private suspend fun playFrom(target: Double) {
        val t = minOf(target, liveEdge() - 10)
        if (anchorSeq == 0L) loadAnchor()
        val p = player ?: return
        // Still inside the current playlist: just jump.
        if (p.mediaItemCount > 0 && t >= baseT && t < playlistEnd - 15) {
            p.seekTo(((t - baseT) * 1000).toLong())
        } else {
            val first = segAt(t); val last = segAt(liveEdge())
            val sb = StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:7\n#EXT-X-MEDIA-SEQUENCE:$first\n#EXT-X-PLAYLIST-TYPE:VOD\n")
            for (s in first..last) sb.append("#EXTINF:%.5f,\n".format(java.util.Locale.US, SEG)).append(segUrl(s)).append('\n')
            sb.append("#EXT-X-ENDLIST\n")
            val f = File(app.cacheDir, "forfra-$first.m3u8")
            app.cacheDir.listFiles { x -> x.name.startsWith("forfra-") }?.forEach { it.delete() }
            withContext(Dispatchers.IO) { f.writeText(sb.toString()) }
            baseT = segTime(first); playlistEnd = segTime(last + 1)
            p.setMediaItem(MediaItem.Builder().setMediaId("forfra").setUri(Uri.fromFile(f)).setMimeType(MimeTypes.APPLICATION_M3U8)
                .setMediaMetadata(MediaMetadata.Builder().setTitle("Go' morgen P3 from the start").setArtist("P3 DJ Forfra").build()).build(),
                ((t - baseT) * 1000).toLong())
            p.prepare()
        }
        p.volume = 1f
        p.setAudioAttributes(attrs, true)
        p.playWhenReady = true
        set(Mode.SHOW)
    }

    // ---------- The song list ----------
    private suspend fun loadLog(force: Boolean) {
        if (!force && System.currentTimeMillis() - logLoadedAt < 60_000) return
        logLoadedAt = System.currentTimeMillis()
        val date = LocalDate.now(CPH)
        try {
            val (code, body) = get("$LOG$date.json?t=${System.currentTimeMillis()}")
            if (code == 404) { songs = emptyList(); _state.value = _state.value.copy(songsToday = -1); return }
            if (code != 200) throw Exception("HTTP $code")
            val arr = JSONArray(body)
            val shift = ICY_DELAY_S + lead()
            val out = mutableListOf<Song>()
            var cur: Song? = null
            for (i in 0 until arr.length()) {
                val e = arr.getJSONObject(i)
                val title = e.optString("title").trim()
                if (title.isEmpty()) continue
                val t = Instant.parse(e.getString("t")).toEpochMilli() / 1000.0 - shift
                if (title.startsWith("/")) {
                    if (cur?.title == title) continue
                    cur?.let { out += it.copy(end = t) }
                    cur = Song(title, t, null)
                } else if (cur != null) { out += cur.copy(end = t); cur = null }
            }
            cur?.let { out += it }
            songs = out
            _state.value = _state.value.copy(songsToday = out.size)
        } catch (e: Exception) { Dj.log("Couldn't load today's song list: ${e.message}") }
    }
    private fun songAt(t: Double) = songs.firstOrNull { it.start <= t + 0.5 && (it.end == null || t < it.end - 2) }

    // ---------- Controls ----------
    fun start() = scope.launch {
        try {
            if (!Spotify.loggedIn) { Dj.log("Connect Spotify first."); return@launch }
            Dj.stopLive()
            loadLog(true)
            val (h, m) = startAt().split(":").map { it.trim().toInt() }
            val start = ZonedDateTime.of(LocalDate.now(CPH), LocalTime.of(h, m), CPH).toEpochSecond().toDouble()
            if (start > liveEdge()) { Dj.log("That time hasn't happened yet today."); return@launch }
            handled.clear()
            Dj.log(if (_state.value.songsToday < 0) "No song list for today yet (it's made on weekday mornings from 05:55), so P3's songs will play."
                   else "Today's song list has ${songs.size} songs.")
            _state.value = _state.value.copy(mode = Mode.SHOW)
            playFrom(start)
            loop?.cancel()
            loop = scope.launch { while (isActive) { tick(); delay(500) } }
        } catch (e: Exception) { Dj.log(e.message ?: "Couldn't start Forfra"); stop() }
    }

    fun stop() {
        loop?.cancel(); loop = null
        if (_state.value.mode == Mode.SPOTIFY) scope.launch { runCatching { Spotify.api("PUT", "/me/player/pause") } }
        player?.let { it.volume = 1f; it.setAudioAttributes(attrs, true); if (it.currentMediaItem?.mediaId == "forfra") it.stop() }
        _state.value = _state.value.copy(mode = Mode.OFF, song = null, text = "")
    }

    /** Car / headphones "next": during your song = next Spotify song, during the show = your music now. */
    fun next() {
        when (_state.value.mode) {
            Mode.SPOTIFY -> scope.launch { runCatching { Spotify.api("POST", "/me/player/next") }; delay(600); watchSpotify(true) }
            Mode.SHOW -> skipNow()
            else -> {}
        }
    }
    fun skipNow() {
        if (_state.value.mode != Mode.SHOW || busy) return
        val t = showTime()
        val nxt = songs.firstOrNull { it.start > t }
        scope.launch { swap(Song("/ this bit - of the show", t, minOf(nxt?.start ?: (t + 210), t + 240))) }
    }
    fun backToShow() { val s = _state.value.song ?: return; scope.launch { back(s.end ?: showTime(), "You went back to the show.") } }
    fun hearP3Song() { val s = _state.value.song ?: return; scope.launch { back(s.start, "Playing P3's song after all.") } }
    fun seek(d: Int) {
        if (_state.value.mode != Mode.SHOW) return
        val t = showTime() + d
        if (d < 0) songs.filter { it.start >= t - 1 }.forEach { handled.remove(key(it)) }
        scope.launch { playFrom(t) }
    }
    fun nudge(d: Int) { Spotify.setPref("ffLead", (lead() + d).coerceIn(-10, 30).toString()); scope.launch { loadLog(true) } }

    // ---------- Swapping ----------
    private suspend fun tick() {
        val p = player ?: return
        val st = _state.value
        if (st.mode == Mode.SHOW && !busy) {
            if (p.currentMediaItem?.mediaId != "forfra") { stop(); return }   // something else took over the player
            val t = showTime()
            songAt(t)?.let { if (key(it) !in handled) { swap(it); return } }
            if (p.playbackState == androidx.media3.common.Player.STATE_ENDED) playFrom(t)
            if (songs.isNotEmpty() && (songs.last().end == null || t > songs.last().start)) loadLog(false)
            set(Mode.SHOW)
        } else if (st.mode == Mode.SPOTIFY && !busy) {
            if (now() >= st.returnAt) { busy = true; try { afterYourSong() } finally { busy = false } }
            else if ((System.currentTimeMillis() / 500) % 20 == 0L) watchSpotify(false)
            set(Mode.SPOTIFY)
        }
    }

    private suspend fun swap(s: Song) {
        handled += key(s)
        val p = player ?: return
        busy = true
        spotifyName = null
        // Keep the show streaming silently (keeps the app alive) without fighting Spotify for audio.
        p.setAudioAttributes(attrs, false)
        p.volume = 0f
        _state.value = _state.value.copy(mode = Mode.SPOTIFY, song = s, returnAt = now() + 180)
        try {
            val p3len = s.end?.let { it - s.start } ?: 0.0
            val (name, _) = Dj.startOnPhone(if (fit() && p3len > 60) p3len else 0.0)
            Dj.log("P3 plays ${s.label}. Your Spotify on $name instead.")
            watchSpotify(true)
        } catch (e: Exception) {
            Dj.log(e.message ?: "Couldn't start Spotify")
            p.volume = 1f; p.setAudioAttributes(attrs, true)
            _state.value = _state.value.copy(mode = Mode.SHOW, song = null)
        } finally { busy = false }
        set(_state.value.mode)
    }

    /** Asks Spotify how long your song has left, so we come back when it ends (even after you skip one). */
    private suspend fun watchSpotify(first: Boolean) {
        repeat(if (first) 6 else 1) {
            if (first) delay(1200)
            val r = runCatching { Spotify.api("GET", "/me/player") }.getOrNull()
            val item = r?.optJSONObject("item")
            if (item != null && r.optBoolean("is_playing")) {
                val left = (item.optLong("duration_ms") - r.optLong("progress_ms")) / 1000.0
                spotifyName = (item.optJSONArray("artists")?.optJSONObject(0)?.optString("name") ?: "") + " · " + item.optString("name")
                _state.value = _state.value.copy(returnAt = now() + left - 0.8)
                return
            }
        }
    }

    private suspend fun afterYourSong() {
        loadLog(true)
        val cur = _state.value.song ?: return
        val s = songs.firstOrNull { key(it) == key(cur) } ?: cur
        if (s.end == null) { Dj.log("P3's song is still on, playing another of yours."); watchSpotify(true); return }
        back(s.end, "Your song is over, back to the show.")
    }

    private suspend fun back(t: Double, why: String) {
        Dj.log(why)
        runCatching { Spotify.api("PUT", "/me/player/pause") }.onFailure { Dj.log("Couldn't pause Spotify: ${it.message}") }
        _state.value = _state.value.copy(song = null)
        playFrom(t)
    }

    private fun set(mode: Mode) {
        val st = _state.value
        val text = when (mode) {
            Mode.OFF -> ""
            Mode.SPOTIFY -> (spotifyName ?: "Your music") + (st.song?.let { "\ninstead of ${it.label}" } ?: "")
            Mode.SHOW -> {
                val t = showTime(); val behind = (now() - t).toLong().coerceAtLeast(0)
                "On air at " + Instant.ofEpochMilli((t * 1000).toLong()).atZone(CPH).format(DateTimeFormatter.ofPattern("HH:mm")) +
                    " · ${behind / 3600} h ${(behind % 3600) / 60} min behind live"
            }
        }
        _state.value = st.copy(mode = mode, text = text)
    }

    fun refreshList() = scope.launch { loadLog(true) }
}
