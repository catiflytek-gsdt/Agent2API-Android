package com.agent2api.service.plugin

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 库库（kuku）官方客户端 Cookie 数据库的导入。
 *
 * 与桌面端 `plugin_host/wasm/cookie_file.rs` + `desktop_credentials/kuku.rs` 对齐：
 * - 用户在系统文件选择器里挑出客户端的 `.db`，宿主只把它当数据库读一遍；
 * - `account.normalize` 的 `source.kind=file_base64` 触发预备（[prepare]），
 *   base64 解码后必须是以 `SQLite format 3\0` 开头的库文件，且不超过 32 MiB；
 * - 插件随后调 `resource.cookie-file.take` 一次性取走 Cookie 列表（[parse]），
 *   取过就作废，插件永远看不到原始库文件字节。
 *
 * 只导出 BDUSS 一系的明文 Cookie：客户端新版本已改为加密存储，遇到加密行按桌面端
 * 同样的文案提示用户改用网页登录或粘贴 Cookie。
 */
object CookieDatabase {

    /** 与 `WasmSpec.HOST_CAPABILITIES` 中的能力名一致。 */
    const val CAPABILITY = "resources.cookie-file.v1"

    /** 桌面端只允许库库声明这条能力（`manifest.rs` 的 provider 限制）。 */
    const val PROVIDER = "kuku"

    private const val MAX_BYTES = 32 * 1024 * 1024
    private const val MAX_ROWS = 256
    private const val MAX_COOKIES = 128
    private const val MAX_VALUE = 8192
    private val HEADER = "SQLite format 3\u0000".toByteArray(Charsets.ISO_8859_1)

    /** 库库客户端会把 Baidu 系 Cookie 存在这些名字下（与桌面端 SQL 的 IN 列表一致）。 */
    private val NAMES = setOf(
        "BDUSS", "BDUSS_BFESS", "STOKEN", "PTOKEN", "PTOKEN_BFESS", "BAIDUID",
        "BAIDUID_BFESS", "PANPSC", "BIDUPSID", "PSTM", "PASS_STOKEN",
    )

    private const val SQL = "SELECT name, value, host_key, path, encrypted_value FROM cookies " +
        "WHERE (host_key = 'baidu.com' OR host_key = '.baidu.com' OR host_key LIKE '%.baidu.com') " +
        "AND path = '/' AND name COLLATE NOCASE IN " +
        "('BDUSS','BDUSS_BFESS','STOKEN','PTOKEN','PTOKEN_BFESS','BAIDUID','BAIDUID_BFESS','PANPSC','BIDUPSID','PSTM','PASS_STOKEN') " +
        "LIMIT ${MAX_ROWS + 1}"

    /** 数据库里读出的一行（供纯函数 [view] 校验与变换）。 */
    data class Row(
        val name: String,
        val value: String,
        val hostKey: String,
        val path: String,
        val encrypted: Boolean,
    )

    /** 导入失败；文案与桌面端保持一致，[code] 走插件的 `desktop_credentials_unavailable` 语义。 */
    class CookieFileException(
        message: String,
        val code: String = "desktop_credentials_unavailable",
    ) : IllegalArgumentException(message)

    /**
     * `account.normalize` 的预备步骤：校验 `source.kind`、base64 与 SQLite 头。
     * 通过后把原始字节交给会话，插件调用 `resource.cookie-file.take` 时再解析。
     */
    fun prepare(params: JsonObject?): ByteArray {
        val source = params?.get("source") as? JsonObject
            ?: throw CookieFileException("选择库库客户端的 Cookie 数据库文件（.db）后重试", code = "invalid")
        val kind = (source["kind"] as? JsonPrimitive)?.content.orEmpty()
        if (kind != "file_base64") throw CookieFileException("不支持的导入来源：$kind（只接受 file_base64）", code = "invalid")
        val encoded = (source["content"] as? JsonPrimitive)?.content.orEmpty()
        val raw = try {
            Base64.getDecoder().decode(encoded)
        } catch (error: IllegalArgumentException) {
            throw CookieFileException("Cookie 数据库文件不是有效的 base64", code = "invalid")
        }
        if (raw.size > MAX_BYTES) throw CookieFileException("Cookie 数据库超过 32 MiB", code = "invalid")
        if (raw.size <= HEADER.size || !raw.copyOfRange(0, HEADER.size).contentEquals(HEADER)) {
            throw CookieFileException("这不是库库客户端的 Cookie 数据库（SQLite）文件", code = "invalid")
        }
        return raw
    }

