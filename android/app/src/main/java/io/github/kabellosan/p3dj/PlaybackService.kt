package io.github.kabellosan.p3dj

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.launch

/**
 * Plays the radio in the background (screen locked, car, lock screen) and turns the
 * "next track" button everywhere (notification, headphones, car, Android Auto) into Skip, and
 * "previous track" into a flip between the radio and your Spotify.
 */
class PlaybackService : MediaLibraryService() {
    private var session: MediaLibrarySession? = null
    private var pausedAt = 0L
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** No signal (a tunnel, a garage)? Keep trying for as long as it takes instead of stopping. */
    @OptIn(UnstableApi::class)
    private val keepTrying = object : DefaultLoadErrorHandlingPolicy() {
        override fun getMinimumLoadableRetryCount(dataType: Int) = Int.MAX_VALUE
        override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long =
            if (info.exception is HttpDataSource.InvalidResponseCodeException && info.errorCount > 3) C.TIME_UNSET
            else super.getRetryDelayMsFor(info)
    }

    /** DR keeps half an hour of a live channel, so a new connection would carry on where the old one stopped. */
    private fun toLive(exo: ExoPlayer) { if (Channels.byId(exo.currentMediaItem?.mediaId) != null) exo.seekToDefaultPosition() }

    private fun reconnect(exo: ExoPlayer, afterMs: Long = 2000) {
        main.removeCallbacksAndMessages(null)
        main.postDelayed({
            if (exo.playWhenReady && (Forfra.active || Shows.active || Dj.state.value.mode != Dj.Mode.OFF)) {
                exo.stop()          // Forfra keeps its place in the show
                toLive(exo)
                exo.prepare()
            }
        }, afterMs)
    }

    private val askAgain = Handler(Looper.getMainLooper())
    private var startedAt = 0L
    private var refusals = 0
    private var askingAgain = false

    /**
     * Android 15 refuses sound to an app that isn't on the screen until its playback service counts as running,
     * and that can be a moment after play was pressed in the car. The player then pauses itself, so press play again.
     */
    private fun askForSoundAgain(exo: ExoPlayer) {
        refusals++
        if (refusals == 1) Dj.log("Android wasn't ready to give the sound, trying again.")
        askAgain.removeCallbacksAndMessages(null)
        askAgain.postDelayed({
            if (exo.playbackState == Player.STATE_IDLE) return@postDelayed          // stopped meanwhile
            askingAgain = true
            exo.playWhenReady = true
            askingAgain = false
        }, 300L * refusals)
    }

    companion object {
        private fun folder(id: String, title: String, type: Int = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED, image: String? = null) = MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder().setTitle(title).setIsPlayable(false).setIsBrowsable(true).setMediaType(type)
                    .setArtworkUri(image?.let(Uri::parse)).build()
            ).build()

