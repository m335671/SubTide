package fr.m335.subtide.data

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DjSpeechTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun starts(vararg turns: String) =
        json.decodeFromString<SessionResponse>("""{"messages":[${turns.joinToString()}]}""").messages!!.speechStartsMs()

    @Test
    fun measuredAirTimeWinsOverTheBookingTime() {
        assertEquals(
            listOf(100_000L),
            starts("""{"t":"1970-01-01T00:01:43Z","role":"segment","meta":{"airedAt":"1970-01-01T00:01:40.000Z","durationMs":4000}}"""),
        )
    }

    @Test
    fun olderServersFallBackToTheBookingTime() {
        assertEquals(listOf(103_000L), starts("""{"t":"1970-01-01T00:01:43Z","role":"segment"}"""))
    }

    @Test
    fun onlyLinesTheListenerHearsCount() {
        val t = """"t":"1970-01-01T00:01:43Z""""
        assertEquals(
            emptyList<Long>(),
            starts(
                """{$t,"role":"dj"}""",
                """{$t,"role":"track"}""",
                """{$t,"role":"segment","kind":"jingle"}""",
                """{$t,"role":"segment","meta":{"carried":true}}""",
                """{"role":"segment"}""",
            ),
        )
    }

    @Test
    fun aLineIsHeldUntilItsAudioArrives() {
        val starts = listOf(50_000L, 100_000L)
        assertNull(starts.justHeard(leadMs = 22_000L, nowMs = 121_999L))
        assertEquals(100_000L, starts.justHeard(leadMs = 22_000L, nowMs = 122_000L))
    }

    @Test
    fun anOldLineIsNotReplayed() {
        assertNull(listOf(100_000L).justHeard(leadMs = 22_000L, nowMs = 140_000L))
    }

    private val spoken = BoothMessage(role = "segment", text = "new", meta = BoothMeta(airedAt = "1970-01-01T00:01:40Z"))

    @Test
    fun aSpokenLineShowsOnlyOnceHeard() {
        val turns = listOf(BoothMessage(t = "1970-01-01T00:00:10Z", role = "segment", text = "old"), spoken)
        assertEquals("old", turns.heardTurns(leadMs = 22_000L, nowMs = 121_999L).latestDjLine(null))
        assertEquals("new", turns.heardTurns(leadMs = 22_000L, nowMs = 122_000L).latestDjLine(null))
        assertNull(listOf(spoken).heardTurns(leadMs = 22_000L, nowMs = 121_999L).latestDjLine(null))
    }

    @Test
    fun silentReasoningAndSkewedClocksAreNotHeld() {
        val pick = BoothMessage(t = "1970-01-01T00:01:40Z", role = "dj", text = "pick")
        assertEquals("pick", listOf(pick).heardTurns(leadMs = 22_000L, nowMs = 100_000L).latestDjLine(null))
        assertEquals("new", listOf(spoken).heardTurns(leadMs = 22_000L, nowMs = 0L).latestDjLine(null))
    }

    @Test
    fun onlyTurnsWithTheirOwnAudioAreHeld() {
        val t = "1970-01-01T00:01:40Z"
        val track = BoothMessage(t = t, role = "track", text = "track")
        val skip = BoothMessage(t = t, role = "event", text = "skip", meta = BoothMeta(airedAt = t))
        val turns = listOf(track, spoken, skip)
        assertEquals(listOf(track), turns.heardTurns(leadMs = 22_000L, nowMs = 110_000L))
        assertEquals(turns, turns.heardTurns(leadMs = 22_000L, nowMs = 122_000L))
    }

    @Test
    fun aPickShowsOnlyOnceItsTrackIsOnScreen() {
        val messages = json.decodeFromString<SessionResponse>(
            """{"messages":[
                {"role":"dj","kind":"pick","text":"why A","meta":{"trackId":"a","say":null}},
                {"role":"segment","kind":"link","text":"here is A","meta":{"airedAt":"1970-01-01T00:01:40Z"}},
                {"role":"dj","kind":"pick","text":"why B","meta":{"trackId":"b"}}]}""",
        ).messages!!
        assertNull(messages.heardTurns(leadMs = 22_000L, nowMs = 110_000L).latestDjLine("z"))
        assertEquals("why A", messages.heardTurns(leadMs = 22_000L, nowMs = 110_000L).latestDjLine("a"))
        assertEquals("here is A", messages.heardTurns(leadMs = 22_000L, nowMs = 122_000L).latestDjLine("a"))
        assertEquals("why B", messages.heardTurns(leadMs = 22_000L, nowMs = 300_000L).latestDjLine("b"))
    }

    @Test
    fun repliesWithoutATrackShowAtOnceButNotThePreviousShowsLines() {
        val reply = BoothMessage(role = "dj", kind = "request", text = "reply")
        val carried = BoothMessage(role = "segment", text = "carried", meta = BoothMeta(carried = true))
        assertEquals("reply", listOf(reply, carried).latestDjLine("a"))
    }
}
