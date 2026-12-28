package io.github.kabellosan.p3dj

import android.Manifest
import android.app.AlertDialog
import android.animation.ObjectAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.speech.RecognizerIntent
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One screen: the birds and what's on, a big Skip button, and further down everything you set once. */
class MainActivity : ComponentActivity() {
    companion object {
        private const val TASTE = "your-taste"

        /** Radio DJ is on the screen right now. */
        var visible = false
            private set
    }

    private var controller: MediaController? = null
    private var wanted: (() -> Unit)? = null        // a play you tapped before the player was ready
    private var joining = false
    private var waitingSince = 0L
    private var pulse: ObjectAnimator? = null
    private lateinit var wake: TextView
    private lateinit var source: TextView
    private lateinit var now: TextView
    private lateinit var skip: Button
    private lateinit var channel: Button
    private lateinit var playStop: Button
    private lateinit var nextSong: Button
    private lateinit var connect: Button
    private lateinit var skipped: Button
    private lateinit var skippedOn: CheckBox
    private lateinit var music: EditText
    private lateinit var logView: TextView
    private lateinit var livePanel: LinearLayout
    private lateinit var ffPanel: LinearLayout
    private lateinit var tabLive: Button
    private lateinit var tabFf: Button
    private lateinit var ffBig: Button
    private lateinit var ffP3: Button
    private lateinit var ffStop: Button
    private lateinit var ffStartAt: EditText
    private lateinit var ffLead: TextView
    private lateinit var showPanel: LinearLayout
    private lateinit var tabShows: Button
    private lateinit var shAnswer: TextView
    private lateinit var shControls: LinearLayout
    private lateinit var shPause: Button
    private lateinit var shLearning: Button
    private lateinit var shList: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var header: FrameLayout
    private lateinit var strip: View
    private lateinit var skipCard: LinearLayout
    private lateinit var shLanguage: Button
    private lateinit var tryShow: Button
    private lateinit var elsewhere: Button
    private lateinit var shMore: Button
    private lateinit var ffSeek: LinearLayout
    private lateinit var note: TextView
    private val hideNote = Runnable { note.animate().alpha(0f).setDuration(200).withEndAction { note.visibility = View.GONE } }
    private var shListed: Any? = null
    private lateinit var talk: Talk
    private val hear = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val said = r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (!said.isNullOrBlank()) asked(said) else if (r.resultCode == RESULT_OK) Dj.note("I didn't catch that. Try again?")
    }

    private lateinit var scene: Scene
    private lateinit var title: TextView
    private lateinit var latest: TextView
    private lateinit var hood: LinearLayout
    private lateinit var hoodToggle: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Look.WELL))
        Spotify.init(this)
        Shows.init(this)
        talk = Talk(this)
        setContentView(buildUi())
        onBackPressedDispatcher.addCallback(this, upOne)
        handleLogin(intent)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)

        lifecycleScope.launch { Dj.state.collect { render() } }
        lifecycleScope.launch { Dj.note.collect { n -> if (n != null && android.os.SystemClock.elapsedRealtime() - n.atMs < 5000) showNote(n.text) } }
        lifecycleScope.launch { SpotifyRemote.status.collect { render() } }
        lifecycleScope.launch { Forfra.state.collect { render() } }
        lifecycleScope.launch { Shows.state.collect { render() } }
        lifecycleScope.launch { while (true) { render(); delay(1000) } }
    }

    override fun onStart() {
        super.onStart()
        visible = true
        Shows.warmUp()
        join()
    }

    /** Gets hold of the player, and then does what you tapped meanwhile. */
    private fun join() {
        if (joining || controller != null) return
        joining = true
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        future.addListener({
            joining = false
            if (!visible) { MediaController.releaseFuture(future); return@addListener }
            controller = runCatching { future.get() }.getOrNull()
            controller?.addListener(object : Player.Listener { override fun onEvents(player: Player, events: Player.Events) = render() })
            val play = wanted
            wanted = null
            if (controller == null && play != null) Dj.tell("The player didn't start, try again.") else play?.invoke()
            render()
        }, MoreExecutors.directExecutor())
    }

    override fun onStop() {
        visible = false
        wanted = null
        pulse(null)
        controller?.release()
        controller = null
        super.onStop()
    }

    override fun onDestroy() {
        talk.close()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleLogin(intent)
    }

    private fun handleLogin(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme != "p3dj") return
        val code = data.getQueryParameter("code")
        if (code == null) { Dj.tell("Spotify login cancelled: ${data.getQueryParameter("error")}"); return }
        lifecycleScope.launch {
            runCatching { Spotify.finishLogin(code) }
                .onSuccess { Dj.tell("Spotify connected."); checkWake() }
                .onFailure { Dj.tell(it.message ?: "Spotify login failed") }
            render()
        }
    }

    /** Tries the background line to the Spotify app, asking for Spotify's permission if it wants one. */
    private suspend fun checkWake() {
        val ok = SpotifyRemote.connect(this, showAuth = true)
        Dj.log("Waking Spotify in the background: " + SpotifyRemote.status.value)
        Dj.note(SpotifyRemote.status.value)
        val on = Dj.state.value.mode != Dj.Mode.OFF || Forfra.active
        if (on) SpotifyRemote.hold(this) else if (ok) SpotifyRemote.release(this)
        render()
    }

    /** Answers a tap. The same answer again hops, so you can see that the second tap was heard too. */
    private fun showNote(text: String) {
        note.removeCallbacks(hideNote)
        note.animate().cancel()
        note.text = text
        note.visibility = View.VISIBLE
        note.alpha = 1f
        note.translationY = dp(14).toFloat()
        note.animate().translationY(0f).setDuration(180).withEndAction(null)
        note.postDelayed(hideNote, 3000L + 40 * text.length)
    }

    /** Only touches the text when it changed, so screen readers aren't told every second. */
    private fun TextView.show(t: String) { if (text.toString() != t) text = t }

    private fun render() {
        if (!::skip.isInitialized) return
        val st = Dj.state.value
        val c = controller
        val playing = c?.playWhenReady == true && st.mode != Dj.Mode.OFF
        val tuning = tuningIn()
        val waiting = tuning || st.waking
        if (tab() == "live") {
            val yours = st.mode == Dj.Mode.SPOTIFY
            if (st.waking) say("Your Spotify", true, slowly("Waking Spotify…", "Spotify is slow to wake up. Still trying…"))
            else if (tuning) say("${Channels.current.name} live", false, slowly("Finding ${Channels.current.name}…", "Still looking for ${Channels.current.name}. Weak signal?"))
            else say(if (yours) "Your Spotify" else "${Channels.current.name} live", yours, if (st.mode == Dj.Mode.OFF) "Psst. Tap play to wake us up."
                else if (st.nowPlaying == "${Channels.current.name} live") "On the air" else st.nowPlaying)
            scene.show(when {
                waiting -> Birds.LISTENING
                yours -> Birds.DANCING
                !playing -> Birds.ASLEEP
                st.songOn -> Birds.SULKING
                else -> Birds.CHATTING
            }, if (yours && !waiting) Sky.AURORA else Sky.at(java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)), bigSun = false)
        }
        if (st.waking) busy(skip, "Getting your music…") else if (tuning && st.mode == Dj.Mode.OFF) busy(skip, "Connecting…") else when (st.mode) {
            Dj.Mode.OFF -> { skip.show("Play ${Channels.current.name}"); tint(skip, Look.BUTTER, Look.INK) }
            Dj.Mode.P3 -> { skip.show("Skip song"); tint(skip, Look.BUTTER, Look.INK) }
            Dj.Mode.SPOTIFY -> if (st.manual || st.returnAtMs == 0L) { skip.show("Back to ${Channels.current.name}"); tint(skip, Look.CORAL, Look.INK) } else {
                val left = ((st.returnAtMs - android.os.SystemClock.elapsedRealtime()) / 1000).coerceAtLeast(0)
                skip.show("Back to ${Channels.current.name} (%d:%02d)".format(left / 60, left % 60))
                tint(skip, Look.CORAL, Look.INK)
            }
        }
        channel.show("Channel: ${Channels.current.name}")
        playStop.show(if (playing || tuning) "Stop" else "Play")
        playStop.visibility = if (st.mode == Dj.Mode.OFF && !tuning) View.GONE else View.VISIBLE      // the big button is Play then
        nextSong.show(if (st.waking) "Never mind, stay on ${Channels.current.name}" else "Next Spotify song")
        nextSong.visibility = if (st.mode == Dj.Mode.SPOTIFY) View.VISIBLE else View.GONE
        connect.show(if (Spotify.loggedIn) "Spotify connected (tap to reconnect)" else "Connect Spotify")
        skipped.show("Songs you've skipped: ${Skips.songs.size}")
        val radio = if (tab() == "shows") View.GONE else View.VISIBLE
        skipCard.visibility = radio
        wake.show("Waking Spotify in the background: ${SpotifyRemote.status.value}")
        latest.show(st.log.firstOrNull() ?: "Nothing has happened yet.")
        logView.show(st.log.joinToString("\n"))
        renderForfra()
        renderShows()
        renderElsewhere()
        if (!waiting && !ffWaiting()) waitingSince = 0
        pulse(if (!visible) null else if (tab() == "live" && (st.waking || tuning && st.mode == Dj.Mode.OFF)) skip else if (tab() == "forfra" && ffWaiting()) ffBig else null)
        title.setTextColor(if (scene.dark) Look.CREAM else Look.INK)
        barIcons()
    }

    /** Play was pressed and the radio isn't heard yet: the player is still starting, or DR hasn't sent any sound. */
    private fun tuningIn(): Boolean {
        if (wanted != null) return tab() == "live"
        val c = controller ?: return false
        val st = Dj.state.value
        return c.playWhenReady && st.mode != Dj.Mode.SPOTIFY && !Forfra.active && !Shows.active &&
            Channels.byId(c.currentMediaItem?.mediaId) != null && (st.mode == Dj.Mode.OFF || c.playbackState != Player.STATE_READY)
    }

    private fun ffWaiting() = Forfra.state.value.let { it.starting || it.waking }

    /** Something is on its way: say so, and after a while say that it's still trying. */
    private fun slowly(first: String, later: String): String {
        val now = android.os.SystemClock.elapsedRealtime()
        if (waitingSince == 0L) waitingSince = now
        return if (now - waitingSince < 8000) first else later
    }

    /** The big button while it works on what you asked for. */
    private fun busy(b: Button, label: String) { b.show(label); tint(b, Look.STONE, Look.CREAM) }

    private fun pulse(b: Button?) {
        if (pulse?.target === b) return
        pulse?.let { (it.target as? View)?.alpha = 1f; it.cancel() }
        pulse = b?.let { ObjectAnimator.ofFloat(it, View.ALPHA, 1f, 0.6f).apply { duration = 700; repeatCount = ObjectAnimator.INFINITE; repeatMode = ObjectAnimator.REVERSE; start() } }
    }

    /** Looking at another tab doesn't stop the sound, so this says what's still on and takes you back to it. */
    private fun renderElsewhere() {
        val st = Dj.state.value
        val ff = Forfra.state.value
        val e = Shows.state.value.episode
        val on = controller?.playWhenReady == true
        val coming = controller?.takeIf { it.playWhenReady && it.playbackState != Player.STATE_READY }?.currentMediaItem?.takeIf { it.mediaId.startsWith(Shows.PREFIX) }
        val (where, what) = when {
            coming != null -> "" to "Getting ${coming.mediaMetadata.title} from DR…"
            e != null -> "shows" to Shows.showOf(e).title
            ff.mode == Forfra.Mode.SPOTIFY || st.mode == Dj.Mode.SPOTIFY -> (if (Forfra.active) "forfra" else "live") to "Your Spotify"
            Forfra.active -> "forfra" to "This morning's show"
            st.mode != Dj.Mode.OFF -> "live" to "${Channels.current.name} live"
            else -> null to ""
        }
        elsewhere.visibility = if (where == null || where == tab()) View.GONE else View.VISIBLE
        elsewhere.show(if (where == "") what else (if (on) "Still on: " else "Paused: ") + what)
        elsewhere.tag = where
    }

    /** What the birds say: whose sound it is, and what's on. */
    private fun say(who: String, yours: Boolean, what: String) {
        source.show(who)
        source.setTextColor(if (yours) Look.MINT_INK else Look.CORAL_INK)
        now.show(what)
    }

    /** The clock and battery sit on the sky at first, and on the dark strip once you've scrolled past it. */
    private fun barIcons() {
        val past = scroll.scrollY > header.height - 2 * strip.height
        strip.alpha = if (past) 1f else 0f
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = !past && !scene.dark
    }

    private fun tab(): String = Spotify.pref("tab") ?: "live"
    /** Only looks. The sound changes when you press play on something else. */
    private fun showTab(t: String) {
        Spotify.setPref("tab", t)
        if (t == "shows" && !Shows.greeted) { browse(TASTE); return }
        render()
    }

    private fun renderForfra() {
        val ff = tab() == "forfra"
        livePanel.visibility = if (tab() == "live") View.VISIBLE else View.GONE
        showPanel.visibility = if (tab() == "shows") View.VISIBLE else View.GONE
        ffPanel.visibility = if (ff) View.VISIBLE else View.GONE
        for ((b, on) in listOf(tabLive to (tab() == "live"), tabFf to ff, tabShows to (tab() == "shows"))) if (b.tag != on) {
            b.tag = on
            b.isSelected = on
            b.background = if (on) Look.round(Look.CARD, dp(20).toFloat()) else null
            b.setTextColor(if (on) Look.BUTTER else Look.SOFT)
            b.compoundDrawableTintList = android.content.res.ColorStateList.valueOf(if (on) Look.BUTTER else Look.SOFT)
        }
        val st = Forfra.state.value
        if (st.starting) {
            if (ff) say("Go' morgen P3 from the start", false, slowly("Finding this morning's show…", "Still looking for the show. Weak signal?"))
            busy(ffBig, "Getting the show…")
        } else if (st.waking) {
            if (ff) say("Your Spotify", true, slowly("Waking Spotify…", "Spotify is slow to wake up. Still trying…"))
            busy(ffBig, "Getting your music…")
        } else when (st.mode) {
            Forfra.Mode.OFF -> {
                if (ff) say("Go' morgen P3 from the start", false, if (st.songsToday >= 0) "Today's list: ${st.songsToday} P3 songs" + (if (Forfra.autoSwap()) " swapped for yours" else ", press back to swap one for yours") else "No song list for today yet")
                ffBig.show("Play from ${Forfra.startAt()}"); tint(ffBig, Look.BUTTER, Look.INK)
            }
            Forfra.Mode.SHOW -> {
                val loading = controller?.let { it.playWhenReady && it.playbackState == Player.STATE_BUFFERING } == true
                if (ff) say("P3 · the show", false, if (loading) "Finding the spot…" else st.text)
                ffBig.show("Skip to my music"); tint(ffBig, Look.BUTTER, Look.INK)
            }
            Forfra.Mode.SPOTIFY -> {
                if (ff) say("Your Spotify", true, st.text)
                val left = (st.returnAt - System.currentTimeMillis() / 1000.0).toLong().coerceAtLeast(0)
                ffBig.show("Back to the show (%d:%02d)".format(left / 60, left % 60)); tint(ffBig, Look.CORAL, Look.INK)
            }
        }
        if (ff) scene.show(if (ffWaiting()) Birds.LISTENING else when (st.mode) {
            Forfra.Mode.OFF -> Birds.ASLEEP
            Forfra.Mode.SHOW -> if (st.songOn) Birds.SULKING else Birds.CHATTING
            Forfra.Mode.SPOTIFY -> Birds.DANCING
        }, if (st.mode == Forfra.Mode.SPOTIFY && !st.waking) Sky.AURORA else Sky.DAWN, bigSun = true)
        ffP3.show(if (st.waking) "Never mind, stay with the show" else "Hear P3's song instead")
        ffP3.visibility = if (st.mode == Forfra.Mode.SPOTIFY) View.VISIBLE else View.GONE
        ffSeek.visibility = if (st.mode == Forfra.Mode.OFF) View.GONE else View.VISIBLE       // nothing to jump in yet
        ffStop.visibility = if (st.mode == Forfra.Mode.OFF && !st.starting) View.GONE else View.VISIBLE
        ffLead.show("Switching ${Forfra.lead()} s early")
    }

    // ---------- Shows ----------
    private fun renderShows() {
        val st = Shows.state.value
        val e = st.episode
        if (tab() == "shows") {
            say(if (e != null) Shows.showOf(e).title else "DR's shows", false,
                e?.title ?: if (st.loading && st.picks.isEmpty()) "Getting the shows from DR…" else "What do you feel like?")
            scene.show(if (e != null && controller?.playWhenReady == true) Birds.LISTENING else Birds.CHATTING, Sky.NIGHT, bigSun = false)
        }
        shAnswer.show(st.answer)
        shAnswer.visibility = if (st.answer.isEmpty()) View.GONE else View.VISIBLE
        shControls.visibility = if (e == null) View.GONE else View.VISIBLE
        shPause.show(if (controller?.playWhenReady == true) "Pause" else "Play")
        val more = e != null && Shows.wantsMore(e)
        shMore.show(if (more) "✓ More like this" else "More like this")
        shMore.isSelected = more
        tint(shMore, if (more) Look.MINT else Look.STONE, if (more) Look.INK else Look.CREAM)
        shLearning.show(if (st.learning) "Don't learn from this one" else "Not learning from this one (tap to undo)")
        shLanguage.show(if (Talk.language == "da-DK") "I talk Danish (tap for English)" else "I talk English (tap for Danish)")
        val top = st.picks.firstOrNull()
        tryShow.visibility = if (top == null) View.GONE else View.VISIBLE
        top?.let { tryShow.show("Or a show? ${it.show.title}: ${it.episode.title}") }

        // While browsing, only a new place, episode or batch of feeds redraws the list.
        val listed: Any = browsing?.let { Triple(it, e?.key, st.loading) } ?: (st.options to st.picks)
        if (shListed == listed) return
        shListed = listed
        shList.removeAllViews()
        browsing?.let { if (it == TASTE) showTaste() else showBrowser(it); return }
        if (st.options.isNotEmpty()) addPicks("You asked for", st.options, numbered = true)
        addPicks("Suggestions for you", st.picks)
    }

    private fun addPicks(title: String, picks: List<Pick>, numbered: Boolean = false) {
        if (picks.isEmpty()) return
        shList.addView(heading(title))
        picks.forEachIndexed { i, p ->
            val label = (if (numbered) "${i + 1}. " else "") + "${p.show.title}: ${p.episode.title}\n${p.why} · ${(p.episode.seconds + 30) / 60} min"
            row(label) { playShow(p.episode) }
        }
    }

    /** Goes through the player's own connection, so Android keeps it running with the screen off. */
    private fun playShow(e: Episode) {
        val c = controller ?: run { Dj.note("Getting ${e.title}…"); wanted = { playShow(e) }; join(); return }
        talk.quiet()
        if (Shows.state.value.episode?.key == e.key && c.playWhenReady) Dj.note("${Shows.showOf(e).title} is already on.")
        Spotify.setPref("tab", "shows")
        if (Shows.state.value.episode?.key != e.key) c.setMediaItem(Shows.item(e))
        c.prepare()
        c.play()
        render()
    }

    private fun startTalking() {
        talk.quiet()
        try { hear.launch(Talk.listen()) }
        catch (_: android.content.ActivityNotFoundException) { typeInstead() }
    }

    private fun typeInstead() {
        val box = EditText(this).apply { hint = "latest Prompt, fun satire, true crime…"; isSingleLine = true }
        AlertDialog.Builder(this).setTitle("What do you feel like?").setView(box)
            .setPositiveButton("Find") { _, _ -> asked(box.text.toString()) }.setNegativeButton("Cancel", null).show()
    }

    private fun asked(text: String) {
        if (text.isBlank()) return
        Dj.note("Looking for “$text”…")
        lifecycleScope.launch {
            val r = Shows.ask(text)
            Dj.note(r.text)
            talk.say(r.text) {
                if (r.radio != null) { play(r.radio); showTab("live") } else r.play?.let { playShow(it) }
            }
        }
    }

    /** Where you are when browsing: null is the front page, "" the list of all shows, otherwise a show. */
    private var browsing: String? = null
    private val upOne = object : OnBackPressedCallback(false) { override fun handleOnBackPressed() = browse(if (browsing.isNullOrEmpty() || browsing == TASTE) null else "") }

    private fun browse(where: String?) {
        if (browsing == TASTE) Shows.greeted = true
        browsing = where
        upOne.isEnabled = where != null
        render()
        scroll.post { scroll.smoothScrollTo(0, if (where == null) 0 else fromTop(shList) - strip.height) }
    }

    /** How far down the page it is, wherever the page is scrolled to. */
    private fun fromTop(v: View): Int {
        val r = android.graphics.Rect(0, 0, v.width, v.height)
        scroll.offsetDescendantRectToMyCoords(v, r)
        return r.top
    }

    private fun heading(t: String) = TextView(this).apply { text = t; textSize = 21f; setTextColor(Look.CREAM); typeface = Look.title(context); setPadding(0, dp(18), 0, dp(4)) }
    /** A row in the list. A second line in [label] is small print. */
    private fun row(label: String, onClick: () -> Unit) = shList.addView(button("", Look.CARD, onClick = onClick).apply {
        val end = label.indexOf('\n')
        text = if (end < 0) label else SpannableString(label).apply {
            setSpan(RelativeSizeSpan(0.88f), end, label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(ForegroundColorSpan(Look.SOFT), end, label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(StyleSpan(Typeface.NORMAL), end, label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setPadding(dp(18), dp(12), dp(18), dp(12) + dp(5))
    }, wide(8))

    private fun showBrowser(where: String) {
        val show = Catalogue.bySlug[where]
        shList.addView(gap(12))
        row(if (show == null) "← Back to suggestions" else "← All shows") { browse(if (show == null) null else "") }
        if (show == null) {
            val all = Catalogue.shows.filter { Shows.episodes(it).isNotEmpty() }
            if (all.isEmpty()) shList.addView(heading("DR's shows aren't loaded yet. Is there signal?"))
            for ((mood, shows) in all.groupBy { it.moods.first() }.toSortedMap()) {
                shList.addView(heading(mood.label))
                for (s in shows.sortedBy { it.title.lowercase() }) row(s.title) { browse(s.slug) }
            }
            return
        }
        shList.addView(heading(show.title))
        shList.addView(TextView(this).apply { text = Shows.about(show); textSize = 14f; setTextColor(Look.SOFT) })
        val day = java.text.SimpleDateFormat("d MMM yyyy", java.util.Locale.getDefault())
        for (e in Shows.episodes(show)) {
            val mark = when { Shows.isDone(e) -> " · heard"; Shows.minutesIn(e) > 0 -> " · ${Shows.minutesIn(e)} min in"; else -> "" }
            row("${e.title}\n${day.format(java.util.Date(e.dateMs))} · ${(e.seconds + 30) / 60} min$mark") { playShow(e) }
        }
    }

    /** Your taste profile. The first time it's the start screen: yay, nay or leave it. */
    private var advanced = false
    private fun showTaste() {
        val small = Look.SOFT
        fun note(t: String) = shList.addView(TextView(this).apply { text = t; textSize = 15f; setTextColor(small) })
        val first = !Shows.greeted
        fun done() { Shows.greeted = true; advanced = false; browse(null) }
        shList.addView(gap(12))
        if (!first) row("← Back to suggestions") { done() }
        shList.addView(heading(if (first) "Yay or nay?" else "Your taste profile"))
        note(if (first) "Tap what you like and what you don't, or leave it open. You can change it any time." else
            "Yay means more often. Nay means rarely, not never. Every set of suggestions still covers different topics and has room for something outside your usual.")
        for (m in Mood.entries) {
            val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            line.addView(TextView(this).apply { text = m.label; textSize = 17f; setTextColor(Look.CREAM) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            val both = mutableListOf<Button>()
            fun paint() {
                tint(both[0], if (Shows.said(m) == true) Look.MINT else Look.STONE, if (Shows.said(m) == true) Look.INK else Look.CREAM)
                tint(both[1], if (Shows.said(m) == false) Look.CORAL else Look.STONE, if (Shows.said(m) == false) Look.INK else Look.CREAM)
                both[0].isSelected = Shows.said(m) == true; both[1].isSelected = Shows.said(m) == false
            }
            for ((name, yay) in listOf("Yay" to true, "Nay" to false)) both += button(name) {
                Shows.say(m, if (Shows.said(m) == yay) null else yay); paint()       // tapping again takes it back
            }.apply { contentDescription = "$name: ${m.label}" }
            paint()
            both.forEach { line.addView(it, LinearLayout.LayoutParams(dp(76), WRAP_CONTENT).apply { leftMargin = dp(6) }) }
            shList.addView(line, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })
        }
        if (first) { row("Done") { done() }; return }

        fun again() { shListed = null; render() }
        shList.addView(gap(10))
        row(if (advanced) "Advanced ▴" else "Advanced ▾") { advanced = !advanced; again() }
        if (!advanced) return
        shList.addView(heading("What it has learned by itself"))
        val l = Shows.learned()
        note(if (l.isEmpty()) "Nothing yet. It learns from what you finish and what you skip in the first two minutes. One or two listens barely count, and old ones fade."
            else "Tap one to forget it. This only exists on this phone.")
        for (x in l) row("${x.name}: ${x.amount}  ✕") { Shows.forget(x); Dj.note("Forgotten: ${x.name}."); again() }
        shList.addView(gap(10))
        row(if (Shows.learnAtAll) "Learning from what I play: on" else "Learning from what I play: off") { Shows.learnAtAll = !Shows.learnAtAll; again() }
        row("Start over") {
            AlertDialog.Builder(this).setTitle("Start over?").setMessage("This clears your yays, nays and everything it has learned. It keeps your place in episodes.")
                .setPositiveButton("Start over") { _, _ -> Shows.forget(); Dj.note("Your taste profile is empty again."); again() }.setNegativeButton("Cancel", null).show()
        }
    }

    private fun buildShows(col: LinearLayout) {
        col.addView(big("Tap and talk") { startTalking() })
        shAnswer = TextView(this).apply { textSize = 17f; setTextColor(Look.CREAM); setPadding(dp(4), dp(10), dp(4), dp(4)) }
        col.addView(shAnswer)
        shControls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        shPause = button("Pause") { controller?.let { if (it.playWhenReady) it.pause() else { it.prepare(); it.play() } } ?: join(); render() }
        shMore = button("More like this") { Shows.moreLikeThis() }
        shControls.addView(sideBySide(button("−30 s") { Shows.seek(-30) }, shPause, button("+30 s") { Shows.seek(30) }), wide(8))
        shControls.addView(sideBySide(button("Something else") { Shows.next() }, shMore, button("Not for me") { Shows.notForMe() }).apply {
            for (i in 0 until childCount) getChildAt(i).setPadding(dp(4), dp(8), dp(4), dp(8) + dp(5))       // or "Something" breaks in two
        }, wide(8))
        shLearning = button("") { Shows.toggleLearning() }
        shControls.addView(shLearning, wide(8))
        col.addView(shControls)
        col.addView(sideBySide(button("Browse all shows") { browse("") }, button("Your taste profile") { browse(TASTE) }), wide(8))
        shList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(shList)
        val c = card("Talking and typing")
        c.addView(small("Say a show (\"latest Prompt\"), a mood (\"fun satire\", \"feeling religious\", \"murder mystery\"), or ask \"what else have you got?\". The suggestions learn from what you finish and what you skip, and that stays on this phone. In the car, next brings something else and back jumps 30 seconds back."))
        c.addView(button("Type instead of talking") { typeInstead() }, wide(10))
        shLanguage = button("") { Talk.language = if (Talk.language == "da-DK") "en-US" else "da-DK"; render() }
        c.addView(shLanguage, wide(8))
        col.addView(c, wide(18))
    }

    private fun play(ch: Channel = Channels.current) {
        val c = controller ?: run { wanted = { play(ch) }; join(); render(); return }
        Forfra.stop()
        Channels.current = ch
        if (c.currentMediaItem?.mediaId != ch.id) c.setMediaItem(ch.item())
        c.play()
        render()
    }

    /** Radio on: change right away. Radio off: it's what Play will play. P4 and P5 ask for the region next. */
    private fun pickChannel(family: String? = null) {
        val names: List<Pair<String, () -> Unit>> =
            if (family == null) Channels.all.map { it.family }.distinct().map { f ->
                if (f in Channels.REGIONAL) "${f.uppercase()} (pick a region)" to { pickChannel(f) }
                else Channels.inFamily(f).first().let { it.name to { useChannel(it) } }
            } else Channels.inFamily(family).map { it.name to { useChannel(it) } }
        AlertDialog.Builder(this).setTitle(if (family == null) "Channel" else "Which ${family.uppercase()}?")
            .setItems(names.map { it.first }.toTypedArray()) { _, i -> names[i].second() }.setNegativeButton("Cancel", null).show()
    }

    private fun useChannel(ch: Channel) {
        if (Dj.state.value.mode != Dj.Mode.OFF && controller?.playWhenReady == true) {
            if (ch == Channels.current) Dj.note("${ch.name} is already on.")
            play(ch); return
        }
        Channels.current = ch
        render()
    }

    // ---------- UI ----------
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun wide(top: Int = 0) = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top) }

    private fun tint(b: Button, fill: Int, text: Int) {
        if (b.tag == fill to text) return       // already looks like that
        b.tag = fill to text
        Look.pebble(b, fill, text)
    }

    private fun button(label: String, fill: Int = Look.STONE, text: Int = Look.CREAM, onClick: () -> Unit) =
        Button(this).apply {
            this.text = label
            isAllCaps = false
            textSize = 16f
            typeface = Typeface.create(Look.body(context), Typeface.BOLD)
            stateListAnimator = null
            minHeight = dp(54); minimumHeight = dp(54); minWidth = 0; minimumWidth = 0
            tint(this, fill, text)
            setPadding(dp(12), dp(8), dp(12), dp(8) + dp(5))       // the edge underneath isn't part of the face
            setOnClickListener { it.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK); onClick() }
        }

    /** The one button you can hit without looking. */
    private fun big(label: String, onClick: () -> Unit) = button(label, Look.BUTTER, Look.INK) { scene.hop(); onClick() }.apply {
        typeface = Look.title(context)
        textSize = 30f
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(116))
    }

    private fun sideBySide(vararg buttons: Button) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        isBaselineAligned = false
        buttons.forEachIndexed { i, b -> addView(b, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { if (i > 0) leftMargin = dp(8) }) }
    }

    private fun card(name: String) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = Look.round(Look.CARD, dp(26).toFloat())
        setPadding(dp(18), dp(16), dp(18), dp(18))
        addView(TextView(context).apply { text = name; textSize = 21f; setTextColor(Look.CREAM); typeface = Look.title(context); setPadding(0, 0, 0, dp(6)) })
    }

    private fun small(t: String) = TextView(this).apply { text = t; textSize = 15f; setTextColor(Look.SOFT); setLineSpacing(0f, 1.08f) }

    private fun field(value: String) = EditText(this).apply {
        setText(value); setTextColor(Look.CREAM); setHintTextColor(Look.SOFT); isSingleLine = true
        background = Look.round(Look.WELL, dp(16).toFloat())
        setPadding(dp(16), dp(13), dp(16), dp(13))
    }

    private fun tick(label: String, on: Boolean, onChange: (Boolean) -> Unit) = CheckBox(this).apply {
        text = label; setTextColor(Look.CREAM); textSize = 16f; isChecked = on
        minHeight = dp(48)
        buttonTintList = android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(Look.BUTTER, Look.SOFT))
        setOnCheckedChangeListener { _, v -> onChange(v) }
    }

    private fun gap(h: Int) = View(this).apply { layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(h)) }

    private fun buildForfra(col: LinearLayout) {
        ffBig = big("Play from 06:00") {
            if (!ffWaiting()) when (Forfra.state.value.mode) {
                Forfra.Mode.OFF -> if (startTime() == null) Dj.note("Write the start time like 06:00.") else Forfra.start()
                Forfra.Mode.SHOW -> Forfra.skipNow()
                Forfra.Mode.SPOTIFY -> Forfra.backToShow()
            }
        }
        col.addView(ffBig)
        ffP3 = button("Hear P3's song instead") { if (Forfra.state.value.waking) Forfra.neverMind() else Forfra.hearP3Song() }
        col.addView(ffP3, wide(10))
        ffSeek = sideBySide(button("−30 s") { Forfra.seek(-30) }, button("+30 s") { Forfra.seek(30) }, button("Next song") { Forfra.next() })
        col.addView(ffSeek, wide(10))
        ffStop = button("Stop") { Forfra.stop() }
        col.addView(ffStop, wide(8))
        val c = card("This morning's show")
        c.addView(small("Bad song? Press back in the car (or the big button) and one of yours plays to the end, then the hosts return where P3's song ended. Back again brings the hosts right away. Works with the screen locked."))
        c.addView(small("Start the show at (HH:MM)"), wide(14))
        ffStartAt = field(Forfra.startAt()).apply {
            inputType = android.text.InputType.TYPE_CLASS_DATETIME or android.text.InputType.TYPE_DATETIME_VARIATION_TIME
        }
        ffStartAt.doAfterTextChanged { startTime()?.let { t -> Spotify.setPref("ffStartAt", t); render() } }       // the big button says when it starts
        c.addView(ffStartAt, wide(6))
        c.addView(tick("Pick songs of mine about as long as P3's", Forfra.fit()) { on -> Spotify.setPref("ffFit", if (on) "1" else "0") }, wide(10))
        c.addView(tick("Swap every P3 song by itself", Forfra.autoSwap()) { on -> Spotify.setPref("ffAuto", if (on) "1" else "0"); render() }, wide())
        ffLead = small("")
        c.addView(ffLead, wide(10))
        c.addView(sideBySide(button("Switch earlier") { Forfra.nudge(1); render() }, button("Later") { Forfra.nudge(-1); render() }), wide(6))
        col.addView(c, wide(18))
        Forfra.refreshList()
    }

    /** The time in the box, 06:00 if it's empty, or null if it isn't a time. */
    private fun startTime(): String? = Forfra.clock(ffStartAt.text.toString().ifBlank { "06:00" })

    private fun useMusic(link: String, name: String?) {
        if (!Dj.canPlay(link)) { Dj.note("That isn't a playlist link, so nothing changed. In Spotify: Share, then Copy link."); return }
        Spotify.setPref("source", link)
        music.setText(link)
        Dj.resetPool()
        Dj.tell("Saved. Music for skips: " + (name ?: link.ifEmpty { "Liked Songs" }))
    }

    private fun pickPlaylist() {
        if (!Spotify.loggedIn) { Dj.tell(Dj.CONNECT_FIRST); return }
        Dj.note("Getting your playlists…")
        lifecycleScope.launch {
            val lists = runCatching { Spotify.playlists() }.getOrElse { Dj.tell("Couldn't load playlists: ${it.message}"); return@launch }
            val all = listOf("♥ Liked Songs" to "", "🎧 Spotify DJ" to "dj") + lists
            if (isFinishing) return@launch
            AlertDialog.Builder(this@MainActivity).setTitle("Music for skips")
                .setItems(all.map { it.first }.toTypedArray()) { _, i -> useMusic(all[i].second, all[i].first) }
                .show()
        }
    }

    /** The skip list. Tapping a song forgets it, so the radio may play it again. */
    private fun showSkipped() {
        val songs = Skips.songs
        val box = AlertDialog.Builder(this).setNegativeButton("Close", null)
        if (songs.isEmpty()) box.setTitle("Nothing skipped yet").setMessage("Skip a song and it shows up here. The next time it's played, on any channel, it's skipped by itself.")
        else box.setTitle("Tap a song to let it play again").setItems(songs.map { it.label }.toTypedArray()) { _, i ->
            Skips.forget(songs[i]); render()
            if (Skips.songs.isNotEmpty()) showSkipped()
        }
        box.show()
    }

    /** The picture with the app's name and the birds' speech bubble on it. */
    private fun buildHeader(): FrameLayout {
        scene = Scene(this)
        title = TextView(this).apply { text = "Radio DJ - Px"; textSize = 25f; typeface = Look.title(context) }
        source = TextView(this).apply { textSize = 15f; typeface = Typeface.create(Look.body(context), Typeface.BOLD) }
        now = TextView(this).apply { textSize = 21f; setTextColor(Look.INK); typeface = Look.title(context); maxLines = 4; ellipsize = android.text.TextUtils.TruncateAt.END }
        val bubble = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Look.Bubble(resources.displayMetrics.density)
            setPadding(dp(20), dp(12), dp(20), dp(14) + dp(18))
            addView(source); addView(now)
        }
        val words = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), 0)
            addView(title, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(4) })
            addView(bubble, wide(8))
            addView(gap(Scene.ROOM))
        }
        return FrameLayout(this).apply {
            addView(scene, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(words, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            setOnClickListener { scene.hop() }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO      // only for fun; its texts still count
        }
    }

    private fun buildLive(col: LinearLayout) {
        skip = big("Play") {
            // A second tap while it's connecting is impatience, not a change of mind. There's a button for that.
            if (!Dj.state.value.waking && !(tuningIn() && Dj.state.value.mode == Dj.Mode.OFF)) when (Dj.state.value.mode) {
                Dj.Mode.OFF -> play()
                Dj.Mode.P3 -> Dj.skip()
                Dj.Mode.SPOTIFY -> Dj.back("You went back to ${Channels.current.name}.")
            }
        }
        col.addView(skip)
        nextSong = button("Next Spotify song", Look.MINT, Look.INK) {
            if (Dj.state.value.waking) Dj.back("Never mind, staying on ${Channels.current.name}.") else Dj.nextOnSpotify()
        }
        col.addView(nextSong, wide(10))
        channel = button("Channel") { pickChannel() }
        playStop = button("Play") {
            val c = controller
            if (wanted != null) { wanted = null; render() }
            else if (c != null && c.playWhenReady && (tuningIn() || Dj.state.value.mode != Dj.Mode.OFF)) { c.stop(); Dj.onStopped() } else play()
        }
        col.addView(sideBySide(playStop, channel).apply {
            // The gap belongs to Stop, so it goes away with it.
            (playStop.layoutParams as LinearLayout.LayoutParams).rightMargin = dp(8)
            (channel.layoutParams as LinearLayout.LayoutParams).apply { weight = 2f; leftMargin = 0 }
        }, wide(10))
        tryShow = button("", Look.CARD) { Shows.state.value.picks.firstOrNull()?.let { playShow(it.episode) } }.apply { textSize = 15f }
        col.addView(tryShow, wide(8))
    }

    private fun buildSettings(col: LinearLayout) {
        skipCard = card("Songs you can't stand")
        skippedOn = tick("Skip songs I've skipped before by itself", Skips.on) { Skips.on = it }
        skipCard.addView(skippedOn)
        skipped = button("") { showSkipped() }
        skipCard.addView(skipped, wide(8))
        col.addView(skipCard, wide(18))

        val yours = card("Your music")
        yours.addView(small("What plays when you skip: a Spotify playlist link, \"dj\" for Spotify's DJ, or empty for your Liked Songs."))
        music = field(Spotify.pref("source") ?: "").apply { hint = "Liked Songs" }
        yours.addView(music, wide(10))
        yours.addView(sideBySide(button("Pick a playlist") { pickPlaylist() }, button("Save") { useMusic(music.text.toString().trim(), null) }), wide(8))
        connect = button("Connect Spotify") { startActivity(Intent(Intent.ACTION_VIEW, Spotify.loginUri())) }
        yours.addView(connect, wide(8))
        wake = small("")
        yours.addView(wake, wide(10))
        col.addView(yours, wide(14))

        val how = card("How it works")
        how.addView(small("DR's radio hosts, live. Bad song? Skip it and your Spotify takes over until the hosts are back. Works with the screen locked, and so do the car's buttons: next skips the song, back flips to your Spotify and back."))
        col.addView(how, wide(14))

        val diary = card("The latest")
        latest = small("")
        diary.addView(latest)
        hood = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        hoodToggle = button("Under the hood ▾") {
            val open = hood.visibility == View.GONE
            hood.visibility = if (open) View.VISIBLE else View.GONE
            latest.visibility = if (open) View.GONE else View.VISIBLE
            hoodToggle.show(if (open) "Under the hood ▴" else "Under the hood ▾")
        }
        diary.addView(hoodToggle, wide(10))
        logView = small("").apply { textSize = 13f }
        hood.addView(button("Check that Spotify wakes up") {
            if (!Spotify.loggedIn) Dj.tell(Dj.CONNECT_FIRST) else { Dj.note("Trying to wake Spotify…"); lifecycleScope.launch { checkWake() } }
        }, wide(8))
        val sha = SpotifyRemote.fingerprint(this)
        hood.addView(small("For the Spotify dashboard:\nApp ID: $packageName\nFingerprint (SHA-1): $sha").apply { textSize = 13f; setTextIsSelectable(true) }, wide(12))
        hood.addView(button("Copy the fingerprint") {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("SHA-1", sha))
            if (Build.VERSION.SDK_INT >= 33) Dj.log("Fingerprint copied.") else Dj.tell("Fingerprint copied.")      // newer phones say it themselves
        }, wide(8))
        hood.addView(logView, wide(12))
        diary.addView(hood)
        col.addView(diary, wide(14))
    }

    private fun panel(col: LinearLayout, fill: (LinearLayout) -> Unit) =
        LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also { fill(it); col.addView(it, wide()) }

    private fun buildTabs() = LinearLayout(this).apply {
        fun tab(label: String, icon: Int, id: String) = Button(context).apply {
            text = label; isAllCaps = false; textSize = 14f
            typeface = Typeface.create(Look.body(context), Typeface.BOLD)
            stateListAnimator = null; background = null
            setCompoundDrawablesWithIntrinsicBounds(0, icon, 0, 0)
            setPadding(0, dp(7), 0, dp(5))
            setOnClickListener { it.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK); showTab(id) }
        }
        setBackgroundColor(Look.WELL)
        setPadding(dp(12), dp(6), dp(12), dp(6))
        tabLive = tab("Live", R.drawable.tab_live, "live")
        tabFf = tab("Forfra", R.drawable.tab_forfra, "forfra")
        tabShows = tab("Shows", R.drawable.tab_shows, "shows")
        for (b in listOf(tabLive, tabFf, tabShows)) addView(b, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = dp(3); rightMargin = dp(3) })
    }

    private fun buildUi(): View {
        header = buildHeader()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(6), dp(16), 0) }
        ffPanel = panel(col, ::buildForfra)
        showPanel = panel(col, ::buildShows)
        livePanel = panel(col, ::buildLive)
        buildSettings(col)
        col.addView(Den(this), wide(10))
        // Down through the hill: green at the top, dark at the bottom.
        val hill = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Look.GROUND, Look.DEEP))
            addView(col, wide())
        }
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isFocusableInTouchMode = true          // so the text boxes don't grab the focus (and the keyboard) at start
            addView(header, wide()); addView(hill, wide())
        }
        scroll = ScrollView(this).apply {
            setBackgroundColor(Look.DEEP)
            isVerticalScrollBarEnabled = false
            addView(page)
            setOnScrollChangeListener { _, _, _, _, _ -> barIcons() }
        }
        strip = View(this).apply { setBackgroundColor(Look.GROUND); alpha = 0f }
        note = TextView(this).apply {
            textSize = 17f; setTextColor(Look.INK); typeface = Typeface.create(Look.body(context), Typeface.BOLD)
            background = Look.round(Look.CREAM, dp(20).toFloat())
            elevation = dp(8).toFloat()
            setPadding(dp(18), dp(13), dp(18), dp(13))
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE       // read out loud too
            setOnClickListener { removeCallbacks(hideNote); hideNote.run() }
        }
        val tabs = buildTabs()
        elsewhere = button("", Look.CARD) { (elsewhere.tag as? String)?.let { if (it == "") scroll.smoothScrollTo(0, 0) else showTab(it) } }.apply {
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; visibility = View.GONE
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Look.WELL)
            addView(FrameLayout(context).apply {
                addView(scroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                addView(strip, FrameLayout.LayoutParams(MATCH_PARENT, 0))
                addView(note, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM).apply { setMargins(dp(12), 0, dp(12), dp(10)) })
            }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(elsewhere, wide().apply { leftMargin = dp(12); rightMargin = dp(12); topMargin = dp(6) })
            addView(tabs, wide())
        }
        // The sky goes up under the clock; everything else keeps clear of the phone's own bars.
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            tabs.visibility = if (insets.isVisible(WindowInsetsCompat.Type.ime())) View.GONE else View.VISIBLE
            v.setPadding(b.left, 0, b.right, b.bottom)
            header.getChildAt(1).setPadding(dp(16), b.top + dp(10), dp(16), 0)
            strip.layoutParams = strip.layoutParams.apply { height = b.top }
            WindowInsetsCompat.CONSUMED
        }
        render()
        return root
    }
}
