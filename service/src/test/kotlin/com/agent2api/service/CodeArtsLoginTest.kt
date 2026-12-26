package com.agent2api.service

import com.agent2api.provider.OutboundRequest
import com.agent2api.provider.UpstreamHttp
import com.agent2api.provider.UpstreamHttpResponse
import com.agent2api.service.plugin.CodeArtsKeyPair
import com.agent2api.service.plugin.CodeArtsLogin
import com.agent2api.service.plugin.CodeArtsSession
import com.agent2api.service.plugin.CodeArtsSigning
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.ECParameterSpec
import java.util.Base64

class CodeArtsLoginTest {

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun response(text: String, status: Int = 200) = UpstreamHttpResponse(
        status,
        mapOf("content-type" to "application/json"),
        flowOf(text.toByteArray(Charsets.UTF_8)),
    )

    @Test
    fun sdkDateUsesUtcCompactForm() {
        assertEquals("20240102T030405Z", CodeArtsSigning.sdkDate(1704164645000L))
    }

    @Test
    fun sdkSignatureHasSortedHeadersAndHexSignature() {
        val headers = CodeArtsSigning.signSdk(
            method = "PUT",
            canonicalPath = "/snap-manager/v1/chat-session/heartbeat",
            query = "status=busy",
            body = "{}".toByteArray(Charsets.UTF_8),
            accessKey = "AK",
            secretKey = "SK",
            extra = mapOf(
                "content-type" to "application/json",
                "accept" to "application/json",
                "x-security-token" to "TK",
                "x-sdk-date" to "20240102T030405Z",
                "host" to "snap-access.cn-north-4.myhuaweicloud.com",
            ),
        )
        val authorization = headers.getValue("authorization")
        assertTrue(authorization.startsWith("SDK-HMAC-SHA256 Access=AK, SignedHeaders="))
        val names = authorization.substringAfter("SignedHeaders=").substringBefore(", Signature=")
        assertEquals("accept;content-type;host;x-sdk-date;x-security-token", names)
        val signature = authorization.substringAfter("Signature=")
        assertEquals(64, signature.length)
        assertTrue(signature.all { it in "0123456789abcdef" })
    }

