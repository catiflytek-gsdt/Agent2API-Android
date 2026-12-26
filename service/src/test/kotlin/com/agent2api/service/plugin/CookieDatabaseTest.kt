package com.agent2api.service.plugin

import java.util.Base64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 库库客户端 Cookie 库的导入规则：预备校验（base64 + SQLite 头）与行级校验
 * （域名收敛、同名去重、明文可打印、必须带 BDUSS）。用例对齐桌面端
 * `cookie_file.rs` / `kuku.rs` 的拒绝路径。
 */
class CookieDatabaseTest {

    private fun sqliteBytes(payload: String = ""): ByteArray =
        "SQLite format 3\u0000".toByteArray(Charsets.ISO_8859_1) + payload.toByteArray()

    private fun source(bytes: ByteArray): JsonObject = buildJsonObject {
        put("provider", "kuku")
        put(
            "source",
            buildJsonObject {
                put("kind", "file_base64")
                put("content", Base64.getEncoder().encodeToString(bytes))
            },
        )
    }

    @Test
    fun prepareAcceptsSqliteHeader() {
        val prepared = CookieDatabase.prepare(source(sqliteBytes("payload")))
        assertEquals("SQLite format 3\u0000payload".length, prepared.size)
        assertEquals('S'.code.toByte(), prepared[0])
    }

    @Test
    fun prepareRejectsNonSqliteFile() {
        try {
            CookieDatabase.prepare(source("not a database".toByteArray()))
            fail("应拒绝非 SQLite 文件")
        } catch (error: CookieDatabase.CookieFileException) {
            assertTrue(error.message.orEmpty().contains("SQLite"))
        }
    }

    @Test
    fun prepareRejectsUnsupportedKind() {
        val params = buildJsonObject {
            put(
                "source",
                buildJsonObject {
                    put("kind", "file_path")
                    put("content", "")
                },
            )
        }
        try {
            CookieDatabase.prepare(params)
            fail("应拒绝非 file_base64 来源")
        } catch (error: CookieDatabase.CookieFileException) {
            assertTrue(error.message.orEmpty().contains("file_base64"))
        }
    }

    private fun row(name: String, value: String, host: String = ".baidu.com", encrypted: Boolean = false) =
        CookieDatabase.Row(name = name, value = value, hostKey = host, path = "/", encrypted = encrypted)

    @Test
    fun viewNormalisesDomainAndKeepsBduss() {
        val view = CookieDatabase.view(listOf(row("BDUSS", "abc123"), row("STOKEN", "tok", host = "passport.baidu.com")))
        val cookies = view["cookies"] as kotlinx.serialization.json.JsonArray
        assertEquals(2, cookies.size)
        val first = cookies[0] as JsonObject
        assertEquals("baidu.com", (first["domain"] as JsonPrimitive).content)
        assertEquals("abc123", (first["value"] as JsonPrimitive).content)
    }

    @Test
    fun viewRejectsForeignDomain() {
        try {
            CookieDatabase.view(listOf(row("BDUSS", "abc", host = ".example.com")))
            fail("应拒绝非百度域名")
        } catch (error: CookieDatabase.CookieFileException) {
            assertTrue(error.message.orEmpty().contains(".example.com"))
        }
    }

    @Test
    fun viewRejectsDuplicateNamesWithDifferentValues() {
        try {
            CookieDatabase.view(listOf(row("BDUSS", "one"), row("BDUSS", "two")))
            fail("应拒绝同名不同值")
        } catch (error: CookieDatabase.CookieFileException) {
            assertTrue(error.message.orEmpty().contains("同名"))
        }
    }

    @Test
    fun viewRejectsControlCharacters() {
        try {
            CookieDatabase.view(listOf(row("BDUSS", "abc\u0007")))
            fail("应拒绝含控制字符的 Cookie")
        } catch (error: CookieDatabase.CookieFileException) {
            assertTrue(error.message.orEmpty().contains("不可用字符"))
        }
    }

    @Test
    fun viewExplainsEncryptedStorage() {
        try {
            CookieDatabase.view(listOf(row("BDUSS", "", encrypted = true)))
            fail("加密存储应给出明确文案")
        } catch (error: CookieDatabase.CookieFileException) {
            assertTrue(error.message.orEmpty().contains("加密格式"))
        }
    }

    @Test
    fun viewRequiresBduss() {
        try {
            CookieDatabase.view(listOf(row("STOKEN", "tok")))
            fail("缺少 BDUSS 应拒绝")
        } catch (error: CookieDatabase.CookieFileException) {
            assertTrue(error.message.orEmpty().contains("BDUSS"))
        }
    }

    @Test
    fun viewRejectsTooManyCookies() {
        val rows = (0 until 129).map { index ->
            if (index == 0) row("BDUSS", "head") else row("EXTRA_$index", "value$index")
        }
        try {
            CookieDatabase.view(rows)
            fail("超过 128 条应拒绝")
        } catch (error: CookieDatabase.CookieFileException) {
            assertTrue(error.message.orEmpty().contains("128"))
        }
    }
}
