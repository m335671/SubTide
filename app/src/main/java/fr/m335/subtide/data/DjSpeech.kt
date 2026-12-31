package fr.m335.subtide.data

import java.time.Instant

/** A line that started longer ago than this is old news (app just opened, or back from the
 * background), not the DJ speaking now. Leaves room for the 5s poll on a short-buffer station. */
private const val SPEECH_FRESH_MS = 10_000L

/** A line due further ahead than this means the clocks disagree: show it rather than hide it. */
private const val MAX_HOLD_MS = 120_000L

/**
 * Epoch ms, at the live edge, at which each spoken DJ line went on air. Only `segment` turns are
 * heard: `dj` turns are silent reasoning, jingles aren't the DJ, and `carried` turns are the previous
 * show's. Servers too old to measure `airedAt` book the line as it airs, so `t` stands in for it.
 */
fun List<BoothMessage>.speechStartsMs(): List<Long> =
    filter { it.role == "segment" && it.kind != "system" && it.kind != "jingle" && it.meta?.carried != true }
        .mapNotNull { it.airStartMs }

/**
 * The most recent of these live-edge [speechStartsMs] that a listener [leadMs] behind has just begun
 * to hear at [nowMs] (a [HeardClock] time), or null when none is recent.
 */
fun List<Long>.justHeard(leadMs: Long, nowMs: Long): Long? =
    filter { nowMs - (it + leadMs) in 0..SPEECH_FRESH_MS }.maxOrNull()

/**
 * The turns a listener [leadMs] behind may see at [nowMs] (a [HeardClock] time): anything spoken
 * stays out until its words are heard. Turns with no audio of their own are never held.
 */
fun List<BoothMessage>.heardTurns(leadMs: Long, nowMs: Long): List<BoothMessage> = filter { turn ->
    val start = turn.airStartMs
    start == null || start + leadMs - nowMs !in 1..MAX_HOLD_MS
}

/**
 * The text of the DJ's latest line, spoken or silent reasoning, that fits the track on screen
 * ([currentTrackId]). The DJ explains a pick while the previous track still plays, often right after
 * speaking: until the pick is on air it is skipped, so it neither gives the next track away nor hides
 * the spoken line. The previous show's `carried` turns are skipped too.
 */
fun List<BoothMessage>.latestDjLine(currentTrackId: String?): String? = lastOrNull {
    val isAboutAnotherTrack = it.role == "dj" && !it.meta?.trackId.isNullOrEmpty() && it.meta?.trackId != currentTrackId
    it.kind != "system" && (it.role == "segment" || it.role == "dj") && !it.text.isNullOrBlank() &&
        it.meta?.carried != true && !isAboutAnotherTrack
}?.text

/** Epoch ms, at the live edge, at which the turn's audio began; null when it has none. */
internal fun BoothMessage.parseAirStartMs(): Long? =
    epochMsOrNull(meta?.airedAt) ?: if (role == "segment") epochMsOrNull(t) else null

private fun epochMsOrNull(iso: String?): Long? =
    iso?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
