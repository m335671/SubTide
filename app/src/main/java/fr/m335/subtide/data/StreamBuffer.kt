package fr.m335.subtide.data

/**
 * Every timestamp the SUB/WAVE API publishes (e.g. [NowPlayingTrack.timestamp]) is stamped at the
 * live broadcast edge, but Icecast bursts [StreamInfo.bufferSeconds] of already-broadcast audio to a
 * client on connect, so a listener sits that far behind the live edge for the whole connection. Both
 * [fr.m335.subtide.ui.player.PlayerViewModel] (the app UI) and [fr.m335.subtide.playback.PlaybackService]
 * (Android Auto / the lock screen / the notification) shift server timestamps into listener-time with
 * this one formula so the two surfaces can't quietly drift apart.
 */
private const val MAX_BUFFER_SECONDS = 60.0

/**
 * A clamped lead time in ms, or null if [StreamInfo.bufferSeconds] is missing/non-finite — callers
 * should keep whatever lead they last had rather than snap back to live-edge on a single torn read.
 */
fun StreamInfo.leadMsOrNull(): Long? {
    val seconds = bufferSeconds ?: return null
    if (!seconds.isFinite()) return null
    return (seconds.coerceIn(0.0, MAX_BUFFER_SECONDS) * 1000).toLong()
}

/** Epoch ms the track started at the live edge: measured in the final mix when the server says so,
 * else the earlier moment the mixer picked it up. */
val NowPlayingTrack.startedAtMs: Long?
    get() = (outputTrackStartedAt ?: outputStartedAt)?.takeIf { it > 0 }?.toLong() ?: timestamp?.let { it * 1000 }

/** How long the track is on air, in ms — the total its progress runs to. */
val NowPlayingTrack.onAirMs: Long?
    get() = (onAirSec ?: duration)?.let { (it * 1000).toLong() }

/** Epoch ms at which a listener sitting exactly the stream's buffer [leadMs] behind hears the track
 * start. Compare it with [HeardClock.nowMs], not with the wall clock: this device may be further behind. */
fun NowPlayingTrack.audibleAtMs(leadMs: Long): Long? = startedAtMs?.let { it + leadMs }
