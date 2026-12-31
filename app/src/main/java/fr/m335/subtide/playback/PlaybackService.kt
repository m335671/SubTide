package fr.m335.subtide.playback

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Metadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.metadata.icy.IcyInfo
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import fr.m335.subtide.MainActivity
import fr.m335.subtide.R
import fr.m335.subtide.data.AdminCredentials
import fr.m335.subtide.data.ApiClient
import fr.m335.subtide.data.CrossfadeHold
import fr.m335.subtide.data.HeardClock
import fr.m335.subtide.data.HistoryTrack
import fr.m335.subtide.data.ListenerAccess
import fr.m335.subtide.data.NowPlayingResponse
import fr.m335.subtide.data.NowPlayingTrack
import fr.m335.subtide.data.RequestSubmitBody
import fr.m335.subtide.data.ServerPreferences
import fr.m335.subtide.data.SubwaveApi
import fr.m335.subtide.data.audibleAtMs
import fr.m335.subtide.data.leadMsOrNull
import fr.m335.subtide.data.onAirMs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import retrofit2.HttpException
import java.io.IOException

private const val ROOT_ID = "root"
private const val LIVE_FOLDER_ID = "live-folder"
private const val LIVE_ID = "live"
private const val HISTORY_ID = "history"
private const val REQUESTS_ID = "requests"
private const val REQUEST_MEDIA_ID_PREFIX = "request:"
private const val SKIP_FOLDER_ID = "skip"
private const val SKIP_ACTION_ID = "skip-action"
private const val NOT_CONFIGURED_ID = "not-configured"
private const val MORE_LIKE_THIS_ID = "morelike"
private const val SKIP_CUSTOM_ACTION = "fr.m335.subtide.ACTION_SKIP"
private val SKIP_COMMAND = SessionCommand(SKIP_CUSTOM_ACTION, Bundle.EMPTY)

/** Diagnostic tag for the Android Auto Previous-button investigation — `adb logcat -s SubTidePb`
 * while a controller (Android Auto/DHU, the media notification, ...) connects or reconnects. */
private const val TAG = "SubTidePb"

/** Delay before re-preparing the stream after a playback error (see onPlayerError). */
private const val RECONNECT_DELAY_MS = 3_000L

/**
 * Fixed request shortcuts for Android Auto — one-tap alternatives to typing, which is disallowed
 * while driving. A real voice-driven request is also supported (see [BrowseTreeCallback.onAddMediaItems]),
 * for when a canned phrase doesn't cover it. "More like this" is deliberately first — see
 * [BrowseTreeCallback.onAddMediaItems] for how its text is built dynamically from the current track.
 */
private val REQUEST_PRESETS = listOf(
    RequestPreset(MORE_LIKE_THIS_ID, "More like this", "Play something more like this"),
    RequestPreset("calmer", "Something calmer", "Something calmer, please"),
    RequestPreset("energy", "More energy", "Play something with more energy"),
    RequestPreset("surprise", "Surprise me", "Surprise me with something different"),
    RequestPreset("other", "Something else", "Play something else"),
    RequestPreset("older", "Something older", "Play something older"),
    RequestPreset("newer", "Something newer", "Play something more recent"),
    RequestPreset("deepcut", "A deep cut", "Play a deep cut, something less obvious"),
    RequestPreset("genre", "Switch genre", "Switch it up, a different genre please"),
)

private data class RequestPreset(val id: String, val label: String, val text: String)

/** Same identity key as [fr.m335.subtide.ui.player.PlayerViewModel]'s own `trackKeyOf` — kept as a
 * separate private copy since the two hold implementations don't otherwise share code. */
private fun trackKeyOf(track: NowPlayingTrack?): String? = track?.let { "${it.title} ${it.artist}" }

/**
 * Owns the ExoPlayer instance and the system [MediaSession] (notification, lock screen) — the same
 * session Android Auto binds to via [onGetSession], per CLAUDE_CODE_PROMPT.md. Polls `/now-playing`
 * + `/state` itself so metadata and the browse tree keep updating even while the app UI isn't
 * visible. Root children are always browsable folders — Live, read-only History, Requests, and
 * (only once admin credentials are saved) Skip — since Android Auto renders each of the root's
 * browsable children as its own tab; a bare playable item there doesn't fit that model.
 */
class PlaybackService : MediaLibraryService() {
    private lateinit var player: ExoPlayer
    private lateinit var mediaSession: MediaLibrarySession
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var streamUrlSet = false

