package fr.m335.subtide.data

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrackTimingTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun track(fields: String) = json.decodeFromString<NowPlayingTrack>("{$fields}")

    @Test
    fun measuredStartWinsOverTheEarlierMixerStamp() {
        // A jingle sat between the mixer picking the track up and its first note.
        val track = track(""""timestamp":1000,"outputStartedAt":1030000,"outputTrackStartedAt":1012500""")
        assertEquals(1_012_500L, track.startedAtMs)
        assertEquals(1_034_500L, track.audibleAtMs(leadMs = 22_000L))
    }

    @Test
    fun olderServersFallBackToTheTimestamp() {
        assertEquals(1_000_000L, track(""""timestamp":1000""").startedAtMs)
        assertNull(track(""""title":"x"""").startedAtMs)
    }

    @Test
    fun trimmedTracksHaveFractionalDurations() {
        assertEquals(213_480L, track(""""duration":213.48""").onAirMs)
        assertEquals(220_000L, track(""""duration":213,"onAirSec":220.0""").onAirMs)
    }
}
