package fr.m335.subtide.data

/** Longest overlap taken for a crossfade: past it, the previous track was skipped before its end. */
private const val MAX_CROSSFADE_MS = 30_000L

/** Longest gap taken for a jingle or a spoken break. Past it the station was paused in between, and
 * the start stamps say nothing about the crossfade. */
private const val MAX_GAP_MS = 60_000L

/**
 * How long after a track's start the display should wait before switching to it.
 *
 * The server stamps a track at the very start of its fade-in, while the previous one is still at full
 * volume: switching there names a song nobody hears yet, for most of a 10 s crossfade. The API doesn't
 * publish the crossfade's length, but the previous track's end minus the new one's start is exactly
 * that, so it is worked out for each change of track.
 *
 * Only the switch waits: the new track's elapsed time still counts from its real start.
 */
class CrossfadeHold {
    private var previous: NowPlayingTrack? = null
    private var current: NowPlayingTrack? = null
    private var lastCrossfadeMs = 0L

    /** To call with the on-air track of every poll — its start stamp may still be refined after the first. */
    fun update(track: NowPlayingTrack?): Long {
        if (track?.title != current?.title || track?.artist != current?.artist) previous = current
        current = track
        crossfadeMs(previous, track)?.let { lastCrossfadeMs = it }
        // Three quarters in, the old track is down to a quarter of its level and the new one leads.
        return lastCrossfadeMs * 3 / 4
    }
}

/** Overlap between two consecutive tracks — 0 when something was played in between, null when their
 * stamps can't tell (first track seen, skip, station paused). */
internal fun crossfadeMs(previous: NowPlayingTrack?, next: NowPlayingTrack?): Long? {
    val previousStart = previous?.startedAtMs ?: return null
    val previousLength = previous.onAirMs ?: return null
    val overlap = previousStart + previousLength - (next?.startedAtMs ?: return null)
    return if (overlap in -MAX_GAP_MS..MAX_CROSSFADE_MS) overlap.coerceAtLeast(0L) else null
}
