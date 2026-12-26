package com.agent2api.http

import com.agent2api.core.GatewayError
import java.security.SecureRandom

/**
 * 内联生成图片的短期下载缓存（对齐源 `api/image_assets.rs`）。
 *
 * 只驻留内存，以随机能力令牌（32 字节 → 64 位十六进制）访问，不落盘、不携带网关 Key；
 * 默认 128 MiB 上限、1 小时过期、重启即失效。上限可用环境变量 [ENV_CACHE_MB] 调整
 * （范围 8~4096 MiB，非法/越界回落默认值，不夹紧）；写满时淘汰**最久未用**的条目，
 * 只有「这一批图片合计就超过上限」时才直接 503 报错。
 */
object ImageAssets {

    /** 条目存活时长（1 小时）：过期即失效，`read` / `store` 都会顺手清掉。 */
    const val TTL_MS: Long = 60 * 60 * 1000L

    const val DEFAULT_CACHE_MB: Int = 128
    const val MIN_CACHE_MB: Int = 8
    const val MAX_CACHE_MB: Int = 4096
    const val ENV_CACHE_MB: String = "AGENT2API_IMAGE_CACHE_MB"

    /** 缓存里的一张图片：原始字节 + 规范 MIME（`image/png` / `image/jpeg` / `image/webp`）。 */
    class Stored(val bytes: ByteArray, val mime: String)

    private class Entry(val bytes: ByteArray, val mime: String, val expiresAt: Long, var used: Long)

    private val lock = Any()
    private val entries = HashMap<String, Entry>()
    private var bytes = 0L
    private var seq = 0L
    private val random = SecureRandom()

    /**
     * 缓存上限（字节）：读环境变量 [ENV_CACHE_MB]（MiB，默认 128，范围 8~4096），
     * 非法 / 越界 / 空串一律回落默认值。
     */
    fun configuredCapBytes(environ: Map<String, String> = System.getenv()): Long {
        val parsed = environ[ENV_CACHE_MB]?.trim()?.takeIf { it.isNotEmpty() }?.toIntOrNull()
        val mb = parsed?.takeIf { it in MIN_CACHE_MB..MAX_CACHE_MB } ?: DEFAULT_CACHE_MB
        return mb.toLong() * 1024 * 1024
    }

    /**
     * 把一批图片放进缓存，返回与 [images] 一一对应的下载令牌。
     *
     * @param nowMs 过期时刻的基准时钟（测试可注入）。
     * @param cap 缓存上限（字节）；默认按 [configuredCapBytes] 现读环境变量。
     */
    fun store(
        images: List<Stored>,
        nowMs: Long = System.currentTimeMillis(),
        cap: Long = configuredCapBytes(),
    ): List<String> {
        // 能提前失败的先失败：这一批合计就超过上限时，淘汰再多旧条目也放不下。
        val total = images.sumOf { it.bytes.size.toLong() }
        if (total > cap) {
            throw GatewayError(
                503,
                "生成图片合计约 ${formatMib(total)} MiB 超过下载缓存上限（${cap / (1024 * 1024)} MiB），请改用 response_format=b64_json",
            )
        }
        val expiresAt = nowMs + TTL_MS
        val tokens = ArrayList<String>(images.size)
        val prepared = ArrayList<Stored>(images.size)
        for (image in images) {
            val raw = ByteArray(32)
            try {
                synchronized(random) { random.nextBytes(raw) }
            } catch (_: Exception) {
                throw GatewayError(500, "无法生成安全的图片下载令牌")
            }
            val id = raw.joinToString("") { "%02x".format(it) }
            tokens += id
            prepared += image
        }
        synchronized(lock) {
            retainLive(nowMs)
            for (index in prepared.indices) {
                val image = prepared[index]
                val used = ++seq
                entries[tokens[index]] = Entry(image.bytes, image.mime, expiresAt, used)
                bytes += image.bytes.size
            }
            evictToFit(cap)
        }
        return tokens
    }

    /** 按令牌取图；过期或不存在返回 null，命中会刷新「最近使用」序号。 */
    fun read(id: String, nowMs: Long = System.currentTimeMillis()): Stored? = synchronized(lock) {
        retainLive(nowMs)
        val entry = entries[id] ?: return@synchronized null
        entry.used = ++seq
        Stored(entry.bytes, entry.mime)
    }

    /** 清空缓存（测试用；正式运行只在进程退出时整体失效）。 */
    internal fun clear() {
        synchronized(lock) {
            entries.clear()
            bytes = 0L
            seq = 0L
        }
    }

    /** 当前缓存条目数（测试用）。 */
    internal fun size(): Int = synchronized(lock) { entries.size }

    private fun retainLive(nowMs: Long) {
        entries.values.removeAll { it.expiresAt <= nowMs }
        bytes = entries.values.sumOf { it.bytes.size.toLong() }
    }

    /** 淘汰最久未用的条目，直到占用回到上限以内；只剩一个条目时不再淘汰。 */
    private fun evictToFit(cap: Long) {
        while (bytes > cap && entries.size > 1) {
            val oldest = entries.entries.minByOrNull { it.value.used }?.key ?: break
            entries.remove(oldest)?.let { bytes -= it.bytes.size }
        }
    }
}

/** 与源 `format!("{:.1}")` 对齐的 MiB 文本（保留一位小数、四舍五入）。 */
internal fun formatMib(bytes: Long): String {
    val tenths = (bytes * 10 + 512 * 1024) / (1024 * 1024)
    return "${tenths / 10}.${tenths % 10}"
}
