package fr.m335.subtide.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CrossfadeHoldTest {
    private fun track(title: String, startSec: Long, durationSec: Double) =
        NowPlayingTrack(title = title, artist = "x", timestamp = startSec, duration = durationSec)

    @Test
    fun crossfadeIsTheOverlapOfTheTwoTracks() {
        // As measured on a real station: 306 s long, the next one starts 296 s in.
        assertEquals(10_000L, crossfadeMs(track("a", 1000, 306.0), track("b", 1296, 343.0)))
    }

    @Test
    fun aJingleInBetweenMeansNoCrossfade() {
        assertEquals(0L, crossfadeMs(track("a", 1000, 306.0), track("b", 1312, 343.0)))
    }

    @Test
    fun skipsAndStationPausesTellNothing() {
        assertNull(crossfadeMs(track("a", 1000, 306.0), track("b", 1100, 343.0)))
        assertNull(crossfadeMs(track("a", 1000, 306.0), track("b", 1800, 343.0)))
        assertNull(crossfadeMs(null, track("b", 1800, 343.0)))
    }

    @Test
    fun theSwitchWaitsForMostOfTheFadeAndRemembersItAcrossASkip() {
        val hold = CrossfadeHold()
        assertEquals(0L, hold.update(track("a", 1000, 306.0)))
        assertEquals(7_500L, hold.update(track("b", 1296, 343.0)))
        assertEquals(7_500L, hold.update(track("b", 1296, 343.0)))
        assertEquals(7_500L, hold.update(track("c", 1350, 200.0)))
    }
}
