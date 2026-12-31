package fr.m335.subtide.playback

import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener

/** Past this much extra lag, resuming rejoins the live stream instead of playing on from the buffer. */
internal const val REJOIN_LAG_MS = 10_000L

/**
 * Extra lag of a connection opened [connectedForMs] ago that has played [positionMs] of audio since:
 * whatever time went by without audio coming out. An [interrupted] playback (paused, or silenced by a
 * call) will rejoin the live stream once past [REJOIN_LAG_MS], so it no longer lags.
 */
internal fun extraLagMs(connectedForMs: Long, positionMs: Long, interrupted: Boolean): Long {
    val lag = (connectedForMs - positionMs).coerceAtLeast(0L)
    return if (interrupted && lag > REJOIN_LAG_MS) 0L else lag
}

/**
 * Measures how far the audio heard on this device has fallen behind a fresh connection — see
 * [fr.m335.subtide.data.HeardClock]. Icecast streams have no timeline of their own, but ExoPlayer
 * restarts its position from 0 on every connection, so "time since connecting" minus "position" is
 * exactly the time spent not playing. Register it both as the stream's [TransferListener] and as a
 * [Player.Listener].
 */
@OptIn(UnstableApi::class)
internal class StreamLag : TransferListener, Player.Listener {
    // elapsedRealtime of the current connection, null while there is none. Written by the loading thread.
    @Volatile private var connectedAt: Long? = null

    fun extraMs(player: Player): Long {
        if (player.playbackState == Player.STATE_IDLE || player.playbackState == Player.STATE_ENDED) return 0L
        val interrupted = !player.playWhenReady ||
            player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE
        return measure(player, interrupted)
    }

    /**
     * To call when playback resumes. After a long interruption the buffer holds stale audio, and the
     * server has usually dropped this listener, so playing on would run behind and then stop. Seeking
     * a live stream makes ExoPlayer reconnect without going through STATE_IDLE, which would take the
     * media notification (and the foreground service) down.
     */
    fun rejoinIfStale(player: Player) {
        if (player.playbackState == Player.STATE_IDLE) return
        if (player.playbackState == Player.STATE_ENDED || measure(player, interrupted = false) > REJOIN_LAG_MS) {
            player.seekTo(0L)
        }
    }

    private fun measure(player: Player, interrupted: Boolean): Long {
        val since = connectedAt ?: return 0L
        return extraLagMs(SystemClock.elapsedRealtime() - since, player.currentPosition, interrupted)
    }

    override fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int,
    ) {
        // INTERNAL is ExoPlayer reporting the position reset of a connection it already reopened by itself.
        if (reason != Player.DISCONTINUITY_REASON_INTERNAL) connectedAt = null
    }

    override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
        connectedAt = null
    }

    override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
        connectedAt = SystemClock.elapsedRealtime()
    }

    override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) = Unit

    override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
}
