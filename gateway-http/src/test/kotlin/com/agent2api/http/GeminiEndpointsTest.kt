package com.agent2api.http

import com.agent2api.provider.ProviderChunk
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Gemini 原生入口 `/v1beta`：模型发现、凭据信封、generateContent 翻译、countTokens 与 streamGenerateContent 流式帧。 */
class GeminiEndpointsTest {

    @Test
    fun listsModelsWithoutKey() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val response = client.get("/v1beta/models")

        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains("\"name\":\"models/gpt-test\""))
        assertTrue(body.contains("supportedGenerationMethods"))
    }

    @Test
    fun rejectsInvalidKeyWithGeminiEnvelope() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val response = client.get("/v1beta/models?key=sk-wrong")

        assertEquals(HttpStatusCode.Unauthorized, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains("\"status\":\"UNAUTHENTICATED\""))
        assertTrue(body.contains("\"code\":401"))
    }

    @Test
    fun getModelReturnsPrefixedName() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val response = client.get("/v1beta/models/gpt-test")

        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.bodyAsText().contains("\"name\":\"models/gpt-test\""))
    }

    @Test
    fun unknownModelUsesGeminiEnvelope() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val response = client.get("/v1beta/models/nope")

        assertEquals(HttpStatusCode.NotFound, response.status)
        assertTrue(response.bodyAsText().contains("\"status\":\"NOT_FOUND\""))
    }

    @Test
    fun countTokensReturnsTotalTokens() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val response = client.post("/v1beta/models/gpt-test:countTokens?key=sk-test") {
            contentType(ContentType.Application.Json)
            setBody("""{"contents":[{"role":"user","parts":[{"text":"hello world"}]}]}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.bodyAsText().contains("totalTokens"))
    }

    @Test
    fun generateContentTranslatesAndReturnsCandidates() = testApplication {
        val provider = FakeProvider()
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1beta/models/gpt-test:generateContent?key=sk-test") {
            contentType(ContentType.Application.Json)
            setBody("""{"contents":[{"role":"user","parts":[{"text":"hello"}]}],"generationConfig":{"temperature":0.3}}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains("\"role\":\"model\""))
        assertTrue(body.contains("\"text\":\"hello\""))
        assertTrue(body.contains("candidates"))
        assertTrue(body.contains("usageMetadata"))
        val call = provider.calls.single()
        assertEquals("gpt-upstream", call.model)
        assertEquals(false, call.stream)
    }

    @Test
    fun invalidBodyIsRejectedWithInvalidArgument() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val response = client.post("/v1beta/models/gpt-test:generateContent?key=sk-test") {
            contentType(ContentType.Application.Json)
            setBody("""{"contents": "not-an-array"}""")
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertTrue(response.bodyAsText().contains("\"status\":\"INVALID_ARGUMENT\""))
    }

    @Test
    fun streamGenerateContentWritesJsonArrayByDefault() = testApplication {
        val provider = FakeProvider()
        provider.chunks = {
            listOf(
                ProviderChunk.Text("hel"),
                ProviderChunk.Text("lo"),
                ProviderChunk.Usage(promptTokens = 7, completionTokens = 2, totalTokens = 9),
                ProviderChunk.Finish("stop"),
            )
        }
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1beta/models/gpt-test:streamGenerateContent?key=sk-test") {
            contentType(ContentType.Application.Json)
            setBody("""{"contents":[{"role":"user","parts":[{"text":"hi"}]}]}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.contentType()?.match(ContentType.Application.Json) == true)
        val frames = Json.parseToJsonElement(response.bodyAsText()) as JsonArray
        assertEquals(3, frames.size)
        val first = frames[0].jsonObject
        val firstPart = first["candidates"]!!.jsonArray[0].jsonObject["content"]!!.jsonObject["parts"]!!.jsonArray[0].jsonObject
        assertEquals("hel", firstPart["text"]!!.jsonPrimitive.content)
        assertEquals("gpt-test", first["modelVersion"]!!.jsonPrimitive.content)
        assertEquals("resp_test-request", first["responseId"]!!.jsonPrimitive.content)
        val last = frames[2].jsonObject
        val candidate = last["candidates"]!!.jsonArray[0].jsonObject
        assertEquals("STOP", candidate["finishReason"]!!.jsonPrimitive.content)
        val usage = last["usageMetadata"]!!.jsonObject
        assertEquals(7, usage["promptTokenCount"]!!.jsonPrimitive.int)
        assertEquals(2, usage["candidatesTokenCount"]!!.jsonPrimitive.int)
        assertEquals(9, usage["totalTokenCount"]!!.jsonPrimitive.int)
        val call = provider.calls.single()
        assertEquals(true, call.stream)
        assertEquals("gpt-upstream", call.model)
    }

    @Test
    fun streamGenerateContentAltSseWritesDataOnlyFrames() = testApplication {
        val provider = FakeProvider()
        provider.chunks = {
            listOf(
                ProviderChunk.Reasoning("想一下"),
                ProviderChunk.Text("你好"),
                ProviderChunk.Finish("length"),
            )
        }
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1beta/models/gpt-test:streamGenerateContent?alt=sse&key=sk-test") {
            contentType(ContentType.Application.Json)
            setBody("""{"contents":[{"role":"user","parts":[{"text":"hi"}]}]}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.contentType()?.match(ContentType.Text.EventStream) == true)
        val body = response.bodyAsText()
        assertFalse(body.contains("event:"))
        val frames = body.split("\n\n").filter { it.isNotBlank() }
        assertEquals(3, frames.size)
        assertTrue(frames.all { it.startsWith("data: ") })
        val thought = Json.parseToJsonElement(frames[0].removePrefix("data: ")) as JsonObject
        val thoughtPart = thought["candidates"]!!.jsonArray[0].jsonObject["content"]!!.jsonObject["parts"]!!.jsonArray[0].jsonObject
        assertEquals("想一下", thoughtPart["text"]!!.jsonPrimitive.content)
        assertEquals("true", thoughtPart["thought"]!!.jsonPrimitive.content)
        val last = Json.parseToJsonElement(frames[2].removePrefix("data: ")) as JsonObject
        assertEquals("MAX_TOKENS", last["candidates"]!!.jsonArray[0].jsonObject["finishReason"]!!.jsonPrimitive.content)
    }

    @Test
    fun streamGenerateContentBuffersToolCallsIntoFinalFrame() = testApplication {
        val provider = FakeProvider()
        provider.chunks = {
            listOf(
                ProviderChunk.ToolCallDelta(0, "call_1", "get_weather", """{"city":"""),
                ProviderChunk.ToolCallDelta(0, null, null, """"Paris"}"""),
                ProviderChunk.Finish("tool_calls"),
            )
        }
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1beta/models/gpt-test:streamGenerateContent?key=sk-test") {
            contentType(ContentType.Application.Json)
            setBody("""{"contents":[{"role":"user","parts":[{"text":"hi"}]}]}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val frames = Json.parseToJsonElement(response.bodyAsText()) as JsonArray
        assertEquals(1, frames.size)
        val candidate = frames[0].jsonObject["candidates"]!!.jsonArray[0].jsonObject
        assertEquals("STOP", candidate["finishReason"]!!.jsonPrimitive.content)
        val part = candidate["content"]!!.jsonObject["parts"]!!.jsonArray[0].jsonObject
        val functionCall = part["functionCall"]!!.jsonObject
        assertEquals("get_weather", functionCall["name"]!!.jsonPrimitive.content)
        assertEquals("call_1", functionCall["id"]!!.jsonPrimitive.content)
        assertEquals("Paris", functionCall["args"]!!.jsonObject["city"]!!.jsonPrimitive.content)
    }

    @Test
    fun streamGenerateContentEmptyStreamStillHasTextPart() = testApplication {
        val provider = FakeProvider()
        provider.chunks = { emptyList() }
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1beta/models/gpt-test:streamGenerateContent?key=sk-test") {
            contentType(ContentType.Application.Json)
            setBody("""{"contents":[{"role":"user","parts":[{"text":"hi"}]}]}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val frames = Json.parseToJsonElement(response.bodyAsText()) as JsonArray
        assertEquals(1, frames.size)
        val candidate = frames[0].jsonObject["candidates"]!!.jsonArray[0].jsonObject
        assertEquals("STOP", candidate["finishReason"]!!.jsonPrimitive.content)
        val parts = candidate["content"]!!.jsonObject["parts"]!!.jsonArray
        assertEquals(1, parts.size)
        assertEquals("", parts[0].jsonObject["text"]!!.jsonPrimitive.content)
    }

    @Test
    fun streamGenerateContentMidStreamFailureEmitsErrorFrame() = testApplication {
        val provider = FakeProvider()
        provider.chunks = { listOf(ProviderChunk.Text("partial")) }
        provider.streamFailure = IllegalStateException("boom")
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1beta/models/gpt-test:streamGenerateContent?alt=sse&key=sk-test") {
            contentType(ContentType.Application.Json)
            setBody("""{"contents":[{"role":"user","parts":[{"text":"hi"}]}]}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains("\"text\":\"partial\""))
        val frames = body.split("\n\n").filter { it.isNotBlank() }
        assertEquals(2, frames.size)
        val error = Json.parseToJsonElement(frames[1].removePrefix("data: ")) as JsonObject
        assertEquals(500, error["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        assertTrue(error["error"]!!.jsonObject["message"]!!.jsonPrimitive.content.contains("上游流式传输中断"))
    }

    @Test
    fun streamGenerateContentRejectsInvalidKeyWithGeminiEnvelope() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val response = client.post("/v1beta/models/gpt-test:streamGenerateContent?key=sk-wrong") {
            contentType(ContentType.Application.Json)
            setBody("""{"contents":[{"role":"user","parts":[{"text":"hi"}]}]}""")
        }

        assertEquals(HttpStatusCode.Unauthorized, response.status)
        assertTrue(response.bodyAsText().contains("\"status\":\"UNAUTHENTICATED\""))
    }

    @Test
    fun missingActionSuffixIsEnveloped() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val response = client.post("/v1beta/models/gpt-test") {
            contentType(ContentType.Application.Json)
            setBody("{}")
        }

        assertEquals(HttpStatusCode.NotFound, response.status)
        assertTrue(response.bodyAsText().contains("\"status\":\"NOT_FOUND\""))
    }
}
