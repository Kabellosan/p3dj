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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
 * We come back from a skip when the hosts are heard talking (HostsEar), or when P3 goes straight into
 * the next song. Song lengths only decide when the ear isn't working, or when it has heard nobody for
 * far longer than the song can last.
 * A song you skip is remembered (Skips) and skipped by itself the next time P3 announces it.
 */
object Dj {
    private const val OUTRO_S = 14.0
    private const val UNKNOWN_SONG_S = 210.0
    private const val PICK_EXTRA_S = 25.0    // your song may run this much past P3's, so it's cut off by the hosts, not the other way round
    private const val EAR_LIMIT_S = 120.0    // nobody heard this long after P3's song must have ended: come back anyway
    private const val EAR_MIN_S = 300.0
    private const val EAR_LIMIT_UNKNOWN_S = 480.0
    private const val MIN_HOLD_S = 30.0      // never bounce back to P3 sooner than this on its own
    private const val DJ_PLAYLIST = "37i9dQZF1EYkqdzj48dyYq"

    const val CONNECT_FIRST = "Connect Spotify first. It's under Your music on this page."

    enum class Mode { OFF, P3, SPOTIFY }

    data class Song(val title: String, val artist: String, val track: String?, val startMs: Long,
                    val startKnown: Boolean, val len: Double?) {
        val endMs: Long get() = startMs + (((len ?: UNKNOWN_SONG_S) - OUTRO_S) * 1000).toLong()
        val label: String get() = if (track != null) "$artist · $track" else artist
    }

