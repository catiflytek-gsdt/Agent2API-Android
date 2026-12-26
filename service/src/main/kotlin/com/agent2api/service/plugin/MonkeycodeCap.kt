package com.agent2api.service.plugin

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.util.concurrent.Semaphore

/**
 * `crypto.monkeycode-cap.v1`：MonkeyCode 官方计算验证（签到 / 领取奖励时下发的挑战）。
 *
 * 逐行对齐桌面端 `plugin_host/wasm/monkeycode_cap.rs`：
 * - 只接受 `monkeycode` / `monkeycode-intl` 两个插件的调用，参数只能是 `{ challenge }`；
 * - 挑战里的 `c`（数量 1..100）、`s`（盐长度 1..64）、`d`（难度 1..4）、`token`（非空 ≤256 位十六进制）、
 *   `expires`（距今 1..600000 毫秒内）任一不合法都按同一个「计算验证无效」错误拒绝；
 * - 每个挑战项用 FNV 风格 PRNG 派生盐（`token+index`）与目标十六进制前缀（`token+index+"d"`），
 *   枚举 nonce 直到 SHA-256(salt+nonce) 的高位半字节匹配目标；
 * - 全局最多 2 个并发求解、单次预算 8,000,000 次哈希、到期或超过 60 秒截止即中止。
 */
object MonkeycodeCap {
    const val CAPABILITY = "crypto.monkeycode-cap.v1"

    private val PROVIDERS = setOf("monkeycode", "monkeycode-intl")
    private const val MAX_HASHES = 8_000_000L
    private const val MAX_NONCE = 4_000_000L
    private const val MAX_LIFETIME_MS = 600_000L
    private const val MAX_DEADLINE_MS = 60_000L
    private const val MAX_TOKEN_LENGTH = 256
    private const val MESSAGE = "MonkeyCode 官方计算验证无效、过期或超过本次预算，请稍后重试；没有提交签到"
    private const val CODE = "monkeycode_cap_unavailable"

    /** 与桌面端 `monkeycode_cap.rs::invalid` 同文案同错误码。 */
    class MonkeycodeCapException(message: String = MESSAGE) : Exception(message) {
        val code: String = CODE
    }

    /** 宿主侧并发上限：桌面端 `Semaphore::new(2)`，拿不到名额直接按无效处理。 */
    private val slots = Semaphore(2)

    /**
     * @param nowMs 当前时间（测试可注入）
     * @param deadlineMs 可选的宿主调用截止时间；与「到期时间 / 60 秒」取最早
     * @param cancelled 取消标记（服务停止时中止长计算）
     */
    fun solve(
        providerId: String,
        params: JsonObject,
        nowMs: Long = System.currentTimeMillis(),
        deadlineMs: Long? = null,
        cancelled: () -> Boolean = { false },
    ): JsonObject {
        if (providerId !in PROVIDERS) throw MonkeycodeCapException()
        if (params.size != 1 || !params.containsKey("challenge")) throw MonkeycodeCapException()
        val challenge = params["challenge"] as? JsonObject ?: throw MonkeycodeCapException()
        val count = challenge.strictLong("c")?.takeIf { it in 1L..100L } ?: throw MonkeycodeCapException()
        val size = challenge.strictLong("s")?.takeIf { it in 1L..64L }?.toInt() ?: throw MonkeycodeCapException()
        val difficulty = challenge.strictLong("d")?.takeIf { it in 1L..4L }?.toInt() ?: throw MonkeycodeCapException()
        val token = (challenge["token"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { it.isNotEmpty() && it.length <= MAX_TOKEN_LENGTH && it.all { ch -> ch.isHexDigit() } }
            ?: throw MonkeycodeCapException()
        val expires = challenge.strictLong("expires") ?: throw MonkeycodeCapException()
        // Rust: expires.checked_sub(now) 落在 1..=600_000 毫秒内才有效；溢出视为无效。
        val lifetime = runCatching { Math.subtractExact(expires, nowMs) }.getOrNull()
            ?.takeIf { it in 1L..MAX_LIFETIME_MS }
            ?: throw MonkeycodeCapException()
        // 截止预算（毫秒）：到期时间、60 秒上限、宿主截止时间取最早；用单调时钟换算成纳秒截止点，
        // 避免测试注入的 nowMs 与真实墙钟不可比。
        val budgetMs = minOf(
            lifetime,
            MAX_DEADLINE_MS,
            deadlineMs?.let { (it - nowMs).coerceAtLeast(0L) } ?: Long.MAX_VALUE,
        )
        val deadlineNanos = System.nanoTime() + budgetMs * 1_000_000L

        if (!slots.tryAcquire()) throw MonkeycodeCapException()
        try {
            val solutions = calculate(token, count, size, difficulty, deadlineNanos, cancelled)
            return buildJsonObject {
                put("solutions", JsonArray(solutions.map { JsonPrimitive(it) }))
            }
        } finally {
            slots.release()
        }
    }

    private fun calculate(
        token: String,
        count: Long,
        size: Int,
        difficulty: Int,
        deadlineNanos: Long,
        cancelled: () -> Boolean,
    ): List<Long> {
        val solutions = ArrayList<Long>(count.toInt())
        var hashes = 0L
        val digest = MessageDigest.getInstance("SHA-256")
        for (index in 1L..count) {
            val seed = token + index
            val salt = prng(seed, size).toByteArray(Charsets.US_ASCII)
            val target = prng("${seed}d", difficulty)
            var solution: Long? = null
            var nonce = 0L
            while (nonce < MAX_NONCE) {
                hashes += 1
                if (hashes > MAX_HASHES || (hashes % 4096 == 1L && (cancelled() || System.nanoTime() >= deadlineNanos))) {
                    throw MonkeycodeCapException()
                }
                digest.update(salt)
                digest.update(nonce.toString().toByteArray(Charsets.US_ASCII))
                val bytes = digest.digest()
                var matched = true
                for (i in target.indices) {
                    val actual = if (i % 2 == 0) {
                        (bytes[i / 2].toInt() shr 4) and 0x0F
                    } else {
                        bytes[i / 2].toInt() and 0x0F
                    }
                    if (actual != target[i].nibble()) {
                        matched = false
                        break
                    }
                }
                if (matched) {
                    solution = nonce
                    break
                }
                nonce += 1
            }
            solutions += solution ?: throw MonkeycodeCapException()
        }
        if (cancelled() || System.nanoTime() >= deadlineNanos) throw MonkeycodeCapException()
        return solutions
    }

    /** 桌面端 `prng`：FNV-1a 种子 + xorshift32 输出 8 位小写十六进制，截取到 `size`。 */
    internal fun prng(seed: String, size: Int): String {
        var state = 2_166_136_261L
        for (byte in seed.toByteArray(Charsets.US_ASCII)) {
            state = ((state xor (byte.toLong() and 0xFFL)) * 16_777_619L) and 0xFFFFFFFFL
        }
        val out = StringBuilder()
        while (out.length < size) {
            state = (state xor (state shl 13)) and 0xFFFFFFFFL
            state = state xor (state ushr 17)
            state = (state xor (state shl 5)) and 0xFFFFFFFFL
            out.append(state.toString(16).padStart(8, '0'))
        }
        return out.substring(0, size)
    }

    private fun JsonObject.strictLong(key: String): Long? {
        val value = this[key] as? JsonPrimitive ?: return null
        if (value.isString) return null
        return value.content.toLongOrNull()
    }

    private fun Char.isHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    private fun Char.nibble(): Int = when (this) {
        in '0'..'9' -> this - '0'
        else -> this - 'a' + 10
    }
}
