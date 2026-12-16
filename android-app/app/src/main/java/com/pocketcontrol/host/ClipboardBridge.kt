package com.pocketcontrol.host

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.SystemClock

/**
 * 唯一的 App 侧剪贴板读写核心。
 *
 * Android 10+ 普通应用在后台只能写、不能读；无障碍服务并不是系统豁免项。
 * 因此这里明确区分「读到空」「后台受限」「读取异常」，绝不把受限伪装成空剪贴板。
 * 前台 Activity 获得焦点时调用 [captureForeground] 采集最近一次内容作为缓存；
 * Shizuku/shell 可用时仍由 shell 提供可靠的后台读取。
 */
object ClipboardBridge {

    data class Result(
        val text: String,
        val ok: Boolean = true,
        val restricted: Boolean = false,
        val error: String? = null,
        val fromCache: Boolean = false
    )

    @Volatile private var cache = ""
    @Volatile private var cacheAt = 0L
    @Volatile private var foreground = false

    val isForeground: Boolean get() = foreground

    fun markForeground(context: Context, active: Boolean) {
        appContext = context.applicationContext
        foreground = active
    }

    /** 只能由前台/获焦点的组件调用；后台读取失败时保留旧缓存，不覆盖成空串。 */
    fun captureForeground(context: Context): Result {
        appContext = context.applicationContext
        val r = readLocal()
        if (r.ok && r.text.isNotEmpty()) {
            cache = r.text
            cacheAt = SystemClock.elapsedRealtime()
        }
        return r
    }

    fun clearCache() {
        cache = ""
        cacheAt = 0L
    }

    private fun freshCache(): String? {
        if (cache.isEmpty()) return null
        // 缓存只用于刚刚在手机前台复制、随即回到电脑操作的场景。
        // 超过两分钟就明确提示需要重新读取，不能把旧内容当成当前剪贴板发给用户。
        if (SystemClock.elapsedRealtime() - cacheAt > 120_000L) return null
        return cache
    }

    fun write(context: Context, text: String): Boolean = try {
        cm(context).setPrimaryClip(ClipData.newPlainText("随手控", text))
        // 自己刚写入的内容也进入缓存，但时间戳由 SessionService 的回声抑制单独管理。
        cache = text
        cacheAt = SystemClock.elapsedRealtime()
        true
    } catch (_: Throwable) {
        false
    }

    /**
     * @param shellRead shell 特权读取；返回 null 表示桥接不可用/超时。
     * @param allowForegroundPrompt 是否允许由调用方拉起透明 Activity 取得焦点。
     *        这里只用于生成受限结果，实际拉起由 SessionService 决策，避免统一核心依赖 UI。
     */
    fun read(context: Context, shellRead: (() -> ShellRead?)? = null): Result {
        appContext = context.applicationContext
        // 前台 App 自己的读取最可靠；先读一次，避免后台 shell 在个别 ROM 上返回陈旧/空内容。
        if (foreground) {
            val local = readLocal()
            if (local.text.isNotEmpty()) {
                cache = local.text
                cacheAt = SystemClock.elapsedRealtime()
                return local
            }
            if (local.ok) return local
        }
        val sh = shellRead?.invoke()
        if (sh != null) {
            if (sh.ok) {
                if (sh.text.isNotEmpty()) {
                    cache = sh.text
                    cacheAt = SystemClock.elapsedRealtime()
                    return Result(sh.text)
                }
                // shell 明确成功且为空：当前剪贴板就是空，不能用旧缓存冒充。
                return Result("")
            }
            // shell 明确失败时仍可尝试本进程：部分 ROM 只允许 App 自己读。
            val local = readLocal()
            if (local.ok && local.text.isNotEmpty()) {
                cache = local.text; cacheAt = SystemClock.elapsedRealtime()
                return local
            }
            return cachedOrRestricted(sh.error ?: local.error)
        }

        val local = readLocal()
        if (local.ok) {
            if (local.text.isNotEmpty()) {
                cache = local.text
                cacheAt = SystemClock.elapsedRealtime()
                return local
            }
            // 后台返回 null/空：不能据此断言用户清空了剪贴板。
            if (!foreground) return cachedOrRestricted(null)
            return Result("")
        }
        return cachedOrRestricted(local.error)
    }

    private fun cachedOrRestricted(reason: String?): Result {
        val cachedText = freshCache()
        if (cachedText != null) {
            return Result(cachedText, ok = false, restricted = true,
                error = reason ?: "后台无法直接读取，已返回最近一次在手机前台复制的内容",
                fromCache = true)
        }
        return Result("", ok = false, restricted = true,
            error = reason ?: "Android 限制后台读取，请点通知「同步手机剪贴板」后再试")
    }

    private fun readLocal(): Result {
        return try {
            val context = appContext
            val cm = context?.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: return Result("", ok = false, error = "剪贴板服务不可用")
            val clip = cm.primaryClip
            if (clip == null || clip.itemCount == 0) return Result("")
            val item = clip.getItemAt(0)
            // 按 ClipData.Item 维度读取，保留 HTML/URI 等信息的文本兜底，不依赖已废弃的 getText()。
            val text = item.coerceToText(context).toString()
                .ifEmpty { item.htmlText ?: item.uri?.toString() ?: "" }
            Result(text)
        } catch (t: Throwable) {
            Result("", ok = false, restricted = true,
                error = t.message?.take(120) ?: "系统拒绝读取剪贴板")
        }
    }

    private var appContext: Context? = null
    private fun cm(context: Context): ClipboardManager {
        appContext = context.applicationContext
        return context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    }

    /** shell 读取结果的最小抽象，避免核心直接依赖 ShellBridge。 */
    data class ShellRead(val ok: Boolean, val text: String, val error: String?)
}
