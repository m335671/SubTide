package fr.m335.subtide.ui.player

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import fr.m335.subtide.data.CrossfadeHold
import fr.m335.subtide.data.HeardClock
import fr.m335.subtide.data.LikeStatusResponse
import fr.m335.subtide.data.NowPlayingCache
import fr.m335.subtide.data.NowPlayingResponse
import fr.m335.subtide.data.NowPlayingTrack
import fr.m335.subtide.data.SessionResponse
import fr.m335.subtide.data.StateResponse
import fr.m335.subtide.data.StreamInfo
import fr.m335.subtide.data.SubwaveApi
import fr.m335.subtide.data.audibleAtMs
import fr.m335.subtide.data.leadMsOrNull
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import retrofit2.HttpException
import java.io.IOException
import kotlin.math.abs

sealed interface PlayerUiState {
    data object Loading : PlayerUiState
    data class Ready(
        val nowPlaying: NowPlayingResponse,
        val state: StateResponse,
        val session: SessionResponse,
        /** Wall-clock round-trip of the `/now-playing` call — a real network latency reading, not a stream buffer position. Null while showing a cached snapshot with no live call to time. */
        val latencyMs: Int?,
        /** True while these values are the last snapshot persisted by [NowPlayingCache], shown while the app re-establishes its own connection rather than fetched from a poll of this session. */
        val isFromCache: Boolean = false,
        /** Null if the station has likes disabled, or the `/like` call hasn't succeeded yet — not cached across launches, unlike the rest of [Ready]. */
        val likeStatus: LikeStatusResponse? = null,
        /**
         * The track actually audible to this listener right now. Held back from
         * `nowPlaying.nowPlaying` until the stream's buffer delay ([StreamInfo.bufferSeconds]) has
         * elapsed, so the title/cover switch when the audio does, not when the server does — matching
         * the official Subwave app's `useStationFeed` track-promotion behaviour. Metadata that isn't
         * track identity (dj, listeners, streamOnline, ...) still updates every poll via [nowPlaying].
         */
        val displayedTrack: NowPlayingTrack? = null,
        /** Epoch ms when [displayedTrack] became audible to this listener — already includes the
         * stream's buffer delay, so an elapsed display only needs `HeardClock.nowMs() - trackAudibleAtMs`. Null
         * before any track has been resolved. */
        val trackAudibleAtMs: Long? = null,
    ) : PlayerUiState
    data class Error(val message: String) : PlayerUiState
}

private const val POLL_INTERVAL_MS = 5000L

private fun trackKeyOf(track: NowPlayingTrack?): String? =
    track?.let { "${it.title} ${it.artist}" }

/**
 * Polls `/now-playing` + `/state` + `/session` every 5s, per CLAUDE_CODE_PROMPT.md's step 2.
 *
 * Track identity and its elapsed clock are held back from the raw poll by [StreamInfo.bufferSeconds]
 * — Icecast bursts that many seconds of already-broadcast audio to a client on connect, so a listener
 * sits that far behind the live edge for the whole connection, and every timestamp this API publishes
 * (including [fr.m335.subtide.data.NowPlayingTrack.timestamp]) is stamped at that live edge. Without
 * this, the title and the elapsed clock switch to the new track ~20s before the audio actually does.
 * Ported from the official Subwave app's `useStationFeed`/`useElapsed` (issue #1114 upstream).
 */
class PlayerViewModel(private val api: SubwaveApi, private val cache: NowPlayingCache) : ViewModel() {
    private val cachedSnapshot = cache.load()
    private val _uiState = MutableStateFlow(initialUiState())
    val uiState: StateFlow<PlayerUiState> = _uiState.asStateFlow()

    // Listener buffer depth in ms, applied to every track-start timestamp. A plain field, not part of
    // uiState, so a torn/missing read on one poll degrades to the last known depth rather than
    // snapping back to live-edge — 0 (live-edge) only until the very first payload arrives.
    var leadMs = 0L
        private set
    private var lastTrackKey: String? = trackKeyOf(cachedSnapshot?.nowPlaying?.nowPlaying)

    // Holds a track whose metadata has arrived but whose audio hasn't reached this listener yet, per
    // the current poll's own estimate of when that is — re-armed every poll while a switch is
    // pending so the wait keeps converging on the freshest server stamp instead of drifting.
    private var promotionJob: Job? = null
    private val crossfadeHold = CrossfadeHold()

    /** Cover id the screen last played its glitch for — kept here so that a rotation doesn't replay it. */
    var glitchedCoverId: String? = null

    /** Same, for the DJ line (its live-edge start, see [fr.m335.subtide.data.speechStartsMs]). */
    var glitchedSpeechMs = 0L

