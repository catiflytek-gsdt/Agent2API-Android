package com.agent2api.http

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ollama 兼容探针：/api/version、/api/tags、/api/ps、/api/show。 */
class OllamaEndpointsTest {

    @Test
    fun versionReportsCompatVersion() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }
        val response = client.get("/api/version")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("""{"version":"0.12.0"}""", response.bodyAsText())
    }

    @Test
    fun psReturnsEmptyModels() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }
        assertEquals("""{"models":[]}""", client.get("/api/ps").bodyAsText())
    }

    @Test
    fun tagsListCatalogModels() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }
        val body = client.get("/api/tags").bodyAsText()
        assertTrue(body.contains("\"name\":\"gpt-test\""))
        assertTrue(body.contains("\"family\":\"gpt\""))
        assertTrue(body.contains("\"format\":\"gguf\""))
    }

    @Test
    fun tagsRespectKeyModelScope() = testApplication {
        val deps = testDeps(
            keys = listOf(ApiKeyRecord(id = 7, name = "限定 Key", key = "sk-scope", scopeModels = listOf("other-model"))),
        )
        application { gatewayModule(deps, ServerConfig()) }
        val scoped = client.get("/api/tags") { header("x-api-key", "sk-scope") }.bodyAsText()
        assertFalse(scoped.contains("gpt-test"))
        val anonymous = client.get("/api/tags").bodyAsText()
        assertTrue(anonymous.contains("gpt-test"))
    }

    @Test
    fun showDescribesModel() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }
        val response = client.post("/api/show") {
            contentType(ContentType.Application.Json)
            setBody("""{"model":"gpt-test"}""")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains("\"capabilities\":[\"completion\",\"tools\"]"))
        assertTrue(body.contains("\"gpt.context_length\":128000"))
        assertTrue(body.contains("\"gateway_model\":true"))
    }

    @Test
    fun showRequiresModelName() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }
        val response = client.post("/api/show") {
            contentType(ContentType.Application.Json)
            setBody("""{"name":""}""")
        }
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertTrue(response.bodyAsText().contains("model is required"))
    }

    // ── /api/chat：Ollama 原生对话 ──

    @Test
    fun chatReturnsNonStreamResponse() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }
        val response = client.post("/api/chat") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","stream":false,"messages":[{"role":"user","content":"hi"}]}""")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains("\"message\":{\"role\":\"assistant\",\"content\":\"hello\"}"))
        assertTrue(body.contains("\"done\":true"))
        assertTrue(body.contains("\"done_reason\":\"stop\""))
        assertTrue(body.contains("\"prompt_eval_count\":3"))
        assertTrue(body.contains("\"eval_count\":5"))
    }

    @Test
    fun chatStreamsNdjsonByDefault() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }
        val response = client.post("/api/chat") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","messages":[{"role":"user","content":"hi"}]}""")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        val frames = response.bodyAsText().lines().filter { it.isNotBlank() }
        assertTrue(frames.size >= 2)
        assertTrue(frames.first().contains("\"content\":\"hi\""))
        assertTrue(frames.last().contains("\"done\":true"))
    }

    @Test
    fun chatRequiresMessages() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }
        val response = client.post("/api/chat") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun chatRequiresApiKey() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }
        val response = client.post("/api/chat") {
            contentType(ContentType.Application.Json)
            setBody("""{"model":"gpt-test","messages":[{"role":"user","content":"hi"}]}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    // ── /api/generate：Ollama 单轮补全 ──

    @Test
    fun generateReturnsNonStreamResponse() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }
        val response = client.post("/api/generate") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","stream":false,"prompt":"hi","system":"be brief"}""")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains("\"response\":\"hello\""))
        assertTrue(body.contains("\"done\":true"))
        assertTrue(body.contains("\"done_reason\":\"stop\""))
        assertTrue(body.contains("\"prompt_eval_count\":3"))
        assertTrue(body.contains("\"eval_count\":5"))
        assertFalse(body.contains("\"message\""))
    }

    @Test
    fun generateStreamsNdjsonByDefault() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }
        val response = client.post("/api/generate") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","prompt":"hi"}""")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        val frames = response.bodyAsText().lines().filter { it.isNotBlank() }
        assertTrue(frames.size >= 2)
        assertTrue(frames.first().contains("\"response\":\"hi\""))
        assertTrue(frames.last().contains("\"done\":true"))
        assertFalse(response.bodyAsText().contains("\"message\""))
    }

    @Test
    fun generateRequiresPrompt() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }
        val response = client.post("/api/generate") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertTrue(response.bodyAsText().contains("prompt is required"))
    }

    @Test
    fun generateRequiresApiKey() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }
        val response = client.post("/api/generate") {
            contentType(ContentType.Application.Json)
            setBody("""{"model":"gpt-test","prompt":"hi"}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun generateRequestTranslatesPromptSystemImagesAndFormat() {
        val endpoints = OllamaEndpoints(testDeps(), ServerConfig())
        val req = Json.parseToJsonElement(
            """{"model":"gpt-test","prompt":"看图说话","system":"你是助手","images":["aGVsbG8="],"format":"json","options":{"temperature":0.2,"num_predict":64,"top_p":0.9,"stop":["END"]}}""",
        ).jsonObject
        val body = endpoints.ollamaGenerateToChat(req, stream = false)
        val messages = body["messages"]!!.jsonArray
        assertEquals(2, messages.size)
        assertEquals("system", messages[0].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("你是助手", messages[0].jsonObject["content"]!!.jsonPrimitive.content)
        val user = messages[1].jsonObject
        assertEquals("user", user["role"]!!.jsonPrimitive.content)
        val parts = user["content"]!!.jsonArray
        assertEquals("text", parts[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("看图说话", parts[0].jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals("image_url", parts[1].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("data:image/png;base64,aGVsbG8=", parts[1].jsonObject["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content)
        assertEquals("json_object", body["response_format"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("0.2", body["temperature"]!!.jsonPrimitive.content)
        assertEquals("64", body["max_tokens"]!!.jsonPrimitive.content)
        assertEquals("0.9", body["top_p"]!!.jsonPrimitive.content)
        assertEquals("false", body["stream"]!!.jsonPrimitive.content)
    }

    @Test
    fun generateSchemaFormatMapsToJsonSchema() {
        val endpoints = OllamaEndpoints(testDeps(), ServerConfig())
        val req = Json.parseToJsonElement(
            """{"model":"m","prompt":"p","format":{"type":"object","properties":{"a":{"type":"string"}}}}""",
        ).jsonObject
        val body = endpoints.ollamaGenerateToChat(req, stream = false)
        val rf = body["response_format"]!!.jsonObject
        assertEquals("json_schema", rf["type"]!!.jsonPrimitive.content)
        val schema = rf["json_schema"]!!.jsonObject
        assertEquals("response", schema["name"]!!.jsonPrimitive.content)
        assertEquals("object", schema["schema"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("p", body["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonPrimitive.content)
    }
}
