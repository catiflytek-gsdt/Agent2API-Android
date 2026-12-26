package com.agent2api.data.secret

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** 加密作用域：进入 AAD，防止把一把账号的密文挪到另一把账号上使用。 */
enum class SecretScope {
    ACCOUNT_CREDENTIALS,
    GATEWAY_API_KEY,
    PROVIDER_SECRET,
}

/** 加解密接口：`enc1:` 信封（与源项目 `core/crypto.rs` 的库文件格式对齐）。 */
interface SecretBox {
    fun seal(scope: SecretScope, plaintext: ByteArray): String

    fun open(scope: SecretScope, envelope: String): ByteArray
}

class SecretDecryptException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Android Keystore 里不可导出的 AES-256-GCM 主密钥。 */
class KeystoreMasterKey(
    private val alias: String = "a2a.masterkey.v1",
) {
    private val keyStore: KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    fun key(): SecretKey {
        (keyStore.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        return generate()
    }

    private fun generate(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    }
}

/**
 * AES-256-GCM 信封：`enc1:` + Base64(IV(12 字节) || 密文+tag)。
 *
 * 主密钥由 Android Keystore 托管，不可导出；数据库文件里只有密文。
 */
class KeystoreSecretBox(
    private val masterKey: KeystoreMasterKey = KeystoreMasterKey(),
) : SecretBox {

    override fun seal(scope: SecretScope, plaintext: ByteArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        // Keystore 密钥用 setRandomizedEncryptionRequired(true) 生成，加密时不允许调用方自带 IV，
        // 必须让 Cipher 自己生成，再用 cipher.iv 取回；否则抛
        // InvalidAlgorithmParameterException: Caller-provided IV not permitted。
        cipher.init(Cipher.ENCRYPT_MODE, masterKey.key())
        cipher.updateAAD(scope.name.toByteArray())
        val iv = cipher.iv
        check(iv.size == IV_LENGTH) { "Keystore 返回了 ${iv.size} 字节 IV，预期 $IV_LENGTH" }
        val encrypted = cipher.doFinal(plaintext)
        val packed = iv + encrypted
        return PREFIX + Base64.getEncoder().encodeToString(packed)
    }

    override fun open(scope: SecretScope, envelope: String): ByteArray {
        if (!envelope.startsWith(PREFIX)) throw SecretDecryptException("未知信封格式")
        val packed = try {
            Base64.getDecoder().decode(envelope.removePrefix(PREFIX))
        } catch (error: IllegalArgumentException) {
            throw SecretDecryptException("信封编码损坏", error)
        }
        if (packed.size <= IV_LENGTH) throw SecretDecryptException("信封长度不合法")
        val iv = packed.copyOfRange(0, IV_LENGTH)
        val encrypted = packed.copyOfRange(IV_LENGTH, packed.size)
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, masterKey.key(), GCMParameterSpec(TAG_BITS, iv))
            cipher.updateAAD(scope.name.toByteArray())
            cipher.doFinal(encrypted)
        } catch (error: Exception) {
            throw SecretDecryptException("解密失败（主密钥可能已失效，需要重新录入凭证）", error)
        }
    }

    companion object {
        const val PREFIX = "enc1:"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_LENGTH = 12
        private const val TAG_BITS = 128
    }
}
