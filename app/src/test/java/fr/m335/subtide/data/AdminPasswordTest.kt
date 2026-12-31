package fr.m335.subtide.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException

class AdminPasswordTest {
    private val password = BasicAuthProvider("admin", "secret")

    @Test
    fun wrongPasswordIsRefusedWhenVerified() {
        val (result, _) = withServer("401 Unauthorized", """{"error":"admin auth required"}""") {
            ApiClient.createAdmin(it, password).verifyAdminCredentials()
        }

        assertEquals(401, (result.exceptionOrNull() as HttpException).code())
    }

    @Test
    fun rightPasswordIsAccepted() {
        val (result, request) = withServer("200 OK", """{"listeners":3}""") {
            ApiClient.createAdmin(it, password).verifyAdminCredentials()
        }

        assertTrue(result.isSuccess)
        assertTrue(request.startsWith("GET /api/stats "))
        assertTrue(request.contains("Authorization: Basic "))
    }
}
