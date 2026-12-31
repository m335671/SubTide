package fr.m335.subtide.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Path

/**
 * Verified against a real SUB/WAVE deployment on 2026-08-19 — these are the actual field
 * names, not guesses. `/now-playing` wraps the track under `nowPlaying`, the on-air DJ is a nested
 * `dj` object (not a flat `djOnAir` string), listener count is `{current, peak}`, and the key field
 * is `musicalKey`, not `key`. Every field stays nullable and unknown keys are ignored, so a future
 * server that differs slightly still degrades to a missing value instead of crashing.
 */
@Serializable
data class NowPlayingTrack(
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    @SerialName("subsonic_id") val subsonicId: String? = null,
    val genre: String? = null,
    val bpm: Double? = null,
    val musicalKey: String? = null,
    val moods: List<String>? = null,
    val year: Int? = null,
    /** Track length in seconds — fractional once the server trims silence off either end. */
    val duration: Double? = null,
    /** Time the track is on air when that differs from its own [duration] (newer servers only). */
    val onAirSec: Double? = null,
    /**
     * Unix seconds at which the mixer picked the track up. That is ahead of its first audible note:
     * the outgoing track's fade, and a jingle if one is played in between, still come first. Only a
     * fallback for the two measured stamps below — see [startedAtMs].
     */
    val timestamp: Long? = null,
    /** Epoch ms at which the track actually entered the final mix (newer servers only). */
    val outputTrackStartedAt: Double? = null,
    /** Same, for the file now on air: moves mid-track when the server hands over between stems. */
    val outputStartedAt: Double? = null,
)

@Serializable
data class NowPlayingDj(
    val name: String? = null,
    val tagline: String? = null,
    val avatar: String? = null,
    val station: String? = null,
)

@Serializable
data class NowPlayingListeners(
    val current: Int? = null,
    val peak: Int? = null,
)

@Serializable
data class StreamInfo(
    val mount: String? = null,
    val format: String? = null,
    val bitrate: Int? = null,
    val opusEnabled: Boolean? = null,
    val flacEnabled: Boolean? = null,
    val aacEnabled: Boolean? = null,
    /**
     * Seconds of already-broadcast audio Icecast bursts to a client on connect — every listener sits
     * this far behind the live edge for the whole connection (server default 22s, absent on an older
     * deployment). Every timestamp this API publishes, [NowPlayingTrack.timestamp] included, is
     * stamped at the live edge, so a listener-facing display must add this before treating that
     * timestamp as "when the audio the listener hears actually started".
     */
    val bufferSeconds: Double? = null,
)

@Serializable
data class NowPlayingResponse(
    val nowPlaying: NowPlayingTrack? = null,
    val dj: NowPlayingDj? = null,
    val listeners: NowPlayingListeners? = null,
    val streamOnline: Boolean? = null,
    val stream: StreamInfo? = null,
)

@Serializable
data class HistoryTrack(
    @SerialName("subsonic_id") val subsonicId: String? = null,
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    /** ISO-8601 instants (e.g. `2026-08-18T21:22:43.589Z`). */
    val startedAt: String? = null,
    val endedAt: String? = null,
)

@Serializable
data class StateTheme(
    val active: String? = null,
)

@Serializable
data class StationInfo(
    val id: String? = null,
    val name: String? = null,
)

@Serializable
data class StateResponse(
    val current: HistoryTrack? = null,
    val upcoming: List<HistoryTrack>? = null,
    /** Most-recent-first, per the real deployment's ordering. */
    val history: List<HistoryTrack>? = null,
    val theme: StateTheme? = null,
    val station: StationInfo? = null,
    /** IANA zone (e.g. `Europe/Paris`) — timestamps display in this zone, not the device's. */
    val timezone: String? = null,
    /**
     * True while the server's idle-pause gate has silenced the programme because nobody is
     * listening (zero listeners for its configured window). The Icecast mounts stay up — a
     * connected player just hears silence — so this is independent from [NowPlayingResponse.streamOnline].
     */
    val streamIdle: Boolean? = null,
)

/**
 * A turn in the Booth transcript. `role` seen in practice: `segment` (an actually-aired spoken
 * line — carries `meta.airedAt`), `dj` (internal reasoning about a track pick, never spoken aloud),
 * `track` (a play announcement), `event` (station-internal narration). `kind == "system"` turns
 * must never be shown, per CLAUDE_CODE_PROMPT.md. `t` is an ISO-8601 instant, not epoch millis.
 */
@Serializable
data class BoothMessage(
    val t: String? = null,
    val role: String? = null,
    val kind: String? = null,
    val text: String? = null,
    val meta: BoothMeta? = null,
) {
    /** Kept once parsed: the screen checks it several times a second. */
    internal val airStartMs: Long? by lazy(LazyThreadSafetyMode.NONE) { parseAirStartMs() }
}

