package fr.m335.subtide.data

/**
 * Wall clock, held back by however much this device's playback lags behind a listener who just
 * connected. The server's advertised buffer ([StreamInfo.bufferSeconds]) only describes the moment
 * of connection: every pause, audio-focus loss or stall since then leaves the audio that much
 * further behind, for as long as the connection lasts.
 *
 * [fr.m335.subtide.playback.PlaybackService] supplies the lag, and both it and the app UI (same
 * process) read the time from here so their track clocks agree. Main thread only.
 */
object HeardClock {
    var extraLagMs: () -> Long = { 0L }

    fun nowMs(): Long = System.currentTimeMillis() - extraLagMs()
}
