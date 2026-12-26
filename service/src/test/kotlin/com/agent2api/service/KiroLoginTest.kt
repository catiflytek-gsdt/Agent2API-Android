package com.agent2api.service

import com.agent2api.provider.OutboundRequest
import com.agent2api.provider.UpstreamHttp
import com.agent2api.provider.UpstreamHttpResponse
import com.agent2api.service.plugin.KiroLogin
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLEncoder

class KiroLoginTest {

    private val port = 3128
    private val state = "state-$port"
    private val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
    private val challenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun portalUrl(override: (String) -> String = { it }): String {
        val redirect = enc("http://localhost:$port")
        return override(
            "https://app.kiro.dev/signin?state=$state&redirect_uri=$redirect" +
                "&code_challenge_method=S256&code_challenge=$challenge&redirect_from=KiroIDE",
        )
    }

    private fun awsUrl(): String {
        val redirect = enc("http://127.0.0.1:$port/oauth/callback")
        return "https://oidc.us-east-1.amazonaws.com/authorize?response_type=code&client_id=client-1" +
            "&redirect_uri=$redirect&scopes=openid&state=$state" +
            "&code_challenge_method=S256&code_challenge=$challenge"
    }

    private fun assertKiroError(block: () -> Unit) {
        val error = runCatching { block() }.exceptionOrNull()
        assertTrue("expected KiroLoginException, got $error", error is KiroLogin.KiroLoginException)
    }

    @Test
    fun s256MatchesRfcVector() {
        assertEquals(challenge, KiroLogin.s256(verifier))
    }

    @Test
    fun authorizationAcceptsPortalAndAws() {
        val portal = KiroLogin.authorization(portalUrl(), KiroLogin.Phase.PORTAL, port, state)
        assertEquals(KiroLogin.PORTAL_ORIGIN, portal.origin)
        assertEquals(challenge, portal.challenge)
        assertEquals(null, portal.clientId)

        val aws = KiroLogin.authorization(awsUrl(), KiroLogin.Phase.AWS, port, state)
        assertEquals("https://oidc.us-east-1.amazonaws.com", aws.origin)
        assertEquals("client-1", aws.clientId)
    }

    @Test
    fun authorizationRejectsUntrustedShapes() {
        assertKiroError { KiroLogin.authorization(portalUrl { it.replace("app.kiro.dev", "evil.example") }, KiroLogin.Phase.PORTAL, port, state) }
        assertKiroError { KiroLogin.authorization(portalUrl { it.replace("app.kiro.dev", "app.kiro.dev:8443") }, KiroLogin.Phase.PORTAL, port, state) }
        assertKiroError { KiroLogin.authorization(portalUrl { it.replace("state=$state", "state=other") }, KiroLogin.Phase.PORTAL, port, state) }
        assertKiroError { KiroLogin.authorization(portalUrl { it.replace("redirect_from=KiroIDE", "redirect_from=other") }, KiroLogin.Phase.PORTAL, port, state) }
        assertKiroError { KiroLogin.authorization(portalUrl { it.replace("code_challenge_method=S256", "code_challenge_method=plain") }, KiroLogin.Phase.PORTAL, port, state) }
        assertKiroError { KiroLogin.authorization(portalUrl { it.replace("code_challenge=$challenge", "code_challenge=$challenge&extra=1") }, KiroLogin.Phase.PORTAL, port, state) }
        assertKiroError { KiroLogin.authorization(portalUrl { it + "&state=dup" }, KiroLogin.Phase.PORTAL, port, state) }
        assertKiroError { KiroLogin.authorization(awsUrl(), KiroLogin.Phase.PORTAL, port, state) }
        assertKiroError { KiroLogin.authorization("http://app.kiro.dev/signin?state=$state", KiroLogin.Phase.PORTAL, port, state) }
    }

    @Test
    fun callbackProducesProofsAndChoices() {
        val publication = KiroLogin.authorization(portalUrl(), KiroLogin.Phase.PORTAL, port, state)
        val social = KiroLogin.callbackFacts(
            KiroLogin.Phase.PORTAL,
            port,
            "http://localhost:$port/signin/callback?state=$state&login_option=google&code=CODE",
            state,
            null,
            publication,
        )
        val proof = (social as KiroLogin.CallbackFacts.Code).proof
        assertEquals(KiroLogin.Outcome.SOCIAL, proof.outcome)
        assertEquals("CODE", proof.code)
        assertEquals(KiroLogin.SOCIAL_TOKEN_ENDPOINT, proof.endpoint)
        assertEquals("google", proof.loginProvider)

        val choice = KiroLogin.callbackFacts(
            KiroLogin.Phase.PORTAL,
            port,
            "http://localhost:$port/oauth/callback?state=$state&login_option=builderid" +
                "&issuer_url=https://view.awsapps.com/start&idc_region=eu-central-1",
            state,
            null,
            publication,
        )
        assertEquals("builderid", (choice as KiroLogin.CallbackFacts.Choice).loginProvider)
        assertEquals("https://oidc.eu-central-1.amazonaws.com", choice.nextOrigin)

        val refused = KiroLogin.callbackFacts(
            KiroLogin.Phase.PORTAL,
            port,
            "http://localhost:$port/signin/callback?state=$state&error=access_denied&login_option=github",
            state,
            null,
            publication,
        )
        assertEquals("github", (refused as KiroLogin.CallbackFacts.Refused).loginProvider)

        assertKiroError {
            KiroLogin.callbackFacts(
                KiroLogin.Phase.PORTAL,
                port,
                "http://localhost:$port/signin/callback?state=other&login_option=google&code=CODE",
                state,
                null,
                publication,
            )
        }
        assertKiroError {
            KiroLogin.callbackFacts(
                KiroLogin.Phase.PORTAL,
                port,
                "http://127.0.0.1:$port/signin/callback?state=$state&login_option=google&code=CODE",
                state,
                null,
                publication,
            )
        }
    }

