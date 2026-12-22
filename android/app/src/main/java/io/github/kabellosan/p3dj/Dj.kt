package io.github.kabellosan.p3dj

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The Radio DJ brain, ported from the web app.
 *
 * P3's stream says "/ Artist - Title" when a song starts and goes back to the show
 * description when the hosts return. On Skip we mute P3 (it keeps streaming, so the app
 * stays alive and we stay at the live edge) and Spotify plays a song on this phone.
 * The back button flips to your Spotify instead: it stays there, and picks up the same song at the
 * same spot next time, until back is pressed again.
 * We come back from a skip when the song's real length has passed, when the show text returns after
 * most of the song, or when P3 starts the next song.
 */
object Dj {
    private const val OUTRO_S = 14.0
    private const val UNKNOWN_SONG_S = 210.0
    private const val MATCH_GAP_S = 20.0
    private const val MIN_HOLD_S = 30.0      // never bounce back to P3 sooner than this on its own
    private const val ADOPT_WINDOW_S = 30.0
    private const val DJ_PLAYLIST = "37i9dQZF1EYkqdzj48dyYq"

    enum class Mode { OFF, P3, SPOTIFY }

    data class Song(val title: String, val artist: String, val track: String?, val startMs: Long,
                    val startKnown: Boolean, val len: Double?) {
        val endMs: Long get() = startMs + (((len ?: UNKNOWN_SONG_S) - OUTRO_S) * 1000).toLong()
        val label: String get() = if (track != null) "$artist · $track" else artist
    }

    data class State(val mode: Mode = Mode.OFF, val nowPlaying: String = "", val returnAtMs: Long = 0,
                     val manual: Boolean = false,
                     val log: List<String> = emptyList())

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var app: Context
    private var player: ExoPlayer? = null
    private var song: Song? = null
    private var skipping: Song? = null
    private var lastSongTitle: String? = null
    private var firstTitle = true
    private var returnJob: Job? = null
    private var startJob: Job? = null
    private var skipStartedMs = 0L
    private var resumePoint: SpotifyPoint? = null
    private var cpu: PowerManager.WakeLock? = null
    private var pool: List<Spotify.Track> = emptyList()
    private var poolIdx = 0
    private val recent = ArrayDeque<String>()

    private val attrs = AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build()

    fun attach(context: Context, exo: ExoPlayer) {
        app = context.applicationContext
        Spotify.init(app)
        player = exo
        cpu = (app.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "p3dj:music").apply { setReferenceCounted(false) }
    }

    fun detach() { player = null; Forfra.detach() }

    /** Keeps the timers running with the screen off while Spotify plays. (ExoPlayer does it while P3 plays.) */
    internal fun keepCpuOn(on: Boolean) {
        cpu?.let { if (on) it.acquire(4 * 3600_000L) else if (it.isHeld) it.release() }
    }

    /** Pauses Spotify both ways: directly on the phone (instant, works without signal) and through its servers. */
    internal fun pauseSpotify() {
        SpotifyRemote.pause()
        scope.launch {
            runCatching { Spotify.api("PUT", "/me/player/pause") }
                .onFailure { if (!SpotifyRemote.connected) log("Couldn't pause Spotify: ${it.message}") }
        }
    }

