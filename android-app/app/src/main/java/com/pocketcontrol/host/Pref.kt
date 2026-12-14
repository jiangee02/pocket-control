package com.pocketcontrol.host

import android.content.Context
import android.content.SharedPreferences

/** 全局偏好设置 */
object Pref {
    /** 中继功能是否启用（见 [relayEnabled] 的说明） */
    private const val RELAY_FEATURE = false

    private lateinit var sp: SharedPreferences

    /** PIN 与中继密钥的唯一随机源：SecureRandom（java.util.Random 由时间种子推导，可被反推） */
    private val rng = java.security.SecureRandom()

    fun init(c: Context) {
        sp = c.getSharedPreferences("cfg", Context.MODE_PRIVATE)
    }

    /** 直连模式端口 */
    var port: Int
        get() = sp.getInt("port", 9371)
        set(v) = sp.edit().putInt("port", v).apply()

    /** 画质: low / mid / high / orig（默认原画，主控可向下切换，避免上行黑屏） */
    var quality: String
        get() = sp.getString("quality", "orig") ?: "orig"
        set(v) = sp.edit().putString("quality", v).apply()

    /** 会话结束自动关闭无障碍 */
    var autoCloseAcc: Boolean
        get() = sp.getBoolean("autoAcc", true)
        set(v) = sp.edit().putBoolean("autoAcc", v).apply()

    /**
     * 中继功能总开关。
     *
     * 当前版本不使用中继：置 false 时设置页隐藏「连接方式 / 中继地址」，
     * 且 [mode] 恒返回 direct（老版本存过 relay 的机器也会被强制拉回直连）。
     * RelayClient.kt、relay-server/ 与网页端的 isRelay 分支全部保留不删，
     * 以后要恢复中继只需把这里改回 true。
     */
    val relayEnabled: Boolean get() = RELAY_FEATURE

    /** 连接模式: direct / relay。中继未启用时恒为 direct。 */
    var mode: String
        get() = if (!RELAY_FEATURE) "direct" else (sp.getString("mode", "direct") ?: "direct")
        set(v) = sp.edit().putString("mode", v).apply()

    /** 中继服务器地址，如 relay.example.com:8787 */
    var relayUrl: String
        get() = sp.getString("relay", "") ?: ""
        set(v) = sp.edit().putString("relay", v).apply()

    /** 中继房间密钥（首次使用自动生成，永久不变） */
    var relaySecret: String
        get() {
            var s = sp.getString("relaySecret", "") ?: ""
            if (s.isBlank()) {
                s = randomHex(32)
                sp.edit().putString("relaySecret", s).apply()
            }
            return s
        }
        set(v) = sp.edit().putString("relaySecret", v).apply()

    /**
     * 配对 PIN：每次安装固定不变，可自定义或随机更换（下次会话生效）。
     * 必须用 SecureRandom：java.util.Random / Math.random 由时间种子推导，
     * 同一毫秒首次启动的两台机器可能生成同一个 PIN，且可被反推——PIN 是唯一凭据。
     */
    var pin: String
        get() {
            var s = sp.getString("pin", "") ?: ""
            if (!Regex("^\\d{6}$").matches(s)) {
                s = newPin()
                sp.edit().putString("pin", s).apply()
            }
            return s
        }
        set(v) = sp.edit().putString("pin", v).apply()

    fun regenPin() {
        pin = newPin()
    }

    private fun newPin(): String = "%06d".format(rng.nextInt(1_000_000))

    fun randomHex(len: Int): String {
        val chars = "0123456789abcdef"
        val sb = StringBuilder(len)
        for (i in 0 until len) sb.append(chars[rng.nextInt(chars.length)])
        return sb.toString()
    }
}
