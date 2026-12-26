package com.agent2api.http

import com.agent2api.core.str
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Base64

/** 生成图片归一：内联图片转下载链接、url 透传与安全校验、b64 回填、转码与失败文案。 */
class ImageOutputNormalizationTest {

    private class RecordingTranscoder(
        private val output: ByteArray,
        private val fail: Boolean = false,
    ) : ImageTranscoder {
        val calls = mutableListOf<Triple<Int, String, Int?>>()
        override fun transcode(bytes: ByteArray, target: String, jpegQuality: Int?): ByteArray {
            calls += Triple(bytes.size, target, jpegQuality)
            if (fail) throw IllegalStateException("boom")
            return output
        }
    }

    @Before
    fun setUp() = ImageAssets.clear()

    @After
    fun tearDown() = ImageAssets.clear()

    private fun withGenerator(
        provider: FakeProvider,
        deps: GatewayDeps = testDeps(provider = provider),
        block: suspend ApplicationTestBuilder.() -> Unit,
    ) = testApplication {
        application { gatewayModule(deps, ServerConfig()) }
        block()
    }

    private suspend fun ApplicationTestBuilder.generate(body: String): HttpResponse =
        client.post("/v1/images/generations") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody(body)
        }

    private suspend fun parse(response: HttpResponse): JsonObject = response.bodyAsText().let { text ->
        Json.parseToJsonElement(text).jsonObject
    }

    private fun errorMessage(body: String): String =
        Json.parseToJsonElement(body).jsonObject["error"]!!.jsonObject.str("message").orEmpty()

    private fun pngBytes(): ByteArray = Base64.getDecoder().decode(TINY_PNG_BASE64)

    private fun data(vararg entries: JsonObject, created: Long = 1_700_000_000): JsonObject = buildJsonObject {
        put("created", created)
        putJsonArray("data") { entries.forEach { add(it) } }
    }

    private fun urlEntry(url: String) = buildJsonObject { put("url", url) }

    @Test
    fun urlFormatPassesUpstreamLinkThrough() = withGenerator(FakeProvider().apply {
        imageGenerationResponse = data(
            buildJsonObject {
                put("url", "https://cdn.example.com/cat.png")
                put("revised_prompt", "一只橘猫")
            },
        )
    }) {
        val response = generate("""{"model":"gpt-test","prompt":"猫","response_format":"url"}""")

        assertEquals(HttpStatusCode.OK, response.status)
        val body = parse(response)
        assertEquals("1700000000", body["created"]!!.jsonPrimitive.content)
        val entry = body["data"]!!.jsonArray.single().jsonObject
        assertEquals("https://cdn.example.com/cat.png", entry.str("url"))
        assertEquals("一只橘猫", entry.str("revised_prompt"))
        assertNull(entry["b64_json"])
        assertNull(body["output_format"])
    }

    @Test
    fun urlFormatRewritesInlineImageToGatewayDownloadLink() = withGenerator(FakeProvider()) {
        val response = generate("""{"model":"gpt-test","prompt":"猫","response_format":"url"}""")

        assertEquals(HttpStatusCode.OK, response.status)
        val entry = parse(response)["data"]!!.jsonArray.single().jsonObject
        assertNull(entry["b64_json"])
        val link = entry.str("url")!!
        val id = Regex("^http://127\\.0\\.0\\.1:3065/v1/images/files/([0-9a-f]{64})$").find(link)?.groupValues?.get(1)
            ?: error("unexpected download link: $link")

        // 免鉴权下载，响应体为原始图片字节，并带私有缓存 / nosniff 头。
        val download = client.get("/v1/images/files/$id")
        assertEquals(HttpStatusCode.OK, download.status)
        assertArrayEquals(pngBytes(), download.bodyAsBytes())
        assertEquals("image/png", download.headers[HttpHeaders.ContentType])
        assertEquals("private, no-store", download.headers[HttpHeaders.CacheControl])
        assertEquals("nosniff", download.headers["X-Content-Type-Options"])

        // 伪造/不存在的令牌统一 404。
        val missing = client.get("/v1/images/files/${"0".repeat(64)}")
        assertEquals(HttpStatusCode.NotFound, missing.status)
        assertEquals("图片下载链接不存在或已过期", errorMessage(missing.bodyAsText()))
        val malformed = client.get("/v1/images/files/not-a-token")
        assertEquals(HttpStatusCode.NotFound, malformed.status)
    }

    @Test
    fun rejectsLinkWithCredentialsWhenPassingThrough() = withGenerator(FakeProvider().apply {
        imageGenerationResponse = data(urlEntry("https://user:pass@cdn.example.com/x.png"))
    }) {
        val response = generate("""{"model":"gpt-test","prompt":"猫","response_format":"url"}""")
        assertEquals(HttpStatusCode.BadGateway, response.status)
        assertEquals("上游返回的图片链接不符合安全要求", errorMessage(response.bodyAsText()))
    }

    @Test
    fun rejectsNonHttpSchemeWhenPassingThrough() = withGenerator(FakeProvider().apply {
        imageGenerationResponse = data(urlEntry("ftp://cdn.example.com/x.png"))
    }) {
        val response = generate("""{"model":"gpt-test","prompt":"猫","response_format":"url"}""")
        assertEquals(HttpStatusCode.BadGateway, response.status)
        assertEquals("上游返回的图片链接不符合安全要求", errorMessage(response.bodyAsText()))
    }

    @Test
    fun rejectsUnparsableLinkWhenPassingThrough() = withGenerator(FakeProvider().apply {
        imageGenerationResponse = data(urlEntry("not a url"))
    }) {
        val response = generate("""{"model":"gpt-test","prompt":"猫","response_format":"url"}""")
        assertEquals(HttpStatusCode.BadGateway, response.status)
        assertEquals("上游返回了无效图片链接", errorMessage(response.bodyAsText()))
    }

    @Test
    fun downloadsUpstreamUrlWhenB64Requested() {
        val fetcher = FakeImageFetcher().apply { responder = { pngBytes() } }
        val provider = FakeProvider().apply {
            imageGenerationResponse = data(urlEntry("https://cdn.example.com/x.png"))
        }
        withGenerator(provider, testDeps(provider = provider, fetcher = fetcher)) {
            val response = generate("""{"model":"gpt-test","prompt":"猫"}""")

            assertEquals(HttpStatusCode.OK, response.status)
            val entry = parse(response)["data"]!!.jsonArray.single().jsonObject
            assertEquals(TINY_PNG_BASE64, entry.str("b64_json"))
            assertNull(entry["url"])
            assertEquals(listOf("https://cdn.example.com/x.png"), fetcher.requested)
        }
    }

    @Test
    fun failsWhenUpstreamReturnsNoData() = withGenerator(FakeProvider().apply {
        imageGenerationResponse = buildJsonObject { put("created", 1_700_000_000) }
    }) {
        val response = generate("""{"model":"gpt-test","prompt":"猫"}""")
        assertEquals(HttpStatusCode.BadGateway, response.status)
        assertEquals("上游没有返回图片数据", errorMessage(response.bodyAsText()))
    }

    @Test
    fun failsWhenUpstreamReturnsFewerImagesThanRequested() = withGenerator(FakeProvider()) {
        val response = generate("""{"model":"gpt-test","prompt":"猫","n":2}""")
        assertEquals(HttpStatusCode.BadGateway, response.status)
        assertEquals("请求 2 张图片，上游仅返回 1 张，未重复调用生图", errorMessage(response.bodyAsText()))
    }

    @Test
    fun transcodesToJpegWithQuality() {
        val transcoder = RecordingTranscoder("JPEGBYTES".toByteArray())
        withGenerator(FakeProvider(), testDeps(transcoder = transcoder)) {
            val response = generate(
                """{"model":"gpt-test","prompt":"猫","output_format":"jpeg","output_compression":70}""",
            )

            assertEquals(HttpStatusCode.OK, response.status)
            val body = parse(response)
            assertEquals("jpeg", body.str("output_format"))
            val entry = body["data"]!!.jsonArray.single().jsonObject
            assertEquals(Base64.getEncoder().encodeToString("JPEGBYTES".toByteArray()), entry.str("b64_json"))
            assertEquals(listOf(Triple(pngBytes().size, "jpeg", 70 as Int?)), transcoder.calls)
        }
    }

    @Test
    fun failsWhenTranscoderIsMissingForJpeg() = withGenerator(FakeProvider()) {
        val response = generate("""{"model":"gpt-test","prompt":"猫","output_format":"jpeg"}""")
        assertEquals(HttpStatusCode.BadGateway, response.status)
        assertEquals("生成图片 JPEG 编码失败", errorMessage(response.bodyAsText()))
    }

    @Test
    fun failsWhenTranscoderThrows() {
        val transcoder = RecordingTranscoder(ByteArray(0), fail = true)
        withGenerator(FakeProvider(), testDeps(transcoder = transcoder)) {
            val response = generate("""{"model":"gpt-test","prompt":"猫","output_format":"webp"}""")
            assertEquals(HttpStatusCode.BadGateway, response.status)
            assertEquals("生成图片编码失败", errorMessage(response.bodyAsText()))
        }
    }

    @Test
    fun rejectsNonImageBytes() = withGenerator(FakeProvider().apply {
        imageGenerationResponse = data(
            buildJsonObject { put("b64_json", Base64.getEncoder().encodeToString("hello world".toByteArray())) },
        )
    }) {
        val response = generate("""{"model":"gpt-test","prompt":"猫"}""")
        assertEquals(HttpStatusCode.BadGateway, response.status)
        assertEquals("上游返回的内容不是有效图片", errorMessage(response.bodyAsText()))
    }

    @Test
    fun rejectsImageFormatOutsidePngJpegWebp() = withGenerator(FakeProvider().apply {
        imageGenerationResponse = data(
            buildJsonObject {
                val gif = "GIF89a".toByteArray() + ByteArray(16)
                put("b64_json", Base64.getEncoder().encodeToString(gif))
            },
        )
    }) {
        val response = generate("""{"model":"gpt-test","prompt":"猫"}""")
        assertEquals(HttpStatusCode.BadGateway, response.status)
        assertEquals("上游返回了不支持的图片编码（仅支持 png、jpeg、webp）", errorMessage(response.bodyAsText()))
    }

    @Test
    fun passesWebpThroughAndEchoesActualFormat() = withGenerator(FakeProvider().apply {
        imageGenerationResponse = data(buildJsonObject { put("b64_json", TINY_WEBP_BASE64) })
    }) {
        val response = generate("""{"model":"gpt-test","prompt":"猫"}""")
        assertEquals(HttpStatusCode.OK, response.status)
        val body = parse(response)
        assertEquals("webp", body.str("output_format"))
        assertEquals(TINY_WEBP_BASE64, body["data"]!!.jsonArray.single().jsonObject.str("b64_json"))
    }

    @Test
    fun rejectsInvalidBase64() = withGenerator(FakeProvider().apply {
        imageGenerationResponse = data(buildJsonObject { put("b64_json", "not-base64!!") })
    }) {
        val response = generate("""{"model":"gpt-test","prompt":"猫"}""")
        assertEquals(HttpStatusCode.BadGateway, response.status)
        assertEquals("上游生成图片不是有效 base64", errorMessage(response.bodyAsText()))
    }

    @Test
    fun rejectsHostHeaderWithPath() = withGenerator(FakeProvider()) {
        val response = client.post("/v1/images/generations") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            header(HttpHeaders.Host, "evil.example.com/path")
            setBody("""{"model":"gpt-test","prompt":"猫","response_format":"url"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals("Host 不是有效的网关地址", errorMessage(response.bodyAsText()))
    }

    @Test
    fun realPngBytesPassThroughUnchanged() {
        withGenerator(FakeProvider()) {
            val response = generate("""{"model":"gpt-test","prompt":"猫"}""")
            assertEquals(HttpStatusCode.OK, response.status)
            val entry = parse(response)["data"]!!.jsonArray.single().jsonObject
            assertTrue(pngBytes().isNotEmpty())
            assertEquals(TINY_PNG_BASE64, entry.str("b64_json"))
        }
    }
}
