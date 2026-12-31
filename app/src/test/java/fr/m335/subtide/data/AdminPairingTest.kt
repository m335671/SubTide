package fr.m335.subtide.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException

/** Answers and refusals copied from the server's `controller/src/routes/access.ts`. */
class AdminPairingTest {
    @Test
    fun pairSendsTheCodeAndReadsTheToken() {
        val (result, request) = withServer(
            "200 OK",
            """{"token":"swt_id_secret","id":"id","name":"Phone","scopes":["read","air"],"createdAt":"x","lastUsedAt":null}""",
        ) { ApiClient.create(it).pair(PairBody("012345", "Phone")) }

        assertEquals("swt_id_secret", result.getOrThrow().token)
        assertTrue(result.getOrThrow().canSkip)
        assertTrue(request.startsWith("POST /api/pair "))
        assertTrue(request.endsWith("""{"code":"012345","name":"Phone"}"""))
    }

    @Test
    fun refusedPairIsReportedWithTheTriesLeft() {
        val (result, _) = withServer(
            "401 Unauthorized",
            """{"error":"that code is not the one the station shows","code":"wrong-code","triesLeft":4}""",
        ) { ApiClient.create(it).pair(PairBody("012345", "Phone")) }

        val error = result.exceptionOrNull() as HttpException
        assertEquals("Wrong code — tries left: 4", pairErrorMessage(error.code(), error.response()?.errorBody()?.string()))
    }

    @Test
    fun tokenIsSentAsBearerToSkipAndUnpair() {
        val token = TokenAuthProvider("swt_id_secret")
        val (_, skip) = withServer("200 OK", """{"ok":true}""") { ApiClient.createAdmin(it, token).skip() }
        val (_, unpair) = withServer("200 OK", """{"ok":true}""") { ApiClient.createAdmin(it, token).unpair() }

        assertTrue(skip.startsWith("POST /api/dj/skip "))
        assertTrue(skip.contains("Authorization: Bearer swt_id_secret\r\n"))
        assertTrue(unpair.startsWith("DELETE /api/tokens/me "))
        assertTrue(unpair.contains("Authorization: Bearer swt_id_secret\r\n"))
    }

    @Test
    fun unknownRouteIsNotMistakenForAMissingCode() {
        assertEquals(
            "No code is active — make a new one in the web admin",
            pairErrorMessage(404, """{"error":"no pairing code is open","code":"no-code"}"""),
        )
        assertEquals("This server doesn't support access codes", pairErrorMessage(404, "<html>Not found</html>"))
        assertEquals("Server error (502)", pairErrorMessage(502, null))
    }

    @Test
    fun onlyAirOrAdminScopesAllowSkipping() {
        assertTrue(PairResponse(scopes = listOf("admin")).canSkip)
        assertFalse(PairResponse(scopes = listOf("read", "shows")).canSkip)
        assertFalse(PairResponse().canSkip)
    }

    @Test
    fun deviceNameFitsTheServerLimit() {
        assertEquals("SubTide · Pixel 8", pairDeviceName("Pixel 8"))
        assertEquals(60, pairDeviceName("x".repeat(100)).length)
    }
}