    fun log(msg: String) {
        val line = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date()) + "  " + msg
        Log.i("P3DJ", msg)
        _state.value = _state.value.copy(log = (listOf(line) + _state.value.log).take(60))
    }

    private fun now() = SystemClock.elapsedRealtime()
    private fun songPlaying() = song?.let { now() < it.endMs } == true

    private fun publish() {
        val s = song
        _state.value = _state.value.copy(
            nowPlaying = when (_state.value.mode) {
                Mode.SPOTIFY -> if (_state.value.manual) SpotifyWatch.last?.point?.name ?: "Your music"
                    else skipping?.let { "Skipping: ${it.label}" } ?: "Skipping"
                else -> if (s != null && songPlaying()) s.label else "P3 live"
            })
    }

    // ---------- Called by the player ----------
    fun onPlaying(isPlaying: Boolean) {
        if (Forfra.active || Shows.active) return
        if (isPlaying && _state.value.mode == Mode.OFF) { _state.value = _state.value.copy(mode = Mode.P3); publish() }
        if (isPlaying) SpotifyRemote.hold(app)
    }

    /** Forfra is starting: leave live mode without touching the player. */
    fun stopLive() {
        if (_state.value.mode == Mode.OFF) return
        endSpotify(pause = true)
        _state.value = _state.value.copy(mode = Mode.OFF)
        publish()
    }

    fun onStopped() {
        endSpotify(pause = true)
        player?.volume = 1f
        _state.value = _state.value.copy(mode = Mode.OFF)
        if (!Forfra.active) SpotifyRemote.release(app)
        publish()
    }

    /** Pause pressed on Radio DJ itself while your music plays: everything goes quiet, play brings the hosts. */
    fun pausedByYou() {
        if (_state.value.mode != Mode.SPOTIFY) return
        endSpotify(pause = true)
        player?.let { it.volume = 1f; it.setAudioAttributes(attrs, true) }
        _state.value = _state.value.copy(mode = Mode.P3)
        publish()
    }

    private fun endSpotify(pause: Boolean) {
        returnJob?.cancel()
        startJob?.cancel()
        SpotifyWatch.stop()
        keepCpuOn(false)
        if (pause && _state.value.mode == Mode.SPOTIFY) pauseSpotify()
        skipping = null
        _state.value = _state.value.copy(returnAtMs = 0, manual = false)
    }

    fun onTitle(raw: String?) {
        val title = raw?.trim() ?: ""
        val first = firstTitle
        firstTitle = false
        if (title.startsWith("/")) {
            if (title == lastSongTitle) return
            lastSongTitle = title
            val s = title.removePrefix("/").trim()
            val i = s.indexOf(" - ")
            val artist = if (i >= 0) s.substring(0, i) else s
            val track = if (i >= 0) s.substring(i + 3) else null
            val seen = now()
            scope.launch {
                val len = if (Spotify.loggedIn) Spotify.songLength(artist, track) else null
                val start = if (!first) seen - 3000 else seen - 45000
                song = Song(title, artist, track, start, !first, len)
                log("P3 song: $artist - ${track ?: ""} (${len?.let { "${it.toInt()} s" } ?: "length unknown"})")
                onNewSong()
                publish()
            }
        } else if (title.isNotEmpty()) {
            // Show text is back: usually the hosts, but only trust it late in the song.
            val sk = skipping
            if (_state.value.mode == Mode.SPOTIFY && !_state.value.manual && sk != null) {
                val played = (now() - sk.startMs) / 1000.0
                val enough = sk.len?.let { played >= 0.6 * it } ?: (played >= 90)
                if (enough && sinceSkipS() >= MIN_HOLD_S) back("P3's now-playing says the show is back, back to P3.")
            }
            publish()
        }
    }

    private fun sinceSkipS() = (now() - skipStartedMs) / 1000.0

    private fun onNewSong() {
        val s = song ?: return
        if (_state.value.mode != Mode.SPOTIFY || _state.value.manual || skipping?.title == s.title) return
        // P3's song info often lags a few seconds: a song announced just after the skip is
        // the one you were actually skipping.
        if (sinceSkipS() < ADOPT_WINDOW_S) {
            skipping = s
            val at = maxOf(s.endMs, skipStartedMs + (MIN_HOLD_S * 1000).toLong())
            _state.value = _state.value.copy(returnAtMs = at)
            scheduleReturn(at)
            log("P3's song info caught up: you're skipping ${s.artist} - ${s.track ?: ""}.")
            publish()
            return
        }
        back("P3 started a new song, back to P3.")
    }

    // ---------- Skip and return ----------
    fun skip() {
        if (_state.value.mode != Mode.P3) return
        if (!Spotify.loggedIn) { log("Connect Spotify first."); return }
        val p = player ?: return
        skipStartedMs = now()
        skipping = if (songPlaying()) song else null
        var returnAt = maxOf(skipping?.endMs ?: (now() + (UNKNOWN_SONG_S * 1000).toLong()),
            skipStartedMs + (MIN_HOLD_S * 1000).toLong())
        if (skipping == null) log("Can't tell which song is on, so skipping for 3:30.")
        else if (!skipping!!.startKnown) log("Started mid-song, so the return time is a guess.")
        _state.value = _state.value.copy(mode = Mode.SPOTIFY, manual = false, returnAtMs = returnAt)
        publish()
        toSpotify("Skip failed") {
            var target = 0.0
            val sk = skipping
            if (sk?.len != null && sk.startKnown) {
                target = (sk.startMs + sk.len * 1000 - now()) / 1000.0 - MATCH_GAP_S
                if (target < 45) target = 0.0
            }
            val (name, len) = startOnPhone(target)
            // P3's song info may have caught up while Spotify was starting.
            _state.value.returnAtMs.takeIf { it > 0 }?.let { returnAt = it }
            if (len != null) returnAt = now() + ((len - 1) * 1000).toLong()
            _state.value = _state.value.copy(returnAtMs = returnAt)
            log("Skipped → Spotify on $name, back in ${(returnAt - now()) / 1000} s")
            scheduleReturn(returnAt)
        }
    }

    /** The car's back button: P3 to your Spotify and back, as often as you like. */
    fun flip() {
        when (_state.value.mode) {
            Mode.OFF -> return
            Mode.SPOTIFY -> { back("Back button: P3 live. Your Spotify song waits where it was."); return }
            Mode.P3 -> {}
        }
        if (!Spotify.loggedIn) { log("Connect Spotify first."); return }
        val pt = resumePoint
        skipping = null
        _state.value = _state.value.copy(mode = Mode.SPOTIFY, manual = true, returnAtMs = 0)
        publish()
        toSpotify("Couldn't switch to Spotify") {
            val (name, _) = if (pt == null) startOnPhone(0.0)
                else startOnPhone({ id -> resumeSpotify(id, pt); null }, { pt.uri to null })
            log(if (pt == null) "Back button: your Spotify on $name." else "Back button: your Spotify, picking up ${pt.name} on $name.")
        }
    }

    /** Hands the sound to Spotify. P3 stays on quietly until your music starts, so there's no dead air. */
    private fun toSpotify(failed: String, start: suspend () -> Unit) {
        val p = player ?: return
        keepCpuOn(true)
        // Keep P3 streaming silently and stop it from pausing when Spotify takes over the audio.
        p.setAudioAttributes(attrs, false)
        p.volume = 0.25f
        startJob?.cancel()
        startJob = scope.launch {
            try {
                start()
                p.volume = 0f
                SpotifyWatch.start(
                    onLook = { publish() },
                    onBack = { back("Back button: P3 live. Your song waits where it was.", it) },
                    onGivenUp = { log("Paused for 15 minutes, stopping."); p.playWhenReady = false; p.stop(); onStopped() },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log(e.message ?: failed)
                restoreP3()
            }
        }
    }

    private fun scheduleReturn(atMs: Long) {
        returnJob?.cancel()
        returnJob = scope.launch {
            delay((atMs - now()).coerceAtLeast(0))
            if (SpotifyWatch.paused) {
                log("Your music is paused, so P3 waits until you press play.")
                while (SpotifyWatch.paused) delay(500)
            }
            back("P3's song should be over, back to P3.")
        }
    }

    fun back(reason: String, point: SpotifyPoint? = null) {
        if (_state.value.mode != Mode.SPOTIFY) return
        log(reason)
        // Remember your song and the spot, so the back button can pick it up again.
        val look = SpotifyWatch.last
        (point ?: look?.point?.let { p -> p.copy(ms = if (look.playing) minOf(p.ms + now() - look.atMs, p.lenMs) else p.ms) })
            ?.let { resumePoint = it }
        pauseSpotify()
        restoreP3()
    }

    private fun restoreP3() {
        endSpotify(pause = false)
        player?.let {
            it.volume = 1f
            it.setAudioAttributes(attrs, true)   // taking audio focus also pauses Spotify
            it.prepare()                         // does nothing unless the stream had stopped
            it.play()
        }
        _state.value = _state.value.copy(mode = Mode.P3)
        publish()
    }

    // ---------- Spotify on this phone ----------
    private fun source(): String = Spotify.pref("source") ?: ""
    private fun isDj() = source().lowercase().let { it == "dj" || it.contains(DJ_PLAYLIST.lowercase()) }
    private fun playlistId(): String? =
        if (isDj()) null else Regex("playlist[/:]([A-Za-z0-9]+)").find(source())?.groupValues?.get(1)

    /** This phone in Spotify's device list, not some other phone or computer. */
    private suspend fun phoneDevice(): Spotify.Device? {
        val phones = Spotify.devices().filter { it.type == "Smartphone" }
        val myName = Settings.Global.getString(app.contentResolver, Settings.Global.DEVICE_NAME)
        val dev = phones.firstOrNull { it.name == myName }
            ?: phones.firstOrNull { it.name.contains(Build.MODEL, true) }
            ?: phones.firstOrNull { it.active }
            ?: phones.firstOrNull()
        if (dev != null) { Spotify.setPref("phoneId", dev.id); Spotify.setPref("phoneName", dev.name) }
        return dev
    }

    internal suspend fun startOnPhone(target: Double): Pair<String, Double?> = startOnPhone({ startMusic(it, target) }) {
        val list = playlistId()
        if (target <= 0 && list != null) "spotify:playlist:$list" to null
        else {
            ensurePool()
            val pick = if (target > 0) pickForLength(target) else null
            (pick?.uri ?: nextUris(1).firstOrNull()) to pick?.seconds
        }
    }

    /**
     * Starts your music on this phone, waking Spotify first if it's asleep.
     * [start] plays on a Spotify device, [direct] says what to play when only the direct line to the app works.
     */
    private suspend fun startOnPhone(
        start: suspend (String) -> Double?, direct: suspend () -> Pair<String?, Double?>,
    ): Pair<String, Double?> {
        val myPhone = Spotify.pref("phoneName") ?: "your phone"
        phoneDevice()?.let { dev ->
            try { return dev.name to start(dev.id) }
            catch (e: Exception) { if (!isDeviceError(e)) throw e }     // listed, but asleep after all
        }
        // Wake the Spotify app in the background. Works with the screen off.
        val awake = SpotifyRemote.connect(app)
        if (awake) {
            repeat(8) {
                val dev = runCatching { phoneDevice() }.getOrNull()
                if (dev != null) {
                    try { val len = start(dev.id); log("Woke Spotify in the background."); return dev.name to len }
                    catch (e: Exception) { if (!isDeviceError(e)) throw e }
                }
                delay(700)
            }
            val (uri, len) = direct()
            if (uri != null) { SpotifyRemote.play(uri); log("Started Spotify directly."); return myPhone to len }
        }
        Spotify.pref("phoneId")?.let { id ->
            try { val len = start(id); log("Woke Spotify on your phone."); return myPhone to len }
            catch (e: Exception) { if (!isDeviceError(e)) throw e }
        }
        // Last resort, and Android only allows it while Radio DJ is on the screen.
        if (MainActivity.visible) {
            log("Spotify is asleep, opening it…")
            app.packageManager.getLaunchIntentForPackage("com.spotify.music")?.let {
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { app.startActivity(it) }
            }
            repeat(20) {
                delay(1000)
                val dev = runCatching { phoneDevice() }.getOrNull()
                if (dev != null) return dev.name to start(dev.id)
            }
        }
        throw Exception("Couldn't wake Spotify (${SpotifyRemote.status.value}). Staying on P3.")
    }

    /** Carries on with the song you left, at the same spot. */
    private suspend fun resumeSpotify(deviceId: String, pt: SpotifyPoint) {
        val url = "/me/player/play?device_id=$deviceId"
        if (pt.context != null && Regex("spotify:(playlist|album):.*").matches(pt.context)) {
            try {
                Spotify.api("PUT", url, org.json.JSONObject().put("context_uri", pt.context)
                    .put("offset", org.json.JSONObject().put("uri", pt.uri)).put("position_ms", pt.ms))
                return
            } catch (e: Exception) { if (e is CancellationException || isDeviceError(e)) throw e }
        }
        runCatching { ensurePool() }
        val uris = org.json.JSONArray(listOf(pt.uri) + nextUris(9).filter { it != pt.uri })
        Spotify.api("PUT", url, org.json.JSONObject().put("uris", uris).put("position_ms", pt.ms))
    }

    private fun isDeviceError(e: Exception) = e is Spotify.ApiError && (e.code == 404 || e.message?.contains("device", true) == true)

    private suspend fun ensurePool() {
        if (pool.isEmpty()) {
            pool = Spotify.loadTracks(playlistId())
            poolIdx = 0
            log("Loaded ${pool.size} songs.")
        }
    }
    fun resetPool() { pool = emptyList() }

    private fun nextUris(n: Int): List<String> = (0 until minOf(n, pool.size)).map { pool[(poolIdx++) % pool.size].uri }

    private fun pickForLength(target: Double): Spotify.Track? {
        val fits = pool.filter { it.seconds in (target - 25)..target && it.uri !in recent }
        val pick = fits.randomOrNull() ?: pool.filter { it.seconds <= target && it.uri !in recent }.maxByOrNull { it.seconds }
        pick?.let { recent.addLast(it.uri); if (recent.size > 30) recent.removeFirst() }
        return pick
    }

    /** Starts music on the device. Returns the song length if it picked a length-matched song. */
    private suspend fun startMusic(deviceId: String, target: Double): Double? {
        val url = "/me/player/play?device_id=$deviceId"
        if (target > 0 && !isDj()) {
            ensurePool()
            pickForLength(target)?.let { pick ->
                val uris = org.json.JSONArray((listOf(pick.uri) + nextUris(5).filter { it != pick.uri }))
                Spotify.api("PUT", url, org.json.JSONObject().put("uris", uris))
                log("Picked \"${pick.name}\" (${pick.seconds.toInt() / 60}:${"%02d".format(pick.seconds.toInt() % 60)}) to fit P3's song.")
                return pick.seconds
            }
            log("No song of yours is short enough to fit, playing as usual.")
        }
        if (isDj()) {
            try {
                Spotify.api("PUT", url, org.json.JSONObject().put("context_uri", "spotify:playlist:$DJ_PLAYLIST"))
                log("Started Spotify's DJ."); return null
            } catch (e: Exception) {
                if (isDeviceError(e)) throw e
                log("Spotify wouldn't start the DJ, playing your Liked Songs instead.")
            }
        }
        playlistId()?.let { id ->
            try {
                runCatching { Spotify.api("PUT", "/me/player/shuffle?state=true&device_id=$deviceId") }
                Spotify.api("PUT", url, org.json.JSONObject().put("context_uri", "spotify:playlist:$id"))
                return null
            } catch (e: Exception) {
                if (isDeviceError(e)) throw e
                log("Couldn't play that playlist, using your songs list instead.")
            }
        }
        ensurePool()
        Spotify.api("PUT", url, org.json.JSONObject().put("uris", org.json.JSONArray(nextUris(10))))
        return null
    }
}
