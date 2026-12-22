package io.github.kabellosan.p3dj

import android.app.PendingIntent
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Metadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.metadata.icy.IcyInfo
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/**
 * Plays P3 in the background (screen locked, car, lock screen) and turns the
 * "next track" button everywhere (notification, headphones, car, Android Auto) into Skip, and
 * "previous track" into a flip between the radio and your Spotify.
 */
class PlaybackService : MediaLibraryService() {
    private var session: MediaLibrarySession? = null
    private var pausedAt = 0L
    private val main = Handler(Looper.getMainLooper())

    /** No signal (a tunnel, a garage)? Keep trying for as long as it takes instead of stopping. */
    @OptIn(UnstableApi::class)
    private val keepTrying = object : DefaultLoadErrorHandlingPolicy() {
        override fun getMinimumLoadableRetryCount(dataType: Int) = Int.MAX_VALUE
        override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long =
            if (info.exception is HttpDataSource.InvalidResponseCodeException && info.errorCount > 3) C.TIME_UNSET
            else super.getRetryDelayMsFor(info)
    }

    private fun reconnect(exo: ExoPlayer, afterMs: Long = 2000) {
        main.removeCallbacksAndMessages(null)
        main.postDelayed({
            if (exo.playWhenReady && (Forfra.active || Dj.state.value.mode != Dj.Mode.OFF)) {
                exo.stop()          // Forfra keeps its place in the show
                exo.prepare()
            }
        }, afterMs)
    }

    companion object {
        const val STREAM = "https://live-icy.dr.dk/A/A05H.mp3"

        fun p3Item(): MediaItem = MediaItem.Builder()
            .setMediaId("p3")
            .setUri(STREAM)
            .setMediaMetadata(
                MediaMetadata.Builder().setTitle("P3 live").setArtist("Radio DJ")
                    .setIsPlayable(true).setIsBrowsable(false)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION).build()
            ).build()

        private val root: MediaItem = MediaItem.Builder()
            .setMediaId("root")
            .setMediaMetadata(
                MediaMetadata.Builder().setTitle("Radio DJ").setIsPlayable(false).setIsBrowsable(true)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS).build()
            ).build()
    }

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        val exo = ExoPlayer.Builder(this, HostsEar.renderers(this))
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setMediaSourceFactory(DefaultMediaSourceFactory(this).setLoadErrorHandlingPolicy(keepTrying))
            .build()
        exo.addListener(object : Player.Listener {
            override fun onMetadata(metadata: Metadata) {
                for (i in 0 until metadata.length()) {
                    val e = metadata.get(i)
                    if (e is IcyInfo) Dj.onTitle(e.title)
                }
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) = Dj.onPlaying(isPlaying)
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                pausedAt = if (playWhenReady) 0 else SystemClock.elapsedRealtime()
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_IDLE && !exo.playWhenReady && !Forfra.active) Dj.onStopped()
                if (state == Player.STATE_READY) main.removeCallbacksAndMessages(null)
                // Still waiting for sound after 12 s: the connection is dead, open a new one.
                if (state == Player.STATE_BUFFERING && exo.playWhenReady) reconnect(exo, 12_000)
                // DR closed the live stream: connect again.
                if (state == Player.STATE_ENDED && exo.playWhenReady && !Forfra.active) reconnect(exo)
            }
            override fun onPlayerError(error: PlaybackException) {
                Dj.log("Stream trouble (${error.errorCodeName}), trying again.")
                // A piece of the recording is missing on DR's side: step over it.
                if (Forfra.active && error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS) exo.seekTo(exo.currentPosition + 7000)
                reconnect(exo)
            }
        })
        Dj.attach(this, exo)
        Forfra.attach(this, exo)

        // What the buttons do, everywhere: notification, lock screen, headphones, car.
        val buttons = object : ForwardingSimpleBasePlayer(exo) {
            override fun getState(): State = super.getState().let { st ->
                st.buildUpon().setAvailableCommands(
                    st.availableCommands.buildUpon().addAll(
                        Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                        Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM).build()
                ).build()
            }

            override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
                when (seekCommand) {
                    Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM ->
                        if (Forfra.active) Forfra.next() else Dj.skip()
                    Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM ->
                        if (Forfra.active) Forfra.flip() else Dj.flip()
                    else -> return super.handleSeek(mediaItemIndex, positionMs, seekCommand)
                }
                return Futures.immediateVoidFuture()
            }

            override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
                if (!playWhenReady) {
                    exo.playWhenReady = false
                    Forfra.pausedByYou()
                    Dj.pausedByYou()
                    return Futures.immediateVoidFuture()
                }
                // Pressing play while your music is on means "back to the hosts".
                if (Forfra.state.value.mode == Forfra.Mode.SPOTIFY) Forfra.backToShow()
                else if (Dj.state.value.mode == Dj.Mode.SPOTIFY) Dj.back("You went back to P3.")
                else {
                    val live = !Forfra.active
                    if (live && exo.currentMediaItem?.mediaId != "p3") exo.setMediaItem(p3Item())
                    val stale = live && pausedAt > 0 && SystemClock.elapsedRealtime() - pausedAt > 5000
                    exo.playWhenReady = true
                    if (stale) exo.stop()         // reconnect, so you hear what's on air now
                    exo.prepare()
                }
                return Futures.immediateVoidFuture()
            }

            override fun handleStop(): ListenableFuture<*> {
                exo.playWhenReady = false
                Forfra.stop()
                exo.stop()
                Dj.onStopped()
                return Futures.immediateVoidFuture()
            }
        }

        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        session = MediaLibrarySession.Builder(this, buttons, LibraryCallback())
            .setSessionActivity(open)
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        Forfra.stop()
        Dj.onStopped()
        Dj.detach()
        session?.run { player.release(); release() }
        session = null
        super.onDestroy()
    }

    private inner class LibraryCallback : MediaLibrarySession.Callback {
        override fun onGetLibraryRoot(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> = Futures.immediateFuture(LibraryResult.ofItem(root, params))

        override fun onGetChildren(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String,
            page: Int, pageSize: Int, params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> =
            Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.of(p3Item()), params))

        override fun onGetItem(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, mediaId: String
        ): ListenableFuture<LibraryResult<MediaItem>> =
            Futures.immediateFuture(LibraryResult.ofItem(if (mediaId == "root") root else p3Item(), null))

        override fun onAddMediaItems(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>
        ): ListenableFuture<MutableList<MediaItem>> =
            Futures.immediateFuture(mediaItems.map { p3Item() }.toMutableList())
    }
}