    @Volatile private var currentBaseUrl: String? = null
    @Volatile private var currentApi: SubwaveApi? = null
    @Volatile private var currentHistory: List<HistoryTrack> = emptyList()
    private lateinit var adminCredentials: AdminCredentials

    // Listener buffer depth in ms, and the on-air track's audible-start/duration derived from it —
    // see LiveTrackProgressPlayer for why the raw ExoPlayer can't supply these itself. Plain fields,
    // not part of any flow: read once per LiveTrackProgressPlayer call, written once per 5s poll.
    private var leadMs = 0L
    @Volatile private var trackAudibleAtMs: Long? = null
    @Volatile private var trackDurationMs: Long? = null

    // The track actually promoted to the notification/Android Auto/Live-folder metadata — held back
    // from the raw poll response by [leadMs], mirroring PlayerViewModel.poll()'s identical hold, so
    // title/cover switch at the same moment as trackAudibleAtMs/trackDurationMs above rather than the
    // instant the server reports a new track (which used to run title/cover ~[leadMs] ahead of the
    // elapsed clock — a station-side track ended early on screen while its audio was still playing).
    @Volatile private var displayedTrack: NowPlayingTrack? = null
    private var lastTrackKey: String? = null
    private var promotionJob: Job? = null
    private var reconnectJob: Job? = null
    private val streamLag = StreamLag()
    private val crossfadeHold = CrossfadeHold()