    private fun initialUiState(): PlayerUiState {
        val cached = cachedSnapshot ?: return PlayerUiState.Loading
        val track = cached.nowPlaying.nowPlaying
        return PlayerUiState.Ready(
            nowPlaying = cached.nowPlaying,
            state = cached.state,
            session = cached.session,
            latencyMs = null,
            isFromCache = true,
            displayedTrack = track,
            // The cached snapshot predates this session's own buffer reading — show it at the live
            // edge (no lead) rather than guess; the first live poll below corrects it.
            trackAudibleAtMs = track?.audibleAtMs(leadMs = 0L),
        )
    }

    init {
        viewModelScope.launch {
            while (isActive) {
                poll()
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    private suspend fun poll() {
        try {
            val start = System.currentTimeMillis()
            val nowPlaying = api.nowPlaying()
            val latencyMs = (System.currentTimeMillis() - start).toInt()
            val state = api.state()
            val session = api.session()
            // Best-effort: an older/likes-disabled server 404s or errors here without failing the
            // whole poll, since every other field on this screen still has something to show.
            val likeStatus = runCatching { api.likeStatus() }.getOrNull()
            cache.save(nowPlaying, state, session)

            nowPlaying.stream?.leadMsOrNull()?.let { leadMs = it }

            val track = nowPlaying.nowPlaying
            val trackKey = trackKeyOf(track)
            // Shift into listener-time: track.timestamp is the live edge, and the audio reaches this
            // listener leadMs later.
            val audibleAtMs = track?.audibleAtMs(leadMs)
            val switchAtMs = (audibleAtMs ?: 0L) + crossfadeHold.update(track)
            val previous = _uiState.value as? PlayerUiState.Ready

            if (trackKey != lastTrackKey) {
                promotionJob?.cancel()
                val wait = switchAtMs - HeardClock.nowMs()
                // Promote immediately when the audio is already out (wait <= 0), when there's no track
                // to hold, or on the very first track this session has seen — a cold load has no
                // earlier track worth keeping on screen.
                if (wait <= 0 || track == null || lastTrackKey == null) {
                    lastTrackKey = trackKey
                    _uiState.value = PlayerUiState.Ready(
                        nowPlaying, state, session, latencyMs,
                        likeStatus = likeStatus, displayedTrack = track, trackAudibleAtMs = audibleAtMs,
                    )
                } else {
                    _uiState.value = PlayerUiState.Ready(
                        nowPlaying, state, session, latencyMs, likeStatus = likeStatus,
                        displayedTrack = previous?.displayedTrack, trackAudibleAtMs = previous?.trackAudibleAtMs,
                    )
                    promotionJob = viewModelScope.launch {
                        // Re-read the clock while waiting: a pause or a stall pushes the moment back.
                        while (true) {
                            val left = switchAtMs - HeardClock.nowMs()
                            if (left <= 0) break
                            delay(left.coerceAtMost(500L))
                        }
                        lastTrackKey = trackKey
                        val latest = _uiState.value as? PlayerUiState.Ready ?: return@launch
                        _uiState.value = latest.copy(displayedTrack = track, trackAudibleAtMs = audibleAtMs)
                    }
                }
            } else {
                // Same track, better information — converge on the server stamp (repairing any
                // mid-track reset) without jittering the elapsed clock over drift under 2.5s.
                val nextAudibleAt = if (audibleAtMs != null &&
                    (previous?.trackAudibleAtMs == null || abs(audibleAtMs - previous.trackAudibleAtMs) > 2500)
                ) {
                    audibleAtMs
                } else {
                    previous?.trackAudibleAtMs
                }
                _uiState.value = PlayerUiState.Ready(
                    nowPlaying, state, session, latencyMs, likeStatus = likeStatus,
                    // Metadata enrichment (genres, bpm, cover) lands on later polls for a track already
                    // on air — keep taking it, same track or not.
                    displayedTrack = track, trackAudibleAtMs = nextAudibleAt,
                )
            }
        } catch (e: IOException) {
            onPollFailed("Impossible de contacter le serveur")
        } catch (e: HttpException) {
            onPollFailed("Erreur serveur (${e.code()})")
        }
    }

    /** Keeps the last known-good (fresh or cached) values on screen through a failed poll instead of
     * blanking them out — only surfaces [PlayerUiState.Error] when there's nothing to show yet. */
    private fun onPollFailed(message: String) {
        if (_uiState.value !is PlayerUiState.Ready) {
            _uiState.value = PlayerUiState.Error(message)
        }
    }

    /** Likes the currently airing track and applies the server's authoritative liked/count back onto
     * [uiState] immediately, rather than waiting for the next poll. */
    fun submitLike() {
        val ready = _uiState.value as? PlayerUiState.Ready ?: return
        if (ready.likeStatus?.liked == true) return
        viewModelScope.launch {
            val result = runCatching { api.submitLike() }.getOrNull() ?: return@launch
            val current = _uiState.value as? PlayerUiState.Ready ?: return@launch
            _uiState.value = current.copy(
                likeStatus = LikeStatusResponse(
                    enabled = true,
                    songId = result.songId,
                    liked = result.liked,
                    count = result.count,
                ),
            )
        }
    }
}
