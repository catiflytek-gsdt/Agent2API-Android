package com.agent2api.http

import com.agent2api.core.ModelBinding
import com.agent2api.core.ModelCatalog
import com.agent2api.provider.DefaultProviderRegistry
import com.agent2api.provider.ProviderCategory
import com.agent2api.provider.ProviderId
import com.agent2api.provider.ProviderMetadata
import com.agent2api.provider.UpstreamErrorClass
import com.agent2api.provider.UpstreamException
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 图片生成：校验规则、默认值补齐、透传与 501 回退。 */
class ImageGenerationEndpointsTest {

    @Test
    fun generatesAndPassesThroughUpstreamBody() = testApplication {
        val stats = RecordingStats()
        application { gatewayModule(testDeps(stats = stats), ServerConfig()) }

        val response = client.post("/v1/images/generations") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","prompt":"一只橘猫"}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.bodyAsText().contains("\"b64_json\":\"$TINY_PNG_BASE64\""))
        assertEquals("images_generations", stats.stats.single().protocol)
    }

    @Test
    fun fillsDefaultNAndResponseFormat() = testApplication {
        val provider = FakeProvider()
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1/images/generations") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"  gpt-test  ","prompt":"猫"}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val payload = provider.lastImagePayload!!
        assertEquals("1", (payload["n"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("b64_json", (payload["response_format"] as kotlinx.serialization.json.JsonPrimitive).content)
        // 适配器层面会把 model 改写成上游真名，网关层保留客户端原值。
        assertEquals("gpt-test", (payload["model"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("gpt-upstream", provider.calls.single().model)
    }

    @Test
    fun rejectsInvalidFields() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        suspend fun status(body: String): HttpStatusCode = client.post("/v1/images/generations") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody(body)
        }.status

        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test"}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","prompt":"   "}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":5,"prompt":"猫"}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","prompt":"猫","n":0}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","prompt":"猫","n":11}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","prompt":"猫","size":"8193x8193"}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","prompt":"猫","size":"abc"}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","prompt":"猫","response_format":"png"}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","prompt":"猫","quality":"ultra"}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","prompt":"猫","output_compression":50}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","prompt":"猫","stream":true}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","prompt":"猫","partial_images":2}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","prompt":"猫","mask":"x"}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","prompt":"猫","image":"x"}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","prompt":"猫","seed":1}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","prompt":"猫","user":5}"""))
    }

    @Test
    fun acceptsValidOptionalFields() = testApplication {
        val provider = FakeProvider().apply {
            imageGenerationResponse = buildJsonObject {
                put("created", 1_700_000_000)
                putJsonArray("data") {
                    add(buildJsonObject { put("b64_json", TINY_PNG_BASE64) })
                    add(buildJsonObject { put("b64_json", TINY_PNG_BASE64) })
                }
            }
        }
        // 请求 output_format=jpeg：需要注入转码器，这里用恒等替身。
        application {
            gatewayModule(testDeps(provider = provider, transcoder = ImageTranscoder { bytes, _, _ -> bytes }), ServerConfig())
        }

        val response = client.post("/v1/images/generations") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody(
                """{"model":"gpt-test","prompt":"猫","n":2,"size":"1024x1024","response_format":"url",""" +
                    """"output_format":"jpeg","output_compression":80,"quality":"hd","style":"vivid",""" +
                    """"background":"transparent","moderation":"low","user":"u-1","stream":false,"partial_images":0}""",
            )
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(1, provider.calls.size)
    }

    @Test
    fun acceptsCodarReferenceFields() = testApplication {
        val provider = FakeProvider()
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val ok = client.post("/v1/images/generations") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody(
                """{"model":"gpt-test","prompt":"换成蓝色","resolution":"2K",""" +
                    """"image_urls":["https://example.com/a.png"],"mask_url":"https://example.com/m.png"}""",
            )
        }
        assertEquals(HttpStatusCode.OK, ok.status)

        val colonSize = client.post("/v1/images/generations") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","prompt":"猫","size":"1024:768"}""")
        }
        assertEquals(HttpStatusCode.OK, colonSize.status)

        val badScheme = client.post("/v1/images/generations") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody(
                """{"model":"gpt-test","prompt":"猫","image_urls":["http://example.com/a.png"]}""",
            )
        }
        assertEquals(HttpStatusCode.BadRequest, badScheme.status)

        val maskOnly = client.post("/v1/images/generations") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","prompt":"猫","mask_url":"https://example.com/m.png"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, maskOnly.status)
    }

    @Test
    fun scopeLimitedKeyIsRejected() = testApplication {
        val deps = testDeps(
            keys = listOf(ApiKeyRecord(id = 7, name = "限定 Key", key = "sk-scope", scopeModels = listOf("other-model"))),
        )
        application { gatewayModule(deps, ServerConfig()) }

        val response = client.post("/v1/images/generations") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-scope")
            setBody("""{"model":"gpt-test","prompt":"猫"}""")
        }

        assertEquals(HttpStatusCode.NotFound, response.status)
        assertTrue(response.bodyAsText().contains("不在这把网关 Key 的允许访问范围内"))
    }

    @Test
    fun unsupportedProviderReturns501() = testApplication {
        val provider = FakeProvider().apply { imageGenerationSupported = false }
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1/images/generations") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","prompt":"猫"}""")
        }

        assertEquals(HttpStatusCode.NotImplemented, response.status)
        assertTrue(response.bodyAsText().contains("不支持图片生成（Images）接口"))
    }

    @Test
    fun quotaLimitedFailsOverToNextAccount() = testApplication {
        val now = 1_700_000_000_000
        val store = FakeAccountStore(listOf(account(1, 0), account(2, 1)))
        val cooldowns = com.agent2api.core.InMemoryCooldownStore()
        val provider = FakeProvider().apply {
            classify = { status, _ -> UpstreamErrorClass.QuotaLimited(status, retryAfterSeconds = 30, message = "额度不足") }
            failures[1] = UpstreamException(429, "quota exceeded", retryAfterSeconds = 30)
        }
        application { gatewayModule(testDeps(accounts = store, provider = provider, cooldowns = cooldowns, nowMs = now), ServerConfig()) }

        val response = client.post("/v1/images/generations") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","prompt":"猫"}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(listOf(1L, 2L), provider.imageGenerationAccounts)
    }

    // ── 缺省 model 的自动挑选（对齐源 api/images.rs::resolve_model） ──

    @Test
    fun selectsImageModelWhenModelOmitted() = testApplication {
        val provider = FakeProvider()
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1/images/generations") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"prompt":"一只橘猫"}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val payload = provider.lastImagePayload!!
        assertEquals("gpt-test", (payload["model"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("gpt-upstream", provider.calls.single().model)
    }

    @Test
    fun selectsFirstModelWhoseProviderSupportsGeneration() = testApplication {
        val chatOnly = FakeProvider().apply { imageGenerationSupported = false }
        val imageCapable = FakeProvider(
            ProviderMetadata(id = ProviderId("second"), displayName = "Second", category = ProviderCategory.CUSTOM),
        ).apply { imageGenerationSupported = true }
        val cat = ModelCatalog(
            listOf(
                ModelBinding(model = "chat-only", provider = "openai", upstreamModel = "chat-up"),
                ModelBinding(model = "image-only", provider = "second", upstreamModel = "img-up"),
            ),
        )
        val providers = DefaultProviderRegistry(listOf(chatOnly, imageCapable))
        val accounts = FakeAccountStore(listOf(account(2, 0, provider = "second")))
        application { gatewayModule(testDeps(catalog = cat, accounts = accounts, providers = providers), ServerConfig()) }

        val response = client.post("/v1/images/generations") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"prompt":"猫"}""")
        }

        assertEquals(response.bodyAsText(), HttpStatusCode.OK, response.status)
        assertEquals("img-up", imageCapable.calls.single().model)
        assertTrue(chatOnly.calls.isEmpty())
    }

    @Test
    fun returns503WhenNoImageCapableModelExists() = testApplication {
        val provider = FakeProvider().apply { imageGenerationSupported = false }
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1/images/generations") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"prompt":"猫"}""")
        }

        assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
        assertTrue(response.bodyAsText().contains("没有可用的图片生成模型"))
    }

    @Test
    fun autoSelectRespectsKeyModelScope() = testApplication {
        val provider = FakeProvider()
        val keys = listOf(ApiKeyRecord(id = 1, name = "限定", key = "sk-test", scopeModels = listOf("other-model")))
        application { gatewayModule(testDeps(provider = provider, keys = keys), ServerConfig()) }

        val response = client.post("/v1/images/generations") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"prompt":"猫"}""")
        }

        assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
        assertTrue(response.bodyAsText().contains("没有可用的图片生成模型"))
    }
}