    @OptIn(UnstableApi::class) // setMediaNotificationProvider / DefaultMediaNotificationProvider
    override fun onCreate() {
        super.onCreate()
        adminCredentials = AdminCredentials(applicationContext)
        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(DefaultDataSource.Factory(this).setTransferListener(streamLag)),
            )
            // Without requesting audio focus, ExoPlayer never asks the system for it — harmless
            // on a phone speaker, but a real Android Auto head unit gates whether it actually
            // opens the car's media audio channel on the app holding focus. This is why audio
            // worked on the Desktop Head Unit (routed through the PC's own audio, no such gate)
            // but was silent in an actual car.
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus= */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            // Background / screen-off playback: the foreground service (started by Media3 as soon as
            // the player plays) keeps the process alive, but not the CPU or the Wi-Fi radio. Once the
            // screen turns off, the device sleeps and the Icecast connection starves within seconds.
            // WAKE_MODE_NETWORK holds a partial wake lock + Wi-Fi lock, only while playing — released
            // automatically on pause/stop, so it costs nothing when idle.
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        player.addListener(streamLag)
        HeardClock.extraLagMs = { streamLag.extraMs(player) }
        // Player.play() is just setPlayWhenReady(true) — it does NOT prepare() an idle player.
        // The stream is deliberately left un-prepared until playback is actually requested (see
        // updatePlayer), so this is what turns any "play" request — the app's power button, the
        // notification, lock screen, Android Auto, a Bluetooth headset — into a real prepare(),
        // regardless of which surface it came from.
        player.addListener(object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playWhenReady && player.playbackState == Player.STATE_IDLE) {
                    player.prepare()
                } else if (playWhenReady) {
                    streamLag.rejoinIfStale(player)
                }
                if (!playWhenReady) reconnectJob?.cancel()
            }

            // End of a call or a voice prompt: playWhenReady stayed true throughout.
            override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
                if (playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE && player.playWhenReady) {
                    streamLag.rejoinIfStale(player)
                }
            }

            // The stream carries each title in-band, at the exact point of the audio where the server
            // switched it: compared with the "promoted" line below, this shows on a device whether the
            // displayed track follows what is being heard (`adb logcat -s SubTidePb`).
            override fun onMetadata(metadata: Metadata) {
                for (i in 0 until metadata.length()) {
                    (metadata[i] as? IcyInfo)?.let { Log.d(TAG, "heard: ${it.title}") }
                }
            }

            // A network drop (Wi-Fi -> mobile handover, tunnel, server restart...) moves the player
            // to STATE_IDLE with playWhenReady still true. In the foreground the user would just tap
            // play again; with the screen off nobody will, so retry on our own while the user still
            // wants playback.
            override fun onPlayerError(error: PlaybackException) {
                Log.w(TAG, "onPlayerError: ${error.errorCodeName}", error)
                reconnectJob?.cancel()
                reconnectJob = serviceScope.launch {
                    delay(RECONNECT_DELAY_MS)
                    if (player.playWhenReady && player.playbackState == Player.STATE_IDLE) {
                        player.prepare()
                    }
                }
            }
        })
        // Media-style notification (status bar + shade + lock screen), posted by Media3 whenever the
        // player has an item and isn't idle — which is also what keeps this service in the foreground
        // while playing. Only the small icon is customised; title/artist/cover come from the session's
        // metadata, and the buttons from its available commands + mediaButtonPreferences.
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this).build().apply {
                setSmallIcon(R.drawable.ic_notification)
            },
        )
        val initialExtras = previousSlotReservationExtras()
        val initialPreferences = mediaButtonPreferences()
        Log.d(
            TAG,
            "onCreate: sessionExtras=$initialExtras " +
                "mediaButtonPreferences=${initialPreferences.map { it.displayName }} " +
                "adminMode=${adminCredentials.hasCredentials}",
        )
        mediaSession = MediaLibrarySession.Builder(this, LiveTrackProgressPlayer(player), BrowseTreeCallback())
            .setSessionActivity(sessionActivityPendingIntent())
            .setSessionExtras(initialExtras)
            .setMediaButtonPreferences(initialPreferences)
            .build()
        startPolling()
        serviceScope.launch {
            // The Skip tab's presence in the root, and the Skip button on the Now Playing screen,
            // both depend on this — if it changes while a car session is already open (e.g.
            // logging in from the phone mid-drive), push a refresh instead of waiting for the
            // browser to reopen the app.
            adminCredentials.hasCredentialsFlow.collect { hasCredentials ->
                val preferences = mediaButtonPreferences()
                Log.d(
                    TAG,
                    "hasCredentialsFlow: adminMode=$hasCredentials " +
                        "mediaButtonPreferences=${preferences.map { it.displayName }}",
                )
                mediaSession.notifyChildrenChanged(ROOT_ID, rootChildCount(), null)
                mediaSession.setMediaButtonPreferences(preferences)
            }
        }
    }

    /** Matches `onGetChildren(ROOT_ID)` — kept in sync here only for the `notifyChildrenChanged` hint. */
    private fun rootChildCount(): Int =
        if (currentBaseUrl == null) 1 else if (adminCredentials.hasCredentials) 4 else 3

    /**
     * A live radio stream has no previous track to rewind to. Android Auto/AAOS reserve the Previous
     * slot on the Now Playing screen for `ACTION_SKIP_TO_PREVIOUS` and, when an app doesn't support
     * it, fill that slot with a custom action or — with none available, as here — a permanently
     * disabled default icon instead of leaving it empty. `EXTRAS_KEY_SLOT_RESERVATION_SEEK_TO_PREV`
     * is the documented opt-out: it tells Android Auto/AAOS to leave the slot genuinely blank. Merely
     * omitting `COMMAND_SEEK_TO_PREVIOUS(_MEDIA_ITEM)` from the player's/session's available commands
     * is not enough — that only disables the button, since the platform media session bridge Android
     * Auto actually reads derives the button's presence from this extra, not from command
     * availability (verified against androidx/media issue #542; command-availability alone was tried
     * first here and confirmed NOT to hide the button).
     */
    @OptIn(UnstableApi::class)
    private fun previousSlotReservationExtras(): Bundle = Bundle().apply {
        putBoolean(MediaConstants.EXTRAS_KEY_SLOT_RESERVATION_SEEK_TO_PREV, true)
    }

    /**
     * Shown on the Now Playing screen (Android Auto, notification, lock screen) next to the
     * standard transport controls — admin-only, same gating as the Skip tab. Uses Media3's own
     * "next" icon rather than a custom one: Android Auto's playback template only reliably renders
     * its own curated icon set for these buttons, a custom bitmap risks being silently dropped.
     *
     * Fed through [MediaSession.Builder.setMediaButtonPreferences] rather than the older
     * `setCustomLayout` — with `setCustomLayout`, Android Auto rendered this Skip action ALONGSIDE
     * the standard (permanently disabled, since the stream is a single non-seekable item) Previous
     * and Next icons instead of the intended one replacing the other, so admin mode showed three
     * buttons. `setMediaButtonPreferences` is the newer, exhaustive descriptor Media3 recommends for
     * exactly this: paired with stripping the seek commands in [BrowseTreeCallback.onConnect], the
     * standard icons have nothing to render and this becomes the only forward-slot action.
     */
    private fun mediaButtonPreferences(): List<CommandButton> =
        if (adminCredentials.hasCredentials) {
            listOf(
                CommandButton.Builder(CommandButton.ICON_NEXT)
                    .setSessionCommand(SKIP_COMMAND)
                    .setDisplayName("Skip")
                    .setSlots(CommandButton.SLOT_FORWARD)
                    .build(),
            )
        } else {
            emptyList()
        }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession = mediaSession

    override fun onDestroy() {
        serviceScope.cancel()
        HeardClock.extraLagMs = { 0L }
        mediaSession.release()
        player.release()
        super.onDestroy()
    }

    private fun sessionActivityPendingIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java)
        return PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    private fun startPolling() {
        val serverPreferences = ServerPreferences(applicationContext)
        serviceScope.launch {
            serverPreferences.baseUrl.distinctUntilChanged().collectLatest { baseUrl ->
                currentBaseUrl = baseUrl
                mediaSession.notifyChildrenChanged(ROOT_ID, rootChildCount(), null)
                if (baseUrl == null) {
                    currentApi = null
                    return@collectLatest
                }
                val api = ApiClient.create(baseUrl)
                currentApi = api
                streamUrlSet = false
                while (isActive) {
                    try {
                        updatePlayer(baseUrl, api.nowPlaying())
                    } catch (e: IOException) {
                        // Network hiccup — keep last known state, retry on the next tick.
                    } catch (e: HttpException) {
                        // Server error — same as above.
                    }
                    try {
                        val history = api.state().history ?: emptyList()
                        if (history != currentHistory) {
                            currentHistory = history
                            // Without this, a browser that already fetched the Recent History
                            // folder (e.g. Android Auto, right after binding) never re-queries
                            // it — it only shows whatever was there at that first, possibly
                            // still-empty, poll tick.
                            mediaSession.notifyChildrenChanged(HISTORY_ID, history.size, null)
                        }
                    } catch (e: IOException) {
                        // Keep the last known history.
                    } catch (e: HttpException) {
                        // Keep the last known history.
                    }
                    delay(5000)
                }
            }
        }
    }

    private fun updatePlayer(baseUrl: String, response: NowPlayingResponse) {
        response.stream?.leadMsOrNull()?.let { leadMs = it }
        val track = response.nowPlaying
        val trackKey = trackKeyOf(track)
        val audibleAtMs = track?.audibleAtMs(leadMs)
        val switchAtMs = (audibleAtMs ?: 0L) + crossfadeHold.update(track)

        if (trackKey != lastTrackKey) {
            promotionJob?.cancel()
            val wait = switchAtMs - HeardClock.nowMs()
            // Promote immediately when the audio is already out (wait <= 0), when there's no track to
            // hold, or on the very first track this service instance has seen — mirrors
            // PlayerViewModel.poll()'s identical rule, so title/cover switch at the same moment as the
            // elapsed clock instead of running ~leadMs ahead of it.
            if (wait <= 0 || track == null || lastTrackKey == null) {
                lastTrackKey = trackKey
                promoteTrack(baseUrl, response, track, audibleAtMs)
            } else {
                promotionJob = serviceScope.launch {
                    // Re-read the clock while waiting: a pause or a stall pushes the moment back.
                    while (true) {
                        val left = switchAtMs - HeardClock.nowMs()
                        if (left <= 0) break
                        delay(left.coerceAtMost(500L))
                    }
                    lastTrackKey = trackKey
                    promoteTrack(baseUrl, response, track, audibleAtMs)
                }
            }
        } else {
            // Same track, better information — metadata enrichment (genre/bpm/cover) still lands.
            promoteTrack(baseUrl, response, track, audibleAtMs)
        }

        val mount = response.stream?.mount
        if (!streamUrlSet && mount != null) {
            val accessKey = ListenerAccess(applicationContext).accessKey
            val streamUrl = ApiClient.rootRelativeUrl(baseUrl, mount, accessKey)
            // Deliberately no prepare() here: that's what opens the actual HTTP connection to the
            // Icecast mount, which the server counts as a listener immediately — before the user
            // ever pressed play. Just registering the MediaItem lets the lock screen/Android Auto
            // show metadata without touching the stream — the play-request listener registered in
            // onCreate() prepares it for real the moment playback is actually requested.
            player.setMediaItem(MediaItem.Builder().setUri(streamUrl).setMediaMetadata(buildMetadata(baseUrl, response)).build())
            streamUrlSet = true
            // promoteTrack() no-ops its own notify above (player.currentMediaItem was still null when
            // it ran) — the Live folder's only child is null (unavailable) until this point, so a
            // browser that opened that tab before this resolves would otherwise never see it appear.
            mediaSession.notifyChildrenChanged(LIVE_FOLDER_ID, 1, null)
        }
    }

    /**
     * Applies [track] as [displayedTrack] and pushes fresh metadata to the player and the Live
     * folder — the one place that keeps title/cover/duration switching together with the elapsed
     * clock, whether called immediately or from [updatePlayer]'s delayed promotion.
     */
    private fun promoteTrack(baseUrl: String, response: NowPlayingResponse, track: NowPlayingTrack?, audibleAtMs: Long?) {
        if (track?.title != displayedTrack?.title) Log.d(TAG, "promoted: ${track?.title} (lead=$leadMs ms, extra lag=${HeardClock.extraLagMs()} ms)")
        displayedTrack = track
        trackAudibleAtMs = audibleAtMs
        trackDurationMs = track?.onAirMs
        val currentItem = player.currentMediaItem ?: return
        player.replaceMediaItem(player.currentMediaItemIndex, currentItem.buildUpon().setMediaMetadata(buildMetadata(baseUrl, response)).build())
        // The Live folder's browsable listing (onGetChildren(LIVE_FOLDER_ID) -> liveItem()) is a
        // separate query from the player's own Now Playing state — a browser only re-fetches it when
        // told to. Notifying every time a track is promoted (not just once) is what keeps a browser
        // already sitting on that folder (e.g. Android Auto) showing the current track instead of
        // whatever was playing when the folder was first opened.
        mediaSession.notifyChildrenChanged(LIVE_FOLDER_ID, 1, null)
    }

    private fun buildMetadata(baseUrl: String, response: NowPlayingResponse): MediaMetadata {
        val track = displayedTrack
        val artworkUri = track?.subsonicId?.let { Uri.parse(ApiClient.coverUrl(baseUrl, it)) }
        return MediaMetadata.Builder()
            .setTitle(track?.title ?: response.dj?.station ?: "Subwave")
            .setArtist(track?.artist)
            .setAlbumTitle(track?.album)
            .setArtworkUri(artworkUri)
            // Read by Media3's legacy bridging alongside LiveTrackProgressPlayer.getDuration() to fill
            // the Now Playing screen's total-time readout.
            .setDurationMs(trackDurationMs)
            .build()
    }

    /**
     * Wraps [player] for the [MediaSession] only, so Android Auto / the lock screen / the notification
     * can show an elapsed/duration readout and progress bar for the ON-AIR TRACK — something the raw
     * ExoPlayer has no concept of, since it just streams continuous Icecast audio with no track
     * boundaries of its own (duration [C.TIME_UNSET], not seekable). Position and duration are derived
     * the same way as the app's own UI ([fr.m335.subtide.ui.player.PlayerViewModel]): the server's
     * live-edge track start shifted into listener-time by the stream's advertised buffer delay, read
     * against [HeardClock] so that pauses and stalls hold it back too.
     * Every other call — play/pause/volume/skip/... — forwards straight through to the real player.
     */
    private inner class LiveTrackProgressPlayer(player: Player) : ForwardingPlayer(player) {
        // A bounded, non-live duration is what makes clients render a normal elapsed/total readout
        // instead of a LIVE badge with no progress bar — this is a deliberate fiction, not a claim
        // that the underlying stream is seekable.
        override fun isCurrentMediaItemLive(): Boolean = false
        override fun isCurrentMediaItemSeekable(): Boolean = false

        // Strip every seek command so the progress bar renders as a read-only readout: this player's
        // "position" is a fiction derived from server timestamps, not a real offset into the stream,
        // and forwarding a seek to it would just skip around the raw Icecast bytes instead.
        //
        // COMMAND_SEEK_TO_PREVIOUS/NEXT (as opposed to their _MEDIA_ITEM siblings) are stripped here
        // too: Android Auto's Now Playing screen reads THIS player's own reported commands for its
        // legacy platform-session bridge, not the connection-level allow-list in
        // BrowseTreeCallback.onConnect (which only binds modern MediaController callers). Confirmed via
        // `adb logcat`: Android Auto's own controller (com.google.android.projection.gearhead) connects
        // and receives exactly this stripped set (issue #542's "the legacy bridge reads the player, not
        // the connection" holds up in practice).
        //
        // COMMAND_GET_TIMELINE must NOT be stripped. Media3's MediaNotificationManager only posts the
        // media notification — and only then promotes this service to the foreground — when its
        // internal controller sees a non-empty timeline (shouldShowNotification() in Media3 1.11).
        // Without this command that controller always gets Timeline.EMPTY: no notification, the
        // service stays a plain background service, and the OS freezes/kills it seconds after the app
        // leaves the screen, cutting the audio. Stripping it never hid Android Auto's queue-driven
        // Previous/Next chrome anyway: the legacy platform-session bridge rebuilds its queue from the
        // raw Player.Listener#onTimelineChanged event, unaffected by getter overrides here. A fix at
        // that layer (rewriting the event via addListener()) was tried and reverted — it broke the
        // app's own MediaController binding entirely (see git log). The greyed Previous/Next chrome on
        // Android Auto is accepted as a platform limitation for now; see androidx/media issue #542.
        // getAvailableCommands() below is called very frequently by Media3's internal polling — logged
        // only when the result actually changes, so `adb logcat -s SubTidePb` stays readable.
        private var lastLoggedCommands: Player.Commands? = null

        override fun getAvailableCommands(): Player.Commands {
            val commands = player.availableCommands.buildUpon()
                .removeAll(
                    Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
                    Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_PREVIOUS,
                    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_NEXT,
                    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_MEDIA_ITEM,
                    Player.COMMAND_SEEK_BACK,
                    Player.COMMAND_SEEK_FORWARD,
                )
                .build()
            if (commands != lastLoggedCommands) {
                lastLoggedCommands = commands
                Log.d(TAG, "LiveTrackProgressPlayer.getAvailableCommands -> ${commands.size()}")
                for (i in 0 until commands.size()) {
                    Log.d(TAG, "LiveTrackProgressPlayer.getAvailableCommands : ${commands.get(i)}")
                }
            }
            return commands
        }

        override fun getDuration(): Long = trackDurationMs ?: C.TIME_UNSET
        override fun getContentDuration(): Long = duration

        override fun getCurrentPosition(): Long {
            val audibleAt = trackAudibleAtMs ?: return 0L
            val elapsed = (HeardClock.nowMs() - audibleAt).coerceAtLeast(0L)
            val duration = trackDurationMs
            // Mirrors PlayerScreen's runaway-reset: a stream left idle can carry a stale timestamp far
            // behind, which would otherwise show a position past the track's own duration.
            return if (duration != null && duration > 0 && elapsed > duration) 0L else elapsed
        }

        override fun getContentPosition(): Long = currentPosition
        override fun getBufferedPosition(): Long = currentPosition
        override fun getContentBufferedPosition(): Long = currentPosition
    }

    /** Shown as the only root child until a server URL is set (see `OnboardingScreen`) — otherwise
     *  Android Auto would just show a set of hollow, empty-looking folders with no explanation. */
    private fun notConfiguredItem(): MediaItem =
        MediaItem.Builder()
            .setMediaId(NOT_CONFIGURED_ID)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle("Radio not configured")
                    .setArtist("Open SUB/TIDE on your phone to set it up")
                    .setIsBrowsable(false)
                    .setIsPlayable(false)
                    .build(),
            )
            .build()

    private fun folderItem(id: String, title: String): MediaItem =
        MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                    .build(),
            )
            .build()

    /** The live stream, playable straight from the browse tree — same URI/session as the app UI. */
    private fun liveItem(): MediaItem? {
        val baseUrl = currentBaseUrl ?: return null
        val existing = player.currentMediaItem ?: return null
        val liveMetadata = existing.mediaMetadata.buildUpon()
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION)
            .build()
        return existing.buildUpon().setMediaId(LIVE_ID).setMediaMetadata(liveMetadata).build()
    }

    private fun presetItem(preset: RequestPreset): MediaItem =
        MediaItem.Builder()
            .setMediaId(REQUEST_MEDIA_ID_PREFIX + preset.id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(preset.label)
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                    .build(),
            )
            .build()

    private fun skipActionItem(): MediaItem =
        MediaItem.Builder()
            .setMediaId(SKIP_ACTION_ID)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle("Skip current track")
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                    .build(),
            )
            .build()

    /** Fire-and-forget — the car UI has no room to show pending/resolved status, unlike [RequestDrawer]. */
    private fun submitRequestText(text: String) {
        val api = currentApi ?: return
        serviceScope.launch {
            try {
                api.submitRequest(RequestSubmitBody(text = text))
            } catch (e: IOException) {
                // Best-effort — no UI to surface the failure to in the car.
            } catch (e: HttpException) {
                // Same as above.
            }
        }
    }

    /**
     * Admin-only, one tap, no confirmation dance — unlike [fr.m335.subtide.ui.components.SkipPage]'s
     * two-tap confirm, a browse-tree item isn't a great place for a stateful "tap again" affordance,
     * and the Skip tab only exists in the tree at all when credentials are already saved (see
     * [BrowseTreeCallback.onGetChildren]), so reaching it is already a deliberate action.
     */
    private fun performSkip() {
        val baseUrl = currentBaseUrl ?: return
        val authProvider = adminCredentials.authProvider(baseUrl) ?: return
        serviceScope.launch {
            try {
                ApiClient.createAdmin(baseUrl, authProvider).skip()
            } catch (e: IOException) {
                // Best-effort — no UI to surface the failure to in the car.
            } catch (e: HttpException) {
                // Same as above.
            }
        }
    }

    /** Read-only — a live radio stream has no seekable past, so history entries aren't playable. */
    private fun historyItem(track: HistoryTrack): MediaItem {
        val artworkUri = (currentBaseUrl to track.subsonicId).let { (baseUrl, id) ->
            if (baseUrl != null && id != null) Uri.parse(ApiClient.coverUrl(baseUrl, id)) else null
        }
        return MediaItem.Builder()
            .setMediaId("history:${track.subsonicId ?: track.title.orEmpty()}")
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(track.title ?: "—")
                    .setArtist(track.artist)
                    .setAlbumTitle(track.album)
                    .setArtworkUri(artworkUri)
                    .setIsBrowsable(false)
                    .setIsPlayable(false)
                    .build(),
            )
            .build()
    }

    private inner class BrowseTreeCallback : MediaLibrarySession.Callback {
        /**
         * Registers [SKIP_COMMAND] as an available session command, seeds the initial media button
         * preferences, and strips the standard seek-to-previous/seek-to-next player commands. A live
         * radio stream is a single, non-seekable item, so those commands were already unusable — but
         * leaving them in the ALLOWED set is what gave Android Auto's Now Playing screen a standard
         * (permanently disabled) icon to render for Previous and Next on top of [mediaButtonPreferences]'s
         * own Skip action, instead of nothing to fall back to.
         */
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
                .buildUpon()
                .add(SKIP_COMMAND)
                .build()
            val playerCommands = MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS
                .buildUpon()
                .removeAll(
                    Player.COMMAND_SEEK_TO_PREVIOUS,
                    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_NEXT,
                    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                )
                .build()
            val preferences = mediaButtonPreferences()
            // The one log line that actually tells us who's connecting and what we're handing them —
            // Android Auto/DHU, the OS's own "media notification controller" (which is what actually
            // configures the shared PLATFORM/legacy session bridge — see MediaSessionImpl's
            // updateLegacySessionConfigurationOnConnectOnHandler, gated on isMediaNotificationController,
            // not on this specific controller), Bluetooth AVRCP, etc. each connect separately and this
            // fires once per connection/reconnection.
            Log.d(
                TAG,
                "onConnect: package=${controller.packageName} uid=${controller.uid} " +
                    "trusted=${controller.isTrusted} playerCommands=$playerCommands " +
                    "mediaButtonPreferences=${preferences.map { it.displayName }}",
            )
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
                .setAvailableSessionCommands(sessionCommands)
                .setAvailablePlayerCommands(playerCommands)
                .setMediaButtonPreferences(preferences)
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            if (customCommand.customAction == SKIP_CUSTOM_ACTION) {
                performSkip()
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> =
            Futures.immediateFuture(LibraryResult.ofItem(folderItem(ROOT_ID, "SUB/WAVE"), params))

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val item = when (mediaId) {
                ROOT_ID -> folderItem(ROOT_ID, "SUB/WAVE")
                LIVE_FOLDER_ID -> folderItem(LIVE_FOLDER_ID, "Live")
                LIVE_ID -> liveItem()
                HISTORY_ID -> folderItem(HISTORY_ID, "History")
                REQUESTS_ID -> folderItem(REQUESTS_ID, "Requests")
                SKIP_FOLDER_ID -> folderItem(SKIP_FOLDER_ID, "Skip")
                SKIP_ACTION_ID -> skipActionItem()
                NOT_CONFIGURED_ID -> notConfiguredItem()
                else -> currentHistory.firstOrNull { "history:${it.subsonicId ?: it.title.orEmpty()}" == mediaId }
                    ?.let { historyItem(it) }
                    ?: REQUEST_PRESETS.firstOrNull { REQUEST_MEDIA_ID_PREFIX + it.id == mediaId }?.let { presetItem(it) }
            }
            return if (item != null) {
                Futures.immediateFuture(LibraryResult.ofItem(item, null))
            } else {
                Futures.immediateFuture(LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE))
            }
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val children = when (parentId) {
                // Every root child is browsable (a tab) — Android Auto only tabs browsable items,
                // so a bare playable item here (the old, unwrapped Live) got shoved into an
                // unlabeled fallback tab instead. Wrapping Live in its own folder like the others
                // keeps the root uniform. No server URL yet? Show one explanatory item instead of
                // a set of hollow, empty-looking folders.
                ROOT_ID -> if (currentBaseUrl == null) {
                    listOf(notConfiguredItem())
                } else {
                    listOfNotNull(
                        folderItem(LIVE_FOLDER_ID, "Live"),
                        folderItem(HISTORY_ID, "History"),
                        folderItem(REQUESTS_ID, "Requests"),
                        folderItem(SKIP_FOLDER_ID, "Skip").takeIf { adminCredentials.hasCredentials },
                    )
                }
                LIVE_FOLDER_ID -> listOfNotNull(liveItem())
                HISTORY_ID -> currentHistory.map { historyItem(it) }
                REQUESTS_ID -> REQUEST_PRESETS.map { presetItem(it) }
                SKIP_FOLDER_ID -> if (adminCredentials.hasCredentials) listOf(skipActionItem()) else emptyList()
                else -> emptyList()
            }
            return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(children), params))
        }

        /**
         * Resolves browse-tree taps into real playable items — per the Media3 migration guide,
         * this is where a legacy `playFromMediaId` (what Android Auto sends on a tap) gets filled
         * in with an actual URI. A request preset or the Skip action has none: tapping fires the
         * corresponding side effect and hands back whatever is already playing, so the live stream
         * just keeps going.
         *
         * This is also where a hands-free voice request lands: "Hey Google, ask SubTide to play
         * something calmer" (or the car's own voice-assistant button) reaches the session as a
         * `playFromSearch`, which Media3 translates into a placeholder [MediaItem] carrying the
         * spoken text in `requestMetadata.searchQuery` rather than a `mediaId`.
         */
        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>,
        ): ListenableFuture<List<MediaItem>> {
            val resolved = mediaItems.map { item ->
                val preset = REQUEST_PRESETS.firstOrNull { REQUEST_MEDIA_ID_PREFIX + it.id == item.mediaId }
                val searchQuery = item.requestMetadata.searchQuery?.trim()?.takeIf { it.isNotEmpty() }
                when {
                    preset != null -> {
                        val text = if (preset.id == MORE_LIKE_THIS_ID) {
                            player.currentMediaItem?.mediaMetadata?.artist?.let { "Play more like $it" } ?: preset.text
                        } else {
                            preset.text
                        }
                        submitRequestText(text)
                        player.currentMediaItem ?: item
                    }
                    searchQuery != null -> {
                        submitRequestText(searchQuery)
                        player.currentMediaItem ?: item
                    }
                    item.mediaId == SKIP_ACTION_ID -> {
                        performSkip()
                        player.currentMediaItem ?: item
                    }
                    item.mediaId == LIVE_ID -> liveItem() ?: item
                    else -> item
                }
            }
            return Futures.immediateFuture(resolved)
        }

        /**
         * The on-screen search icon, wired to submit whatever text comes back as a real request —
         * Android Auto disables its own keyboard while the car is in motion and falls back to
         * voice dictation through the same search bar, so this doesn't reopen the "typing while
         * driving" problem [onAddMediaItems]'s `searchQuery` path was already built to avoid.
         */
        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<Void>> {
            query.trim().takeIf { it.isNotEmpty() }?.let { submitRequestText(it) }
            session.notifySearchResultChanged(browser, query, 1, params)
            return Futures.immediateFuture(LibraryResult.ofVoid(params))
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val confirmation = MediaItem.Builder()
                .setMediaId("search-confirmation")
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle("Request sent: “$query”")
                        .setIsBrowsable(false)
                        .setIsPlayable(false)
                        .build(),
                )
                .build()
            return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.of(confirmation), params))
        }

        /**
         * Called when a controller (Android Auto's own "resume" affordance, the lock screen, an
         * Assistant "play" request) asks to start playback without picking a browse item first —
         * without this, opening the app in the car just shows the empty-looking folder list
         * instead of the live stream's Now Playing screen.
         */
        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            isForPlayback: Boolean,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val current = player.currentMediaItem
            val items = if (current != null) ImmutableList.of(current) else ImmutableList.of()
            return Futures.immediateFuture(MediaSession.MediaItemsWithStartPosition(items, 0, C.TIME_UNSET))
        }
    }
}
