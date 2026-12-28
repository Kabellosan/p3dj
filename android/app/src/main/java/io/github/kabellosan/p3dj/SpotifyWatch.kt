package io.github.kabellosan.p3dj

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Looks at Spotify every 2 s while it plays your music: what's on, is it paused, was back pressed? */
object SpotifyWatch {
    private const val GIVE_UP_PAUSED_MS = 15 * 60_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val backPress = BackPressWatcher()
    private var job: Job? = null

    var last: SpotifyLook? = null
        private set

    /** Your music is paused in the middle of a song (you, or a phone call): don't bring the radio back now. */
    val paused: Boolean get() = last?.pausedMidSong == true

    fun start(onLook: (SpotifyLook) -> Unit, onBack: (SpotifyPoint) -> Unit, onGivenUp: () -> Unit) {
        stop()
        job = scope.launch {
            delay(1500)         // Spotify reports the old song for a moment
            var pausedSince = 0L
            while (isActive) {
                val now = SystemClock.elapsedRealtime()
                val look = runCatching { SpotifyLook.from(Spotify.api("GET", "/me/player"), now) }.getOrNull()
                if (!isActive) return@launch
                if (look != null) {
                    last = look
                    if (look.playing) Dj.heard(look.point.uri)
                    val pressed = backPress.see(look)
                    if (pressed != null) { onBack(pressed); return@launch }
                    onLook(look)
                }
                if (!paused) pausedSince = 0
                else if (pausedSince == 0L) pausedSince = now
                else if (now - pausedSince > GIVE_UP_PAUSED_MS) { onGivenUp(); return@launch }
                delay(2000)
            }
        }
    }

    fun stop() { job?.cancel(); job = null; last = null; backPress.reset() }
}
