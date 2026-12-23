package io.github.kabellosan.p3dj

import android.Manifest
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.speech.RecognizerIntent
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One screen: P3 status, a big Skip button, Spotify connection, music source and a log. */
class MainActivity : ComponentActivity() {
    companion object {
        private const val TASTE = "your-taste"

        /** Radio DJ is on the screen right now. */
        var visible = false
            private set
    }

    private var controller: MediaController? = null
    private lateinit var wake: TextView
    private lateinit var source: TextView
    private lateinit var now: TextView
    private lateinit var skip: Button
    private lateinit var channel: Button
    private lateinit var playStop: Button
    private lateinit var nextSong: Button
    private lateinit var connect: Button
    private lateinit var skipped: Button
    private lateinit var skippedOn: android.widget.CheckBox
    private lateinit var music: EditText
    private lateinit var logView: TextView
    private lateinit var livePanel: LinearLayout
    private lateinit var ffPanel: LinearLayout
    private lateinit var tabLive: Button
    private lateinit var tabFf: Button
    private lateinit var ffSource: TextView
    private lateinit var ffNow: TextView
    private lateinit var ffBig: Button
    private lateinit var ffP3: Button
    private lateinit var ffStop: Button
    private lateinit var ffStartAt: EditText
    private lateinit var ffLead: TextView
    private lateinit var showPanel: LinearLayout
    private lateinit var tabShows: Button
    private lateinit var shSource: TextView
    private lateinit var shNow: TextView
    private lateinit var shAnswer: TextView
    private lateinit var shControls: LinearLayout
    private lateinit var shPause: Button
    private lateinit var shLearning: Button
    private lateinit var shList: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var shLanguage: Button
    private lateinit var tryShow: Button
    private var shListed: Any? = null
    private lateinit var talk: Talk
    private val hear = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let(::asked)
    }

    private val bg = Color.parseColor("#111111")
    private val red = Color.parseColor("#FF001E")
    private val green = Color.parseColor("#1DB954")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
        lifecycleScope.launch { SpotifyRemote.status.collect { render() } }
        lifecycleScope.launch { Forfra.state.collect { render() } }
        lifecycleScope.launch { Shows.state.collect { render() } }
        lifecycleScope.launch { while (true) { render(); delay(1000) } }
    }

    override fun onStart() {
        super.onStart()
        visible = true
        Shows.warmUp()
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        future.addListener({ controller = runCatching { future.get() }.getOrNull(); render() }, MoreExecutors.directExecutor())
    }

    override fun onStop() {
        visible = false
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
        if (code == null) { Dj.log("Spotify login cancelled: ${data.getQueryParameter("error")}"); return }
        lifecycleScope.launch {
            runCatching { Spotify.finishLogin(code) }
                .onSuccess { Dj.log("Spotify connected."); checkWake() }
                .onFailure { Dj.log(it.message ?: "Spotify login failed") }
            render()
        }
    }

    /** Tries the background line to the Spotify app, asking for Spotify's permission if it wants one. */
    private suspend fun checkWake() {
        val ok = SpotifyRemote.connect(this, showAuth = true)
        Dj.log("Waking Spotify in the background: " + SpotifyRemote.status.value)
        val on = Dj.state.value.mode != Dj.Mode.OFF || Forfra.active
        if (on) SpotifyRemote.hold(this) else if (ok) SpotifyRemote.release(this)
        render()
    }

    /** Only touches the text when it changed, so screen readers aren't told every second. */
    private fun TextView.show(t: String) { if (text.toString() != t) text = t }

    private fun render() {
        if (!::skip.isInitialized) return
        val st = Dj.state.value
        val c = controller
        val playing = c?.playWhenReady == true && st.mode != Dj.Mode.OFF
        source.show(if (st.mode == Dj.Mode.SPOTIFY) "YOUR SPOTIFY" else "${Channels.current.name.uppercase()} LIVE")
        source.setTextColor(if (st.mode == Dj.Mode.SPOTIFY) green else red)
        now.show(if (st.mode == Dj.Mode.OFF) "Tap play to start" else st.nowPlaying)
        when (st.mode) {
            Dj.Mode.OFF -> { skip.show("Play ${Channels.current.name}"); tint(skip, green, Color.BLACK) }
            Dj.Mode.P3 -> { skip.show("Skip song"); tint(skip, green, Color.BLACK) }
            Dj.Mode.SPOTIFY -> if (st.manual || st.returnAtMs == 0L) { skip.show("Back to ${Channels.current.name}"); tint(skip, red, Color.WHITE) } else {
                val left = ((st.returnAtMs - android.os.SystemClock.elapsedRealtime()) / 1000).coerceAtLeast(0)
                skip.show("Back to ${Channels.current.name} (%d:%02d)".format(left / 60, left % 60))
                tint(skip, red, Color.WHITE)
            }
        }
        channel.show("Channel: ${Channels.current.name}")
        playStop.show(if (playing) "Stop" else "Play")
        nextSong.visibility = if (st.mode == Dj.Mode.SPOTIFY) View.VISIBLE else View.GONE
        connect.show(if (Spotify.loggedIn) "Spotify connected (tap to reconnect)" else "Connect Spotify")
        skipped.show("Songs you've skipped: ${Skips.songs.size}")
        val radio = if (tab() == "shows") View.GONE else View.VISIBLE
        skipped.visibility = radio; skippedOn.visibility = radio
        wake.show("Waking Spotify in the background: ${SpotifyRemote.status.value}")
        logView.show(st.log.joinToString("\n"))
        renderForfra()
        renderShows()
    }

    private fun tab(): String = Spotify.pref("tab") ?: "live"
    private fun showTab(t: String) {
        Spotify.setPref("tab", t)
        if (t == "shows" && !Shows.greeted) { browse(TASTE); return }
        if (t != "shows" && Shows.active) Shows.stop()
        if (t == "forfra" && Dj.state.value.mode != Dj.Mode.OFF) controller?.stop()
        if (t == "live" && Forfra.active) Forfra.stop()
        render()
    }

    private fun renderForfra() {
        val ff = tab() == "forfra"
        livePanel.visibility = if (tab() == "live") View.VISIBLE else View.GONE
        showPanel.visibility = if (tab() == "shows") View.VISIBLE else View.GONE
        ffPanel.visibility = if (ff) View.VISIBLE else View.GONE
        tint(tabLive, if (tab() == "live") Color.parseColor("#333333") else bg, Color.WHITE)
        tint(tabShows, if (tab() == "shows") Color.parseColor("#333333") else bg, Color.WHITE)
        tint(tabFf, if (ff) Color.parseColor("#333333") else bg, Color.WHITE)
        val st = Forfra.state.value
        when (st.mode) {
            Forfra.Mode.OFF -> {
                ffSource.show("GO' MORGEN P3 FROM THE START"); ffSource.setTextColor(red)
                ffNow.show(if (st.songsToday >= 0) "Today's list: ${st.songsToday} P3 songs" + (if (Forfra.autoSwap()) " swapped for yours" else ", press back to swap one for yours") else "No song list for today yet")
                ffBig.show("Play from ${Forfra.startAt()}"); tint(ffBig, green, Color.BLACK)
            }
            Forfra.Mode.SHOW -> {
                ffSource.show("P3 · THE SHOW"); ffSource.setTextColor(red)
                ffNow.show(st.text)
                ffBig.show("Skip to my music"); tint(ffBig, Color.parseColor("#333333"), Color.WHITE)
            }
            Forfra.Mode.SPOTIFY -> {
                ffSource.show("YOUR SPOTIFY"); ffSource.setTextColor(green)
                ffNow.show(st.text)
                val left = (st.returnAt - System.currentTimeMillis() / 1000.0).toLong().coerceAtLeast(0)
                ffBig.show("Back to the show (%d:%02d)".format(left / 60, left % 60)); tint(ffBig, red, Color.WHITE)
            }
        }
        ffP3.visibility = if (st.mode == Forfra.Mode.SPOTIFY) View.VISIBLE else View.GONE
        ffStop.visibility = if (st.mode == Forfra.Mode.OFF) View.GONE else View.VISIBLE
        ffLead.show("Switching ${Forfra.lead()} s early")
    }

    // ---------- Shows ----------
    private fun renderShows() {
        val st = Shows.state.value
        val e = st.episode
        shSource.show(if (e != null) Shows.showOf(e).title.uppercase() else "DR'S SHOWS")
        shSource.setTextColor(red)
        shNow.show(e?.title ?: if (st.loading && st.picks.isEmpty()) "Getting the shows from DR…" else "What do you feel like?")
        shAnswer.show(st.answer)
        shAnswer.visibility = if (st.answer.isEmpty()) View.GONE else View.VISIBLE
        shControls.visibility = if (e == null) View.GONE else View.VISIBLE
        shPause.show(if (controller?.playWhenReady == true) "Pause" else "Play")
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
        val c = controller ?: return
        talk.quiet()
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
        lifecycleScope.launch {
            val r = Shows.ask(text)
            talk.say(r.text) {
                if (r.radio != null) { showTab("live"); play(r.radio) } else r.play?.let { playShow(it) }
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
        scroll.post { scroll.smoothScrollTo(0, if (where == null) 0 else shList.top + showPanel.top) }
    }

    private fun heading(t: String) = TextView(this).apply { text = t; textSize = 17f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD; setPadding(0, dp(14), 0, 0) }
    private fun row(label: String, onClick: () -> Unit) = shList.addView(button(label, onClick = onClick).apply {
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setPadding(dp(16), dp(10), dp(16), dp(10))
    }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })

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
        shList.addView(TextView(this).apply { text = Shows.about(show); textSize = 14f; setTextColor(Color.parseColor("#9A9A9A")) })
        val day = java.text.SimpleDateFormat("d MMM yyyy", java.util.Locale.getDefault())
        for (e in Shows.episodes(show)) {
            val mark = when { Shows.isDone(e) -> " · heard"; Shows.minutesIn(e) > 0 -> " · ${Shows.minutesIn(e)} min in"; else -> "" }
            row("${e.title}\n${day.format(java.util.Date(e.dateMs))} · ${(e.seconds + 30) / 60} min$mark") { playShow(e) }
        }
    }

    /** Your taste profile. The first time it's the start screen: yay, nay or leave it. */
    private var advanced = false
    private fun showTaste() {
        val small = Color.parseColor("#9A9A9A")
        fun note(t: String) = shList.addView(TextView(this).apply { text = t; textSize = 14f; setTextColor(small) })
        val first = !Shows.greeted
        fun done() { Shows.greeted = true; advanced = false; browse(null) }
        shList.addView(gap(12))
        if (!first) row("← Back to suggestions") { done() }
        shList.addView(heading(if (first) "Yay or nay?" else "Your taste profile"))
        note(if (first) "Tap what you like and what you don't, or leave it open. You can change it any time." else
            "Yay means more often. Nay means rarely, not never. Every set of suggestions still covers different topics and has room for something outside your usual.")
        for (m in Mood.entries) {
            val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            line.addView(TextView(this).apply { text = m.label; textSize = 16f; setTextColor(Color.WHITE) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            val both = mutableListOf<Button>()
            fun paint() {
                tint(both[0], if (Shows.said(m) == true) green else Color.parseColor("#333333"), if (Shows.said(m) == true) Color.BLACK else Color.WHITE)
                tint(both[1], if (Shows.said(m) == false) red else Color.parseColor("#333333"), Color.WHITE)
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
        for (x in l) row("${x.name}: ${x.amount}  ✕") { Shows.forget(x); again() }
        shList.addView(gap(10))
        row(if (Shows.learnAtAll) "Learning from what I play: on" else "Learning from what I play: off") { Shows.learnAtAll = !Shows.learnAtAll; again() }
        row("Start over") {
            AlertDialog.Builder(this).setTitle("Start over?").setMessage("This clears your yays, nays and everything it has learned. It keeps your place in episodes.")
                .setPositiveButton("Start over") { _, _ -> Shows.forget(); again() }.setNegativeButton("Cancel", null).show()
        }
    }

    private fun buildShows(col: LinearLayout) {
        val wide = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        fun third() = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        shSource = TextView(this).apply { textSize = 13f; typeface = Typeface.DEFAULT_BOLD; letterSpacing = 0.06f }
        col.addView(shSource)
        shNow = TextView(this).apply { textSize = 19f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD }
        col.addView(shNow)
        col.addView(gap(14))
        col.addView(button("Tap and talk", green, Color.BLACK) { startTalking() }
            .apply { textSize = 26f; layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(110)) })
        shAnswer = TextView(this).apply { textSize = 16f; setTextColor(Color.WHITE); setPadding(0, dp(8), 0, dp(4)) }
        col.addView(shAnswer)
        shControls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(button("−30 s") { Shows.seek(-30) }, third())
        shPause = button("Pause") { controller?.let { if (it.playWhenReady) it.pause() else { it.prepare(); it.play() } }; render() }
        row.addView(shPause, third())
        row.addView(button("+30 s") { Shows.seek(30) }, third())
        shControls.addView(row)
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row2.addView(button("Something else") { Shows.next() }, third())
        row2.addView(button("More like this") { Shows.moreLikeThis() }, third())
        row2.addView(button("Not for me") { Shows.notForMe() }, third())
        shControls.addView(row2)
        shLearning = button("") { Shows.toggleLearning() }
        shControls.addView(shLearning, wide)
        col.addView(shControls)
        col.addView(gap(6))
        col.addView(button("Browse all shows") { browse("") }, wide)
        col.addView(button("Your taste profile") { browse(TASTE) }, wide)
        shList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(shList)
        col.addView(gap(10))
        col.addView(button("Type instead of talking") { typeInstead() }, wide)
        shLanguage = button("") { Talk.language = if (Talk.language == "da-DK") "en-US" else "da-DK"; render() }
        col.addView(shLanguage, wide)
        col.addView(TextView(this).apply {
            text = "Say a show (\"latest Prompt\"), a mood (\"fun satire\", \"feeling religious\", \"murder mystery\"), or ask \"what else have you got?\". The suggestions learn from what you finish and what you skip, and that stays on this phone. In the car, next brings something else and back jumps 30 seconds back."
            setTextColor(Color.parseColor("#9A9A9A")); textSize = 14f
        })
    }

    private fun play(ch: Channel = Channels.current) {
        val c = controller ?: return
        if (Forfra.active) Forfra.stop()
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
        if (Dj.state.value.mode != Dj.Mode.OFF && controller?.playWhenReady == true) { play(ch); return }
        Channels.current = ch
        render()
    }

    // ---------- UI ----------
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun tint(b: Button, fill: Int, text: Int) {
        if (b.tag == fill to text) return       // already looks like that
        b.tag = fill to text
        b.background = GradientDrawable().apply { setColor(fill); cornerRadius = dp(22).toFloat() }
        b.setTextColor(text)
    }

    private fun button(label: String, fill: Int = Color.parseColor("#333333"), text: Int = Color.WHITE, onClick: () -> Unit) =
        Button(this).apply {
            this.text = label
            isAllCaps = false
            textSize = 16f
            tint(this, fill, text)
            setOnClickListener { onClick() }
        }

    private fun gap(h: Int) = View(this).apply { layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(h)) }

    private fun buildForfra(col: LinearLayout) {
        ffSource = TextView(this).apply { textSize = 13f; typeface = Typeface.DEFAULT_BOLD; letterSpacing = 0.06f }
        col.addView(ffSource)
        ffNow = TextView(this).apply { textSize = 19f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD }
        col.addView(ffNow)
        col.addView(gap(14))
        ffBig = button("Play from 06:00", green, Color.BLACK) {
            when (Forfra.state.value.mode) {
                Forfra.Mode.OFF -> { Spotify.setPref("ffStartAt", ffStartAt.text.toString().trim().ifEmpty { "06:00" }); Forfra.start() }
                Forfra.Mode.SHOW -> Forfra.skipNow()
                Forfra.Mode.SPOTIFY -> Forfra.backToShow()
            }
        }.apply { textSize = 26f; layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(110)) }
        col.addView(ffBig)
        ffP3 = button("Hear P3's song instead") { Forfra.hearP3Song() }
        col.addView(ffP3, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(button("−30 s") { Forfra.seek(-30) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(button("+30 s") { Forfra.seek(30) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(button("Next song") { Forfra.next() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        col.addView(row)
        ffStop = button("Stop") { Forfra.stop() }
        col.addView(ffStop, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        col.addView(gap(10))
        col.addView(TextView(this).apply { text = "Start the show at (HH:MM)"; setTextColor(Color.parseColor("#9A9A9A")); textSize = 14f })
        ffStartAt = EditText(this).apply {
            setText(Forfra.startAt()); setTextColor(Color.WHITE); isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_DATETIME or android.text.InputType.TYPE_DATETIME_VARIATION_TIME
        }
        col.addView(ffStartAt, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        col.addView(android.widget.CheckBox(this).apply {
            text = "Pick songs of mine about as long as P3's"; setTextColor(Color.WHITE); isChecked = Forfra.fit()
            setOnCheckedChangeListener { _, on -> Spotify.setPref("ffFit", if (on) "1" else "0") }
        })
        col.addView(android.widget.CheckBox(this).apply {
            text = "Swap every P3 song by itself"; setTextColor(Color.WHITE); isChecked = Forfra.autoSwap()
            setOnCheckedChangeListener { _, on -> Spotify.setPref("ffAuto", if (on) "1" else "0"); render() }
        })
        ffLead = TextView(this).apply { setTextColor(Color.parseColor("#9A9A9A")); textSize = 14f }
        col.addView(ffLead)
        val nudge = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        nudge.addView(button("Switch earlier") { Forfra.nudge(1); render() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        nudge.addView(button("Later") { Forfra.nudge(-1); render() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        col.addView(nudge)
        col.addView(TextView(this).apply {
            text = "This morning's show from the start. Bad song? Press back in the car (or the big button) and one of yours plays to the end, then the hosts return where P3's song ended. Back again brings the hosts right away. Works with the screen locked."
            setTextColor(Color.parseColor("#9A9A9A")); textSize = 14f
        })
        Forfra.refreshList()
    }

    private fun useMusic(link: String, name: String?) {
        Spotify.setPref("source", link)
        music.setText(link)
        Dj.resetPool()
        Dj.log("Music for skips: " + (name ?: link.ifEmpty { "Liked Songs" }))
    }

    private fun pickPlaylist() {
        if (!Spotify.loggedIn) { Dj.log("Connect Spotify first."); return }
        lifecycleScope.launch {
            val lists = runCatching { Spotify.playlists() }.getOrElse { Dj.log("Couldn't load playlists: ${it.message}"); return@launch }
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

    private fun buildUi(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(28), dp(16), dp(28))
            isFocusableInTouchMode = true          // so the text boxes don't grab the focus (and the keyboard) at start
        }
        col.addView(TextView(this).apply { text = "Radio DJ - Px"; textSize = 28f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD })
        col.addView(TextView(this).apply {
            text = "DR's radio hosts, live. Bad song? Skip it and your Spotify takes over until the hosts are back. Works with the screen locked, and so do the car's buttons: next skips the song, back flips to your Spotify and back."
            setTextColor(Color.parseColor("#9A9A9A")); textSize = 14f
        })
        col.addView(gap(14))
        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tabLive = button("Live") { showTab("live") }
        tabFf = button("Forfra") { showTab("forfra") }
        tabs.addView(tabLive, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        tabs.addView(tabFf, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        tabShows = button("Shows") { showTab("shows") }
        tabs.addView(tabShows, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        col.addView(tabs)
        col.addView(gap(14))
        val outer = col
        ffPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        buildForfra(ffPanel)
        outer.addView(ffPanel)
        showPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        buildShows(showPanel)
        outer.addView(showPanel)
        livePanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        outer.addView(livePanel)
        run {
        val col = livePanel
        channel = button("Channel") { pickChannel() }
        col.addView(channel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        col.addView(gap(10))
        source = TextView(this).apply { textSize = 13f; typeface = Typeface.DEFAULT_BOLD; letterSpacing = 0.06f }
        col.addView(source)
        now = TextView(this).apply { textSize = 21f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD }
        col.addView(now)
        col.addView(gap(14))
        skip = button("Play", green, Color.BLACK) {
            when (Dj.state.value.mode) {
                Dj.Mode.OFF -> play()
                Dj.Mode.P3 -> Dj.skip()
                Dj.Mode.SPOTIFY -> Dj.back("You went back to ${Channels.current.name}.")
            }
        }.apply { textSize = 28f; layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(120)) }
        col.addView(skip)
        col.addView(gap(10))
        playStop = button("Play") {
            val c = controller ?: return@button
            if (c.playWhenReady && Dj.state.value.mode != Dj.Mode.OFF) { c.stop(); Dj.onStopped() } else play()
        }
        col.addView(playStop, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        nextSong = button("Next Spotify song") {
            lifecycleScope.launch {
                runCatching { Spotify.api("POST", "/me/player/next") }
                    .onSuccess { Dj.log("Next song on Spotify.") }
                    .onFailure { Dj.log("Couldn't skip on Spotify: ${it.message}") }
            }
        }
        col.addView(nextSong, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        tryShow = button("") { Shows.state.value.picks.firstOrNull()?.let { playShow(it.episode) } }.apply { textSize = 14f }
        col.addView(tryShow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
        }
        col.addView(gap(20))

        skippedOn = android.widget.CheckBox(this).apply {
            text = "Skip songs I've skipped before by itself"; setTextColor(Color.WHITE); isChecked = Skips.on
            setOnCheckedChangeListener { _, on -> Skips.on = on }
        }
        col.addView(skippedOn)
        skipped = button("") { showSkipped() }
        col.addView(skipped, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        col.addView(gap(12))
        connect = button("Connect Spotify") { startActivity(Intent(Intent.ACTION_VIEW, Spotify.loginUri())) }
        col.addView(connect, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        wake = TextView(this).apply { setTextColor(Color.parseColor("#9A9A9A")); textSize = 14f }
        col.addView(wake)
        val sha = SpotifyRemote.fingerprint(this)
        col.addView(TextView(this).apply {
            text = "For the Spotify dashboard:\nApp ID: $packageName\nFingerprint (SHA-1): $sha"
            setTextColor(Color.parseColor("#9A9A9A")); textSize = 13f; setTextIsSelectable(true)
        })
        col.addView(button("Copy the fingerprint") {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("SHA-1", sha))
            Dj.log("Fingerprint copied.")
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        col.addView(button("Check that Spotify wakes up") {
            if (!Spotify.loggedIn) Dj.log("Connect Spotify first.") else lifecycleScope.launch { checkWake() }
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        col.addView(gap(12))
        col.addView(TextView(this).apply {
            text = "Music for skips: a Spotify playlist link, \"dj\" for Spotify's DJ, or empty for your Liked Songs"
            setTextColor(Color.parseColor("#9A9A9A")); textSize = 14f
        })
        music = EditText(this).apply {
            setText(Spotify.pref("source") ?: "")
            setTextColor(Color.WHITE); setHintTextColor(Color.GRAY); hint = "Liked Songs"
            isSingleLine = true
        }
        col.addView(music, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(button("Pick a playlist") { pickPlaylist() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(button("Save") { useMusic(music.text.toString().trim(), null) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        col.addView(row)
        col.addView(gap(16))
        logView = TextView(this).apply { textSize = 12f; setTextColor(Color.parseColor("#9A9A9A")) }
        col.addView(logView)

        scroll = ScrollView(this).apply {
            setBackgroundColor(bg)
            addView(col)
            // Android 15+ draws apps under the status and navigation bars, so make room for them.
            ViewCompat.setOnApplyWindowInsetsListener(this) { v, insets ->
                val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
                v.setPadding(b.left, b.top, b.right, b.bottom)
                WindowInsetsCompat.CONSUMED
            }
        }
        render()
        return scroll
    }
}