    @Test
    fun awsCallbackNeedsProviderAndPublication() {
        val publication = KiroLogin.authorization(awsUrl(), KiroLogin.Phase.AWS, port, state)
        val facts = KiroLogin.callbackFacts(
            KiroLogin.Phase.AWS,
            port,
            "http://127.0.0.1:$port/oauth/callback?state=$state&code=CODE",
            state,
            "builderid",
            publication,
        )
        val proof = (facts as KiroLogin.CallbackFacts.Code).proof
        assertEquals(KiroLogin.Outcome.AWS, proof.outcome)
        assertEquals("https://oidc.us-east-1.amazonaws.com/token", proof.endpoint)
        assertEquals("client-1", proof.clientId)

        assertKiroError {
            KiroLogin.callbackFacts(
                KiroLogin.Phase.AWS,
                port,
                "http://127.0.0.1:$port/oauth/callback?state=$state&code=CODE",
                state,
                null,
                publication,
            )
        }
        assertKiroError {
            KiroLogin.callbackFacts(
                KiroLogin.Phase.AWS,
                port,
                "http://127.0.0.1:$port/oauth/callback?state=$state&code=CODE",
                state,
                "builderid",
                null,
            )
        }
    }

    @Test
    fun prepareBindsVerifierToChallenge() {
        val publication = KiroLogin.authorization(portalUrl(), KiroLogin.Phase.PORTAL, port, state)
        val facts = KiroLogin.callbackFacts(
            KiroLogin.Phase.PORTAL,
            port,
            "http://localhost:$port/signin/callback?state=$state&login_option=google&code=CODE",
            state,
            null,
            publication,
        )
        val proof = (facts as KiroLogin.CallbackFacts.Code).proof
        val body = """{"code":"CODE","code_verifier":"$verifier","redirect_uri":"http://localhost:$port"}"""
        val prepared = KiroLogin.prepare(body, proof, System.currentTimeMillis() + 60_000)
        assertEquals(verifier, prepared.verifier)
        assertEquals(KiroLogin.SOCIAL_TOKEN_ENDPOINT, prepared.endpoint)

        assertKiroError {
            KiroLogin.prepare(body.replace(verifier, verifier.dropLast(1) + "x"), proof, System.currentTimeMillis() + 60_000)
        }
        assertKiroError {
            KiroLogin.prepare(body.replace("\"code\":\"CODE\"", "\"code\":\"OTHER\""), proof, System.currentTimeMillis() + 60_000)
        }
        assertKiroError {
            KiroLogin.prepare(body + "x", proof, System.currentTimeMillis() + 60_000)
        }
        assertKiroError {
            KiroLogin.prepare(body, proof, System.currentTimeMillis() - 1)
        }
    }

    @Test
    fun tokenAndProfileValidation() {
        assertKiroError { KiroLogin.parseToken(200, """{"accessToken":"ksk_live_1"}""".toByteArray()) }
        assertKiroError { KiroLogin.parseToken(200, """{"accessToken":"a","refresh_token":"b","refreshToken":"c"}""".toByteArray()) }
        assertKiroError { KiroLogin.parseToken(200, """{"accessToken":"a","expiresIn":null,"expires_in":60}""".toByteArray()) }
        assertKiroError { KiroLogin.parseToken(200, """{"error":"invalid_grant"}""".toByteArray()) }
        assertKiroError { KiroLogin.parseToken(500, "{}".toByteArray()) }

        val token = KiroLogin.parseToken(
            200,
            """{"accessToken":"access-1","refreshToken":"refresh-1","expiresIn":3600,"profileArn":"arn:aws:codewhisperer:us-east-1:123:profile/abcd"}""".toByteArray(),
        )
        assertEquals("access-1", token.access)
        assertEquals("refresh-1", token.refresh)
        assertTrue((token.expiresAtMs ?: 0) > System.currentTimeMillis())

        assertKiroError {
            KiroLogin.parseProfile(200, """{"userInfo":{"email":"not-an-email"}}""".toByteArray(), token)
        }
        assertKiroError {
            KiroLogin.parseProfile(200, """{"userInfo":{"email":"a@b.c"},"subscriptionInfo":{"subscriptionTitle":"access-1"}}""".toByteArray(), token)
        }
        val profile = KiroLogin.parseProfile(
            200,
            """{"userInfo":{"email":"A@B.com"},"subscriptionInfo":{"subscriptionTitle":"  kiro   pro "}}""".toByteArray(),
            token,
        )
        assertEquals("A@B.com", profile.email)
        assertEquals("Kiro Pro", profile.plan)
    }

