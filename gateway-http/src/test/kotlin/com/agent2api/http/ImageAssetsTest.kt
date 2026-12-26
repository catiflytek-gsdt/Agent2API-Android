package com.agent2api.http

import com.agent2api.core.GatewayError
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 内联生成图片的下载令牌缓存：令牌形状、过期、LRU 淘汰与上限。 */
class ImageAssetsTest {

    @Before
    fun setUp() = ImageAssets.clear()

    @After
    fun tearDown() = ImageAssets.clear()

    private fun bytes(size: Int, fill: Byte = 7): ByteArray = ByteArray(size) { fill }

    @Test
    fun storesReadsAndReturnsHexTokens() {
        val stored = ImageAssets.Stored(bytes(3), "image/png")
        val ids = ImageAssets.store(listOf(stored), nowMs = 1_000, cap = 1_024)

        assertEquals(1, ids.size)
        assertTrue(ids[0].matches(Regex("[0-9a-f]{64}")))
        val read = ImageAssets.read(ids[0], nowMs = 1_000 + ImageAssets.TTL_MS - 1)
        assertNotNull(read)
        assertEquals("image/png", read!!.mime)
        assertTrue(bytes(3).contentEquals(read.bytes))
        assertNull(ImageAssets.read("f".repeat(64), nowMs = 1_000))
    }

    @Test
    fun expiresAfterOneHour() {
        val ids = ImageAssets.store(listOf(ImageAssets.Stored(bytes(3), "image/png")), nowMs = 1_000, cap = 1_024)
        assertEquals(1, ImageAssets.size())

        assertNull(ImageAssets.read(ids[0], nowMs = 1_000 + ImageAssets.TTL_MS))
        assertEquals(0, ImageAssets.size())
    }

    @Test
    fun evictsLeastRecentlyUsedWhenFull() {
        val a = ImageAssets.store(listOf(ImageAssets.Stored(bytes(6), "image/png")), nowMs = 0, cap = 10).single()
        val b = ImageAssets.store(listOf(ImageAssets.Stored(bytes(4), "image/png")), nowMs = 0, cap = 10).single()
        // 读一下 a：它变成「刚用过」，接下来该淘汰 b。
        assertNotNull(ImageAssets.read(a, nowMs = 0))
        val c = ImageAssets.store(listOf(ImageAssets.Stored(bytes(3), "image/png")), nowMs = 0, cap = 10).single()

        assertNull(ImageAssets.read(b, nowMs = 0))
        assertNotNull(ImageAssets.read(a, nowMs = 0))
        assertNotNull(ImageAssets.read(c, nowMs = 0))
        assertEquals(2, ImageAssets.size())
    }

    @Test
    fun rejectsBatchLargerThanCap() {
        val half = 1024L * 1024
        val error = try {
            ImageAssets.store(
                listOf(
                    ImageAssets.Stored(bytes(half.toInt()), "image/png"),
                    ImageAssets.Stored(bytes(half.toInt()), "image/png"),
                ),
                nowMs = 0,
                cap = half,
            )
            null
        } catch (e: GatewayError) {
            e
        }

        assertNotNull(error)
        assertEquals(503, error!!.status)
        assertEquals(
            "生成图片合计约 2.0 MiB 超过下载缓存上限（1 MiB），请改用 response_format=b64_json",
            error.message,
        )
    }

    @Test
    fun configuredCapFallsBackToDefaultForInvalidValues() {
        val mib = 1024L * 1024
        assertEquals(128 * mib, ImageAssets.configuredCapBytes(emptyMap()))
        assertEquals(16 * mib, ImageAssets.configuredCapBytes(mapOf(ImageAssets.ENV_CACHE_MB to "16")))
        assertEquals(8 * mib, ImageAssets.configuredCapBytes(mapOf(ImageAssets.ENV_CACHE_MB to "8")))
        assertEquals(4096 * mib, ImageAssets.configuredCapBytes(mapOf(ImageAssets.ENV_CACHE_MB to "4096")))
        assertEquals(128 * mib, ImageAssets.configuredCapBytes(mapOf(ImageAssets.ENV_CACHE_MB to "7")))
        assertEquals(128 * mib, ImageAssets.configuredCapBytes(mapOf(ImageAssets.ENV_CACHE_MB to "4097")))
        assertEquals(128 * mib, ImageAssets.configuredCapBytes(mapOf(ImageAssets.ENV_CACHE_MB to "abc")))
        assertEquals(128 * mib, ImageAssets.configuredCapBytes(mapOf(ImageAssets.ENV_CACHE_MB to " ")))
    }

    @Test
    fun formatMibMatchesRustOneDecimalFormatting() {
        assertEquals("0.0", formatMib(0))
        assertEquals("1.0", formatMib(1024L * 1024))
        assertEquals("1.5", formatMib(1536L * 1024))
        assertEquals("32.0", formatMib(32L * 1024 * 1024))
        // 四舍五入（不是截断）：0.06 MiB → 0.1。
        assertEquals("0.1", formatMib(64L * 1024))
    }
}
