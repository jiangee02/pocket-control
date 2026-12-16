package com.pocketcontrol.host

import android.content.Context
import android.content.SharedPreferences

/** 全局偏好设置 */
object Pref {
    private lateinit var sp: SharedPreferences

    /** PIN 的唯一随机源：SecureRandom（java.util.Random 由时间种子推导，可被反推） */
    private val rng = java.security.SecureRandom()

    fun init(c: Context) {
        sp = c.getSharedPreferences("cfg", Context.MODE_PRIVATE)
        // 2.0.4 起默认均衡。老版本把默认值“orig”写进了设置，无法与用户主动选择区分；
        // 只对没有记录过手动选择的安装迁移一次，之后用户选什么都永久保留。
        if (!sp.getBoolean("qualityChoiceMade", false)) {
            if (sp.contains("quality")) sp.edit().remove("quality").apply()
            sp.edit().putBoolean("qualityChoiceMade", true).apply()
        }
    }

    /** 服务端口 */
    var port: Int
        get() = sp.getInt("port", 9371)
        set(v) = sp.edit().putInt("port", v).apply()

    /** 画质: low / mid / high（默认均衡：原生高分辨率屏走 720p，优先跟手）。
     *  旧版本存过 orig 的，读出来回退到高清——原画档已移除（码率高时单帧太大，反而更容易花屏）。 */
    var quality: String
        get() {
            val v = sp.getString("quality", "mid") ?: "mid"
            return if (v == "low" || v == "mid" || v == "high") v else "high"
        }
        set(v) = sp.edit().putString("quality", v)
            .putBoolean("qualityChoiceMade", true).apply()

    /** 会话结束自动关闭无障碍 */
    var autoCloseAcc: Boolean
        get() = sp.getBoolean("autoAcc", true)
        set(v) = sp.edit().putBoolean("autoAcc", v).apply()

    /** 是否已经在首次启动时引导过运行权限（通知 / 所有文件访问 / 后台弹出界面）。
     *  之后只有在功能真的被用到时才再次提醒，不再每次开 App 都弹。 */
    var permIntroDone: Boolean
        get() = sp.getBoolean("permIntroDone", false)
        set(v) = sp.edit().putBoolean("permIntroDone", v).apply()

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
}