    @Test
    fun exchangeReturnsNormalisedAccount() = runBlocking {
        val calls = mutableListOf<OutboundRequest>()
        val http = object : UpstreamHttp {
            override suspend fun execute(request: OutboundRequest): UpstreamHttpResponse {
                calls += request
                return if (calls.size == 1) {
                    UpstreamHttpResponse(
                        200,
                        mapOf("content-type" to "application/json"),
                        flowOf(
                            """{"accessToken":"access-1","refreshToken":"refresh-1","expiresIn":3600}"""
                                .toByteArray(),
                        ),
                    )
                } else {
                    UpstreamHttpResponse(
                        200,
                        mapOf("content-type" to "application/json"),
                        flowOf(
                            """{"userInfo":{"email":"user@example.com"},"subscriptionInfo":{"subscriptionTitle":"Kiro Pro"}}"""
                                .toByteArray(),
                        ),
                    )
                }
            }
        }
        val publication = KiroLogin.authorization(portalUrl(), KiroLogin.Phase.PORTAL, port, state)
        val facts = KiroLogin.callbackFacts(
            KiroLogin.Phase.PORTAL,
            port,
            "http://localhost:$port/signin/callback?state=$state&login_option=github&code=CODE",
            state,
            null,
            publication,
        )
        val proof = (facts as KiroLogin.CallbackFacts.Code).proof
        val body = """{"code":"CODE","code_verifier":"$verifier","redirect_uri":"http://localhost:$port"}"""
        val prepared = KiroLogin.prepare(body, proof, System.currentTimeMillis() + 60_000)
        val account = KiroLogin.exchange(http, prepared)

        assertEquals(2, calls.size)
        assertEquals(KiroLogin.SOCIAL_TOKEN_ENDPOINT, calls[0].url)
        assertEquals(body, calls[0].body)
        assertTrue(calls[0].headers.getValue("user-agent").startsWith("KiroIDE-1.1.70-"))
        assertTrue(calls[1].url.startsWith("https://management.us-east-1.kiro.dev/Get-Usage-Limits?"))
        assertTrue(calls[1].url.contains("isEmailRequired=true"))
        assertEquals("Bearer access-1", calls[1].headers.getValue("authorization"))

        assertEquals("kiro:user@example.com:github", account.getValue("identity").jsonPrimitive.content)
        val secret = account.getValue("secret").jsonObject
        assertEquals("social", secret.getValue("method").jsonPrimitive.content)
        assertEquals("access-1", secret.getValue("access").jsonPrimitive.content)
        assertEquals("Kiro Pro", secret.getValue("plan").jsonPrimitive.content)
        val publicText = account.getValue("public").toString()
        assertTrue("public must not leak access token: $publicText", !publicText.contains("access-1"))
        assertTrue("public must not leak refresh token: $publicText", !publicText.contains("refresh-1"))
    }

    @Test
    fun exchangeRejectsUnreachableOrOversizedUpstream() = runBlocking {
        val http = object : UpstreamHttp {
            override suspend fun execute(request: OutboundRequest): UpstreamHttpResponse =
                UpstreamHttpResponse(
                    200,
                    mapOf("content-type" to "application/json"),
                    flowOf(ByteArray(200 * 1024) { 'x'.code.toByte() }),
                )
        }
        val publication = KiroLogin.authorization(portalUrl(), KiroLogin.Phase.PORTAL, port, state)
        val facts = KiroLogin.callbackFacts(
            KiroLogin.Phase.PORTAL,
            port,
            "http://localhost:$port/signin/callback?state=$state&login_option=google&code=CODE",
            state,
            null,
            publication,
        )
        val proof = (facts as KiroLogin.CallbackFacts.Code).proof
        val body = """{"code":"CODE","code_verifier":"$verifier","redirect_uri":"http://localhost:$port"}"""
        val prepared = KiroLogin.prepare(body, proof, System.currentTimeMillis() + 60_000)
        assertKiroError { runBlocking { KiroLogin.exchange(http, prepared) } }
    }

    @Test
    fun regionsRoundTrip() {
        assertEquals("us-east-1", KiroLogin.tokenRegion("https://oidc.us-east-1.amazonaws.com/token"))
        assertEquals(null, KiroLogin.tokenRegion("https://evil.example/token"))
        assertEquals("https://oidc.eu-central-1.amazonaws.com", KiroLogin.originForRegion("eu-central-1"))
        assertEquals(null, KiroLogin.originForRegion("mars-1"))
        assertEquals(KiroLogin.Phase.PORTAL, KiroLogin.phaseOf(KiroLogin.PORTAL_PROFILE))
        assertEquals(KiroLogin.Phase.AWS, KiroLogin.phaseOf(KiroLogin.AWS_PROFILE))
        assertEquals(null, KiroLogin.phaseOf("other.v1"))
    }
}