    /** 把原始库文件落到临时路径只读打开，读出 Cookie 行后交给 [view] 校验。 */
    fun parse(raw: ByteArray, context: Context?): JsonObject {
        val directory = context?.cacheDir ?: throw CookieFileException("宿主缺少临时目录，无法读取 Cookie 数据库", code = "invalid")
        val file = File.createTempFile("kuku-cookies-", ".db", directory)
        try {
            file.writeBytes(raw)
            val database = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
            try {
                database.rawQuery("PRAGMA query_only=ON", null).use { it.moveToFirst() }
                database.rawQuery("PRAGMA trusted_schema=OFF", null).use { it.moveToFirst() }
                val rows = buildList {
                    database.rawQuery(SQL, null).use { cursor ->
                        if (cursor.count > MAX_ROWS) {
                            throw CookieFileException("库库客户端的 Cookie 数据库条目过多（超过 $MAX_ROWS 条）", code = "invalid")
                        }
                        while (cursor.moveToNext()) {
                            add(
                                Row(
                                    name = cursor.getString(0).orEmpty(),
                                    value = cursor.getString(1).orEmpty(),
                                    hostKey = cursor.getString(2).orEmpty(),
                                    path = cursor.getString(3).orEmpty(),
                                    encrypted = !cursor.isNull(4) && (cursor.getBlob(4)?.isNotEmpty() == true),
                                ),
                            )
                        }
                    }
                }
                return view(rows)
            } finally {
                database.close()
            }
        } finally {
            file.delete()
        }
    }

    /**
     * 纯校验：域名收敛到 `baidu.com`、同名去重、明文可打印、必须带 BDUSS。
     * 结果与桌面端 `resource.cookie-file.take` 的返回一致：`{"cookies":[...]}`。
     */
    fun view(rows: List<Row>): JsonObject {
        if (rows.size > MAX_ROWS) throw CookieFileException("库库客户端的 Cookie 数据库条目过多（超过 $MAX_ROWS 条）", code = "invalid")
        val seen = HashMap<String, String>()
        var encryptedOnly = false
        val cookies = ArrayList<JsonObject>()
        for (row in rows) {
            val domain = normaliseDomain(row.hostKey)
                ?: throw CookieFileException("Cookie 数据库里的域名 ${row.hostKey} 不属于库库", code = "invalid")
            if (row.value.isEmpty()) {
                if (row.encrypted) {
                    encryptedOnly = true
                    continue
                }
                throw CookieFileException("Cookie ${row.name} 缺少值，请在库库客户端重新登录后导入", code = "invalid")
            }
            if (row.value.length > MAX_VALUE) throw CookieFileException("Cookie ${row.name} 过长", code = "invalid")
            if (row.value.any { it.code < 0x21 || it.code > 0x7e }) {
                throw CookieFileException("Cookie ${row.name} 含不可用字符（客户端可能已加密存储）", code = "invalid")
            }
            val key = row.name.lowercase()
            val previous = seen.putIfAbsent(key, row.value)
            if (previous != null && previous != row.value) {
                throw CookieFileException("库库客户端含不同账号的同名 Cookie，请在官方客户端重新登录后导入")
            }
            if (previous != null) continue
            if (cookies.size >= MAX_COOKIES) throw CookieFileException("可用的 Cookie 超过 $MAX_COOKIES 条，请先在客户端清理", code = "invalid")
            cookies += buildJsonObject {
                put("name", row.name)
                put("value", row.value)
                put("domain", domain)
                put("path", "/")
            }
        }
        val names = cookies.map { (it["name"] as? JsonPrimitive)?.content.orEmpty().lowercase() }
        val hasBduss = "bduss" in names || "bduss_bfess" in names
        if (!hasBduss && encryptedOnly) {
            throw CookieFileException("库库客户端的 Cookie 已改为加密格式，请改用网页登录或粘贴 Cookie")
        }
        if (!hasBduss) {
            throw CookieFileException("库库官方客户端未提供有效的明文 BDUSS，请先在客户端登录后重试", code = "invalid")
        }
        return buildJsonObject { put("cookies", JsonArray(cookies)) }
    }

    /** `baidu.com` / `.baidu.com` / `*.baidu.com` 收敛为不带前导点的域名；其余一律拒绝。 */
    private fun normaliseDomain(hostKey: String): String? {
        val trimmed = hostKey.trim().removePrefix(".").lowercase()
        if (trimmed == "baidu.com") return trimmed
        if (trimmed.endsWith(".baidu.com") && trimmed.length > ".baidu.com".length) return trimmed
        return null
    }

}
