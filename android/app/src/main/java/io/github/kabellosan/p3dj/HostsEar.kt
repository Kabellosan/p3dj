package io.github.kabellosan.p3dj

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.Executors

/**
 * Listens to P3 while it's muted, to hear when the hosts talk again.
 *
 * P3's song titles come late, early or not at all, and P3 cuts songs short, so neither tells when the
 * hosts are back. The sound does. Once a second, the last second of P3 goes through YAMNet (Google's
 * small sound recogniser, Apache 2.0, assets/yamnet.tflite), which says how much it sounds like speech.
 * It all happens on the phone and takes a few milliseconds.
 */
@OptIn(UnstableApi::class)
object HostsEar : TeeAudioProcessor.AudioBufferSink {
    private const val WINDOW = 15_600           // what YAMNet takes: 0.975 s at 16 kHz
    private const val EVERY = 16_000            // one look per second
    private val SPEECH = intArrayOf(0, 2, 3)    // YAMNet's Speech, Conversation, Narration

    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var app: Context? = null
    private var debug = false
    private var model: Interpreter? = null
    @Volatile private var broken = false
    @Volatile private var listener: ((Float) -> Unit)? = null
    @Volatile private var lastScoreMs = 0L

    private var channels = 0
    private var resampler: Resampler? = null
    private val ring = FloatArray(WINDOW)
    private var pos = 0
    private var fresh = 0
    private var looks = 0

    /** The ear is hearing P3 right now. If not (no signal, or the model won't load), don't rely on it. */
    val working: Boolean get() = SystemClock.elapsedRealtime() - lastScoreMs < 5000

    /** Audio output for the player that also lets us listen in. The volume comes after this, so muting doesn't matter. */
    fun renderers(context: Context): DefaultRenderersFactory {
        app = context.applicationContext
        debug = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        return object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioOutputPlaybackParams: Boolean): AudioSink =
                DefaultAudioSink.Builder(context).setAudioProcessors(arrayOf(TeeAudioProcessor(this@HostsEar))).build()
        }
    }

    /** [onScore] gets 0..1 (how much the last second sounded like talking), once a second, on the main thread. */
    fun listen(onScore: (Float) -> Unit) { listener = onScore }
    fun stop() { listener = null }

    // ---------- The player's audio thread ----------
    override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
        channels = if (encoding == C.ENCODING_PCM_16BIT) channelCount else 0
        resampler = Resampler(sampleRateHz)
        pos = 0; fresh = 0; ring.fill(0f)
    }

    override fun handleBuffer(buffer: ByteBuffer) {
        val r = resampler ?: return
        if (channels == 0 || broken || (listener == null && !debug)) return
        val pcm = buffer.asShortBuffer()
        while (pcm.remaining() >= channels) {
            var sum = 0f
            repeat(channels) { sum += pcm.get() }
            r.add(sum / channels / 32768f) { s ->
                ring[pos] = s
                pos = (pos + 1) % WINDOW
                if (++fresh >= EVERY) { fresh = 0; look() }
            }
        }
    }

    private fun look() {
        val window = FloatArray(WINDOW) { ring[(pos + it) % WINDOW] }
        worker.execute {
            try {
                val m = model ?: load().also { model = it }
                val out = Array(1) { FloatArray(521) }
                m.run(window, out)
                val speech = SPEECH.maxOf { out[0][it] }
                lastScoreMs = SystemClock.elapsedRealtime()
                if (debug && looks++ % 10 == 0) Log.i("P3DJ", "Ear: talking %.2f, music %.2f".format(speech, out[0][132]))
                main.post { listener?.invoke(speech) }
            } catch (e: Throwable) {        // includes a native library that won't load
                broken = true
                main.post { Dj.log("Can't listen for the hosts (${e.message}), going by song lengths instead.") }
            }
        }
    }

    private fun load(): Interpreter = app!!.assets.openFd("yamnet.tflite").use { fd ->
        FileInputStream(fd.fileDescriptor).use {
            Interpreter(it.channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength),
                Interpreter.Options().setNumThreads(1))
        }
    }
}
