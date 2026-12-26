package com.agent2api.service.plugin

import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * CodeArts（华为云）登录与会话需要的密码学/编码工具。
 *
 * 与桌面端 `codearts_login/protocol.rs` 一致：
 * - DPoP 证明用 ES256（P-256 + SHA-256），JCA 给的是 DER，这里转成 JWS 需要的 64 字节 `R || S`；
 * - 华为云 SDK 的 `SDK-HMAC-SHA256` 签名按头名升序拼 canonical request。
 */
internal object CodeArtsSigning {

    private val random = SecureRandom()
    private val b64u: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()

    fun b64u(bytes: ByteArray): String = b64u.encodeToString(bytes)

    fun randomBytes(size: Int): ByteArray = ByteArray(size).also { random.nextBytes(it) }

    /** 32 字节随机数的 base64url（PKCE verifier / ticket 形状一致）。 */
    fun randomToken(): String = b64u(randomBytes(32))

    fun randomHex(size: Int): String = randomBytes(size).joinToString("") { "%02x".format(it) }

    fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    fun sha256Hex(bytes: ByteArray): String = sha256(bytes).joinToString("") { "%02x".format(it) }

    fun s256(verifier: String): String = b64u(sha256(verifier.toByteArray(Charsets.UTF_8)))

    fun hmacSha256Hex(key: String, data: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(data).joinToString("") { "%02x".format(it) }
    }

    /** `x-sdk-date`：UTC 的 `yyyyMMdd'T'HHmmss'Z'`。 */
    fun sdkDate(now: Long = System.currentTimeMillis()): String {
        val format = SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return format.format(Date(now))
    }

    /** RFC 3339 时间（`expires_at` 等），解析失败返回 null。 */
    fun rfc3339(text: String?): Long? {
        val value = text?.trim().orEmpty()
        if (value.isEmpty()) return null
        val normalised = value.replace("Z", "+00:00")
        return runCatching { java.time.OffsetDateTime.parse(normalised).toInstant().toEpochMilli() }.getOrNull()
    }

    /** 取 JWT 载荷里的 `exp`（毫秒），非 JWT 返回 null。 */
    fun jwtExp(token: String): Long? {
        val parts = token.split('.')
        if (parts.size < 2) return null
        val payload = runCatching { b64uBytes(parts[1]) }.getOrNull() ?: return null
        val exp = runCatching {
            val root = kotlinx.serialization.json.Json.parseToJsonElement(payload.decodeToString())
            (root as? kotlinx.serialization.json.JsonObject)
                ?.get("exp")
                ?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.toDoubleOrNull() }
        }.getOrNull() ?: return null
        return (exp * 1000).toLong()
    }

    fun b64uBytes(text: String): ByteArray = Base64.getUrlDecoder().decode(text)

    /**
     * 华为云 SDK-HMAC-SHA256：返回需要附加的请求头（含 `authorization` 与签名用的全部头）。
     *
     * @param canonicalPath canonical request 里的 URI（桌面端统一带结尾 `/`）
     * @param query 参与签名的查询串（如 `status=busy`），可为空
     * @param extra 其它参与签名的头（小写名，值不做额外编码）
     */
    fun signSdk(
        method: String,
        canonicalPath: String,
        query: String,
        body: ByteArray,
        accessKey: String,
        secretKey: String,
        extra: Map<String, String>,
    ): Map<String, String> {
        val date = extra["x-sdk-date"] ?: sdkDate()
        val headers = LinkedHashMap<String, String>()
        headers.putAll(extra)
        headers["x-sdk-date"] = date
        val sorted = headers.entries.sortedBy { it.key.lowercase(Locale.US) }
        val names = sorted.joinToString(";") { it.key.lowercase(Locale.US) }
        val canonicalHeaders = sorted.joinToString("") { "${it.key.lowercase(Locale.US)}:${it.value.trim()}\n" }
        val uri = if (canonicalPath.endsWith("/")) canonicalPath else "$canonicalPath/"
        val input = "$method\n$uri\n$query\n$canonicalHeaders\n$names\n${sha256Hex(body)}"
        val toSign = "SDK-HMAC-SHA256\n$date\n${sha256Hex(input.toByteArray(Charsets.UTF_8))}"
        val signature = hmacSha256Hex(secretKey, toSign.toByteArray(Charsets.UTF_8))
        val result = LinkedHashMap(sorted.associate { it.key.lowercase(Locale.US) to it.value })
        result["authorization"] = "SDK-HMAC-SHA256 Access=$accessKey, SignedHeaders=$names, Signature=$signature"
        return result
    }
}

/**
 * P-256 密钥对：DPoP 证明用 ES256 签名，JWK 形状与桌面端 `dpop_key_pair` 一致。
 */
internal class CodeArtsKeyPair {

    private val pair: KeyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    private val publicKey = pair.public as ECPublicKey
    private val privateKey = pair.private

    val publicJwk: Map<String, String> by lazy {
        mapOf(
            "kty" to "EC",
            "crv" to "P-256",
            "x" to CodeArtsSigning.b64u(coordinate(publicKey.w.affineX)),
            "y" to CodeArtsSigning.b64u(coordinate(publicKey.w.affineY)),
        )
    }

    val privateJwk: Map<String, String> by lazy {
        val d = (privateKey as? java.security.interfaces.ECPrivateKey)?.s
            ?: throw IllegalStateException("P-256 私钥不可用")
        publicJwk + mapOf("d" to CodeArtsSigning.b64u(coordinate(d)))
    }

    /** ES256：返回 64 字节 `R || S`（JWS 要求），不是 DER。 */
    fun sign(data: ByteArray): ByteArray {
        val signature = Signature.getInstance("SHA256withECDSA").apply {
            initSign(privateKey)
            update(data)
        }.sign()
        return derToRaw(signature)
    }

    private fun coordinate(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        val trimmed = if (raw.size > 32) raw.copyOfRange(raw.size - 32, raw.size) else raw
        return ByteArray(32 - trimmed.size) + trimmed
    }

    private fun derToRaw(der: ByteArray): ByteArray {
        var index = 0
        require(der.size > 8 && der[index++] == 0x30.toByte()) { "ES256 签名不是 DER 序列" }
        index = skipLength(der, index)
        require(der[index++] == 0x02.toByte()) { "ES256 签名缺少 R" }
        val rLength = der[index++].toInt() and 0xff
        val r = der.copyOfRange(index, index + rLength)
        index += rLength
        require(der[index++] == 0x02.toByte()) { "ES256 签名缺少 S" }
        val sLength = der[index++].toInt() and 0xff
        val s = der.copyOfRange(index, index + sLength)
        return pad32(r) + pad32(s)
    }

    private fun skipLength(der: ByteArray, index: Int): Int {
        val first = der[index].toInt() and 0xff
        return if (first < 0x80) index + 1 else index + 1 + (first and 0x7f)
    }

    private fun pad32(value: ByteArray): ByteArray {
        var start = 0
        while (start < value.size - 1 && value[start] == 0.toByte()) start++
        val trimmed = value.copyOfRange(start, value.size)
        require(trimmed.size <= 32) { "ES256 签名分量过长" }
        return ByteArray(32 - trimmed.size) + trimmed
    }
}
