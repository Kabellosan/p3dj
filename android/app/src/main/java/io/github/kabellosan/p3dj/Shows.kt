package io.github.kabellosan.p3dj

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * DR's podcasts, found by mood, by name or by what you tend to like.
 *
 * The shows come from DR's open podcast feeds. Everything learned about your taste stays on the phone.
 * Next moves on to another suggestion, back jumps 30 seconds back, and when an episode ends the next part
 * or another suggestion follows.
 */
object Shows {
    private const val FEEDS = "https://api.dr.dk/podcasts/v1/feeds/"
    private const val KEEP_MS = 3 * 3600_000L
    const val PREFIX = "show:"

    data class State(val episode: Episode? = null, val picks: List<Pick> = emptyList(), val options: List<Pick> = emptyList(),
                     val answer: String = "", val loading: Boolean = false,
                     /** Off: this listen is kept out of what the app learns. */
                     val learning: Boolean = true)

    /** What to say back, and what to play once it's said. */
    data class Reply(val text: String, val play: Episode? = null, val radio: Channel? = null)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state
    val active get() = _state.value.episode != null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val http = OkHttpClient.Builder().callTimeout(40, TimeUnit.SECONDS).build()
    private val atOnce = Semaphore(6)
    private val loadLock = Mutex()
    private lateinit var app: Context
    private lateinit var prefs: SharedPreferences
    private lateinit var taste: Taste
    private var player: ExoPlayer? = null
    private var feeds: Map<String, List<Episode>> = emptyMap()
    private var abouts: Map<String, String> = emptyMap()
    private var loadedAt = 0L
    private var loop: Job? = null
    private var lastPos = 0                 // seconds into the episode
    private var heard = 0                   // seconds listened this time
    private val turnedDown = mutableSetOf<String>()      // skipped since the app started: don't offer again right away
    private val attrs = AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build()

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        prefs = app.getSharedPreferences("shows", Context.MODE_PRIVATE)
        taste = Taste(prefs.getString("taste", null))
    }
    fun attach(context: Context, exo: ExoPlayer) { init(context); player = exo }
    fun detach() { left(movedOn = false); player = null }

    fun showOf(e: Episode): Show = Catalogue.bySlug.getValue(e.show)
    fun episodes(show: Show): List<Episode> = feeds[show.slug].orEmpty()
    fun about(show: Show): String = abouts[show.slug].orEmpty()
    fun isDone(e: Episode) = taste.isDone(e)
    fun minutesIn(e: Episode): Int = if (taste.started(e)) taste.spot(e) / 60 else 0
    fun said(m: Mood) = taste.said(m)
    fun say(m: Mood, yay: Boolean?) { taste.say(m, yay); save(); refresh() }
    fun toggleLearning() {
        val on = !_state.value.learning
        _state.value = _state.value.copy(learning = on)
        Dj.log(if (on) "This listen counts again." else "This listen won't affect your suggestions.")
    }
    fun learned() = taste.learned(Catalogue.shows)
    fun forget(l: Taste.Learned) { taste.forget(l); save(); refresh() }
    fun forget() { taste.forget(); save(); refresh() }
    fun wantsMore(e: Episode) = taste.wantsMore(showOf(e))
    /** Counts once per show. Tapping again takes it back. */
    fun moreLikeThis() {
        val show = showOf(_state.value.episode ?: return)
        val undo = taste.wantsMore(show)
        if (undo) taste.undoMore(show) else taste.more(show)
        save()
        Dj.tell(if (undo) "Undone. ${show.title} counts as before." else "OK, more like ${show.title}. Tap again to undo.")
        refresh()
    }
    /** The switch for all learning. Your yays and nays still count when it's off. */
    var learnAtAll: Boolean
        get() = prefs.getBoolean("learn", true)
        set(v) = prefs.edit().putBoolean("learn", v).apply()
    /** The yay-or-nay start has been shown. */
    var greeted: Boolean
        get() = prefs.getBoolean("greeted", false)
        set(v) = prefs.edit().putBoolean("greeted", v).apply()
    private fun save() = prefs.edit().putString("taste", taste.toJson()).apply()

    // ---------- DR's feeds ----------
    /** Loads the feeds that are missing or old. Shows that fail keep what the phone had saved. */
    suspend fun load() = loadLock.withLock {
        val now = System.currentTimeMillis()
        if (feeds.isNotEmpty() && now - loadedAt < KEEP_MS) return@withLock
        _state.value = _state.value.copy(loading = true)
        try {
            val got = coroutineScope {
                Catalogue.shows.map { s -> async { s.slug to atOnce.withPermit { feed(s) } } }.awaitAll()
            }.toMap()
            feeds = got.mapValues { (k, v) -> v?.episodes ?: feeds[k].orEmpty() }
            abouts = got.mapValues { (k, v) -> v?.about ?: abouts[k].orEmpty() }
            val missing = got.count { it.value == null }
            if (missing > 0) Dj.log("Couldn't load $missing of ${got.size} DR shows.")
            // After a bad try (no signal), look again soon instead of in three hours.
            loadedAt = if (missing > got.size / 2) now - KEEP_MS + 60_000 else now
        } finally { _state.value = _state.value.copy(loading = false) }
        refresh()
    }

    private suspend fun feed(s: Show): FeedData? = withContext(Dispatchers.IO) {
        val f = File(app.cacheDir, "feed-${s.slug}.xml")
        val fresh = f.exists() && System.currentTimeMillis() - f.lastModified() < KEEP_MS
        if (!fresh) try {
            val base = Spotify.pref("showsBase") ?: FEEDS          // the emulator test brings its own feeds
            http.newCall(Request.Builder().url(base + s.slug).build()).execute().use { r ->
                if (!r.isSuccessful) throw Exception("HTTP ${r.code}")
                val tmp = File.createTempFile("feed", null, app.cacheDir)
                tmp.outputStream().use { out -> r.body!!.byteStream().copyTo(out) }
                tmp.renameTo(f)
            }
        } catch (e: Exception) { android.util.Log.w("P3DJ", "Feed ${s.slug}: ${e.message}") }
        if (!f.exists()) return@withContext null
        try { f.inputStream().use { Feed.parse(s.slug, it) } }
        catch (e: Exception) { android.util.Log.w("P3DJ", "Feed ${s.slug} unreadable: ${e.message}"); f.delete(); null }
    }

    fun refresh() {
        val skip = turnedDown + setOfNotNull(_state.value.episode?.key)
        _state.value = _state.value.copy(picks = Picker.suggest(Catalogue.shows, feeds, taste, System.currentTimeMillis(), skip = skip))
    }

    // ---------- Playing ----------
    fun item(e: Episode): MediaItem = MediaItem.Builder().setMediaId(PREFIX + e.key).setUri(e.url)
        .setMediaMetadata(MediaMetadata.Builder().setTitle(e.title).setArtist(showOf(e).title).setDescription(e.about)
            .setArtworkUri(e.image?.let(Uri::parse)).setIsPlayable(true).setIsBrowsable(false)
            .setMediaType(MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE).build())
        .build()

    fun byId(mediaId: String): Episode? {
        val key = mediaId.removePrefix(PREFIX)
        return feeds[key.substringBefore(':')]?.firstOrNull { it.key == key }
    }

    fun startMs(e: Episode): Long = (taste.spot(e) - 5).coerceAtLeast(0) * 1000L

    /** The radio and your Spotify step aside, and the player gets its normal sound back. */
    fun takeOver() {
        Forfra.stop()
        Dj.stopLive()
        SpotifyRemote.release(app)
        player?.let { it.volume = 1f; it.setAudioAttributes(attrs, true) }
    }

    fun play(e: Episode) {
        val p = player ?: return
        if (_state.value.episode?.key == e.key) { p.prepare(); p.playWhenReady = true; return }
        takeOver()
        p.setMediaItem(item(e), startMs(e))
        p.prepare()
        p.playWhenReady = true
    }

    /** The player moved to another item, whoever asked for it: this screen, the car or the radio. */
    fun onItem(mediaId: String?) {
        val e = mediaId?.takeIf { it.startsWith(PREFIX) }?.let(::byId)
        if (e?.key == _state.value.episode?.key) return
        left(movedOn = e != null)
        if (e == null) return
        lastPos = (startMs(e) / 1000).toInt(); heard = 0
        _state.value = _state.value.copy(episode = e, options = emptyList(), learning = learnAtAll)
        Dj.log("${showOf(e).title}: ${e.title}")
        refresh()
        loop = scope.launch {
            var n = 0
            while (true) {
                delay(1000)
                val p = player ?: break
                if (!p.isPlaying) continue
                lastPos = (p.currentPosition / 1000).toInt(); heard++
                if (++n % 10 == 0) { taste.remember(e, lastPos); save() }
            }
        }
    }

    private fun left(movedOn: Boolean) {
        val e = _state.value.episode ?: return
        loop?.cancel(); loop = null
        taste.left(showOf(e), e, lastPos, heard, movedOn, _state.value.learning)
        save()
        _state.value = _state.value.copy(episode = null)
    }

    fun stop() {
        if (!active) return
        left(movedOn = false)
        player?.let { it.playWhenReady = false; it.stop(); it.clearMediaItems() }
        refresh()
    }

    /** Next in the car or on the headphones: something else. */
    fun next() {
        val e = _state.value.episode ?: return
        turnedDown += e.key
        Dj.log("You wanted something else.")
        playPick { "Something else: ${it.show.title}." }
    }

    fun notForMe() {
        val e = _state.value.episode ?: return
        taste.notForMe(showOf(e), e); save()
        turnedDown += e.key
        Dj.log("OK, less ${showOf(e).title}.")
        playPick { "OK, less ${showOf(e).title}. Here's ${it.show.title} instead." }
    }

    fun ended() {
        val e = _state.value.episode ?: return
        taste.finished(showOf(e), e, _state.value.learning); save()
        val part = Picker.following(e, episodes(showOf(e)), taste)
        if (part != null) { Dj.log("On to the next part."); play(part) } else {
            Dj.log("That was the end, here's another one.")
            playPick { "That was the end. Here's ${it.show.title}." }
        }
    }

    private fun playPick(say: (Pick) -> String) {
        refresh()
        val p = _state.value.picks.firstOrNull() ?: run { Dj.tell("No more DR shows to suggest right now."); stop(); return }
        Dj.note(say(p))
        play(p.episode)
    }

    fun seek(seconds: Int) {
        val p = player ?: return
        val to = (p.currentPosition + seconds * 1000L).coerceAtLeast(0)
        p.seekTo(to)
        Dj.note((if (seconds < 0) "${-seconds} s back" else "$seconds s ahead") + ", now at " + android.text.format.DateUtils.formatElapsedTime(to / 1000))
    }

    /** DR refused the audio file. Trying again won't help. */
    fun refused(code: Int) {
        val e = _state.value.episode ?: return
        Dj.tell(if (code == 403) "DR wouldn't play ${e.title}. DR's shows can only be played in Denmark." else "DR couldn't find the sound for ${e.title} (HTTP $code).")
        _state.value = _state.value.copy(answer = if (code == 403) "DR's shows can only be played in Denmark." else "That episode is missing at DR.")
        stop()
    }

    // ---------- Asking ----------
    /** Works out what you said and what to answer. Shared by the talk button and the car's own voice search. */
    suspend fun ask(text: String): Reply {
        load()
        val open = _state.value.options
        val now = System.currentTimeMillis()
        val r = when (val a = Asker.parse(text, Catalogue.shows, open.isNotEmpty())) {
            is Ask.Radio -> Channels.asked(a.channel).let { Reply("Here's ${it.name}.", radio = it) }
            is Ask.Choose -> open.getOrNull(a.index)?.let { playing(it.episode) } ?: Reply("There's no number ${a.index + 1}.")
            is Ask.Play -> {
                val eps = episodes(a.show)
                val e = if (a.latest) eps.firstOrNull() else Picker.next(a.show, eps, taste) ?: eps.firstOrNull()
                if (e == null) Reply("I couldn't get ${a.show.title} from DR right now.") else playing(e)
            }
            is Ask.Surprise, is Ask.Another -> {
                _state.value.episode?.let { turnedDown += it.key }
                refresh()
                _state.value.picks.firstOrNull()?.let { playing(it.episode) } ?: nothing()
            }
            is Ask.Options -> { refresh(); offer(_state.value.picks.take(3), "How about") }
            is Ask.Find -> {
                val found = Asker.find(a, Catalogue.shows, feeds, taste, now)
                if (found.isEmpty()) offer(_state.value.picks.take(3), "I didn't find anything about that. How about")
                else { _state.value = _state.value.copy(options = found); playing(found.first().episode) }
            }
        }
        _state.value = _state.value.copy(answer = r.text)
        Dj.log("You said: $text")
        return r
    }

    private fun playing(e: Episode) = Reply("${showOf(e).title}: ${e.title}", play = e)
    private fun nothing() = Reply("I couldn't get any shows from DR right now.")
    private fun offer(picks: List<Pick>, intro: String): Reply {
        if (picks.isEmpty()) return nothing()
        _state.value = _state.value.copy(options = picks)
        return Reply(intro + " " + picks.mapIndexed { i, p -> "${i + 1}: ${p.show.title}, ${p.episode.title}" }.joinToString(". ") + "?")
    }

    // ---------- The car's screen ----------
    fun suggestions(): List<Pick> = _state.value.picks
    fun forMood(m: Mood): List<Pick> =
        Asker.find(Ask.Find(listOf(m), emptyList()), Catalogue.shows, feeds, taste, System.currentTimeMillis(), 12)
    fun find(text: String): List<Pick> = when (val a = Asker.parse(text, Catalogue.shows)) {
        is Ask.Play -> episodes(a.show).take(10).map { Pick(a.show, it, "") }
        is Ask.Find -> Asker.find(a, Catalogue.shows, feeds, taste, System.currentTimeMillis(), 10)
        else -> _state.value.picks
    }

    /** Loads in the background, so the screens fill in by themselves. */
    fun warmUp() = scope.launch { try { load() } catch (e: CancellationException) { throw e } catch (e: Exception) { Dj.log("DR shows: ${e.message}") } }
}
