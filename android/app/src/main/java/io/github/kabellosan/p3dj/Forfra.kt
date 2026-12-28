package io.github.kabellosan.p3dj

import android.content.Context
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CancellationException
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
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Radio DJ Forfra: this morning's show from the start, with your Spotify instead of the P3 songs you
 * don't like.
 *
 * DR's own P3 stream (HLS) keeps many hours of past audio in 6.83 s segments. A GitHub job finds
 * the songs in the show's audio (songlog branch). We play the show from a chosen time. P3's songs
 * play too, until you press back (or the big button): then the show goes quiet, one of your songs
 * plays to the end, and the hosts return where P3's song ended. Back during your song brings the
 * hosts right away. A song you've swapped before (Skips) is swapped by itself. With auto swap on, every P3 song is swapped by itself. The show keeps streaming muted underneath, which keeps the
 * app running with the screen locked.
 */
object Forfra {
    private const val BASE = "https://drliveradio2.akamaized.net/hls/live/2118698/p3/"
    private const val SEG = 1024.0 * 320 / 48000
    private const val LOG = "https://raw.githubusercontent.com/Kabellosan/p3dj/songlog/songlog/"
    private const val MANUAL = "manual"
    private val CPH: ZoneId = ZoneId.of("Europe/Copenhagen")

    enum class Mode { OFF, SHOW, SPOTIFY }
    data class State(val mode: Mode = Mode.OFF, val text: String = "", val song: FfSong? = null,
                     val returnAt: Double = 0.0, val songsToday: Int = -1,
                     /** The show is in one of P3's songs right now. */
                     val songOn: Boolean = false,
                     /** You pressed play and the show is being found. What was on before plays until it's ready. */
                     val starting: Boolean = false,
                     /** Spotify has been asked for your music, but it isn't on yet. */
                     val waking: Boolean = false)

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
    private var songs: List<FfSong> = emptyList()
    private var logLoadedAt = 0L
    private var fromAudio = false
    private var audioUntil = 0.0
    private var onAir: String? = null
    private val handled = mutableSetOf<String>()
    private var loop: Job? = null
    private var busy = false
    private var swapJob: Job? = null
    private var startJob: Job? = null
    private var spotifyName: String? = null
    private var skipTitle: String? = null       // the P3 song that this swap put on, or took from, your skip list
    private val attrs = AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build()

    fun attach(context: Context, exo: ExoPlayer) { app = context.applicationContext; player = exo }
    fun detach() { player = null }

    private fun now() = System.currentTimeMillis() / 1000.0
    private fun liveEdge() = now() - 20
    // P3's song info lags, so switch 15 s early on that. Times found in the audio are exact: 1 s.
    private fun audioLead() = Spotify.pref("ffAudioLead")?.toIntOrNull() ?: 1
    private fun icyLead() = Spotify.pref("ffIcyLead")?.toIntOrNull() ?: 15
    fun lead(): Int = if (fromAudio) audioLead() else icyLead()
    fun autoSwap(): Boolean = Spotify.pref("ffAuto") == "1"
    fun startAt(): String = Spotify.pref("ffStartAt")?.let(::clock) ?: "06:00"
    /** "6.30" and "06:30" are both half past six. Null if it isn't a time. */
    fun clock(s: String): String? = Regex("""([01]?\d|2[0-3])[:.]([0-5]\d)""").matchEntire(s.trim())?.destructured?.let { (h, m) -> h.padStart(2, '0') + ":" + m }
    fun fit(): Boolean = Spotify.pref("ffFit") != "0"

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
    private fun segUrl(s: Long) = "$BASE%05d/seg_96000-%08d.ts".format(Locale.US, s / 2000 + 1, s)
    private fun showTime(): Double = baseT + (player?.currentPosition ?: 0) / 1000.0

    /** Plays the show from time t: a playlist file from t up to almost live, like a recording. */
    private suspend fun playFrom(target: Double, play: Boolean = true) {
        val t = minOf(target, liveEdge() - 10)
        if (anchorSeq == 0L) loadAnchor()
        if (!active) return          // stopped while loading
        val p = player ?: return
        // Still inside the current playlist: just jump.
        if (p.currentMediaItem?.mediaId == "forfra" && t >= baseT && t < playlistEnd - 15) {
            p.seekTo(((t - baseT) * 1000).toLong())
            p.prepare()          // does nothing unless the stream had stopped
        } else {
            val first = segAt(t); val last = segAt(liveEdge())
            val sb = StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:7\n#EXT-X-MEDIA-SEQUENCE:$first\n#EXT-X-PLAYLIST-TYPE:VOD\n")
            for (s in first..last) sb.append("#EXTINF:%.5f,\n".format(Locale.US, SEG)).append(segUrl(s)).append('\n')
            sb.append("#EXT-X-ENDLIST\n")
            val f = File(app.cacheDir, "forfra-$first.m3u8")
            app.cacheDir.listFiles { x -> x.name.startsWith("forfra-") }?.forEach { it.delete() }
            withContext(Dispatchers.IO) { f.writeText(sb.toString()) }
            baseT = segTime(first); playlistEnd = segTime(last + 1)
            p.setMediaItem(MediaItem.Builder().setMediaId("forfra").setUri(Uri.fromFile(f)).setMimeType(MimeTypes.APPLICATION_M3U8)
                .setMediaMetadata(MediaMetadata.Builder().setTitle("Go' morgen P3 from the start").setArtist("Radio DJ Forfra").build()).build(),
                ((t - baseT) * 1000).toLong())
            p.prepare()
        }
        p.volume = 1f
        p.setAudioAttributes(attrs, true)
        p.playWhenReady = play
        set(Mode.SHOW)
    }

