package com.agent2api.http

import com.agent2api.core.GatewayError
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException

/** 参考图外链安全下载器：地址判定、无凭证请求、重定向与大小上限。 */
class SafeImageDownloaderTest {

    private val loopback: (String) -> List<InetAddress> = { listOf(InetAddress.getByName("127.0.0.1")) }
    private val allowAll: (InetAddress) -> Boolean = { true }

    private fun assertDownloadFails(downloader: ImageFetcher, url: String): String = runBlocking {
        val error = try {
            downloader.fetch(url)
            throw AssertionError("应当失败：$url")
        } catch (error: GatewayError) {
            error
        }
        assertEquals(502, error.status)
        assertEquals("image_generation_error", error.code)
        error.message.orEmpty()
    }

    private fun MockWebServer.target(path: String): String =
        url(path).newBuilder().host("images.test").build().toString()

    @Test
    fun publicAddressPolicyMatchesDesktopRules() {
        val public = listOf("8.8.8.8", "1.1.1.1", "172.32.0.1", "100.128.0.1", "2606:4700:4700::1111", "2001:4860:4860::8888")
        for (address in public) {
            assertTrue("应为公网地址：$address", isPublicAddress(InetAddress.getByName(address)))
        }
        val private = listOf(
            "10.0.0.1", "172.16.0.1", "172.31.255.255", "192.168.1.1", "127.0.0.1", "169.254.1.1", "0.0.0.0",
            "224.0.0.1", "100.64.0.1", "198.18.0.1", "192.0.2.1", "198.51.100.1", "203.0.113.1", "255.255.255.255",
            "::1", "::", "fe80::1", "fc00::1", "fd12::1", "2001:db8::1", "ff02::1",
        )
        for (address in private) {
            assertFalse("不应视为公网地址：$address", isPublicAddress(InetAddress.getByName(address)))
        }
    }

    @Test
    fun rejectsNonPublicResolvedAddressBeforeConnecting() {
        val downloader = SafeImageDownloader(resolver = { listOf(InetAddress.getByName("10.0.0.7")) })
        assertEquals("拒绝从本机或内网地址下载上游图片", assertDownloadFails(downloader, "http://images.test/a.png"))
    }

    @Test
    fun rejectsUnresolvableHost() {
        val downloader = SafeImageDownloader(resolver = { throw UnknownHostException("no such host") })
        assertEquals("无法解析上游图片下载主机", assertDownloadFails(downloader, "http://images.test/a.png"))
    }

    @Test
    fun rejectsCredentialedOrNonHttpLinks() {
        val downloader = SafeImageDownloader(resolver = loopback, addressAllowed = allowAll)
        assertEquals(
            "上游图片链接的协议或凭证不符合安全要求",
            assertDownloadFails(downloader, "http://user:pass@images.test/a.png"),
        )
        assertEquals(
            "上游图片链接的协议或凭证不符合安全要求",
            assertDownloadFails(downloader, "ftp://images.test/a.png"),
        )
        assertEquals("上游图片链接缺少主机", assertDownloadFails(downloader, "http:///a.png"))
    }

    @Test
    fun downloadsWithoutAccountCredentials() {
        val server = MockWebServer()
        server.start()
        try {
            val payload = byteArrayOf(1, 2, 3, 4, 5)
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(payload)))
            val downloader = SafeImageDownloader(resolver = loopback, addressAllowed = allowAll)
            val bytes = runBlocking { downloader.fetch(server.target("/a.png?token=x")) }
            assertArrayEquals(payload, bytes)
            val recorded = server.takeRequest()
            assertEquals("/a.png?token=x", recorded.path)
            assertEquals("GET", recorded.method)
            assertEquals(null, recorded.getHeader("Authorization"))
            assertEquals(null, recorded.getHeader("Cookie"))
            assertEquals(1, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun followsRedirectsUpToTheLimit() {
        val server = MockWebServer()
        server.start()
        try {
            val payload = byteArrayOf(9, 8, 7)
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/next.png"))
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(payload)))
            val downloader = SafeImageDownloader(resolver = loopback, addressAllowed = allowAll)
            val bytes = runBlocking { downloader.fetch(server.target("/a.png")) }
            assertArrayEquals(payload, bytes)
            assertEquals("/a.png", server.takeRequest().path)
            assertEquals("/next.png", server.takeRequest().path)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun redirectLoopIsCapped() {
        val server = MockWebServer()
        server.start()
        try {
            repeat(6) { server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/loop.png")) }
            val downloader = SafeImageDownloader(resolver = loopback, addressAllowed = allowAll)
            assertEquals("生成图片下载跳转次数超限", assertDownloadFails(downloader, server.target("/loop.png")))
            assertEquals(5, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun redirectWithoutLocationFails() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(301))
            val downloader = SafeImageDownloader(resolver = loopback, addressAllowed = allowAll)
            assertEquals("图片下载跳转缺少 Location", assertDownloadFails(downloader, server.target("/a.png")))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun nonSuccessStatusFails() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(404).setBody("missing"))
            val downloader = SafeImageDownloader(resolver = loopback, addressAllowed = allowAll)
            assertEquals("下载生成图片失败（HTTP 404）", assertDownloadFails(downloader, server.target("/a.png")))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun oversizedBodyIsRejectedByDeclaredAndStreamedLength() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(ByteArray(100))))
            val byLength = SafeImageDownloader(resolver = loopback, addressAllowed = allowAll, maxBytes = 64)
            assertEquals("生成图片超过 64 字节 下载上限", assertDownloadFails(byLength, server.target("/a.png")))

            server.enqueue(MockResponse().setResponseCode(200).setChunkedBody(Buffer().write(ByteArray(100)), 16))
            val byStream = SafeImageDownloader(resolver = loopback, addressAllowed = allowAll, maxBytes = 64)
            assertEquals("生成图片超过 64 字节 下载上限", assertDownloadFails(byStream, server.target("/b.png")))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun defaultLimitIs32MiB() {
        assertEquals(32 * 1024 * 1024, SafeImageDownloader.MAX_DOWNLOAD_BYTES)
        assertEquals("32 MiB", formatLimit(SafeImageDownloader.MAX_DOWNLOAD_BYTES))
    }
}
