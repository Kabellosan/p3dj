package io.github.kabellosan.p3dj

import androidx.media3.common.C
import androidx.media3.common.Player
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * What the radio is playing, for the live channels.
 *
 * The sound comes from DR's HLS stream, which starts in a second but has no song titles. Those are only in DR's
 * older mp3 stream, which can take ten seconds to answer. So that one is read on the side, for its titles only,
 * and each title waits until the sound it belongs to is heard.
 */
object Titles {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val http = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS).build()
    private var channel: Channel? = null
    private var job: Job? = null
    private val waiting = ArrayDeque<TimedTitle>()

    /** Reads along with the channel in the player, for as long as it's on. */
    fun follow(player: Player) {
        val c = Channels.byId(player.currentMediaItem?.mediaId)?.takeIf { player.playWhenReady }
        if (c == channel) return
        stop()
        channel = c ?: return
        job = scope.launch {
            launch { read(c) }
            while (isActive) {
                delay(250)
                val behind = player.currentLiveOffset
                if (behind == C.TIME_UNSET) continue
                val heard = System.currentTimeMillis() - behind
                while (waiting.isNotEmpty() && waiting.first().atMs <= heard) waiting.removeFirst().let { Dj.onTitle(it.title, it.began) }
            }
        }
    }

    fun stop() { job?.cancel(); job = null; channel = null; waiting.clear() }

    private suspend fun read(c: Channel) {
        var wait = 1000L
        while (true) {
            try {
                val call = http.newCall(Request.Builder().url(c.titlesUrl).header("Icy-MetaData", "1").build())
                val r = runInterruptible(Dispatchers.IO) { call.execute() }
                try {
                    val every = r.header("icy-metaint")?.toIntOrNull()
                    if (!r.isSuccessful || every == null) throw Exception("HTTP ${r.code}")
                    val titles = IcyTitles(r.body!!.source().inputStream(), every, r.header("icy-br")?.toIntOrNull() ?: 128, System.currentTimeMillis())
                    while (true) {
                        val t = runInterruptible(Dispatchers.IO) { titles.next() } ?: break
                        waiting.addLast(t)
                        wait = 1000
                    }
                } finally { call.cancel() }
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) { android.util.Log.i("P3DJ", "No song titles from DR yet: ${e.message}") }
            delay(wait)
            wait = (wait * 2).coerceAtMost(30_000)
        }
    }
}