    // ---------- The song list ----------
    private suspend fun loadLog(force: Boolean) {
        if (!force && System.currentTimeMillis() - logLoadedAt < 60_000) return
        logLoadedAt = System.currentTimeMillis()
        val date = LocalDate.now(CPH)
        try {
            val icy = getLog("$date")?.let { SongList.fromIcy(JSONArray(it), icyLead()) }
            val found = getLog("$date-audio")?.let { JSONObject(it) }?.takeIf { (it.optJSONArray("songs")?.length() ?: 0) > 0 }
            val list = if (found != null) SongList.fromAudio(found, icy.orEmpty(), icyLead(), audioLead())
                else FfList(icy.orEmpty(), false, 0.0)
            songs = list.songs; fromAudio = list.fromAudio; audioUntil = list.audioUntil
            _state.value = _state.value.copy(songsToday = if (icy == null && found == null) -1 else songs.size)
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { Dj.log("Couldn't load today's song list: ${e.message}") }
    }
    private suspend fun getLog(name: String): String? {
        val (code, body) = get("$LOG$name.json?t=${System.currentTimeMillis()}")
        if (code == 404) return null
        if (code != 200) throw Exception("HTTP $code")
        return body
    }
    private fun onAirText(s: FfSong) = if (s.title == SongList.UNNAMED) "P3 is playing a song" else "P3 plays ${s.label}"
    private fun songAt(t: Double) = SongList.at(songs, t)
    /** The song list is still growing: P3's last song is on, or the audio check is catching up with us. */
    private fun listMayGrow(t: Double) = if (fromAudio) t > audioUntil - 240 else songs.lastOrNull().let { it == null || it.end == null || t > it.start }

    // ---------- Controls ----------
    fun start() {
        if (startJob?.isActive == true) return
        _state.value = _state.value.copy(starting = true)
        startJob = scope.launch {
            open()
            _state.value = _state.value.copy(starting = false)
        }
    }

    private suspend fun open() {
        try {
            anchorSeq = 0            // read DR's clock afresh each time
            loadLog(true)
            val (h, m) = startAt().split(":").map { it.trim().toInt() }
            val start = ZonedDateTime.of(LocalDate.now(CPH), LocalTime.of(h, m), CPH).toEpochSecond().toDouble()
            if (start > liveEdge()) { Dj.tell("It isn't ${startAt()} yet, so there's nothing to play from there."); return }
            loadAnchor()
            // Only now does whatever was playing make way.
            Dj.stopLive()
            handled.clear(); onAir = null
            Dj.log(when {
                _state.value.songsToday < 0 -> "No song list for today yet (it's made on weekday mornings from 05:55). P3's songs play, back still brings your music."
                fromAudio -> "Today's ${songs.size} songs were found in the show's audio, so you come back as the hosts start talking."
                else -> "Today's song list has ${songs.size} songs."
            })
            _state.value = _state.value.copy(mode = Mode.SHOW)
            SpotifyRemote.hold(app)
            Dj.prepareSongs()
            playFrom(start)
            loop?.cancel()
            loop = scope.launch {
                while (isActive) {
                    try { tick() } catch (e: CancellationException) { throw e } catch (e: Exception) { Dj.log("Forfra: ${e.message}") }
                    delay(500)
                }
            }
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { Dj.tell(e.message ?: "Couldn't start Forfra"); stop() }
    }

    fun stop() {
        startJob?.cancel()
        _state.value = _state.value.copy(starting = false)
        if (!active) return
        loop?.cancel(); loop = null
        swapJob?.cancel()
        endSpotify(pause = true)
        _state.value = _state.value.copy(mode = Mode.OFF, song = null, text = "")
        SpotifyRemote.release(app)
        player?.let {
            it.volume = 1f; it.setAudioAttributes(attrs, true)
            if (it.currentMediaItem?.mediaId == "forfra") { it.playWhenReady = false; it.stop() }
            else Dj.onPlaying(it.isPlaying)          // live P3 was started instead (Android Auto)
        }
    }

    private fun endSpotify(pause: Boolean) {
        SpotifyWatch.stop()
        Dj.keepCpuOn(false)
        if (pause && _state.value.mode == Mode.SPOTIFY) Dj.pauseSpotify()
        busy = false
        _state.value = _state.value.copy(waking = false)
    }

    /** Car / headphones "next": during your song = next Spotify song, during the show = your music now. */
    fun next() {
        when (_state.value.mode) {
            Mode.SPOTIFY -> Dj.nextOnSpotify()
            Mode.SHOW -> skipNow()
            else -> {}
        }
    }

    /** The back button flips: show, your Spotify, back to the hosts. */
    fun flip() { if (_state.value.mode == Mode.SPOTIFY) backToShow("Back button: back to the hosts.") else skipNow() }

    /**
     * Your music right away. During a P3 song it takes the rest of that song. Between songs it takes
     * the time up to P3's next song, at most 4 minutes.
     */
    fun skipNow() {
        if (_state.value.mode != Mode.SHOW || busy) return
        if (!Spotify.loggedIn) { Dj.tell(Dj.CONNECT_FIRST); return }
        val t = showTime()
        val s = songAt(t)
        val title = s?.takeIf { it.sure && it.title != SongList.UNNAMED }?.title
        if (s?.end != null) { swap(s, t, title); return }
        val next = songs.firstOrNull { it.start > t }
        swap(FfSong(MANUAL, t, if (next != null) minOf(next.start, t + 240) else t + 210), t, title)
    }
    fun backToShow(why: String = "You went back to the show.") {
        val s = _state.value.song ?: return
        val to = endOf(s)
        scope.launch { back(to, why) }
    }
    private fun endOf(s: FfSong) = (if (s.title == MANUAL) s.end else SongList.again(songs, s)?.end ?: s.end) ?: showTime()
    fun hearP3Song() { val s = _state.value.song ?: return; skipTitle?.let(Skips::forget); scope.launch { back(s.start, "Playing P3's song after all.") } }

    /** You changed your mind before your music started: the show just gets its volume back. */
    fun neverMind() {
        if (!_state.value.waking) return
        swapJob?.cancel()
        endSpotify(pause = true)
        player?.let { it.volume = 1f; it.setAudioAttributes(attrs, true) }
        _state.value = _state.value.copy(mode = Mode.SHOW, song = null)
        Dj.log("Never mind, staying with the show.")
        set(Mode.SHOW)
    }

    /** Pause pressed on Radio DJ itself while your music plays: all quiet, and play brings the hosts. */
    fun pausedByYou() {
        val s = _state.value.song ?: return
        if (_state.value.mode != Mode.SPOTIFY) return
        val to = endOf(s)
        scope.launch { back(to, "Paused.", play = false) }
    }
    fun seek(d: Int) {
        if (_state.value.mode == Mode.SPOTIFY) Dj.note("Your music is on. Go back to the show first.")
        if (_state.value.mode != Mode.SHOW) return
        val t = showTime() + d
        Dj.note(if (d > 0 && t > liveEdge() - 10) "You've caught up with live, so that's as far as it goes." else if (d < 0) "${-d} s back" else "$d s ahead")
        if (d < 0) songs.filter { it.start >= t - 1 }.forEach { handled.remove(it.key) }
        scope.launch { playFrom(t) }
    }
    fun nudge(d: Int) {
        val to = (lead() + d).coerceIn(-10, 30)
        if (to == lead()) { Dj.note(if (d > 0) "That's as early as it goes." else "That's as late as it goes."); return }
        Spotify.setPref(if (fromAudio) "ffAudioLead" else "ffIcyLead", to.toString())
        scope.launch { loadLog(true) }
    }

    // ---------- Swapping ----------
    private suspend fun tick() {
        val p = player ?: return
        val st = _state.value
        if (busy) return
        if (st.mode == Mode.SHOW) {
            if (p.currentMediaItem?.mediaId != "forfra") { stop(); return }   // something else took over the player
            if (!p.playWhenReady) return
            val t = showTime()
            val s = songAt(t)
            if (s != null && s.key !in handled) {
                // P3's own song info is moved early, so on that wait for the song itself, not to cut off the hosts.
                val begun = t >= s.start + if (fromAudio && s.start <= audioUntil) 0 else icyLead()
                if (s.sure && begun && Skips.wants(s.title)) { Dj.log("You've skipped ${s.label} before."); swap(s, t, s.title); return }
                if (autoSwap()) { swap(s, t, null); return }
            }
            if (s?.key != onAir) { onAir = s?.key; if (s != null) Dj.log("${onAirText(s)}. Press back for your music instead.") }
            if (p.playbackState == Player.STATE_ENDED) playFrom(t)
            if (listMayGrow(t)) loadLog(false)
            set(Mode.SHOW)
        } else if (st.mode == Mode.SPOTIFY) {
            // The quiet show underneath reached live: rewind it, because it keeps the app running.
            if (p.playbackState == Player.STATE_ENDED) st.song?.let { p.seekTo(((it.start - baseT) * 1000).toLong().coerceAtLeast(0)) }
            if (now() >= st.returnAt && !SpotifyWatch.paused) afterYourSong()
            else set(Mode.SPOTIFY)
        }
    }

    /** [title] = the P3 song to put on your skip list, once your music is on. Null when you didn't choose, or it's unknown. */
    private fun swap(s: FfSong, from: Double, title: String?) {
        handled += s.key
        val p = player ?: return
        busy = true
        spotifyName = null
        skipTitle = title
        Dj.keepCpuOn(true)
        // Keep the show streaming silently (keeps the app alive) without fighting Spotify for audio.
        p.setAudioAttributes(attrs, false)
        p.volume = 0.25f
        _state.value = _state.value.copy(mode = Mode.SPOTIFY, song = s, returnAt = now() + 180, waking = true)
        swapJob?.cancel()
        swapJob = scope.launch {
            try {
                val left = s.end?.let { it - maxOf(s.start, from) } ?: 0.0       // what's left of P3's song
                val (name, len) = Dj.startOnPhone(if (fit() && left > 60) left else 0.0)
                p.volume = 0f
                title?.let(Skips::add)
                if (len != null) _state.value = _state.value.copy(returnAt = now() + len - 1)
                Dj.log(if (s.title == MANUAL) "Your Spotify on $name." else "Your Spotify on $name instead of ${s.label}.")
                SpotifyWatch.start(
                    onLook = { look ->
                        spotifyName = look.point.name
                        // Come back when your song ends, also after you skip to another one.
                        if (look.playing) _state.value = _state.value.copy(returnAt = now() + look.leftMs / 1000.0 - 0.8)
                    },
                    onBack = { backToShow("Back button: back to the hosts.") },
                    onGivenUp = { Dj.log("Paused for 15 minutes, stopping."); stop() },
                )
                busy = false
                _state.value = _state.value.copy(waking = false)
            } catch (e: CancellationException) {
                if (_state.value.mode != Mode.SPOTIFY) Dj.pauseSpotify()     // the call to start it may have got through after all
                throw e
            } catch (e: Exception) {
                Dj.tell(e.message ?: "Couldn't start Spotify")
                endSpotify(pause = false)
                p.volume = 1f; p.setAudioAttributes(attrs, true)
                _state.value = _state.value.copy(mode = Mode.SHOW, song = null)
            }
            set(_state.value.mode)
        }
    }

    private suspend fun afterYourSong() {
        val cur = _state.value.song ?: return
        if (cur.title != MANUAL) {
            loadLog(true)
            if (_state.value.song?.key != cur.key) return       // you pressed back meanwhile
        }
        val s = if (cur.title == MANUAL) cur else SongList.again(songs, cur)
        if (s == null && fromAudio) { back(cur.start, "That was only a jingle, back to the show."); return }
        val end = (s ?: cur).end
        if (end == null) {
            Dj.log("P3's song is still on, playing another of yours.")
            _state.value = _state.value.copy(returnAt = now() + 30)     // the next look at Spotify sets the real time
            return
        }
        back(end, "Your song is over, back to the show.")
    }

    private suspend fun back(t: Double, why: String, play: Boolean = true) {
        if (_state.value.mode != Mode.SPOTIFY) return
        Dj.log(why)
        swapJob?.cancel()
        endSpotify(pause = true)
        _state.value = _state.value.copy(mode = Mode.SHOW, song = null)
        playFrom(t, play)
    }

    private fun set(mode: Mode) {
        val st = _state.value
        val text = when (mode) {
            Mode.OFF -> ""
            Mode.SPOTIFY -> (spotifyName ?: "Your music") + (st.song?.takeIf { it.title != MANUAL }?.let { "\ninstead of ${it.label}" } ?: "")
            Mode.SHOW -> {
                val t = showTime(); val behind = (now() - t).toLong().coerceAtLeast(0)
                "On air at " + Instant.ofEpochMilli((t * 1000).toLong()).atZone(CPH).format(DateTimeFormatter.ofPattern("HH:mm")) +
                    " · ${behind / 3600} h ${(behind % 3600) / 60} min behind live" +
                    (songAt(t)?.let { "\n" + onAirText(it) } ?: "")
            }
        }
        _state.value = st.copy(mode = mode, text = text, songOn = mode == Mode.SHOW && songAt(showTime()) != null)
    }

    fun refreshList() = scope.launch { loadLog(true) }
}
