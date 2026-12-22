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
import androidx.activity.ComponentActivity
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
        /** Radio DJ is on the screen right now. */
        var visible = false
            private set
    }

    private var controller: MediaController? = null
    private lateinit var wake: TextView
    private lateinit var source: TextView
    private lateinit var now: TextView
    private lateinit var skip: Button
    private lateinit var playStop: Button
    private lateinit var nextSong: Button
    private lateinit var connect: Button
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

    private val bg = Color.parseColor("#111111")
    private val red = Color.parseColor("#FF001E")
    private val green = Color.parseColor("#1DB954")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Spotify.init(this)
        setContentView(buildUi())
        handleLogin(intent)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)

        lifecycleScope.launch { Dj.state.collect { render() } }
        lifecycleScope.launch { SpotifyRemote.status.collect { render() } }
        lifecycleScope.launch { Forfra.state.collect { render() } }
        lifecycleScope.launch { while (true) { render(); delay(1000) } }
    }

    override fun onStart() {
        super.onStart()
        visible = true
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
        source.show(if (st.mode == Dj.Mode.SPOTIFY) "YOUR SPOTIFY" else "P3 LIVE")
        source.setTextColor(if (st.mode == Dj.Mode.SPOTIFY) green else red)
        now.show(if (st.mode == Dj.Mode.OFF) "Tap play to start" else st.nowPlaying)
        when (st.mode) {
            Dj.Mode.OFF -> { skip.show("Play P3"); tint(skip, green, Color.BLACK) }
            Dj.Mode.P3 -> { skip.show("Skip song"); tint(skip, green, Color.BLACK) }
            Dj.Mode.SPOTIFY -> if (st.manual || st.returnAtMs == 0L) { skip.show("Back to P3"); tint(skip, red, Color.WHITE) } else {
                val left = ((st.returnAtMs - android.os.SystemClock.elapsedRealtime()) / 1000).coerceAtLeast(0)
                skip.show("Back to P3 (%d:%02d)".format(left / 60, left % 60))
                tint(skip, red, Color.WHITE)
            }
        }
        playStop.show(if (playing) "Stop" else "Play")
        nextSong.visibility = if (st.mode == Dj.Mode.SPOTIFY) View.VISIBLE else View.GONE
        connect.show(if (Spotify.loggedIn) "Spotify connected (tap to reconnect)" else "Connect Spotify")
        wake.show("Waking Spotify in the background: ${SpotifyRemote.status.value}")
        logView.show(st.log.joinToString("\n"))
        renderForfra()
    }

    private fun tab(): String = Spotify.pref("tab") ?: "live"
    private fun showTab(t: String) {
        Spotify.setPref("tab", t)
        if (t == "forfra" && Dj.state.value.mode != Dj.Mode.OFF) controller?.stop()
        if (t == "live" && Forfra.active) Forfra.stop()
        render()
    }

    private fun renderForfra() {
        val ff = tab() == "forfra"
        livePanel.visibility = if (ff) View.GONE else View.VISIBLE
        ffPanel.visibility = if (ff) View.VISIBLE else View.GONE
        tint(tabLive, if (ff) bg else Color.parseColor("#333333"), Color.WHITE)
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

    private fun play() {
        val c = controller ?: return
        if (Forfra.active) Forfra.stop()
        if (c.currentMediaItem?.mediaId != "p3") c.setMediaItem(PlaybackService.p3Item())
        c.play()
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

    private fun buildUi(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(28), dp(16), dp(28))
            isFocusableInTouchMode = true          // so the text boxes don't grab the focus (and the keyboard) at start
        }
        col.addView(TextView(this).apply { text = "Radio DJ - Px"; textSize = 28f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD })
        col.addView(TextView(this).apply {
            text = "The P3 hosts, live. Bad song? Skip it and your Spotify takes over until the hosts are back. Works with the screen locked, and so do the car's buttons: next skips the song, back flips to your Spotify and back."
            setTextColor(Color.parseColor("#9A9A9A")); textSize = 14f
        })
        col.addView(gap(14))
        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tabLive = button("Live") { showTab("live") }
        tabFf = button("Forfra") { showTab("forfra") }
        tabs.addView(tabLive, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        tabs.addView(tabFf, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        col.addView(tabs)
        col.addView(gap(14))
        val outer = col
        ffPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        buildForfra(ffPanel)
        outer.addView(ffPanel)
        livePanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        outer.addView(livePanel)
        run {
        val col = livePanel
        source = TextView(this).apply { textSize = 13f; typeface = Typeface.DEFAULT_BOLD; letterSpacing = 0.06f }
        col.addView(source)
        now = TextView(this).apply { textSize = 21f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD }
        col.addView(now)
        col.addView(gap(14))
        skip = button("Play P3", green, Color.BLACK) {
            when (Dj.state.value.mode) {
                Dj.Mode.OFF -> play()
                Dj.Mode.P3 -> Dj.skip()
                Dj.Mode.SPOTIFY -> Dj.back("You went back to P3.")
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
        }
        col.addView(gap(20))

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

        return ScrollView(this).apply {
            setBackgroundColor(bg)
            addView(col)
            // Android 15+ draws apps under the status and navigation bars, so make room for them.
            ViewCompat.setOnApplyWindowInsetsListener(this) { v, insets ->
                val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
                v.setPadding(b.left, b.top, b.right, b.bottom)
                WindowInsetsCompat.CONSUMED
            }
        }.also { render() }
    }
}