    data class State(val mode: Mode = Mode.OFF, val nowPlaying: String = "", val returnAtMs: Long = 0,
                     val manual: Boolean = false,
                     /** The radio is playing a song right now, not the hosts talking. */
                     val songOn: Boolean = false,
                     /** Spotify has been asked for your music, but it isn't on yet. */
                     val waking: Boolean = false,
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
    private var tuned = Channels.all.first()  // the channel in the player
    private var titleIsSong = false          // P3's latest text is a song, not the show's description
    private val judge = SkipJudge()
    private var againJob: Job? = null
    private var returnJob: Job? = null
    private var startJob: Job? = null
    private var skipStartedMs = 0L
    private var resumePoint: SpotifyPoint? = null
    private var cpu: PowerManager.WakeLock? = null
    private var songs: Spotify.Songs? = null     // your music, as far as Spotify lets us list it
    private val loading = Mutex()
    private val shuffle by lazy { SmartShuffle(Spotify.pref("heard")) }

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

    /** An answer to something you just did, shown on the screen for a few seconds. */
    data class Note(val text: String, val atMs: Long)
    private val _note = MutableStateFlow<Note?>(null)
    val note: StateFlow<Note?> = _note
    fun note(msg: String) { _note.value = Note(msg, now()) }
    /** Shown on the screen, and kept in the log. */
    fun tell(msg: String) { log(msg); note(msg) }

    private fun now() = SystemClock.elapsedRealtime()
    private fun songPlaying() = song?.let { now() < it.endMs } == true

    private fun publish() {
        val s = song
        _state.value = _state.value.copy(
            songOn = titleIsSong && songPlaying(),
            nowPlaying = when (_state.value.mode) {
                Mode.SPOTIFY -> if (_state.value.manual) SpotifyWatch.last?.point?.name ?: "Your music"
                    else skipping?.let { "Skipping: ${it.label}" } ?: "Skipping"
                else -> if (s != null && songPlaying()) s.label else "${tuned.name} live"
            })
    }

    // ---------- Called by the player ----------
    fun onPlaying(isPlaying: Boolean) {
        if (Forfra.active || Shows.active) return
        if (isPlaying && _state.value.mode == Mode.OFF) { _state.value = _state.value.copy(mode = Mode.P3); skipAgain(); publish() }
        if (isPlaying) { SpotifyRemote.hold(app); prepareSongs() }
    }

    /** Another channel is in the player: what the last one was playing doesn't count any more. */
    fun tunedTo(c: Channel) {
        Channels.current = c
        if (c == tuned) return
        // Your music gives way: you picked a channel to hear it.
        if (_state.value.mode == Mode.SPOTIFY) back("Changing to ${c.name}.", byYou = false)
        againJob?.cancel()
        HostsEar.stop()
        judge.reset()
        titleIsSong = false
        tuned = c
        song = null
        lastSongTitle = null
        firstTitle = true
        log("Channel: ${c.name}")
        publish()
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
        againJob?.cancel()
        judge.reset()
        HostsEar.stop()
        startJob?.cancel()
        SpotifyWatch.stop()
        keepCpuOn(false)
        if (pause && _state.value.mode == Mode.SPOTIFY) pauseSpotify()
        skipping = null
        _state.value = _state.value.copy(returnAtMs = 0, manual = false, waking = false)
    }

    /** [began] = the title came up while we were reading along, so the song starts now. Otherwise it may have been on for a while. */
    fun onTitle(raw: String?, began: Boolean = true) {
        val title = raw?.trim() ?: ""
        val first = firstTitle || !began
        firstTitle = false
        if (title.isNotEmpty()) titleIsSong = title.startsWith("/")
        if (title.startsWith("/")) {
            if (title == lastSongTitle) return
            lastSongTitle = title
            val s = title.removePrefix("/").trim()
            val i = s.indexOf(" - ")
            val artist = if (i >= 0) s.substring(0, i) else s
            val track = if (i >= 0) s.substring(i + 3) else null
            val seen = now()
            val from = tuned
            scope.launch {
                val len = if (Spotify.loggedIn) Spotify.songLength(artist, track) else null
                if (tuned != from) return@launch       // you changed channel meanwhile
                val start = if (!first) seen - 3000 else seen - 45000
                song = Song(title, artist, track, start, !first, len)
                log("${tuned.name} song: $artist - ${track ?: ""} (${len?.let { "${it.toInt()} s" } ?: "length unknown"})")
                onNewSong()
                skipAgain()
                publish()
            }
        } else if (title.isNotEmpty()) {
            // Show text is back: usually the hosts, but only trust it late in the song.
            // It has been seen coming back in the middle of a song, so the ear goes first.
            val sk = skipping
            if (_state.value.mode == Mode.SPOTIFY && !_state.value.manual && sk != null && !HostsEar.working) {
                val played = (now() - sk.startMs) / 1000.0
                val enough = sk.len?.let { played >= 0.6 * it } ?: (played >= 90)
                if (enough && sinceSkipS() >= MIN_HOLD_S) back("${tuned.name}'s now-playing says the show is back, back to ${tuned.name}.", byYou = false)
            }
            publish()
        }
    }

    private fun sinceSkipS() = (now() - skipStartedMs) / 1000.0

    private fun onNewSong() {
        val s = song ?: return
        if (_state.value.mode != Mode.SPOTIFY || _state.value.manual || skipping?.title == s.title) return
        // A skip from the list started at its title, so there the next title really is another song.
        // The titles can take a minute to come in. The first one is then the song you're already skipping, not a new one.
        if (!judge.again && (isLateTitle(sinceSkipS()) || (skipping == null && !s.startKnown))) {
            skipping = s
            judge.lateTitle(s.title)
            log("${tuned.name}'s song info caught up: you're skipping ${s.artist} - ${s.track ?: ""}.")
            publish()
            return
        }
        if (Skips.wants(s.title)) {
            judge.remember(sinceSkipS(), over = true)?.let(Skips::add)
            log("${tuned.name} went straight into ${s.label}, which you've skipped before. Still skipping.")
            skipStartedMs = now()
            skipping = s
            judge.skipped(s.title, again = true)
            returnWhenHostsTalk()
            return
        }
        back("${tuned.name} started a new song, back to ${tuned.name}.", byYou = false)
    }

    /** P3 plays a song you've skipped before: skip it as soon as the music is on and the hosts are quiet. */
    private fun skipAgain() {
        val s = song ?: return
        if (_state.value.mode != Mode.P3 || !titleIsSong || !songPlaying() || !Skips.wants(s.title)) return
        log("You've skipped ${s.label} before, so it goes as soon as the hosts are quiet.")
        val rule = MusicRule()
        var music = false
        againJob?.cancel()
        HostsEar.listen { talking -> if (rule.hear(talking)) music = true }
        againJob = scope.launch {
            val from = now()
            while (true) {
                delay(250)
                if (song != s || !titleIsSong || !songPlaying() || player?.playWhenReady != true) { HostsEar.stop(); return@launch }
                val deaf = now() - from > 5000 && !HostsEar.working
                if (music || deaf) break
            }
            skip(again = true)
        }
    }

    // ---------- Skip and return ----------
    fun skip(again: Boolean = false) {
        if (_state.value.mode != Mode.P3) return
        if (!Spotify.loggedIn) { tell(CONNECT_FIRST); return }
        if (player == null) return
        if (!again) againJob?.cancel()
        skipStartedMs = now()
        skipping = if (songPlaying()) song else null
        judge.skipped(skipping?.title?.takeIf { titleIsSong }, again)
        _state.value = _state.value.copy(mode = Mode.SPOTIFY, manual = false, returnAtMs = 0)
        publish()
        returnWhenHostsTalk()
        toSpotify("Skip failed") {
            var target = 0.0
            val sk = skipping
            if (sk?.len != null && sk.startKnown) {
                target = (sk.startMs + sk.len * 1000 - now()) / 1000.0 + PICK_EXTRA_S
                if (target < 70) target = 0.0
            }
            val (name, _) = startOnPhone(target)
            log((if (again) "Skipped it for you" else "Skipped") + " → Spotify on $name, back when the hosts talk.")
        }
    }

    /** The car's back button: P3 to your Spotify and back, as often as you like. */
    fun flip() {
        when (_state.value.mode) {
            Mode.OFF -> return
            Mode.SPOTIFY -> { back("Back button: ${tuned.name} live. Your Spotify song waits where it was."); return }
            Mode.P3 -> {}
        }
        if (!Spotify.loggedIn) { tell(CONNECT_FIRST); return }
        val pt = resumePoint
        againJob?.cancel()
        HostsEar.stop()
        skipping = null
        judge.reset()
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
        _state.value = _state.value.copy(waking = true)
        startJob = scope.launch {
            try {
                start()
                p.volume = 0f
                _state.value = _state.value.copy(waking = false)
                SpotifyWatch.start(
                    onLook = { publish() },
                    onBack = { back("Back button: ${tuned.name} live. Your song waits where it was.", it) },
                    onGivenUp = { log("Paused for 15 minutes, stopping."); p.playWhenReady = false; p.stop(); onStopped() },
                )
            } catch (e: CancellationException) {
                if (_state.value.mode != Mode.SPOTIFY && !Forfra.active) pauseSpotify()     // the call to start it may have got through after all
                throw e
            } catch (e: Exception) {
                tell(e.message ?: failed)
                restoreP3()
            }
        }
    }

    private fun returnWhenHostsTalk() {
        val rule = HostsRule()
        var why: String? = null
        HostsEar.listen { talking -> if (rule.hear(talking) && why == null) why = "The hosts are talking, back to ${tuned.name}." }
        returnJob?.cancel()
        returnJob = scope.launch {
            var toldPaused = false
            while (true) {
                delay(250)
                judge.remember(sinceSkipS())?.let(Skips::add)
                if (why == null && now() >= limitMs()) why = "${tuned.name}'s song should be over, back to ${tuned.name}."
                // Only shown when it's a real countdown, not when we're waiting for the hosts.
                val shown = if (HostsEar.working || sinceSkipS() < 5) 0 else limitMs()
                if (shown != _state.value.returnAtMs) _state.value = _state.value.copy(returnAtMs = shown)
                val reason = why ?: continue
                if (!SpotifyWatch.paused) { back(reason, byYou = false); return@launch }
                if (!toldPaused) log("Your music is paused, so ${tuned.name} waits until you press play.")
                toldPaused = true
            }
        }
    }

    /** When to come back even if nobody was heard: late when the ear works, else when the song should end. */
    private fun limitMs(): Long {
        val s = skipping
        val at = when {
            !HostsEar.working -> s?.endMs ?: (skipStartedMs + (UNKNOWN_SONG_S * 1000).toLong())
            // The title may be the previous song's, so never give up early on its length.
            s?.len != null && s.startKnown -> maxOf(s.startMs + ((s.len + EAR_LIMIT_S) * 1000).toLong(), skipStartedMs + (EAR_MIN_S * 1000).toLong())
            else -> skipStartedMs + (EAR_LIMIT_UNKNOWN_S * 1000).toLong()
        }
        return maxOf(at, skipStartedMs + (MIN_HOLD_S * 1000).toLong())
    }

    fun back(reason: String, point: SpotifyPoint? = null, byYou: Boolean = true) {
        if (_state.value.mode != Mode.SPOTIFY) return
        log(reason)
        if (byYou) judge.wentBack(sinceSkipS())?.let(Skips::forget)
        else judge.remember(sinceSkipS(), over = true)?.let(Skips::add)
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
    private fun isDj(link: String = source()) = link.lowercase().let { it == "dj" || it.contains(DJ_PLAYLIST.lowercase()) }
    private fun playlistId(link: String = source()): String? =
        if (isDj(link)) null else Regex("playlist[/:]([A-Za-z0-9]+)").find(link)?.groupValues?.get(1)
    /** Is this something to play: a playlist link, Spotify's DJ, or nothing for your Liked Songs? */
    fun canPlay(link: String) = link.isEmpty() || isDj(link) || playlistId(link) != null

    /** Your music is on: the next song, please. */
    fun nextOnSpotify() {
        note("Asking Spotify for the next song…")
        scope.launch {
            runCatching { Spotify.api("POST", "/me/player/next") }
                .onSuccess { tell("Next song on Spotify.") }
                .onFailure { tell("Couldn't skip on Spotify: ${it.message}") }
        }
    }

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
            val mine = loadSongs().tracks
            val fit = if (target > 0) pickForLength(mine, target) else null
            val pick = fit ?: shuffle.pick(mine)
            pick?.let { heard(it.uri) }
            pick?.uri to fit?.seconds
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
            if (uri != null) {
                if (uri.startsWith("spotify:playlist:")) SpotifyRemote.playShuffled(uri) else SpotifyRemote.play(uri)
                log("Started Spotify directly.")
                return myPhone to len
            }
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
        throw Exception("Couldn't wake Spotify (${SpotifyRemote.status.value}). Staying on ${tuned.name}.")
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
        val mine = runCatching { loadSongs().tracks }.getOrDefault(emptyList())
        val uris = org.json.JSONArray(listOf(pt.uri) + shuffle.order(mine.filter { it.uri != pt.uri }, 9).map { it.uri })
        Spotify.api("PUT", url, org.json.JSONObject().put("uris", uris).put("position_ms", pt.ms))
    }

    private fun isDeviceError(e: Exception) = e is Spotify.ApiError && (e.code == 404 || e.message?.contains("device", true) == true)

    private suspend fun loadSongs(): Spotify.Songs = loading.withLock {
        val list = playlistId()
        songs ?: Spotify.loadTracks(list).also {
            if (list == playlistId()) songs = it        // else you chose other music meanwhile
            log("Loaded ${it.tracks.size} songs" + (if (list != null && !it.ofPlaylist) " from your Liked Songs: Spotify won't list that playlist." else "."))
        }
    }
    /** You chose other music. */
    fun resetPool() { songs = null; prepareSongs() }

    /** Reads your song list while the radio plays, so the first skip doesn't have to wait for it. */
    internal fun prepareSongs() {
        if (songs == null && Spotify.loggedIn && !isDj()) scope.launch { runCatching { loadSongs() } }
    }

    /** This song of yours is on, so it goes to the back of the shuffle. */
    internal fun heard(uri: String) { if (shuffle.heard(uri)) Spotify.setPref("heard", shuffle.save()) }

    private fun pickForLength(mine: List<Spotify.Track>, target: Double): Spotify.Track? =
        shuffle.pick(mine.filter { it.seconds in (target - 25)..target })
            ?: mine.filter { it.seconds <= target }.sortedByDescending { it.seconds }.take(10).let(shuffle::pick)

    /**
     * Plays your playlist from a random song. Spotify itself always begins at the top song, even with shuffle on,
     * so we name the song to begin with. When Spotify won't list the playlist's songs we can't,
     * and go one song on from the top one instead: with shuffle on, that one is random.
     */
    private suspend fun playPlaylist(deviceId: String, id: String) {
        val url = "/me/player/play?device_id=$deviceId"
        val context = "spotify:playlist:$id"
        suspend fun shuffleOn() = attempt { Spotify.api("PUT", "/me/player/shuffle?state=true&device_id=$deviceId") }
        val pick = attempt { loadSongs() }?.takeIf { it.ofPlaylist }?.let { shuffle.pick(it.tracks) }
        if (pick != null) {
            try {
                Spotify.api("PUT", url, org.json.JSONObject().put("context_uri", context)
                    .put("offset", org.json.JSONObject().put("uri", pick.uri)))
                shuffleOn()
                heard(pick.uri)
                log("Shuffled your playlist: \"${pick.name}\".")
                return
            } catch (e: Exception) {        // the song may have left the playlist since we read it
                if (e is CancellationException || isDeviceError(e)) throw e
                songs = null
            }
        }
        Spotify.api("PUT", url, org.json.JSONObject().put("context_uri", context))
        for (i in 1..6) {       // Spotify takes a moment to get there
            delay(400)
            if (attempt { playing() }?.context == context) break
        }
        shuffleOn()
        for (i in 1..3) {
            if (attempt { Spotify.api("POST", "/me/player/next"); true } == null) { log("Couldn't shuffle that playlist."); break }
            delay(800)
            val on = attempt { playing() } ?: break
            if (!shuffle.justHeard(on.uri)) { heard(on.uri); break }
        }
    }

    private suspend fun playing(): SpotifyPoint? = SpotifyLook.from(Spotify.api("GET", "/me/player"), now())?.point

    /** Null when it fails, which is fine here. Being told to stop isn't a failure. */
    private suspend fun <T> attempt(what: suspend () -> T): T? =
        try { what() } catch (e: CancellationException) { throw e } catch (e: Exception) { null }

    /** Starts music on the device. Returns the song length if it picked a length-matched song. */
    private suspend fun startMusic(deviceId: String, target: Double): Double? {
        val url = "/me/player/play?device_id=$deviceId"
        if (target > 0 && !isDj()) {
            val mine = loadSongs().tracks
            pickForLength(mine, target)?.let { pick ->
                val uris = org.json.JSONArray(listOf(pick.uri) + shuffle.order(mine.filter { it.uri != pick.uri }, 5).map { it.uri })
                Spotify.api("PUT", url, org.json.JSONObject().put("uris", uris))
                heard(pick.uri)
                log("Picked \"${pick.name}\" (${pick.seconds.toInt() / 60}:${"%02d".format(pick.seconds.toInt() % 60)}) to fit ${tuned.name}'s song.")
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
                playPlaylist(deviceId, id)
                return null
            } catch (e: Exception) {
                if (e is CancellationException || isDeviceError(e)) throw e
                log("Couldn't play that playlist, using your songs list instead.")
            }
        }
        val next = shuffle.order(loadSongs().tracks, 10).map { it.uri }
        Spotify.api("PUT", url, org.json.JSONObject().put("uris", org.json.JSONArray(next)))
        next.firstOrNull()?.let(::heard)
        return null
    }
}