    @Test
    fun es256SignatureIsRawAndVerifiable() {
        val key = CodeArtsKeyPair()
        val data = "payload".toByteArray(Charsets.UTF_8)
        val raw = key.sign(data)
        assertEquals(64, raw.size)

        val x = Base64.getUrlDecoder().decode(key.publicJwk.getValue("x"))
        val y = Base64.getUrlDecoder().decode(key.publicJwk.getValue("y"))
        val params = java.security.AlgorithmParameters.getInstance("EC").apply {
            init(ECParameterSpecHolder.secp256r1)
        }.getParameterSpec(ECParameterSpec::class.java)
        val point = ECPoint(java.math.BigInteger(1, x), java.math.BigInteger(1, y))
        val publicKey = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, params))
        val signature = Signature.getInstance("SHA256withECDSA").apply {
            initVerify(publicKey)
            update(data)
        }
        assertTrue(signature.verify(rawToDer(raw)))
    }

    @Test
    fun startReturnsLoopbackAuthorizeFlow() {
        val started = CodeArtsLogin.start(
            buildJsonObject {
                put("method", "browser")
                put("payload", buildJsonObject { put("methodIndex", 1) })
            },
        )
        val flow = started.getValue("flow").jsonPrimitive.content
        assertTrue(flow.startsWith("codearts_login_"))
        val url = started.getValue("url").jsonPrimitive.content
        assertTrue(url.startsWith("https://codearts.huaweicloud.com/portal/authorize?"))
        assertTrue(url.contains("client_id=vscode-codebot"))
        assertTrue(url.contains("code_challenge_method=SHA-256"))
        assertTrue(url.contains("plugin-name=snap_vscode"))
        assertEquals(1500, started.getValue("poll_interval_ms").jsonPrimitive.content.toInt())
        CodeArtsLogin.cancel(buildJsonObject { put("flow", flow) })
    }

    @Test
    fun startRejectsNonBrowserMethod() {
        val error = runCatching {
            CodeArtsLogin.start(json("""{"method":"device"}"""))
        }.exceptionOrNull()
        assertTrue(error is CodeArtsLogin.CodeArtsLoginException)
    }

    @Test
    fun callbackAndPollCompleteAccount() {
        val calls = mutableListOf<OutboundRequest>()
        val http = object : UpstreamHttp {
            override suspend fun execute(request: OutboundRequest): UpstreamHttpResponse {
                calls += request
                return if (request.url.contains("oauth2/tokens")) {
                    response(
                        """{"credentials":{"access_key_id":"AK","secret_access_key":"SK","security_token":"TK","expiration":"2030-01-01T00:00:00Z"},"refresh_token":"refresh-1"}""",
                    )
                } else {
                    response("""{"account_id":"D1","principal_id":"U1","principal_urn":"urn:huawei:iam::/users/alice"}""")
                }
            }
        }
        val started = CodeArtsLogin.start(
            buildJsonObject {
                put("method", "browser")
                put("payload", buildJsonObject { put("methodIndex", 1) })
            },
        )
        val flow = started.getValue("flow").jsonPrimitive.content
        val port = started.getValue("url").jsonPrimitive.content.substringAfter("port=").substringBefore("&")

        val pending = CodeArtsLogin.callback(
            http,
            buildJsonObject {
                put("flow", flow)
                put("url", "http://127.0.0.1:$port/oauth/callback?code=CODE&state=state-1")
            },
        )
        assertEquals("pending", pending.getValue("state").jsonPrimitive.content)

        val done = runBlocking { CodeArtsLogin.poll(http, buildJsonObject { put("flow", flow) }) }
        assertEquals("done", done.getValue("state").jsonPrimitive.content)
        val account = done.getValue("account").jsonObject
        assertEquals("codearts-D1-U1", account.getValue("identity").jsonPrimitive.content)
        val secret = account.getValue("secret").jsonObject
        assertEquals("AK", secret.getValue("access_key_id").jsonPrimitive.content)
        assertEquals("WEB", secret.getValue("login_type").jsonPrimitive.content)
        val publicText = account.getValue("public").toString()
        assertTrue(publicText.contains("\"hasRefreshToken\":true"))
        assertTrue(calls[0].url == "https://sts.cn-north-4.myhuaweicloud.com/v1/oauth2/tokens")
        assertNotNull(calls[0].headers["dpop"])
        assertTrue(calls[1].url == "https://sts.cn-north-4.myhuaweicloud.com/v5/caller-identity")
    }

    @Test
    fun callbackRejectsForeignPortOrHost() {
        val started = CodeArtsLogin.start(
            buildJsonObject {
                put("method", "browser")
                put("payload", buildJsonObject { put("methodIndex", 1) })
            },
        )
        val flow = started.getValue("flow").jsonPrimitive.content
        val port = started.getValue("url").jsonPrimitive.content.substringAfter("port=").substringBefore("&")
        val http = object : UpstreamHttp {
            override suspend fun execute(request: OutboundRequest) = response("{}")
        }
        listOf(
            "http://127.0.0.1:1/oauth/callback?code=C",
            "http://evil.example:$port/oauth/callback?code=C",
            "https://127.0.0.1:$port/oauth/callback?code=C",
            "http://127.0.0.1:$port/other?code=C",
        ).forEach { url ->
            val error = runCatching {
                CodeArtsLogin.callback(http, buildJsonObject { put("flow", flow); put("url", url) })
            }.exceptionOrNull()
            assertTrue("expected rejection for $url", error is CodeArtsLogin.CodeArtsLoginException)
        }
        val rejected = CodeArtsLogin.callback(
            http,
            buildJsonObject {
                put("flow", flow)
                put("url", "http://127.0.0.1:$port/oauth/callback?error=denied")
            },
        )
        assertEquals("failed", rejected.getValue("state").jsonPrimitive.content)
        CodeArtsLogin.cancel(buildJsonObject { put("flow", flow) })
    }

    @Test
    fun pollWithoutCallbackStaysPending() {
        runBlocking {
            val http = object : UpstreamHttp {
                override suspend fun execute(request: OutboundRequest) = response("{}")
            }
            val started = CodeArtsLogin.start(
                buildJsonObject {
                    put("method", "browser")
                    put("payload", buildJsonObject { put("methodIndex", 1) })
                },
            )
            val flow = started.getValue("flow").jsonPrimitive.content
            val pending = CodeArtsLogin.poll(http, buildJsonObject { put("flow", flow) })
            assertEquals("pending", pending.getValue("state").jsonPrimitive.content)
            CodeArtsLogin.cancel(buildJsonObject { put("flow", flow) })
        }
    }

    @Test
    fun sessionRejectsMissingSecret() {
        val error = runCatching {
            CodeArtsSession.open(7L, json("""{"access_key_id":"AK"}"""), NoopHttp)
        }.exceptionOrNull()
        assertTrue(error is CodeArtsSession.CodeArtsSessionException)
    }

    private object NoopHttp : UpstreamHttp {
        override suspend fun execute(request: OutboundRequest): UpstreamHttpResponse =
            UpstreamHttpResponse(200, emptyMap(), flowOf("{}".toByteArray(Charsets.UTF_8)))
    }

    private object ECParameterSpecHolder {
        val secp256r1: java.security.spec.ECParameterSpec = run {
            val algorithm = java.security.AlgorithmParameters.getInstance("EC")
            algorithm.init(java.security.spec.ECGenParameterSpec("secp256r1"))
            algorithm.getParameterSpec(java.security.spec.ECParameterSpec::class.java)
        }
    }

    private fun rawToDer(raw: ByteArray): ByteArray {
        fun integer(part: ByteArray): ByteArray {
            var start = 0
            while (start < part.size - 1 && part[start] == 0.toByte()) start++
            val value = part.copyOfRange(start, part.size)
            val padded = if (value[0] < 0) byteArrayOf(0) + value else value
            return byteArrayOf(0x02, padded.size.toByte()) + padded
        }

        val r = integer(raw.copyOfRange(0, 32))
        val s = integer(raw.copyOfRange(32, 64))
        val body = r + s
        return byteArrayOf(0x30, body.size.toByte()) + body
    }
}
