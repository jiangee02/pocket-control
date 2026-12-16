package com.pocketcontrol.host

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 端到端加密：
 * 密钥 = PBKDF2-HMAC-SHA256(PIN, 会话盐, 200000 轮, 256bit)
 * 每条消息随机 12 字节 IV，AES-256-GCM（认证标签 128bit，附在密文尾部，与 WebCrypto 一致）。
 * 握手阶段（auth / hello / auth-fail / bye）为明文，之后所有文本与二进制帧全部加密。
 */
object Crypt {

    const val ITERATIONS = 200_000
    private val rng = SecureRandom()

    fun newSalt(): ByteArray = ByteArray(16).also { rng.nextBytes(it) }

    fun deriveKey(pin: String, salt: ByteArray): SecretKeySpec {
        val f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(pin.toCharArray(), salt, ITERATIONS, 256)
        return try {
            SecretKeySpec(f.generateSecret(spec).encoded, "AES")
        } finally {
            spec.clearPassword()   // 用完立即清掉内存中的 PIN 字符副本
        }
    }

    // Cipher 初始化与对象创建在每一帧都做并不便宜；加密固定发生在编码/文件/文本等少量线程，
    // 用 ThreadLocal 复用，既避免跨线程共享，也省掉每帧一次 getInstance。
    private val cipher = ThreadLocal.withInitial { Cipher.getInstance("AES/GCM/NoPadding") }

    fun encrypt(key: SecretKeySpec, plain: ByteArray): ByteArray {
        val iv = ByteArray(12).also { rng.nextBytes(it) }
        val c = cipher.get()!!
        c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        // 直接把密文写到 IV 后面，避免再产生 ct 数组和 iv + ct 的整帧拷贝。
        val out = ByteArray(12 + c.getOutputSize(plain.size))
        System.arraycopy(iv, 0, out, 0, 12)
        val n = c.doFinal(plain, 0, plain.size, out, 12)
        return if (n == out.size - 12) out else out.copyOf(12 + n)
    }

    fun decrypt(key: SecretKeySpec, data: ByteArray): ByteArray {
        require(data.size >= 28) { "ciphertext too short" }
        val c = cipher.get()!!
        // GCMParameterSpec 直接引用 data 的 IV 区间，doFinal 只读密文区间，省掉两次 copyOfRange。
        c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data, 0, 12))
        return c.doFinal(data, 12, data.size - 12)
    }

    fun b64(b: ByteArray): String = android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP)
    fun unb64(s: String): ByteArray = android.util.Base64.decode(s, android.util.Base64.NO_WRAP)
}
