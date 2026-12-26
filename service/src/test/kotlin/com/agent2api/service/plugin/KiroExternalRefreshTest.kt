package com.agent2api.service.plugin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class KiroExternalRefreshTest {

    private fun secret(vararg pairs: Pair<String, String>): JsonObject =
        Json.parseToJsonElement(
            "{" + pairs.joinToString(",") { (k, v) -> "\"$k\":\"$v\"" } + "}",
        ) as JsonObject

    @Test
    fun endpointMustBeHttpsOn443WithDottedHost() {
        assertNotNull(KiroExternalRefresh.endpointOf(secret("tokenURL" to "https://oidc.us-east-1.amazonaws.com/token")))
        assertNull(KiroExternalRefresh.endpointOf(secret("tokenURL" to "http://oidc.us-east-1.amazonaws.com/token")))
        assertNull(KiroExternalRefresh.endpointOf(secret("tokenURL" to "https://oidc.us-east-1.amazonaws.com:8443/token")))
        assertNull(KiroExternalRefresh.endpointOf(secret("tokenURL" to "https://127.0.0.1/token")))
        assertNull(KiroExternalRefresh.endpointOf(secret("tokenURL" to "https://localhost/token")))
        assertNull(KiroExternalRefresh.endpointOf(secret("tokenURL" to "https://oidc.amazonaws.com/token?x=1")))
        assertNull(KiroExternalRefresh.endpointOf(secret("tokenURL" to "https://user@oidc.amazonaws.com/token")))
        assertNull(KiroExternalRefresh.endpointOf(secret("tokenURL" to "")))
    }

    @Test
    fun stampIsStableAndSensitiveToRefresh() {
        val a = KiroExternalRefresh.stampOf("https://oidc.us-east-1.amazonaws.com/token", "r1")
        assertEquals(a, KiroExternalRefresh.stampOf("https://oidc.us-east-1.amazonaws.com/token", "r1"))
        assertEquals(64, a.length)
        assert(a != KiroExternalRefresh.stampOf("https://oidc.us-east-1.amazonaws.com/token", "r2"))
    }

    @Test
    fun parseAcceptsStandardTokenResponse() {
        val body = """{"access_token":"AT","refresh_token":"RT","expires_in":3600}""".toByteArray()
        val parsed = KiroExternalRefresh.parse(body, "old")
        assertNotNull(parsed)
        assertEquals("AT", parsed!!.accessToken)
        assertEquals("RT", parsed.refreshToken)
        assertNotNull(parsed.expiresAt)
    }

    @Test
    fun parseKeepsOldRefreshWhenAbsent() {
        val parsed = KiroExternalRefresh.parse("""{"access_token":"AT"}""".toByteArray(), "old")
        assertNotNull(parsed)
        assertEquals("old", parsed!!.refreshToken)
        assertNull(parsed.expiresAt)
    }

    @Test
    fun parseRejectsMissingTokenControlCharsAndOversizedBody() {
        assertNull(KiroExternalRefresh.parse("""{"refresh_token":"RT"}""".toByteArray(), "old"))
        assertNull(KiroExternalRefresh.parse("""{"access_token":"A\nB"}""".toByteArray(), "old"))
        assertNull(KiroExternalRefresh.parse(ByteArray(200 * 1024) { 0x20 }, "old"))
        assertNull(KiroExternalRefresh.parse("not json".toByteArray(), "old"))
    }
}
