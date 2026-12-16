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

    // 原地加密时 IV 要写到另一段缓冲区，12 字节按线程复用
    private val ivBuf = ThreadLocal.withInitial { ByteArray(12) }

    /**
     * 原地加密：密文直接写回 [buf] 的 [off, off+len) 区间，IV 写到 buf[ivOff, ivOff+12)。
     * 视频每帧几十 KB，这样能省掉「明文一份 + 密文一份」的整帧拷贝。
     * 要求 ivOff + 12 <= off（IV 区不能和明文区重叠）。
     * @return 这一段的总长度（12 + len），IV 在前
     */
    fun encryptInPlace(key: SecretKeySpec, buf: ByteArray, off: Int, len: Int, ivOff: Int): Int {
        val iv = ivBuf.get()!!
        rng.nextBytes(iv)
        val c = cipher.get()!!
        c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        // in/out 同一数组同一位置：Conscrypt/OpenSSL 与 SunJCE 都支持原地 GCM。
        // 不支持的实现会抛异常，调用方必须退回 encrypt()（多一次拷贝，绝不丢帧）。
        val n = c.doFinal(buf, off, len, buf, off)
        System.arraycopy(iv, 0, buf, ivOff, 12)
        return 12 + n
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
