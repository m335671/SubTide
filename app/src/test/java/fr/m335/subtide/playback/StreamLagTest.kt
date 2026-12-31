package fr.m335.subtide.playback

import org.junit.Assert.assertEquals
import org.junit.Test

class StreamLagTest {
    @Test
    fun timeSpentNotPlayingIsLag() {
        assertEquals(700L, extraLagMs(connectedForMs = 60_700L, positionMs = 60_000L, interrupted = false))
        assertEquals(45_000L, extraLagMs(connectedForMs = 105_000L, positionMs = 60_000L, interrupted = false))
    }

    @Test
    fun aShortInterruptionResumesWhereItStopped() {
        assertEquals(8_000L, extraLagMs(connectedForMs = 68_000L, positionMs = 60_000L, interrupted = true))
    }

    @Test
    fun aLongInterruptionWillRejoinTheLiveStream() {
        assertEquals(0L, extraLagMs(connectedForMs = 100_000L, positionMs = 60_000L, interrupted = true))
    }

    @Test
    fun aPositionFromThePreviousConnectionIsNotNegativeLag() {
        assertEquals(0L, extraLagMs(connectedForMs = 10L, positionMs = 300_000L, interrupted = false))
    }
}
