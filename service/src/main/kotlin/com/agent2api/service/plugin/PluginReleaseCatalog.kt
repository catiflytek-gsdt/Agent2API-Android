package com.agent2api.service.plugin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 官方 wasm 插件发布目录。
 *
 * 发布仓库 `Agent2Builder/agent2api-providers-releases` 每个 tag 下都带一组
 * `agent2api-wasm-<providerId>-<version>-wasm32-unknown-unknown.zip`；这里只做两件事：
 * 列出可下载的 wasm 包，并把「providerId -> 最新 asset」算出来给界面用。
 *
 * 目录只读、不缓存到磁盘：包体下载仍交给 [PluginManager.installFromUrl]，与手动粘贴 URL 同一条路径。
 */
object PluginReleaseCatalog {

    /** 一个 wasm 插件发布包。 */
    data class WasmAsset(
        val providerId: String,
        val version: String,
        val name: String,
        val url: String,
    )

    private const val API = "https://api.github.com/repos/Agent2Builder/agent2api-providers-releases/releases?per_page=40"

    /** 目录请求同样走插件出口（跟随设置页「上游代理」）。 */
    private val client: OkHttpClient get() = PluginEgress.client()

    /** 拉取最近若干次发布；网络失败时抛出异常，由界面转成提示文本。 */
    fun fetch(): List<WasmAsset> {
        val request = Request.Builder()
            .url(API)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "agent2api-android")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("插件发布目录请求失败：HTTP ${response.code}")
            return parse(response.body?.string().orEmpty())
        }
    }

    /** 解析 GitHub releases 数组，只保留能识别出 providerId 的 wasm 包。 */
    fun parse(text: String): List<WasmAsset> {
        val releases = Json.parseToJsonElement(text) as? JsonArray ?: return emptyList()
        val found = ArrayList<WasmAsset>()
        releases.forEach { element ->
            val release = element as? JsonObject ?: return@forEach
            val tag = (release["tag_name"] as? JsonPrimitive)?.content.orEmpty().removePrefix("v")
            val assets = release["assets"] as? JsonArray ?: return@forEach
            assets.forEach { item ->
                val asset = item as? JsonObject ?: return@forEach
                val name = (asset["name"] as? JsonPrimitive)?.content ?: return@forEach
                val url = (asset["browser_download_url"] as? JsonPrimitive)?.content ?: return@forEach
                val parsed = splitAssetName(name) ?: return@forEach
                found += WasmAsset(parsed.first, parsed.second.ifBlank { tag }, name, url)
            }
        }
        return found
    }

    /** 每个 provider 取版本最高的一个包（按 [isNewer] 的语义化比较）。 */
    fun latestPerProvider(assets: List<WasmAsset>): LinkedHashMap<String, WasmAsset> {
        val result = LinkedHashMap<String, WasmAsset>()
        assets.forEach { asset ->
            val current = result[asset.providerId]
            if (current == null || isNewer(current.version, asset.version)) {
                result[asset.providerId] = asset
            }
        }
        return result
    }

    /**
     * `agent2api-wasm-<providerId>-<version>-wasm32-unknown-unknown.zip` 拆成 (providerId, version)。
     *
     * providerId 允许带连字符（`modelscope-intl`），所以从尾部按「版本号」锚点切分，而不是按第一个 `-`。
     */
    fun splitAssetName(name: String): Pair<String, String>? {
        val match = ASSET.matchEntire(name) ?: return null
        return match.groupValues[1] to match.groupValues[2]
    }

    /** 判断 `candidate` 是否比 `current` 新；数字段逐段比较，非数字段按字符串比较兜底。 */
    fun isNewer(current: String, candidate: String): Boolean {
        if (current == candidate) return false
        val left = current.split('.').filter { it.isNotBlank() }
        val right = candidate.split('.').filter { it.isNotBlank() }
        left.zip(right).forEach { (a, b) ->
            val x = a.toIntOrNull()
            val y = b.toIntOrNull()
            val order = if (x != null && y != null) x.compareTo(y) else a.compareTo(b)
            if (order != 0) return order < 0
        }
        return left.size < right.size
    }

    private val ASSET =
        Regex("^agent2api-wasm-(.+)-([0-9][0-9A-Za-z.\\-]*)-wasm32-unknown-unknown\\.zip$")
}
