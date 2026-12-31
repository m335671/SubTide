package fr.m335.subtide.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** Length of the code shown in the station's web admin (Connect → Access): six digits. */
const val PAIR_CODE_LENGTH = 6

/** The server refuses a device name longer than this. */
private const val DEVICE_NAME_MAX = 60

/** `POST /pair` — trades the one-time code for this device's own token. [name] is what the web admin lists. */
@Serializable
data class PairBody(
    val code: String,
    val name: String,
)

/** The token is only ever sent in this one answer. */
@Serializable
data class PairResponse(
    val token: String? = null,
    val name: String? = null,
    val scopes: List<String>? = null,
) {
    /** `/dj/skip` — the only admin action SubTide has — needs `air`; `admin` covers every scope. */
    val canSkip: Boolean get() = scopes.orEmpty().any { it == "air" || it == "admin" }
}

@Serializable
private data class PairError(
    val code: String? = null,
    val triesLeft: Int? = null,
)

private val errorJson = Json { ignoreUnknownKeys = true }

fun pairDeviceName(model: String): String = "SubTide · $model".take(DEVICE_NAME_MAX).trim()

/**
 * Tells the refusals of `POST /pair` apart by the `code` in their body rather than by status alone:
 * a 404 means "no code is open" on a server that knows pairing, but "no such route" on an older one.
 */
fun pairErrorMessage(status: Int, body: String?): String {
    val error = try {
        body?.let { errorJson.decodeFromString<PairError>(it) }
    } catch (e: SerializationException) {
        null // Not JSON — e.g. a reverse proxy's or an older server's HTML error page.
    }
    return when (error?.code) {
        "wrong-code" -> "Wrong code" + error.triesLeft?.let { " — tries left: $it" }.orEmpty()
        "no-code" -> "No code is active — make a new one in the web admin"
        "code-burned" -> "Too many wrong codes — make a new one in the web admin"
        "pair-limited" -> "Too many tries — wait a minute"
        else -> if (status == 404) "This server doesn't support access codes" else "Server error ($status)"
    }
}
