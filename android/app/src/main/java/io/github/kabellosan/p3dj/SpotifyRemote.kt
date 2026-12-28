package io.github.kabellosan.p3dj

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import com.spotify.android.appremote.api.ConnectionParams
import com.spotify.android.appremote.api.Connector
import com.spotify.android.appremote.api.SpotifyAppRemote
import com.spotify.android.appremote.api.error.CouldNotFindSpotifyApp
import com.spotify.android.appremote.api.error.NotLoggedInException
import com.spotify.android.appremote.api.error.UserNotAuthorizedException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.security.MessageDigest
import java.util.Locale

/**
 * Keeps the Spotify app awake while you listen, without opening it.
 *
 * Android puts Spotify to sleep when it isn't used, and then it can't be told to play. Spotify's own
 * App Remote SDK connects to the Spotify app in the background: that starts it if needed, and it stays
 * awake for as long as we're connected. We connect when the radio starts and let go when it stops.
 *
 * Spotify only accepts this from an app whose package name and signing fingerprint are listed in the
 * Spotify dashboard. Until then we hold on to Spotify's media service instead, which keeps the
 * app running but isn't something Spotify promises.
 */
object SpotifyRemote {
    private const val SPOTIFY = "com.spotify.music"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var remote: SpotifyAppRemote? = null
    private var pending: CompletableDeferred<Boolean>? = null
    private var held = false
    private var retry: Job? = null
    private var bound = false

    private val _status = MutableStateFlow("Not checked yet")
    val status: StateFlow<String> = _status

    val connected: Boolean get() = remote?.isConnected == true

    /** The radio is on: wake Spotify and keep it awake. */
    fun hold(context: Context) {
        if (held || !Spotify.loggedIn) return
        held = true
        keepTrying(context.applicationContext, 0)
    }

    fun release(context: Context) {
        held = false
        retry?.cancel(); retry = null
        remote?.let { runCatching { SpotifyAppRemote.disconnect(it) } }
        remote = null
        unbind(context.applicationContext)
    }

    private fun keepTrying(app: Context, firstDelayMs: Long) {
        retry?.cancel()
        retry = scope.launch {
            var wait = firstDelayMs
            while (held && !connected) {
                delay(wait)
                if (connect(app)) return@launch
                bind(app)
                wait = (wait * 2).coerceIn(15_000, 300_000)
            }
        }
    }

    /** Connects to the Spotify app, starting it in the background if it's asleep. */
    suspend fun connect(context: Context, showAuth: Boolean = false): Boolean {
        if (connected) return true
        val app = context.applicationContext
        val waiting = pending ?: CompletableDeferred<Boolean>().also { d ->
            pending = d
            val params = ConnectionParams.Builder(Spotify.CLIENT_ID).setRedirectUri(Spotify.REDIRECT).showAuthView(showAuth).build()
            runCatching { SpotifyAppRemote.connect(context, params, Listener(app, d)) }
                .onFailure { _status.value = explain(it); d.complete(false) }
        }
        try {
            val ok = withTimeoutOrNull(if (showAuth) 60_000 else 8_000) { waiting.await() }
            if (ok == null) _status.value = "Spotify didn't answer"
            return ok == true
        } finally { if (pending === waiting) pending = null }
    }

    private class Listener(private val app: Context, private val result: CompletableDeferred<Boolean>) : Connector.ConnectionListener {
        override fun onConnected(r: SpotifyAppRemote) {
            if (connected || (!held && pending !== result)) { SpotifyAppRemote.disconnect(r); result.complete(true); return }
            remote = r
            _status.value = "Ready: Spotify wakes up by itself"
            unbind(app)
            result.complete(true)
        }

        // Also called later, when an open connection drops (Spotify updated, crashed, was closed).
        override fun onFailure(e: Throwable) {
            _status.value = explain(e)
            if (result.complete(false)) return
            if (connected) return          // an old connection's goodbye; the current one is fine
            remote = null
            if (held) keepTrying(app, 3_000)
        }
    }

    private fun explain(e: Throwable): String = when (e) {
        is CouldNotFindSpotifyApp -> "The Spotify app isn't installed"
        is NotLoggedInException -> "Log in to the Spotify app first"
        // Spotify says the same thing for a fingerprint that doesn't match and for a missing permission.
        is UserNotAuthorizedException -> "Spotify refused. Compare the app ID and fingerprint below with the Spotify dashboard, " +
            "then tap Connect Spotify again. Spotify's words: ${e.message?.take(160)}"
        else -> "${e.javaClass.simpleName}: ${e.message?.take(120)}"
    }

    /** SHA-1 of the certificate this copy of the app is signed with, as the Spotify dashboard wants it. */
    fun fingerprint(context: Context): String = runCatching {
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val certs = if (Build.VERSION.SDK_INT >= 28)
            pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo?.apkContentsSigners
        else pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES).signatures
        MessageDigest.getInstance("SHA-1").digest(certs!!.first().toByteArray()).joinToString(":") { "%02X".format(Locale.US, it) }
    }.getOrDefault("unknown")

    // ---------- Local controls, used when Spotify's servers can't reach the phone ----------
    fun pause() { remote?.takeIf { it.isConnected }?.playerApi?.pause() }

    fun play(uri: String) { remote?.takeIf { it.isConnected }?.playerApi?.play(uri) }

    /** Spotify starts a playlist at its top song, also with shuffle on. The song after that is a random one. */
    fun playShuffled(playlist: String) {
        val p = remote?.takeIf { it.isConnected }?.playerApi ?: return
        p.play(playlist).setResultCallback { p.setShuffle(true).setResultCallback { p.skipNext() } }
    }

    // ---------- Fallback: hold on to Spotify's media service ----------
    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {}
        override fun onServiceDisconnected(name: ComponentName?) {}
    }

    private fun bind(app: Context) {
        if (bound || !held) return
        val intent = Intent("android.media.browse.MediaBrowserService").setPackage(SPOTIFY)
        val service = app.packageManager.queryIntentServices(intent, 0).firstOrNull()?.serviceInfo ?: return
        intent.component = ComponentName(service.packageName, service.name)
        bound = true       // even a refused bind has to be unbound
        runCatching { app.bindService(intent, conn, Context.BIND_AUTO_CREATE) }
    }

    private fun unbind(app: Context) {
        if (!bound) return
        bound = false
        runCatching { app.unbindService(conn) }
    }
}