@Serializable
data class BoothMeta(
    /** ISO-8601 live-edge instant the words of a `segment` began (newer servers only). */
    val airedAt: String? = null,
    /** True on the previous show's last turns, briefly repeated after a show change. */
    val carried: Boolean? = null,
    /** On a `dj` turn, the track it is about: for a pick, the one to play next. */
    val trackId: String? = null,
)

@Serializable
data class SessionResponse(
    /** Oldest-first — reverse for most-recent-first display. */
    val messages: List<BoothMessage>? = null,
)

/**
 * The 7 themable tokens as raw CSS strings (hex, `rgb()`, `oklch()`, or `color-mix()`) — see
 * [fr.m335.subtide.data.parseCssColor] for what's actually parsed, and `ThemeMapper.kt` for how a
 * [ThemeDto] becomes a [fr.m335.subtide.ui.theme.SubwaveThemeOption].
 */
@Serializable
data class ThemeTokensDto(
    @SerialName("--bg") val bg: String? = null,
    @SerialName("--ink") val ink: String? = null,
    @SerialName("--muted") val muted: String? = null,
    @SerialName("--accent") val accent: String? = null,
    @SerialName("--overlay") val overlay: String? = null,
    @SerialName("--soft-border") val softBorder: String? = null,
    @SerialName("--field") val field: String? = null,
)

@Serializable
data class ThemeDto(
    val id: String? = null,
    val name: String? = null,
    val description: String? = null,
    val mode: String? = null,
    val tokens: ThemeTokensDto? = null,
)

@Serializable
data class ThemesResponse(
    val active: String? = null,
    val themes: List<ThemeDto>? = null,
)

@Serializable
data class RequestSubmitBody(
    val text: String,
    val name: String? = null,
)

@Serializable
data class RequestSubmitResponse(
    val success: Boolean? = null,
    val requestId: String? = null,
    val status: String? = null,
)

/** `status` settles into `resolved`/`rejected`/`failed`; a 404 means "unknown", per CLAUDE_CODE_PROMPT.md. */
@Serializable
data class RequestStatusResponse(
    val status: String? = null,
    val track: HistoryTrack? = null,
    val queuePosition: Int? = null,
)

/** `GET /like` — liked-state and total like count for whichever track is currently airing; no id
 * needed, the server resolves it from its own on-air state. `enabled` is false if the station has
 * likes turned off. */
@Serializable
data class LikeStatusResponse(
    val enabled: Boolean? = null,
    val songId: String? = null,
    val liked: Boolean? = null,
    val count: Int? = null,
)

/** `POST /like` — likes the currently airing track (no body needed for that case). */
@Serializable
data class LikeSubmitResponse(
    val ok: Boolean? = null,
    val songId: String? = null,
    val liked: Boolean? = null,
    val alreadyLiked: Boolean? = null,
    val count: Int? = null,
)

interface SubwaveApi {
    @GET("health")
    suspend fun health(): Response<Unit>

    @GET("now-playing")
    suspend fun nowPlaying(): NowPlayingResponse

    @GET("state")
    suspend fun state(): StateResponse

    @GET("session")
    suspend fun session(): SessionResponse

    @GET("themes")
    suspend fun themes(): ThemesResponse

    @POST("request")
    suspend fun submitRequest(@Body body: RequestSubmitBody): RequestSubmitResponse

    @GET("request/{id}")
    suspend fun requestStatus(@Path("id") id: String): RequestStatusResponse

    @GET("like")
    suspend fun likeStatus(): LikeStatusResponse

    @POST("like")
    suspend fun submitLike(): LikeSubmitResponse

    /** Admin-only — requires [AdminAuthProvider], see [ApiClient.createAdmin]. */
    @POST("dj/skip")
    suspend fun skip(): SkipResponse

    /**
     * Admin-only, side-effect-free — used only to verify a username/password pair before saving
     * them (see [fr.m335.subtide.ui.admin.AdminViewModel.saveCredentials]); the stats payload
     * itself is out of scope v1, so the body is never parsed, just the 200-vs-401 status.
     * Returns `Unit`, not `Response<Unit>`: only then does Retrofit throw on a 401.
     */
    @GET("stats")
    suspend fun verifyAdminCredentials()

    /** No credentials needed — the code itself is the proof, see [pairErrorMessage] for the refusals. */
    @POST("pair")
    suspend fun pair(@Body body: PairBody): PairResponse

    /** The token carried by the request revokes itself, so the device leaves the web admin's list. */
    @DELETE("tokens/me")
    suspend fun unpair(): Response<Unit>
}

@Serializable
data class SkipResponse(
    val ok: Boolean? = null,
)
