package com.agent2api.http

import com.agent2api.provider.UpstreamErrorClass
import com.agent2api.provider.UpstreamException
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 语音转写：multipart 解析、字段校验、文件透传与 501 回退。 */
class TranscriptionsTest {

    private val boundary = "test-boundary-42"

    private fun form(fields: List<Pair<String, String>>, file: ByteArray?): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        fun line(text: String) = out.write((text + "\r\n").toByteArray(Charsets.ISO_8859_1))
        fields.forEach { (name, value) ->
            line("--$boundary")
            line("Content-Disposition: form-data; name=\"$name\"")
            line("")
            line(value)
        }
        if (file != null) {
            line("--$boundary")
            line("Content-Disposition: form-data; name=\"file\"; filename=\"clip.mp3\"")
            line("Content-Type: audio/mpeg")
            line("")
            out.write(file)
            line("")
        }
        line("--$boundary--")
        line("")
        return out.toByteArray()
    }

    private fun HttpRequestBuilder.sendForm(fields: List<Pair<String, String>>, file: ByteArray?) {
        header("x-api-key", "sk-test")
        header("Content-Type", "multipart/form-data; boundary=$boundary")
        setBody(form(fields, file))
    }

    @Test
    fun transcribesAndPassesThroughUpstreamResponse() = testApplication {
        val stats = RecordingStats()
        val provider = FakeProvider()
        application { gatewayModule(testDeps(provider = provider, stats = stats), ServerConfig()) }

        val file = byteArrayOf(0x49, 0x44, 0x33, 0x04, 0x00, 0x01)
        val response = client.post("/v1/audio/transcriptions") {
            sendForm(listOf("model" to "gpt-test"), file)
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertArrayEquals(provider.transcriptionBytes, response.bodyAsBytes())
        assertTrue(response.headers["Content-Type"]!!.startsWith("application/json"))
        assertEquals("audio_transcription", stats.stats.single().protocol)

        val request = provider.lastTranscriptionRequest!!
        assertEquals("gpt-test", (request.fields["model"] as JsonPrimitive).content)
        assertEquals("json", (request.fields["response_format"] as JsonPrimitive).content)
        assertArrayEquals(file, request.file.bytes)
        assertEquals("clip.mp3", request.file.filename)
        assertEquals("audio/mpeg", request.file.contentType)
    }

    @Test
    fun textFormatFallsBackToTextMime() = testApplication {
        val provider = FakeProvider()
        provider.transcriptionContentType = null
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1/audio/transcriptions") {
            sendForm(
                listOf("model" to "gpt-test", "response_format" to "text", "language" to "zh"),
                byteArrayOf(1, 2, 3),
            )
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.headers["Content-Type"]!!.startsWith("text/plain"))
        assertEquals("zh", (provider.lastTranscriptionRequest!!.fields["language"] as JsonPrimitive).content)
    }

    @Test
    fun rejectsMissingOrEmptyFile() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val missing = client.post("/v1/audio/transcriptions") {
            sendForm(listOf("model" to "gpt-test"), null)
        }
        assertEquals(HttpStatusCode.BadRequest, missing.status)

        val empty = client.post("/v1/audio/transcriptions") {
            sendForm(listOf("model" to "gpt-test"), ByteArray(0))
        }
        assertEquals(HttpStatusCode.BadRequest, empty.status)
    }

    @Test
    fun rejectsInvalidFields() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        suspend fun status(fields: List<Pair<String, String>>): HttpStatusCode =
            client.post("/v1/audio/transcriptions") { sendForm(fields, byteArrayOf(1)) }.status

        assertEquals(HttpStatusCode.BadRequest, status(emptyList()))
        assertEquals(HttpStatusCode.BadRequest, status(listOf("model" to "gpt-test", "response_format" to "yaml")))
        assertEquals(HttpStatusCode.BadRequest, status(listOf("model" to "gpt-test", "temperature" to "1.5")))
        assertEquals(HttpStatusCode.BadRequest, status(listOf("model" to "gpt-test", "language" to "大".repeat(65))))
        assertEquals(HttpStatusCode.BadRequest, status(listOf("model" to "gpt-test", "prompt" to "长".repeat(1025))))
        assertEquals(
            HttpStatusCode.BadRequest,
            status(listOf("model" to "gpt-test", "timestamp_granularities" to "word")),
        )
    }

    @Test
    fun unsupportedProviderReturns501() = testApplication {
        val provider = FakeProvider()
        provider.transcriptionSupported = false
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1/audio/transcriptions") {
            sendForm(listOf("model" to "gpt-test"), byteArrayOf(1))
        }

        assertEquals(HttpStatusCode.NotImplemented, response.status)
        assertTrue(response.bodyAsText().contains("not_implemented"))
    }

    @Test
    fun requiresMultipartAndApiKey() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val noKey = client.post("/v1/audio/transcriptions") {
            header("Content-Type", "multipart/form-data; boundary=$boundary")
            setBody(form(listOf("model" to "gpt-test"), byteArrayOf(1)))
        }
        assertEquals(HttpStatusCode.Unauthorized, noKey.status)

        val notMultipart = client.post("/v1/audio/transcriptions") {
            header("x-api-key", "sk-test")
            header("Content-Type", "application/json")
            setBody("""{"model":"gpt-test"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, notMultipart.status)
    }

    @Test
    fun failsOverToNextAccountOnQuota() = testApplication {
        val provider = FakeProvider()
        provider.classify = { status, _ -> UpstreamErrorClass.QuotaLimited(status = status, message = "quota") }
        val cooldowns = com.agent2api.core.InMemoryCooldownStore()
        val deps = testDeps(
            accounts = FakeAccountStore(listOf(account(1, 0), account(2, 1))),
            provider = provider,
            cooldowns = cooldowns,
        )
        provider.failures[1L] = UpstreamException(429, "quota")
        application { gatewayModule(deps, ServerConfig()) }

        val response = client.post("/v1/audio/transcriptions") {
            sendForm(listOf("model" to "gpt-test"), byteArrayOf(1))
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(listOf(1L, 2L), provider.transcriptionAccounts)
        assertTrue(cooldowns.isCooling(1L, "gpt-upstream", 1_700_000_000_000))
    }

    @Test
    fun upstreamErrorIsPassedThrough() = testApplication {
        val provider = FakeProvider()
        provider.failures[1L] = UpstreamException(400, """{"error":{"message":"bad audio"}}""")
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1/audio/transcriptions") {
            sendForm(listOf("model" to "gpt-test"), byteArrayOf(1))
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertTrue(response.bodyAsText().contains("bad audio"))
    }

    @Test
    fun translationsReuseTheSamePipeline() = testApplication {
        val stats = RecordingStats()
        val provider = FakeProvider()
        application { gatewayModule(testDeps(provider = provider, stats = stats), ServerConfig()) }

        val response = client.post("/v1/audio/translations") {
            sendForm(listOf("model" to "gpt-test", "prompt" to "翻译成英文"), byteArrayOf(9, 8, 7))
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertArrayEquals(provider.transcriptionBytes, response.bodyAsBytes())
        assertEquals("audio_translation", stats.stats.single().protocol)
    }

    @Test
    fun translationsRejectLanguageField() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val response = client.post("/v1/audio/translations") {
            sendForm(listOf("model" to "gpt-test", "language" to "zh"), byteArrayOf(1))
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertTrue(response.bodyAsText().contains("当前语音翻译不支持参数 language"))
    }

    @Test
    fun translationsReturn501WhenUnsupported() = testApplication {
        val provider = FakeProvider()
        provider.transcriptionSupported = false
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1/audio/translations") {
            sendForm(listOf("model" to "gpt-test"), byteArrayOf(1))
        }

        assertEquals(HttpStatusCode.NotImplemented, response.status)
    }
}