        private val root = folder("root", "Radio DJ")
        /** The tabs on the car's screen. Android Auto shows four at most, and only folders. */
        private val tabs = listOf(
            folder("radio", "Radio", MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS),
            folder("foryou", "For you", MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS),
            folder("moods", "Moods"),
            folder("shows", "Shows", MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS),
        )
        /** P4 and P5 in the Radio tab, with their regions inside. */
        private val regional = Channels.REGIONAL.map { folder("regions:$it", it.uppercase(), MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS) }
        private val radio: List<MediaItem> = Channels.all.map { it.family }.distinct().map { f ->
            regional.firstOrNull { it.mediaId == "regions:$f" } ?: Channels.inFamily(f).first().item()
        }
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
            override fun onEvents(player: Player, events: Player.Events) = Titles.follow(player)
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                Shows.onItem(mediaItem?.mediaId)
                Channels.byId(mediaItem?.mediaId)?.let(Dj::tunedTo)
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) = Dj.onPlaying(isPlaying)
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                val now = SystemClock.elapsedRealtime()
                pausedAt = if (playWhenReady) 0 else now
                if (playWhenReady) {
                    startedAt = now
                    if (!askingAgain) refusals = 0
                } else if (reason != Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS) {
                    askAgain.removeCallbacksAndMessages(null)
                } else if (now - startedAt < 1500 && refusals < 5) {
                    askForSoundAgain(exo)
                } else Dj.log("Paused: Android gave the sound to something else.")
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_IDLE && !exo.playWhenReady && !Forfra.active) Dj.onStopped()
                if (state == Player.STATE_READY) main.removeCallbacksAndMessages(null)
                // Still waiting for sound after 12 s: the connection is dead, open a new one.
                if (state == Player.STATE_BUFFERING && exo.playWhenReady) reconnect(exo, 12_000)
                // DR closed the live stream: connect again.
                if (state == Player.STATE_ENDED && Shows.active) Shows.ended()
                else if (state == Player.STATE_ENDED && exo.playWhenReady && !Forfra.active) reconnect(exo)
            }
            override fun onPlayerError(error: PlaybackException) {
                val http = generateSequence(error.cause) { it.cause }.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()
                if (Shows.active && http != null && http.responseCode in 400..499) { Shows.refused(http.responseCode); return }
                Dj.log("Stream trouble (${error.errorCodeName}), trying again.")
                // A piece of the recording is missing on DR's side: step over it.
                if (Forfra.active && error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS) exo.seekTo(exo.currentPosition + 7000)
                reconnect(exo)
            }
        })
        Dj.attach(this, exo)
        Forfra.attach(this, exo)
        Shows.attach(this, exo)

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
                        if (Shows.active) Shows.next() else if (Forfra.active) Forfra.next() else Dj.skip()
                    Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM ->
                        if (Shows.active) Shows.seek(-30) else if (Forfra.active) Forfra.flip() else Dj.flip()
                    else -> return super.handleSeek(mediaItemIndex, positionMs, seekCommand)
                }
                return Futures.immediateVoidFuture()
            }

            override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
                if (!playWhenReady) {
                    askAgain.removeCallbacksAndMessages(null)
                    exo.playWhenReady = false
                    Forfra.pausedByYou()
                    Dj.pausedByYou()
                    return Futures.immediateVoidFuture()
                }
                // Pressing play while your music is on means "back to the hosts".
                if (Forfra.state.value.mode == Forfra.Mode.SPOTIFY) Forfra.backToShow()
                else if (Dj.state.value.mode == Dj.Mode.SPOTIFY) Dj.back("You went back to ${Channels.current.name}.")
                else {
                    val live = !Forfra.active && !Shows.active
                    if (live && Channels.byId(exo.currentMediaItem?.mediaId) == null) exo.setMediaItem(Channels.current.item())
                    val stale = live && pausedAt > 0 && SystemClock.elapsedRealtime() - pausedAt > 5000
                    exo.playWhenReady = true
                    if (stale) { exo.stop(); toLive(exo) }         // so you hear what's on air now
                    exo.prepare()
                }
                return Futures.immediateVoidFuture()
            }

            override fun handleStop(): ListenableFuture<*> {
                askAgain.removeCallbacksAndMessages(null)
                exo.playWhenReady = false
                Forfra.stop()
                Shows.stop()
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
        askAgain.removeCallbacksAndMessages(null)
        Titles.stop()
        Forfra.stop()
        Dj.onStopped()
        Shows.detach()
        Dj.detach()
        scope.cancel()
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
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future {
            if (parentId != "root" && parentId != "radio" && !parentId.startsWith("regions:")) Shows.load()
            val all = children(parentId)
            val from = (page.toLong() * pageSize).coerceIn(0L, all.size.toLong()).toInt()
            val to = (from.toLong() + pageSize).coerceAtMost(all.size.toLong()).toInt()
            LibraryResult.ofItemList(ImmutableList.copyOf(all.subList(from, to)), params)
        }

        private fun children(id: String): List<MediaItem> = when {
            id == "root" -> tabs
            id == "radio" -> radio
            id.startsWith("regions:") -> Channels.inFamily(id.drop(8)).map { it.item() }
            id == "foryou" -> Shows.suggestions().map { listed(it.episode) }
            id == "moods" -> Mood.entries.map { folder("mood:${it.name}", it.label, MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS) }
            id == "shows" -> Catalogue.shows.filter { Shows.episodes(it).isNotEmpty() }.sortedBy { it.title.lowercase() }.map {
                folder("feed:${it.slug}", it.title, MediaMetadata.MEDIA_TYPE_PODCAST, Shows.episodes(it).first().image)
            }
            id.startsWith("mood:") -> Mood.entries.firstOrNull { it.name == id.drop(5) }?.let { m -> Shows.forMood(m).map { listed(it.episode) } }.orEmpty()
            id.startsWith("feed:") -> Catalogue.bySlug[id.drop(5)]?.let { s -> Shows.episodes(s).take(30).map(Shows::item) }.orEmpty()
            else -> emptyList()
        }

        /** In mixed lists the show's name matters most, and drivers only see the first words. */
        private fun listed(e: Episode): MediaItem = Shows.item(e).let {
            it.buildUpon().setMediaMetadata(it.mediaMetadata.buildUpon().setTitle(Shows.showOf(e).title).setArtist(e.title).setSubtitle(e.title).build()).build()
        }

        override fun onGetItem(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, mediaId: String
        ): ListenableFuture<LibraryResult<MediaItem>> = scope.future {
            if (mediaId.startsWith(Shows.PREFIX)) Shows.load()
            val item = Shows.byId(mediaId)?.let(Shows::item) ?: if (mediaId == "root") root else (tabs + regional).firstOrNull { it.mediaId == mediaId } ?: (Channels.byId(mediaId) ?: Channels.current).item()
            LibraryResult.ofItem(item, null)
        }

        // The car's voice search, where the car still passes it on to apps.
        override fun onSearch(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, params: LibraryParams?
        ): ListenableFuture<LibraryResult<Void>> {
            scope.launch { Shows.load(); session.notifySearchResultChanged(browser, query, Shows.find(query).size, params) }
            return Futures.immediateFuture(LibraryResult.ofVoid())
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, page: Int, pageSize: Int, params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future {
            Shows.load()
            LibraryResult.ofItemList(ImmutableList.copyOf(Shows.find(query).map { listed(it.episode) }.drop(page * pageSize).take(pageSize)), params)
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>
        ): ListenableFuture<MutableList<MediaItem>> = scope.future { mutableListOf(resolve(mediaItems).first) }

        /** One thing plays at a time: a show from where you left it, what you asked for, or the radio. */
        override fun onSetMediaItems(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>,
            startIndex: Int, startPositionMs: Long
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = scope.future {
            val (item, at) = resolve(mediaItems)
            MediaSession.MediaItemsWithStartPosition(listOf(item), 0, at)
        }

        private suspend fun resolve(items: List<MediaItem>): Pair<MediaItem, Long> {
            val asked = items.firstOrNull()
            val query = asked?.requestMetadata?.searchQuery
            Channels.byId(asked?.mediaId)?.let { return it.item() to C.TIME_UNSET }
            var channel = Channels.current
            val e = when {
                asked?.mediaId?.startsWith(Shows.PREFIX) == true -> { Shows.load(); Shows.byId(asked.mediaId) }
                !query.isNullOrBlank() -> Shows.ask(query).let { r -> r.radio?.let { channel = it }; r.play }
                else -> null
            } ?: return channel.item() to C.TIME_UNSET
            Shows.takeOver()
            return Shows.item(e) to Shows.startMs(e)
        }
    }
}
