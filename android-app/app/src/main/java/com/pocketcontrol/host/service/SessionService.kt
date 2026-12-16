package com.pocketcontrol.host.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.WindowManager
import android.webkit.MimeTypeMap
import com.pocketcontrol.host.AccessUtil
import com.pocketcontrol.host.ClipboardBridge
import com.pocketcontrol.host.ClipboardActivity
import com.pocketcontrol.host.Crypt
import com.pocketcontrol.host.ImeUtil
import com.pocketcontrol.host.MainActivity
import com.pocketcontrol.host.PickerActivity
import com.pocketcontrol.host.Pref
import com.pocketcontrol.host.R
import com.pocketcontrol.host.capture.ScreenEncoder
import com.pocketcontrol.host.ime.RemoteIme
import com.pocketcontrol.host.server.HostServer
import com.pocketcontrol.host.shell.ShellBridge
import com.pocketcontrol.host.share.ShareStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

interface VideoSink {
    /** @return true 表示已写入发送队列 */
    fun sendFrame(frame: ByteArray): Boolean
}

/**
 * 会话服务：唯一的前台服务，只在会话期间存在。
 * 职责：投屏采集推流 / 接收并分发主控指令 / 文件收发 / PIN 鉴权 / 端到端加密。
 * 会话结束：自动关闭无障碍（可选）、还原输入法、停服务 —— 不留任何后台。
 */
class SessionService : Service() {

    companion object {
        const val NOTI_ID = 1001
        const val PICK_NOTI_ID = 1002
        const val OPEN_NOTI_ID = 1003
        const val CLIP_NOTI_ID = 1004
        const val CHANNEL_ID = "session"
        const val PICK_CHANNEL_ID = "pick"
        const val ACTION_STOP = "com.pocketcontrol.host.STOP"
        const val ACTION_QUALITY = "com.pocketcontrol.host.QUALITY"
        private const val SELF_CLIP_ECHO_WINDOW_MS = 5000L
        val QUALITY_PRESETS = setOf("low", "mid", "high")
        val QUALITY_NAMES = mapOf("low" to "流畅", "mid" to "均衡", "high" to "高清")
        /** 码率上限相关：不再提供帧率档位，镜像最高就是 60fps，有多少给多少 */

        @Volatile var instance: SessionService? = null
        @Volatile var uiVisible = false
        var uiCb: ((String, String) -> Unit)? = null

        // 投屏授权结果由 Activity 收到后原样放在这里，Service 直接用同一进程内的对象。
        // 部分小米/MIUI 机型经 Intent extra 二次打包后拿不到录屏令牌，getMediaProjection 会返回 null。
        @Volatile var pendingProjCode: Int? = null
        @Volatile var pendingProjData: Intent? = null

        // 本端刚写入剪贴板的内容（用于抑制剪贴板监听把自己的写入回声给主控）
        @Volatile var lastSelfClip: String? = null
        @Volatile var lastSelfClipAt = 0L

        // 最近一次已推给主控的内容：外部跨设备剪贴板（妙享/手机连接等）会把电脑内容回写手机，
        // 再被监听推回电脑形成回声环；同内容在窗口期内不再推送（回声持续时不断续期）
        @Volatile var lastPushedClip: String? = null
        @Volatile var lastPushedAt = 0L
        private const val CLIP_ECHO_WINDOW_MS = 8000L
    }

    lateinit var sessionPin: String; private set
    lateinit var sessionSalt: ByteArray; private set
    private var sessionKey: SecretKeySpec? = null
    @Volatile var isSessionActive = false; private set
    var curW = 0; var curH = 0
    var actualPort = 0; private set

    /** 下行流通道（视频/文本推给主控），独立于 WebSocket */
    interface StreamSink {
        /** 发送一段尚未打 TLV 头的已加密负载（文本/文件/配置等小消息）。
         *  @param droppable 拥塞时能否丢弃：只有非关键帧视频为 true，
         *  关键帧/配置/文本/文件必须送达，否则主控会永久黑屏。 */
        fun send(type: Int, payload: ByteArray, droppable: Boolean = false)
        /** 发送一条已带 5 字节 TLV 头的完整帧（[type][len4][密文]）。
         *  视频每帧几十 KB，走这条路省掉一次整帧拷贝，实现里直接入队即可。
         *  @param ptsMs 该帧的采集时间(ms)，0 表示无时间戳（配置/文本）；发送队列据此按「时间」判断积压。 */
        fun sendFramed(framed: ByteArray, droppable: Boolean, ptsMs: Long = 0L)
        fun close()
        /** 清掉队列里积压的旧视频帧（文本帧保留），传输开始/结束时让画面立刻回到实时 */
        fun flushVideo() {}
    }
    private val streamClients = CopyOnWriteArrayList<StreamSink>()

    fun registerStream(sink: StreamSink) {
        // 多主控：每个主控各自一条下行流。旧逻辑会关闭已有连接，导致先连的主控画面停在最后一帧
        streamClients.addIfAbsent(sink)
        // 息屏时采集出来的就是纯黑：主控一连上就必须把屏幕点亮，并保持常亮（否则过一会又黑）
        wakeForViewer()
        updateStayAwake()
        // 传输中重连/新开的主控：同步一次「画面已暂停」状态，否则它只会看到静止画面
        if (videoHeld) try {
            broadcastText(JSONObject().put("t", "xfer").put("on", true).toString())
        } catch (_: Exception) {}
        updateEncoderPause()
        // setPaused(false) 会重新挂回 VirtualDisplay 的 Surface；随后必须马上请求 IDR。
        // 否则新观看者只有等固定 2 秒 GOP，甚至在静止画面上一直等不到可解码帧。
        requestKeyFrame()
        // 起播阶段连打几次关键帧：第一次请求可能在握手/派发密钥期间被丢，
        // 主控就只能等下一个 GOP（2 秒）才出画面，表现就是「连上了先黑一会」
        for (delay in longArrayOf(300, 700, 1300, 2100, 3200)) {
            mainHandler.postDelayed({
                if (isSessionActive && streamClients.contains(sink)) requestKeyFrame()
            }, delay)
        }
        // 静止页面不产生新帧，「请求关键帧」要等下一帧才生效 —— 这就是重连后一直黑、
        // 手动点一下屏幕才出画面的原因。1.2 秒后如果编码器一帧都没出过，制造一次极小的
        // 重绘把它逼出来；只在「真的没有帧」时做，不像旧版每次连接都无条件 poke。
        mainHandler.postDelayed({
            if (!isSessionActive || !streamClients.contains(sink)) return@postDelayed
            if ((encoder?.outputFps ?: 0) <= 0) {
                pokeScreenForFrame(0)
                mainHandler.postDelayed({ if (isSessionActive) requestKeyFrame() }, 200)
            }
        }, 1200)
    }

    /** 制造一次极小的屏幕重绘：SurfaceFlinger 只有收到新的画面才会给编码器送帧。
     *  1x1 透明悬浮窗闪一下即可，不改变用户可见内容（需要悬浮窗权限，没有就跳过）。 */
    private fun pokeScreenForFrame(delayMs: Long) {
        val canOverlay = try { Settings.canDrawOverlays(this) } catch (_: Throwable) { false }
        if (!canOverlay) return
        mainHandler.postDelayed({
            if (!isSessionActive) return@postDelayed
            val wm = getSystemService(WINDOW_SERVICE) as? WindowManager ?: return@postDelayed
            val v = android.view.View(this).apply { setBackgroundColor(0x01000000) }
            val lp = WindowManager.LayoutParams(
                1, 1,
                if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                android.graphics.PixelFormat.TRANSLUCENT
            )
            val added = try { wm.addView(v, lp); true } catch (_: Throwable) { false }
            if (!added) return@postDelayed
            mainHandler.postDelayed({ try { wm.removeView(v) } catch (_: Throwable) {} }, 150)
        }, delayMs)
    }


    /** 直连模式不再因为「暂时没有观看者」暂停编码：部分机型 VirtualDisplay 摘掉 Surface
     *  再挂回后不会重新出帧，表现就是「连上了但永远黑屏」。会话期间本来就在前台服务，
     *  空转的耗电远低于一次黑屏带来的体验损失。 */
    private fun updateEncoderPause() {
        encoder?.setPaused(false)
    }

    fun cachedCfg(): ByteArray? = encoder?.cachedConfig()

    /** 发送队列的积压时间预算：档位越高越宽松——高清宁可多几十毫秒延迟，也绝不丢帧花屏；
     *  流畅档相反，网络一慢就尽快丢掉旧画面，保证看到的是最新帧。 */
    fun streamLagBudgetMs(): Long = when (encoder?.preset ?: Pref.quality) {
        "low" -> 300L
        "high" -> if (Build.VERSION.SDK_INT >= 31) 700L else 500L
        else -> 400L
    }

    fun requestKeyFrame() { encoder?.requestKeyframe() }

    /** 主控的一次点按：优先用 shell 注入真实触摸（文件管理器/安装器对无障碍手势没反应） */
    fun tapAt(x: Float, y: Float): Boolean {
        val sh = shell ?: return false
        return sh.tap(x.toInt(), y.toInt())
    }

    /** 新观看者注册后补发 SPS/PPS：配置还没产出时最多等 3 秒，
     *  一旦编码器给出配置就立即下发并请求关键帧，避免「有流量但永远黑屏」。 */
    fun sendConfigWhenReady(sink: StreamSink) {
        val cfg = cachedCfg()
        if (cfg != null) {
            videoFrameFor(cfg)?.let { try { sink.send(0x03, it) } catch (_: Exception) {} }
            return
        }
        thread(isDaemon = true, name = "pc-cfg-wait") {
            var waited = 0
            while (waited < 3000 && isSessionActive && streamClients.contains(sink)) {
                try { Thread.sleep(100) } catch (_: InterruptedException) { return@thread }
                waited += 100
                val c = cachedCfg() ?: continue
                videoFrameFor(c)?.let { try { sink.send(0x03, it) } catch (_: Exception) {} }
                requestKeyFrame()
                return@thread
            }
        }
    }

    // ================= 文件传输让路：传输期间整条画面暂停，Wi-Fi 全给文件 =================
    private val xferCount = java.util.concurrent.atomic.AtomicInteger(0)

    /** 传输期间暂停下发视频（编码器继续跑，只丢发送端，避免重挂 Surface 后黑屏的机型问题） */
    @Volatile private var videoHeld = false

    /** 专用通道开始传输时调用：首个任务暂停画面下发，把带宽全部让给文件；
     *  同时通知主控显示「传输中，画面已暂停」灰色遮罩。 */
    fun beginTransfer() {
        if (xferCount.getAndIncrement() == 0) {
            videoHeld = true
            encoder?.setTransferMode(true)
            flushVideoBacklog()
            broadcastText(JSONObject().put("t", "xfer").put("on", true).toString())
        }
    }

    fun endTransfer() {
        val n = xferCount.decrementAndGet()
        if (n == 0) {
            videoHeld = false
            encoder?.setTransferMode(false)
            flushVideoBacklog()
            requestKeyFrame()
            broadcastText(JSONObject().put("t", "xfer").put("on", false).toString())
        } else if (n < 0) {
            xferCount.set(0)
        }
    }

    private fun flushVideoBacklog() {
        for (s in streamClients) { try { s.flushVideo() } catch (_: Exception) {} }
    }

    fun unregisterStream(sink: StreamSink) {
        streamClients.remove(sink)
        updateStayAwake()
        updateEncoderPause()
    }

    /** 有主控在看就保持屏幕常亮：息屏后采集是纯黑，用户只会以为软件坏了 */
    private var stayAwake: PowerManager.WakeLock? = null
    private fun updateStayAwake() {
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (streamClients.isNotEmpty() && stayAwake == null) {
                stayAwake = pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "pocketcontrol:stayawake")
                    .also { it.setReferenceCounted(false); it.acquire() }
            } else if (streamClients.isEmpty() && stayAwake != null) {
                try { stayAwake?.release() } catch (_: Throwable) {}
                stayAwake = null
            }
        } catch (_: Throwable) {}
    }

    /** 屏幕熄灭时点亮一次（主控刚连上，画面不该是黑的） */
    private fun wakeForViewer() {
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (pm.isInteractive) return
            pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "pocketcontrol:wake"
            ).also { it.setReferenceCounted(false); it.acquire(6000) }
        } catch (_: Throwable) {}
    }

    fun streamBroadcast(type: Int, payload: ByteArray, droppable: Boolean = false) {
        for (s in streamClients) {
            try { s.send(type, payload, droppable) } catch (e: Exception) { unregisterStream(s); try { s.close() } catch (_: Exception) {} }
        }
    }

    /** 给定原始配置帧（SPS/PPS），返回可直接下发的加密帧；加密失败绝不退回明文。 */
    fun videoFrameFor(b: ByteArray): ByteArray? = wrapFrameOrNull(withTag(b))

    private var wake: PowerManager.WakeLock? = null
    // 息屏时投屏只能采到黑屏：把屏幕开关状态同步给主控显示「点一下唤醒」提示
    private var lastScreenOn: Boolean? = null
    private var lastWakeAt = 0L
    private val screenWatch = object : Runnable {
        override fun run() {
            if (!isSessionActive) return
            try {
                if (hasViewer()) {
                    val on = (getSystemService(POWER_SERVICE) as PowerManager).isInteractive
                    if (lastScreenOn != on) broadcastScreenState()
                }
            } catch (_: Throwable) {}
            taskGoneWatch()
            mainHandler.postDelayed(this, 1000)
        }
    }

    // 任务被划掉后，部分 ROM 不会回调 onTaskRemoved（服务继续活着、投屏一直不结束）。
    // 这里直接看本应用还有没有最近任务：连续两次为空就认定用户关掉了 App，立即结束会话。
    private var sessionStartAt = 0L
    private var emptyTaskStreak = 0
    private fun taskGoneWatch() {
        if (!isSessionActive) return
        if (SystemClock.elapsedRealtime() - sessionStartAt < 8000) return   // 刚启动时任务列表可能还没建立
        val hasTask = try {
            (getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager).appTasks.isNotEmpty()
        } catch (_: Throwable) { true }
        if (hasTask) { emptyTaskStreak = 0; return }
        emptyTaskStreak++
        if (emptyTaskStreak >= 2) {
            stopSession("应用已关闭")
            mainHandler.postDelayed({ killSelf() }, 1200)
        }
    }
    private var projection: MediaProjection? = null
    private var encoder: ScreenEncoder? = null
    private var server: HostServer? = null
    private var clipListener: ClipboardManager.OnPrimaryClipChangedListener? = null
    private var shell: ShellBridge? = null
    private var authFails = 0
    @Volatile private var tearingDown = false
    /** 我们自己调用 projection.stop() 时置位，避免把「主动结束」误判成用户点了系统停止而杀进程 */
    @Volatile private var selfStopping = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val rng = SecureRandom()

    // 上传（主控 → 手机）
    private val upLock = Any()
    private var upOs: OutputStream? = null
    private var upId = -1
    private var upSize = 0L
    private var upDone = 0L
    private var upLastProg = 0L
    private var upName = ""
    private var upPath = ""
    // meta 已到、文件还没建好时先缓存数据块，避免开头几块因为流未就绪被丢掉
    private var upStarting = false
    private val upPre = ArrayList<ByteArray>()
    // 建文件期间就收到了 file-up-end：等流就绪后再收尾
    private var upFinishPending = false
    private var upFinishId = -1
    // 最近一次保存结果：主控重连后补发 file-up-end 时重放，避免“文件已保存但页面一直等不到确认”
    private var lastUpId = -1
    private var lastUpOk = false
    private var lastUpPath = ""
    private var lastUpName = ""
    // 并行上传：同一文件的多条连接各写一段偏移，收齐后统一落盘
    private val uploadParts = ConcurrentHashMap<String, UploadPart>()

    private class UploadPart(
        val temp: File, val name: String, val dest: String, val rel: String,
        val size: Long, val parts: Int, val createdAt: Long = System.currentTimeMillis()
    ) {
        val done = BooleanArray(parts)
        var finished = false
        var result: String? = null
    }
    // 下载（手机 → 主控）
    private var dlId = 0
    private var lastSendErrLog = 0L

    // 旋转检测
    private var lastRealW = 0
    private var lastRealH = 0
    private val dispListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            mainHandler.removeCallbacks(rotCheck)
            // 旋转防抖 400→200ms：事件停止后更快重启采集，缩短横竖屏切换的定格时间
            mainHandler.postDelayed(rotCheck, 200)
        }
    }
    private val rotCheck = Runnable {
        val s = realSize()
        if (s.first != lastRealW || s.second != lastRealH) {
            lastRealW = s.first; lastRealH = s.second
            encoder?.requestRestart()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSession("手机端停止了会话")
            return START_NOT_STICKY
        }
        if (instance == null) startSession(intent)
        return START_NOT_STICKY
    }

    /** 任务从最近任务里划掉 = 用户关闭了 App：会话立即结束，绝不在后台继续投屏。
     *  否则手机会隔一会儿又弹「屏幕共享中」，用户以为关不掉。 */
    override fun onTaskRemoved(rootIntent: Intent?) {
        stopSession("应用已关闭")
        // 划掉任务后服务可能被 ROM 保活，直接结束进程：MediaProjection 的 binder 随进程销毁，
        // 系统那条「正在共享屏幕」一定会消失，不会过一会儿再弹一条。
        mainHandler.postDelayed({ killSelf() }, 1200)
        super.onTaskRemoved(rootIntent)
    }

    /** 结束进程，确保投屏会话与全部 binder 一起销毁（只在「用户主动停止/关闭」时调用） */
    private fun killSelf() {
        try { android.os.Process.killProcess(android.os.Process.myPid()) } catch (_: Throwable) {}
    }

    override fun onDestroy() {
        // 系统回收服务（含划掉任务、stopWithTask）时同样要完整拆解：
        // 不 stop projection 会让系统一直显示「共享中」，这是用户反复遇到的残留问题。
        try { stopSession("服务已销毁") } catch (_: Throwable) {}
        try { projection?.stop() } catch (_: Throwable) {}
        projection = null
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Throwable) {}
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTI_ID); nm.cancel(PICK_NOTI_ID); nm.cancel(OPEN_NOTI_ID)
        } catch (_: Throwable) {}
        instance = null
        super.onDestroy()
    }

    private fun startSession(intent: Intent?) {
        try {
            doStartSession(intent)
        } catch (t: Throwable) {
            log("启动失败：${t.message}")
            stopSession("启动失败：${t.message}")
        }
    }

    private fun doStartSession(intent: Intent?) {
        instance = this
        ClipboardBridge.clearCache()
        sessionPin = Pref.pin
        sessionSalt = Crypt.newSalt()
        sessionKey = try { Crypt.deriveKey(sessionPin, sessionSalt) } catch (e: Throwable) { null }
        isSessionActive = true
        sessionStartAt = SystemClock.elapsedRealtime()
        emptyTaskStreak = 0
        cleanupUploadParts(all = false)
        val ver = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (e: Exception) { "?" }
        log("随手控 v$ver 会话已启动")

        createChannel()
        val n = buildNotif("正在启动…")
        if (Build.VERSION.SDK_INT >= 29) {
            // 必须显式声明 mediaProjection 类型：MIUI 在 Android 13 上就回移了安卓 14 的校验，
            // 类型为 0 时 getMediaProjection() 会抛 SecurityException（"require a foreground service..."）。
            startForeground(NOTI_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTI_ID, n)
        }

        val resultCode = pendingProjCode ?: intent?.getIntExtra("code", -1) ?: -1
        @Suppress("DEPRECATION")
        val data = pendingProjData ?: intent?.getParcelableExtra<Intent>("data")
        pendingProjCode = null
        pendingProjData = null
        projection = try {
            (getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager)
                .getMediaProjection(resultCode, data ?: Intent())
        } catch (e: Throwable) {
            log("获取投屏许可失败：${e.javaClass.simpleName}：${e.message}")
            null
        }
        if (projection == null) {
            stopSession("投屏授权失败（系统没有返回录屏许可）")
            return
        }
        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                // 我们自己调的 projection.stop() 会走到这里：只拆解，不结束进程
                if (selfStopping) { mainHandler.post { stopSession("系统投屏已停止") }; return }
                // 用户点了系统「停止共享」：完整拆解后结束进程，避免系统里残留投影会话
                //（否则过一会儿又弹一条「正在共享屏幕」，怎么点都停不干净）
                mainHandler.post { stopSession("系统投屏已停止") }
                mainHandler.postDelayed({ killSelf() }, 1200)
            }
        }, mainHandler)

        @Suppress("DEPRECATION")
        wake = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "pc:session"
            )
            .also { it.acquire(6 * 60 * 60 * 1000L) }

        if (RcAccessibilityService.instance == null) {
            // 设置里可能仍写着「已启用」，但服务实际已解绑（系统回收过或手动关过一次）。
            // 这种状态下画面正常，触控/返回/主页/最近会静默全部失效，所以先强关再开触发重绑。
            if (AccessUtil.isEnabled(this)) {
                try { AccessUtil.disable(this) } catch (_: Exception) {}
            }
            if (!AccessUtil.enable(this)) {
                stopSession("无障碍服务没能自动开启：请到「设置 → 无障碍」里手动打开随手控")
                notifyAccessibility()
                return
            }
            // 绑定是异步的，主线程不能等；稍后确认一次，没连上就明确停下，不带着半个功能跑
            val sessKey = sessionKey
            mainHandler.postDelayed({
                if (isSessionActive && sessionKey === sessKey && RcAccessibilityService.instance == null) {
                    stopSession("无障碍服务没有连上：请到「设置 → 无障碍」里关掉再打开随手控")
                }
            }, 3000)
        }
        // 不再把默认输入法切到隐藏的远控输入法：那会让手机键盘区在远控画面里变成黑块，
        // 且 HyperOS 会拒绝绑定。文字输入改走无障碍「剪贴板+粘贴」，真实输入法正常显示。
        cleanupLegacyIme()
        startClipWatch()
        // Shizuku 运行时启用系统级桥接（真实按键注入+剪贴板特权读写+所有文件访问）；否则回退无障碍
        shell = ShellBridge().also { b ->
            b.log = { log(it) }
            val ok = b.start(this)
            log(if (ok) "完整模式已启用（Shizuku 已连接）"
            else "标准模式（Shizuku 未运行）：触控与按键走无障碍，文件走系统权限")
            if (ok) {
                b.grantFiles(packageName)
                b.grantClip(packageName)
            }
        }
        // 从电脑（后台）打开手机界面需要「显示在其他应用上层 / 后台弹出界面」，
        // 没有它 MIUI 会把系统页面开成小窗（一半黑）或直接没反应
        try {
            if (!Settings.canDrawOverlays(this)) {
                log("未授予「显示在其他应用上层／后台弹出界面」：从电脑打开手机界面可能只闪一下或变成小窗")
                notifyOverlayPermission()
            }
        } catch (_: Throwable) {}
        if (!hasAllFiles()) {
            log("未授予「所有文件访问」：在电脑上浏览/打开手机文件不可用，可在随手控首页「运行权限」里一键开启")
        }

        val s = realSize()
        lastRealW = s.first; lastRealH = s.second
        (getSystemService(DISPLAY_SERVICE) as? DisplayManager)
            ?.registerDisplayListener(dispListener, mainHandler)

        encoder = ScreenEncoder(
            projection!!, this, Pref.quality,
            onVideo = { b, ptsUs, isKey -> pushVideo(b, ptsUs, isKey) },
            onConfig = { w, h ->
                curW = w; curH = h
                pushUi("vid", "$w x $h")
                broadcastText("""{"t":"vid-start","w":$w,"h":$h,"quality":"${Pref.quality}"}""")
            },
            onError = { log(it) }
        )
        encoder?.start()
        updateEncoderPause()   // 直连且尚无主控：先暂停编码，等主控连上再恢复（省电）

        var started = false
        actualPort = Pref.port
        for (attempt in 0 until 12) {
            try {
                val s = HostServer(actualPort, this)
                s.start()
                server = s
                started = true
                break
            } catch (e: Throwable) {
                actualPort++
            }
        }
        if (!started) {
            stopSession("无法开启内置服务器：端口都被占用")
            return
        }
        pushUi("direct-ready", actualPort.toString())
        mainHandler.removeCallbacks(screenWatch)
        mainHandler.postDelayed(screenWatch, 1000)
        notifyUpdate()
    }

    /** 把被控端屏幕开关状态推给主控：息屏时投屏只能采到黑屏，但触控仍可用 */
    private fun broadcastScreenState() {
        val on = try { (getSystemService(POWER_SERVICE) as PowerManager).isInteractive } catch (_: Throwable) { true }
        lastScreenOn = on
        try { broadcastText(JSONObject().put("t", "screen").put("on", on).toString()) } catch (_: Throwable) {}
        if (!on) log("被控端屏幕已息屏：画面为黑屏，主控点一下画面即可唤醒")
    }

    /** 主控点击黑屏时唤醒被控端：息屏下注入的手指事件唤不亮屏幕，必须走系统唤醒键 */
    private fun wakeIfScreenOff() {
        val pm = try { getSystemService(POWER_SERVICE) as PowerManager } catch (_: Throwable) { return }
        if (pm.isInteractive) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastWakeAt < 1500) return
        lastWakeAt = now
        val sh = shell
        if (sh != null && sh.alive) thread { try { sh.key(224) } catch (_: Throwable) {} }
        else mainHandler.post {
            // 没有 Shizuku 时退一步：重新拿一次「亮屏」锁，部分系统会顺带点亮屏幕
            try {
                val w = wake ?: return@post
                if (w.isHeld) w.release()
                w.acquire(6 * 60 * 60 * 1000L)
            } catch (_: Throwable) {}
        }
        mainHandler.postDelayed({ broadcastScreenState() }, 500)
    }

    // ================= 视频推流 =================

    private var encFailStreak = 0
    private var lastEncWarnAt = 0L
    /** 视频帧序号：主控据此判断丢帧/流重启，不需要再靠扫描 NAL 猜关键帧 */
    private var vidSeq = 0

    private fun pushVideo(b: ByteArray, ptsUs: Long, isKeyFrame: Boolean) {
        // 帧：0x01 + 4B 采集时间戳(ms) + 4B 序号 + 1B 标志(bit0=IDR) + H.264
        // 配置包(SPS/PPS)：0x03 + H.264（不带时间戳与序号）
        val isCfg = ptsUs < 0
        // 文件传输期间画面整体暂停：编码器继续出帧（重挂 Surface 在部分机型上会永久黑屏），
        // 但普通帧一帧都不下发，Wi-Fi 全给文件；配置包照发，新连上的主控仍能建解码器。
        if (videoHeld && !isCfg) return
        val now = SystemClock.elapsedRealtime()
        val seq = if (isCfg) 0 else ++vidSeq
        try {
            val framed = buildFramed(isCfg, ptsUs, seq, isKeyFrame, b)
            if (framed == null) {
                // 加密失败绝不能静默丢帧：真机上会表现为「连上了但一直黑屏、毫无提示」。
                encFailStreak++
                if (encFailStreak >= 15 && now - lastEncWarnAt > 5000) {
                    lastEncWarnAt = now
                    log("视频加密连续失败 ${encFailStreak} 帧，画面无法下发")
                    try { broadcastText(JSONObject().put("t", "toast")
                        .put("s", "手机端视频加密失败，画面无法发送").toString()) } catch (_: Throwable) {}
                }
                return
            }
            encFailStreak = 0
            if (streamClients.isNotEmpty()) {
                // 只有非关键帧可以丢：关键帧一丢，主控就再也没有可解码的参考帧（永久黑屏）
                val droppable = !isCfg && !isKeyFrame
                val ptsMs = if (isCfg) 0L else ptsUs / 1000
                for (s in streamClients) {
                    try { s.sendFramed(framed, droppable, ptsMs) } catch (e: Exception) {
                        unregisterStream(s); try { s.close() } catch (_: Exception) {}
                    }
                }
            } else {
                // 没有 HTTP 下行流（主控以 file:// 打开页面）时走 WS 二进制帧，那边自己加密
                broadcastBinaryFallback(plainFrame(isCfg, ptsUs, seq, isKeyFrame, b))
            }
        } catch (e: Exception) {
            if (now - lastSendErrLog > 5000) { lastSendErrLog = now; log("视频发送失败：${e.message}") }
        }
    }

    /**
     * 组装一帧可直接入队的下行数据：TLV 头(5B) + 加密体。
     * 布局 [0..5) TLV | [5..17) IV | [17..) 明文(帧头+H.264)，加密后 IV 填在 [5..17)、
     * 密文就地覆盖 [17..)：整帧只分配一次、只拷一次 H.264（旧实现每帧要拷三次）。
     */
    private fun buildFramed(isCfg: Boolean, ptsUs: Long, seq: Int, isKey: Boolean, b: ByteArray): ByteArray? {
        val head = if (isCfg) 1 else 10
        val ptLen = head + b.size
        val key = sessionKey
        val wire = ByteArray(5 + 12 + ptLen)
        val tag = if (isCfg) 0x03 else 0x01
        wire[0] = tag.toByte()
        wire[17] = tag.toByte()
        if (!isCfg) {
            val pts = (ptsUs / 1000).toInt()
            wire[18] = (pts ushr 24 and 0xff).toByte()
            wire[19] = (pts ushr 16 and 0xff).toByte()
            wire[20] = (pts ushr 8 and 0xff).toByte()
            wire[21] = (pts and 0xff).toByte()
            wire[22] = (seq ushr 24 and 0xff).toByte()
            wire[23] = (seq ushr 16 and 0xff).toByte()
            wire[24] = (seq ushr 8 and 0xff).toByte()
            wire[25] = (seq and 0xff).toByte()
            wire[26] = (if (isKey) 1 else 0).toByte()
        }
        System.arraycopy(b, 0, wire, 17 + head, b.size)
        var bodyLen = ptLen
        if (key != null) {
            val inPlace = try { Crypt.encryptInPlace(key, wire, 17, ptLen, 5); true } catch (_: Throwable) { false }
            if (!inPlace) {
                // 个别实现不支持原地 GCM：退回「另分配一份密文」，宁可多一次拷贝也绝不丢帧
                val plain = wire.copyOfRange(17, 17 + ptLen)
                val enc = try { Crypt.encrypt(key, plain) } catch (e: Exception) {
                    log("数据加密失败：${e.message}")
                    return null
                }
                val alt = ByteArray(5 + enc.size)
                alt[0] = tag.toByte()
                System.arraycopy(enc, 0, alt, 5, enc.size)
                writeTlvLen(alt, enc.size)
                return alt
            }
            bodyLen = 12 + ptLen
        } else {
            // 密钥未就绪（未启用加密）：明文前移到 TLV 头之后
            System.arraycopy(wire, 17, wire, 5, ptLen)
        }
        writeTlvLen(wire, bodyLen)
        return wire
    }

    private fun writeTlvLen(buf: ByteArray, len: Int) {
        buf[1] = (len ushr 24 and 0xff).toByte()
        buf[2] = (len ushr 16 and 0xff).toByte()
        buf[3] = (len ushr 8 and 0xff).toByte()
        buf[4] = (len and 0xff).toByte()
    }

    /** 明文帧（[type][pts][seq][flags][H.264]）：只有 WS 二进制回退路径用得到，由 Sock 负责加密 */
    private fun plainFrame(isCfg: Boolean, ptsUs: Long, seq: Int, isKey: Boolean, b: ByteArray): ByteArray {
        val head = if (isCfg) 1 else 10
        val f = ByteArray(head + b.size)
        f[0] = if (isCfg) 0x03 else 0x01
        if (!isCfg) {
            val pts = (ptsUs / 1000).toInt()
            f[1] = (pts ushr 24 and 0xff).toByte()
            f[2] = (pts ushr 16 and 0xff).toByte()
            f[3] = (pts ushr 8 and 0xff).toByte()
            f[4] = (pts and 0xff).toByte()
            f[5] = (seq ushr 24 and 0xff).toByte()
            f[6] = (seq ushr 16 and 0xff).toByte()
            f[7] = (seq ushr 8 and 0xff).toByte()
            f[8] = (seq and 0xff).toByte()
            f[9] = (if (isKey) 1 else 0).toByte()
        }
        System.arraycopy(b, 0, f, head, b.size)
        return f
    }

    fun sendConfigTo(sink: VideoSink) {
        val cfg = encoder?.cachedConfig()
        if (cfg != null) sink.sendFrame(withTag(cfg))
        encoder?.requestKeyframe()
    }

    /** 没有 HTTP 下行流时（例如主控以 file:// 打开页面），视频/文件走 WS 二进制帧 */
    private fun broadcastBinaryFallback(frame: ByteArray): Boolean {
        val socks = server?.clients.orEmpty()
        if (socks.isEmpty()) return false
        var any = false
        for (c in socks) { if (c.sendFrame(frame)) any = true }
        return any
    }

    /** 配置包（SPS/PPS）前缀：0x03，与带时间戳的视频帧 0x01 区分 */
    private fun withTag(b: ByteArray): ByteArray {
        val f = ByteArray(b.size + 1)
        f[0] = 0x03
        System.arraycopy(b, 0, f, 1, b.size)
        return f
    }

    // ================= 协议：加密包装 =================

    fun wrapText(text: String): String {
        val k = sessionKey ?: return text
        return try {
            val enc = Crypt.encrypt(k, text.toByteArray(Charsets.UTF_8))
            JSONObject().put("t", "enc").put("d", Crypt.b64(enc)).toString()
        } catch (e: Exception) {
            // 加密失败绝不能退回明文：明文一发出，主控会把「剪贴板内容 / 文件回执 / 输入框文本」
            // 当成正常消息接收，端到端加密静默失效而用户完全看不出来。
            // 这里改发一条无内容标记，主控忽略未知类型，同时记一条日志便于排查。
            log("消息加密失败，已丢弃一条下行文本：${e.message}")
            "{\"t\":\"enc-fail\"}"
        }
    }

    fun unwrapText(wrapped: String): String? = try {
        val j = JSONObject(wrapped)
        if (j.optString("t") == "enc") {
            val k = sessionKey ?: return null
            String(Crypt.decrypt(k, Crypt.unb64(j.optString("d"))), Charsets.UTF_8)
        } else {
            // 密钥已协商时，鉴权后的业务消息一律必须加密。
            // 以前这里原样返回明文，导致「密钥还没就绪的窗口期」发出的触控/剪贴板被直接执行，
            // 局域网内也可以绕过加密注入指令。只有密钥本身不可用（极端派生失败）才允许明文模式。
            if (sessionKey != null) null else wrapped
        }
    } catch (e: Exception) { null }

    fun wrapFrame(frame: ByteArray): ByteArray {
        val k = sessionKey ?: return frame
        return wrapFrameOrNull(frame) ?: frame
    }

    /** 加密失败返回 null。视频/文件绝不能在加密失败时退回明文：
     *  主控拿着密钥会把明文当密文解密失败（表现为黑屏/文件损坏），
     *  更糟的是用户以为仍在端到端加密，实际内容已明文上了局域网。 */
    fun wrapFrameOrNull(frame: ByteArray): ByteArray? {
        val k = sessionKey ?: return frame
        return try { Crypt.encrypt(k, frame) } catch (e: Exception) {
            log("数据加密失败：${e.message}")
            null
        }
    }

    fun unwrapFrame(data: ByteArray): ByteArray? {
        val k = sessionKey ?: return data
        return try { Crypt.decrypt(k, data) } catch (e: Exception) { null }
    }

    // ================= 协议：鉴权与握手 =================

    fun tryAuth(text: String): Boolean {
        val j = try { JSONObject(text) } catch (e: Exception) { return false }
        if (j.optString("t") != "auth") return false
        val supplied = j.optString("pin").toByteArray(Charsets.UTF_8)
        val expected = sessionPin.toByteArray(Charsets.UTF_8)
        val ok = expected.isNotEmpty() && java.security.MessageDigest.isEqual(supplied, expected)
        if (ok) return true
        authFails++
        log("PIN 验证失败（第 $authFails 次）")
        try { Thread.sleep(350) } catch (_: Exception) {}
        return false
    }

    fun helloJson(): String {
        val name = try {
            Settings.Global.getString(contentResolver, "device_name") ?: Build.MODEL
        } catch (e: Exception) { Build.MODEL }
        return JSONObject()
            .put("t", "hello")
            .put("w", curW)
            .put("h", curH)
            .put("name", name)
            .put("quality", Pref.quality)
            .put("salt", Crypt.b64(sessionSalt))
            .put("enc", sessionKey != null)
            .toString()
    }

    private var lastHelloLogAt = 0L
    private var lastGoneLogAt = 0L
    private var goneGrace: Runnable? = null
    private val GONE_GRACE_MS = 8000L

    fun onClientHello() {
        cancelGoneGrace()
        val now = SystemClock.elapsedRealtime()
        // 网页会同时建立指令 WS 与视频流，2 秒内重复回调只记一条日志
        if (now - lastHelloLogAt > 2000) log("主控端已连接")
        lastHelloLogAt = now
        // 新主控接手时清掉上一条连接残留的触点（断线/关页面会丢 up）
        RcAccessibilityService.instance?.resetTouches()
        // 息屏时投屏采集到的是全黑画面，且注入事件唤不亮 HyperOS 的锁屏；
        // 主控接入即唤醒一次，避免主控看到黑屏、点一下才有画面
        wakeIfScreenOff()
        broadcastScreenState()
        pushUi("client", "on")
    }

    /** 主控密钥就绪后重发编码配置（SPS/PPS）并请求关键帧 —— 解决密钥派生期间丢配置包导致黑屏 */
    fun onClientReady() {
        val cfg = encoder?.cachedConfig()
        if (cfg != null) {
            try {
                val tagged = withTag(cfg)
                val enc = wrapFrameOrNull(tagged) ?: return
                if (streamClients.isNotEmpty()) streamBroadcast(0x03, enc)
                else broadcastBinaryFallback(tagged)
            } catch (_: Exception) {}
        }
        encoder?.requestKeyframe()
        sendEditRects()
        imeOn = false          // 新主控刚连上：把当前输入法状态无条件同步一次
        updateIme()
        startImeWatch()
    }

    /** 把当前窗口里的输入框位置发给所有主控：主控点击时据此决定是否弹出本机键盘。
     *  屏幕内容变化后主控会主动再问一次（editq），成本只有一次节点遍历。 */
    fun sendEditRects() {
        // 无障碍节点遍历放到主线程（服务回调线程），避免跨线程调用节点接口的不确定性
        mainHandler.post {
            val acc = RcAccessibilityService.instance ?: return@post
            try {
                val rects = JSONArray()
                for (r in acc.editableRects()) {
                    rects.put(
                        JSONArray().put((r[0] * 1000).toInt() / 1000.0).put((r[1] * 1000).toInt() / 1000.0)
                            .put((r[2] * 1000).toInt() / 1000.0).put((r[3] * 1000).toInt() / 1000.0)
                    )
                }
                broadcastText(JSONObject().put("t", "editrects").put("r", rects).toString())
            } catch (_: Throwable) {}
        }
    }

    // ================= 输入法状态（手机系统输入法弹出 → 主控跟随弹键盘） =================
    private var imeOn = false
    /** 输入法窗口高度占屏幕的比例：系统投屏时输入法区域是黑块，主控用它把这块盖成半透明面板 */
    private var imeH = 0f
    private val imeProbe = Runnable { updateIme() }

    /** 无障碍服务看到窗口变化时回调；也用于点击后短时间内的多次复查。 */
    fun onImeMaybeChanged() {
        if (!isSessionActive) return
        mainHandler.post(imeProbe)
    }

    /** 系统输入法弹出/收起时通知所有主控；主控只在收到「弹出」后才调起本机键盘。 */
    private fun updateIme() {
        val acc = RcAccessibilityService.instance ?: return
        val on = try { acc.imeShown() } catch (_: Throwable) { return }
        val h = if (on) (try { acc.imeHeightRatio() } catch (_: Throwable) { 0f }) else 0f
        // 高度变化也要上报：切换输入法/弹出候选栏时黑块高度会变，主控的盖板得跟着走
        if (on == imeOn && kotlin.math.abs(h - imeH) < 0.004f) return
        imeOn = on
        imeH = h
        broadcastText(JSONObject().put("t", "ime").put("on", on).put("h", h.toDouble()).toString())
    }

    /** 点击后输入法要过几百毫秒才完全弹出，分几个时间点复查一次 */
    private fun checkImeSoon() {
        mainHandler.removeCallbacks(imeProbe)
        for (d in longArrayOf(120, 350, 800, 1500)) mainHandler.postDelayed(imeProbe, d)
    }

    /** 兜底轮询：部分系统不派发输入法窗口事件 */
    private val imePoll = object : Runnable {
        override fun run() {
            if (!isSessionActive) return
            updateIme()
            warnEncodeLag()
            sendHostStats()
            // 只要会话还在就继续轮询：此前「没有观看者就停止」会导致之后新主控接入时
            // 输入法状态、编码延迟统计永久停更（要等下一次点击事件才偶然恢复）。
            mainHandler.postDelayed(this, 700)
        }
    }
    private var lastHstatAt = 0L
    /** 每 2 秒把编码排队耗时上报主控顶栏（「编码 xxms」） */
    private fun sendHostStats() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastHstatAt < 2000) return
        lastHstatAt = now
        val lag = encoder?.encodeLagMs ?: 0
        val fps = encoder?.outputFps ?: 0
        broadcastText(JSONObject().put("t", "hstat").put("lag", lag).put("fps", fps).toString())
        // 自动调档已下线：画质/码率只由用户选择决定。之前按「编码排队」自动降码率，
        // 滑动时排队必然升高，结果越滑越降、越降越糊，方向是反的。
    }

    private var lastLagWarnAt = 0L
    private fun warnEncodeLag() {
        val lag = encoder?.encodeLagMs ?: return
        if (lag < 80) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastLagWarnAt < 20000) return
        lastLagWarnAt = now
        log("编码延迟偏高（约 ${lag}ms）：画面会比手指慢半拍，可把画质调低一档")
    }
    /** 有观看者才编码：按实际的流/WS 连接判断，没人看就暂停编码省电。 */
    private fun hasViewer() = streamClients.isNotEmpty() ||
        (server?.clients?.isNotEmpty() == true)

    private fun startImeWatch() {
        mainHandler.removeCallbacks(imePoll)
        mainHandler.post(imePoll)
    }

    /** 画质以被控端设置为准：主控下拉框或手机设置任一处修改都走这里，
     *  重启编码并广播给所有主控，避免网页显示与实际编码不一致。 */
    fun applyQuality(q: String, auto: Boolean = false): Boolean {
        if (q !in QUALITY_PRESETS) return false
        val cur = encoder?.preset ?: Pref.quality
        if (q == cur) return false
        Pref.quality = q
        encoder?.requestRestart(q)
        broadcastText(JSONObject().put("t", "quality").put("preset", q).put("auto", auto).toString())
        try {
            sendBroadcast(Intent(ACTION_QUALITY).setPackage(packageName).putExtra("quality", q))
        } catch (_: Throwable) {}
        return true
    }
    fun onClientGone() {
        val now = SystemClock.elapsedRealtime()
        RcAccessibilityService.instance?.resetTouches()
        if (now - lastGoneLogAt > 2000) log("主控端已断开")
        lastGoneLogAt = now
        pushUi("client", "off")
        // 浏览器切后台、打开文件选择器都会瞬间掐断 WS。先保留下行流和编码 8 秒：
        // 短暂断开再回来可以直接续上；确实关闭或刷新，到期后再清理并暂停编码省电。
        scheduleGoneCleanup()
        if (!hasViewer()) { mainHandler.removeCallbacks(imePoll); imeOn = false }
    }

    private fun cancelGoneGrace() {
        goneGrace?.let { mainHandler.removeCallbacks(it) }
        goneGrace = null
    }

    private fun scheduleGoneCleanup() {
        cancelGoneGrace()
        val r = Runnable {
            goneGrace = null
            if (hasViewer()) return@Runnable   // 宽限期内已经重新连上
            if (server?.clients?.isEmpty() != false) {
                for (s in streamClients) { try { s.close() } catch (_: Exception) {} }
                streamClients.clear()
            }
            updateEncoderPause()
            if (!hasViewer()) { mainHandler.removeCallbacks(imePoll); imeOn = false }
        }
        goneGrace = r
        mainHandler.postDelayed(r, GONE_GRACE_MS)
    }

    // ================= 协议：指令分发 =================

    fun onClientText(raw: String) {
        val text = unwrapText(raw) ?: return
        val j = try { JSONObject(text) } catch (e: Exception) { return }
        val acc = RcAccessibilityService.instance
        val ime = RemoteIme.instance
        when (j.optString("t")) {
            "touch" -> {
                val a = j.optString("a")
                if (a == "down") wakeIfScreenOff()   // 主控点在黑屏上：先点亮屏幕再注入
                acc?.touch(
                    a, j.optInt("p"),
                    j.optDouble("x", 0.0).toFloat(), j.optDouble("y", 0.0).toFloat()
                )
                if (a == "up") checkImeSoon()
            }
            "scroll" -> acc?.scroll(j.optInt("dy"))
            "key" -> handleKey(j.optString("k"), j.optInt("n", 1), acc, ime)
            "text" -> {
                val s = j.optString("s")
                if (s.isEmpty()) return
                // 剪贴板由 App 侧写入（桥接进程的系统 Context 在部分 HyperOS 上创建失败，写不了剪贴板），
                // 再由桥接注入粘贴键在光标处插入：不重设整段文本，刚输入的字不会被冲掉
                lastSelfClip = s; lastSelfClipAt = SystemClock.elapsedRealtime()
                val clipOk = ClipboardBridge.write(this, s)
                val sh = shell
                val pasted = clipOk && ((sh != null && sh.alive && sh.key(279)) || acc?.paste() == true)
                if (!pasted) {
                    if (ime != null) ime.commit(s)
                    else broadcastText("""{"t":"toast","s":"请先在手机上点一下输入框"}""")
                }
            }
            "clip-set" -> {
                val s = j.optString("s")
                lastSelfClip = s; lastSelfClipAt = SystemClock.elapsedRealtime()
                val ok = ClipboardBridge.write(this, s)
                broadcastText(if (ok) """{"t":"clip-ok"}""" else """{"t":"toast","s":"写入手机剪贴板失败"}""")
            }
            "clip-get" -> {
                // shell 读取最多等待 1.5 秒，放到后台线程，绝不能阻塞 WebSocket 接收线程。
                val peek = j.optBoolean("peek")
                thread { requestClipboardRead(auto = false, peek = peek, explicit = true) }
            }
            "file-up-meta" -> startUpload(j.optInt("id"), j.optString("name"), j.optLong("size"), j.optString("dest"))
            "file-up-end" -> finishUpload(j.optInt("id", -1))
            "file-dl-req" -> requestFilePick()
            "fs-list" -> handleFsList(j.optString("path"))
            "fs-get" -> handleFsGet(j.optString("path"))
            // shell 拉起界面最多等 1.2 秒，放后台线程，绝不能卡住 WebSocket 接收（触控会跟着卡）
            "open-fs-dir" -> thread { openFsDir(j.optString("path")) }
            "open-fs-file" -> thread { openFileWith(j.optString("path")) }
            "quality" -> applyQuality(j.optString("preset"))
            "editq" -> sendEditRects()
            "share-list" -> sendShareList()
            "share-clear" -> clearShares()
            // 主控迟迟收不到首帧时请求一个关键帧。只打标记，不重建编码器：
            // 重建会摘挂 VirtualDisplay 的 Surface，MIUI 上挂回后镜像不再刷新（画面卡在最后一帧）
            "kf" -> encoder?.requestKeyframe()
            "ready" -> onClientReady()
            "ping" -> broadcastText(
                JSONObject().put("t", "pong").put("ts", j.optDouble("ts")).toString()
            )
            "end" -> mainHandler.post { stopSession("主控端结束了会话") }
        }
    }

    private fun handleKey(k: String, times0: Int, acc: RcAccessibilityService?, ime: RemoteIme?) {
        val times = times0.coerceIn(1, 32)
        when (k) {
            "back" -> acc?.globalAction("back")
            "home" -> acc?.globalAction("home")
            "recents" -> acc?.globalAction("recents")
            "lock" -> {
                val ok = if (Build.VERSION.SDK_INT >= 28) acc?.globalAction("lock") else false
                if (ok != true) broadcastText("""{"t":"toast","s":"锁屏需要安卓 9+"}""")
            }
            "volup" -> acc?.volume(1)
            "voldown" -> acc?.volume(-1)
            "enter", "del", "tab", "esc", "up", "down", "left", "right" -> {
                val code = when (k) {
                    "enter" -> 66; "del" -> 67; "tab" -> 61; "esc" -> 111
                    "up" -> 19; "down" -> 20; "left" -> 21; "right" -> 22; else -> 0
                }
                val sh = shell
                // shell 注入真实 KeyEvent；失败时退回无障碍，避免按键静默失效
                val ok = sh != null && sh.alive && sh.key(code, times)
                if (!ok) {
                    if (ime != null) {
                        when (k) {
                            "enter" -> ime.keyEvent(66)
                            "del" -> ime.del(times)
                            "tab" -> ime.keyEvent(61)
                            "esc" -> ime.keyEvent(111)
                            "up" -> ime.keyEvent(19)
                            "down" -> ime.keyEvent(20)
                            "left" -> ime.keyEvent(21)
                            "right" -> ime.keyEvent(22)
                        }
                    } else repeat(times) { acc?.inputKeyFallback(k) }
                }
            }
        }
    }

    /** 若默认输入法是随手控的远控输入法（会让键盘区在投屏里变黑块），
     *  改回用户原来的输入法，并把远控输入法移出启用列表。 */
    private fun cleanupLegacyIme() {
        try {
            val ours = ImeUtil.imeId(this)
            val def = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD) ?: ""
            val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_INPUT_METHODS) ?: ""
            val list = enabled.split(':').filter { it.isNotBlank() }
            if (def.equals(ours, ignoreCase = true)) {
                val alt = list.firstOrNull { !it.substringBefore(';').equals(ours, ignoreCase = true) }
                if (alt != null) {
                    val altId = alt.substringBefore(';')
                    Settings.Secure.putString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD, altId)
                }
            }
            if (list.any { it.substringBefore(';').equals(ours, ignoreCase = true) }) {
                val cleaned = list.filter { !it.substringBefore(';').equals(ours, ignoreCase = true) }
                Settings.Secure.putString(contentResolver, Settings.Secure.ENABLED_INPUT_METHODS, cleaned.joinToString(":"))
            }
        } catch (_: Throwable) {
        }
    }

    fun onClientBinary(data: ByteArray) {
        if (data.isEmpty()) return
        if (data[0] == 0x02.toByte()) {
            val payload = data.copyOfRange(1, data.size)
            synchronized(upLock) {
                if (upStarting) { upPre.add(payload); return }
                val os = upOs ?: return
                writeUploadLocked(os, payload)
            }
        }
    }

    /** 调用方须持有 upLock */
    private fun writeUploadLocked(os: OutputStream, payload: ByteArray) {
        try {
            os.write(payload)
            upDone += payload.size
            if (upDone - upLastProg > 512 * 1024 || (upSize > 0 && upDone >= upSize)) {
                upLastProg = upDone
                broadcastText(
                    JSONObject().put("t", "file-progress").put("id", upId)
                        .put("done", upDone).toString()
                )
            }
        } catch (e: Exception) { log("写入文件失败：${e.message}") }
    }

    private fun clipboard(): ClipboardManager =
        getSystemService(CLIPBOARD_SERVICE) as ClipboardManager

    private val clipExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "pc-clipboard").apply { isDaemon = true }
    }

    /** shell 不可用/超时也返回明确结果，让统一核心能区分“空”和“读不到”。 */
    private fun shellClipRead(): ClipboardBridge.ShellRead? {
        val sh = shell ?: return null
        if (!sh.alive) return null
        val r = try { sh.getClip(1200) } catch (t: Throwable) {
            return ClipboardBridge.ShellRead(false, "", t.message ?: "桥接读取异常")
        }
        return if (r == null) ClipboardBridge.ShellRead(false, "", "Shizuku 桥接响应超时")
        else ClipboardBridge.ShellRead(r.ok, r.text, r.reason)
    }

    /**
     * 所有剪贴板读取的唯一调度入口。始终在单线程 executor 中执行：
     * shell 等待最多 1.2s，不阻塞 WS 接收线程，也不让多次监听回调并发读剪贴板。
     */
    private fun requestClipboardRead(auto: Boolean, peek: Boolean = false, explicit: Boolean = false) {
        if (!isSessionActive) return
        try {
            clipExecutor.execute {
                if (!isSessionActive) return@execute
                // 后台且没有 shell 时，系统不会给出内容；自动监听直接忽略，避免拿旧缓存反复打扰主控。
                if (auto && !ClipboardBridge.isForeground && shell?.alive != true) return@execute
                val r = try { ClipboardBridge.read(this, ::shellClipRead) }
                catch (t: Throwable) { ClipboardBridge.Result("", ok = false, restricted = true,
                    error = t.message ?: "读取失败") }
                if (r.text.isNotEmpty()) {
                    val now = SystemClock.elapsedRealtime()
                    if (auto) {
                        if (r.fromCache) return@execute
                        if (r.text == lastSelfClip && now - lastSelfClipAt < SELF_CLIP_ECHO_WINDOW_MS) return@execute
                        if (r.text == lastPushedClip && now - lastPushedAt < CLIP_ECHO_WINDOW_MS) {
                            lastPushedAt = now
                            return@execute
                        }
                    }
                    lastPushedClip = r.text; lastPushedAt = now
                    val o = JSONObject().put("t", "clip").put("s", r.text)
                    if (auto) o.put("auto", true)
                    if (peek) o.put("peek", true)
                    if (r.fromCache) o.put("cached", true)
                    if (r.restricted) o.put("restricted", true)
                    r.error?.let { o.put("e", it) }
                    broadcastText(o.toString())
                    if (!peek && !r.fromCache) cancelClipNotification()
                    return@execute
                }
                if (auto) return@execute
                val o = JSONObject().put("t", "clip").put("s", "")
                if (peek) o.put("peek", true)
                if (!r.ok || r.restricted) {
                    o.put("e", r.error ?: "当前无法读取手机剪贴板")
                    o.put("restricted", true)
                    o.put("needAction", true)
                }
                broadcastText(o.toString())
                // 用户明确点了“重新读取”且系统限制后台访问：给一条通知并尝试透明前台读取。
                // 不使用悬浮窗 flags、循环 sleep 或特权权限去赌系统行为。
                if (explicit && !peek && r.restricted && !ClipboardBridge.isForeground) {
                    mainHandler.post { presentClipboardConsent() }
                }
            }
        } catch (_: Exception) {}
    }

    /** ClipboardActivity 获得焦点后调用：在剪贴板线程采集并推送，不阻塞 UI。 */
    fun onForegroundClipboard() {
        if (!isSessionActive) return
        try {
            clipExecutor.execute {
                if (!isSessionActive) return@execute
                val r = ClipboardBridge.captureForeground(this)
                if (r.text.isNotEmpty()) {
                    val now = SystemClock.elapsedRealtime()
                    if (r.text == lastSelfClip && now - lastSelfClipAt < SELF_CLIP_ECHO_WINDOW_MS) {
                        cancelClipNotification()
                        broadcastText(JSONObject().put("t", "toast").put("s", "手机剪贴板已与电脑同步").toString())
                        return@execute
                    }
                    lastPushedClip = r.text; lastPushedAt = now
                    broadcastText(JSONObject().put("t", "clip").put("s", r.text)
                        .put("auto", true).toString())
                    cancelClipNotification()
                } else {
                    broadcastText(JSONObject().put("t", "clip").put("s", "")
                        .put("e", "手机剪贴板为空").toString())
                    cancelClipNotification()
                }
            }
        } catch (_: Exception) {}
    }

    private fun presentClipboardConsent() {
        val pi = PendingIntent.getActivity(
            this, 5,
            Intent(this, ClipboardActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        try {
            val n = Notification.Builder(this, PICK_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_fg)
                .setContentTitle("同步手机剪贴板")
                .setContentText("Android 限制后台读取；点此短暂打开随手控完成同步")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(CLIP_NOTI_ID, n)
        } catch (_: Exception) {}
        // 部分系统允许前台服务从后台拉起透明 Activity；被拦截时上面的通知仍然可用。
        try { startActivity(Intent(this, ClipboardActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Throwable) {}
    }

    private fun cancelClipNotification() {
        try {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).cancel(CLIP_NOTI_ID)
        } catch (_: Exception) {}
    }

    /** 剪贴板自动同步（手机→主控）：监听系统剪贴板变化，读到新内容就推给主控。 */
    private fun startClipWatch() {
        if (clipListener != null) return
        val cm = clipboard()
        val l = ClipboardManager.OnPrimaryClipChangedListener {
            mainHandler.removeCallbacks(clipWatchFire)
            // 150ms 去抖：部分 ROM 一次复制会回调多次；只调度一次非阻塞读取。
            mainHandler.postDelayed(clipWatchFire, 150)
        }
        clipListener = l
        try { cm.addPrimaryClipChangedListener(l) } catch (_: Exception) {}
    }

    private val clipWatchFire = Runnable { requestClipboardRead(auto = true) }

    private fun stopClipWatch() {
        mainHandler.removeCallbacks(clipWatchFire)
        val l = clipListener ?: return
        clipListener = null
        try { clipboard().removePrimaryClipChangedListener(l) } catch (_: Exception) {}
    }

    fun broadcastText(text: String) {
        // 下行流拥塞时 StreamQueue 会对可靠消息短暂背压；不能在主线程（剪贴板/输入法回调）等待，
        // 否则多个慢客户端叠加可能 ANR。统一放到单线程发送队列，同时保证文本消息顺序。
        try {
            textSender.execute {
                try {
                    val wrapped = wrapText(text)
                    val payload = wrapped.toByteArray(Charsets.UTF_8)
                    for (s in streamClients) {
                        try { s.send(0x10, payload) }
                        catch (e: Exception) { unregisterStream(s); try { s.close() } catch (_: Exception) {} }
                    }
                    // 没有可用 HTTP 下行流（例如 file:// 主控、流正在重建）时走 WS 文本帧，
                    // 否则 ping/pong、文件回执、剪贴板会全部丢失。
                    if (streamClients.isEmpty()) {
                        for (c in server?.clients.orEmpty()) { try { c.send(wrapped) } catch (_: Exception) {} }
                    }
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    private val textSender = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "pc-text-downlink").apply { isDaemon = true }
    }

    // ================= 文件收发 =================

    private val pickNotiFallback = Runnable { showPickNotification() }

    /** 主控请求从手机下载文件：拉起透明 PickerActivity；被后台限制静默拦截时补发通知兜底 */
    private fun requestFilePick() {
        try {
            startActivity(Intent(this, PickerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Throwable) {
        }
        mainHandler.removeCallbacks(pickNotiFallback)
        mainHandler.postDelayed(pickNotiFallback, 1000)
        broadcastText("""{"t":"toast","s":"请在手机画面中选择文件；如未弹出，请点击通知栏「选择要发送的文件」"}""")
    }

    /** PickerActivity 成功起来后调用：取消兜底通知 */
    fun cancelPickFallback() {
        mainHandler.removeCallbacks(pickNotiFallback)
        try {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).cancel(PICK_NOTI_ID)
        } catch (_: Exception) {}
    }

    private fun showPickNotification() {
        try {
            val pi = PendingIntent.getActivity(
                this, 3,
                Intent(this, PickerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val n = Notification.Builder(this, PICK_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_fg)
                .setContentTitle(getString(R.string.pick_title))
                .setContentText(getString(R.string.pick_text))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(PICK_NOTI_ID, n)
        } catch (e: Throwable) {
            log("发送文件选择通知失败：${e.message}")
        }
    }

    /** 主控→手机：保存到用户指定的接收目录（默认 下载/随手控），保留原文件名，完成后回报完整路径。 */
    private fun startUpload(id: Int, name: String, size: Long, dest: String) {
        val safeName = name.replace(Regex("[\\\\/]"), "_").ifBlank { "file" }
        // 接收位置白名单（借鉴 scrcpy --push-target 的「明确目的地」），避免任意路径写入
        val rel = when (dest) {
            "downloadroot" -> android.os.Environment.DIRECTORY_DOWNLOADS
            else -> android.os.Environment.DIRECTORY_DOWNLOADS + "/随手控"
        }
        synchronized(upLock) {
            closeUploadLocked()   // 上一份没收到结束帧的残留先关掉，避免数据写串到新文件
            upId = id; upSize = size; upDone = 0; upLastProg = 0; upName = safeName
            upPath = "$rel/$safeName"
            upStarting = true
        }
        thread {
            try {
                val os: OutputStream
                if (Build.VERSION.SDK_INT >= 29) {
                    // 不用 IS_PENDING：它会让 MediaStore 生成 .pending-<id>-<name> 临时文件名（用户看到的怪前缀）
                    val cv = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
                        put(MediaStore.MediaColumns.MIME_TYPE, mimeOf(safeName))
                        put(MediaStore.MediaColumns.RELATIVE_PATH, rel)
                    }
                    val uri = contentResolver.insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv
                    ) ?: throw IllegalStateException("MediaStore 插入失败")
                    os = contentResolver.openOutputStream(uri)
                        ?: throw IllegalStateException("打开文件失败")
                } else {
                    val dir = File(
                        android.os.Environment.getExternalStoragePublicDirectory(
                            android.os.Environment.DIRECTORY_DOWNLOADS
                        ), if (dest == "downloadroot") "" else "随手控"
                    )
                    dir.mkdirs()
                    os = FileOutputStream(File(dir, safeName))
                }
                var pendingFinish = -2
                synchronized(upLock) {
                    if (upId != id) {   // 已被更新的一次上传取代：丢弃本次
                        try { os.close() } catch (_: Exception) {}
                        return@thread
                    }
                    upOs = os
                    upStarting = false
                    for (b in upPre) writeUploadLocked(os, b)   // 补写建文件期间先到的块
                    upPre.clear()
                    if (upFinishPending) { pendingFinish = upFinishId; upFinishPending = false; upFinishId = -1 }
                }
                broadcastText("""{"t":"file-up-ack","id":$id}""")
                if (pendingFinish != -2) finishUpload(pendingFinish)
            } catch (e: Throwable) {
                synchronized(upLock) {
                    if (upId == id) {
                        try { upOs?.close() } catch (_: Exception) {}
                        clearUploadLocked()
                    }
                }
                log("接收文件失败：${e.message}")
                broadcastText(JSONObject().put("t", "file-end").put("id", id).put("ok", false).toString())
            }
        }
    }

    /** 主控发来 file-up-end。按 id 幂等：重复/重连后补发的结束帧重放上次结果，绝不动另一份正在接收的文件。 */
    private fun finishUpload(id0: Int) {
        thread {
            var msg: String? = null
            var savedName = ""
            synchronized(upLock) {
                if (upStarting) {
                    // 文件还在创建：先记下，等流就绪后由 startUpload 调用收尾
                    upFinishPending = true; upFinishId = id0
                    return@thread
                }
                val id = if (id0 >= 0) id0 else upId
                val os = upOs
                if (id != upId) {
                    msg = if (id >= 0 && id == lastUpId)
                        JSONObject().put("t", "file-end").put("id", id).put("ok", lastUpOk)
                            .put("name", lastUpName).put("path", lastUpPath).toString()
                    else
                        JSONObject().put("t", "file-end").put("id", id).put("ok", false)
                            .put("unknown", true).toString()
                } else if (os == null) {
                    msg = JSONObject().put("t", "file-end").put("id", id).put("ok", false)
                        .put("unknown", true).toString()
                } else {
                    val savedId = upId
                    savedName = upName
                    try { os.flush(); os.close() } catch (_: Exception) {}
                    lastUpId = savedId; lastUpOk = true; lastUpName = upName; lastUpPath = upPath
                    msg = JSONObject().put("t", "file-end").put("id", savedId).put("ok", true)
                        .put("path", upPath).put("name", upName).toString()
                    log("文件已保存：$upPath")
                    clearUploadLocked()
                }
            }
            msg?.let { broadcastText(it) }
            if (savedName.isNotEmpty()) pushUi("saved", savedName)
        }
    }

    /** 调用方须持有 upLock */
    private fun closeUploadLocked() {
        try { upOs?.flush() } catch (_: Exception) {}
        try { upOs?.close() } catch (_: Exception) {}
        clearUploadLocked()
    }

    /** 调用方须持有 upLock */
    private fun clearUploadLocked() {
        upOs = null; upId = -1; upSize = 0; upDone = 0; upLastProg = 0; upName = ""; upPath = ""
        upStarting = false; upPre.clear(); upFinishPending = false; upFinishId = -1
    }

    /** 专用 HTTP 上传通道：流式读请求体（[4 字节大端长度][AES-GCM 密文]…），解密直写接收目录。
     *  独立于 WS 上传状态机，不与触控指令/视频挤同一条队列。rel 为文件夹上传的相对子目录（逐段净化防穿越）。
     *  plain=true 表示主控关了「传输加密」：帧内是明文，不做解密（PIN 仍校验）。
     *  返回 JSON 结果字符串（由 HostServer 加密后回给主控）。调用方须在独立线程阻塞执行。 */
    fun receiveHttpUpload(name: String, dest: String, rel: String, total: Long, expectedSize: Long? = null,
                          ins: java.io.InputStream, plain: Boolean = false): String {
        val safeName = name.replace(Regex("[\\\\/]"), "_").ifBlank { "file" }
        val (relPath, savedPath) = uploadTarget(dest, rel, safeName)
        var os: OutputStream? = null
        var savedUri: Uri? = null      // 中断/取消时删掉半截文件，不留垃圾
        var savedFile: File? = null
        var completed = false
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                val cv = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
                    put(MediaStore.MediaColumns.MIME_TYPE, mimeOf(safeName))
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                    ?: throw IllegalStateException("MediaStore 插入失败")
                savedUri = uri
                os = contentResolver.openOutputStream(uri) ?: throw IllegalStateException("打开文件失败")
            } else {
                val f = File(android.os.Environment.getExternalStorageDirectory(), savedPath)
                f.parentFile?.mkdirs()
                savedFile = f
                os = FileOutputStream(f)
            }
            val din = java.io.DataInputStream(ins)
            val key = sessionKey
            var remaining = total
            var written = 0L
            while (remaining > 0) {
                if (remaining < 4) throw IllegalStateException("帧头不完整")
                val len = din.readInt().toLong() and 0xffffffffL
                remaining -= 4
                if (len <= 0 || len > remaining || len > 8 * 1024 * 1024) throw IllegalStateException("帧长度异常 $len")
                val enc = ByteArray(len.toInt())
                din.readFully(enc)
                remaining -= len
                val body = if (key != null && !plain) Crypt.decrypt(key, enc) else enc
                os.write(body)
                written += body.size
            }
            // 声明了原始文件大小时必须逐字节一致，防止代理截断/客户端 bug 留下「成功」的残缺文件
            if (expectedSize != null && written != expectedSize)
                throw IllegalStateException("接收不完整（$written/$expectedSize 字节）")
            os.flush(); os.close(); os = null
            completed = true
            log("文件已保存（专用通道）：$savedPath")
            // 记下我们写入的 MediaStore URI：之后「打开文件位置」用它，不需要任何存储权限
            savedUri?.let {
                val key = try { File(fsRoot(), savedPath).canonicalPath } catch (_: Throwable) { savedPath }
                ownUploads[key] = it
            }
            pushUi("saved", safeName)
            JSONObject().put("ok", true).put("path", savedPath).put("name", safeName).toString()
        } catch (e: Throwable) {
            try { os?.close() } catch (_: Exception) {}
            if (!completed) {
                savedUri?.let { try { contentResolver.delete(it, null, null) } catch (_: Exception) {} }
                savedFile?.let { try { it.delete() } catch (_: Exception) {} }
            }
            log("接收文件失败（专用通道）：${e.message}")
            JSONObject().put("ok", false).put("err", e.message ?: "写入失败").toString()
        }
    }

    /** 接收目录只允许「下载」或「下载/随手控」下的位置；rel 逐段净化，防止 ../ 穿越。 */
    private fun uploadTarget(dest: String, rel: String, name: String): Pair<String, String> {
        val baseRel = when (dest) {
            "downloadroot" -> android.os.Environment.DIRECTORY_DOWNLOADS
            else -> android.os.Environment.DIRECTORY_DOWNLOADS + "/随手控"
        }
        val sub = rel.split('/').map { it.replace(Regex("[\\\\:]"), "_").trim() }
            .filter { it.isNotEmpty() && it != "." && it != ".." }.joinToString("/")
        val relPath = if (sub.isEmpty()) baseRel else "$baseRel/$sub"
        return relPath to "$relPath/$name"
    }

    private fun uploadTempDir(): File {
        val base = getExternalFilesDir(null) ?: cacheDir
        return File(base, "xfer").apply { mkdirs() }
    }

    /** 应用启动/结束时清理并行上传的临时文件：结束全删，启动只删一小时前的残留（可能还有别处在传） */
    private fun cleanupUploadParts(all: Boolean) {
        val now = System.currentTimeMillis()
        try {
            uploadTempDir().listFiles()?.forEach {
                if (all || now - it.lastModified() > 3600_000) it.delete()
            }
        } catch (_: Exception) {}
        if (all) uploadParts.clear()
    }

    /** 并行上传的一段：body 是 [4 字节长度][密文] 帧，按 off 写入临时文件；
     *  各段到齐后在最后一段的请求里统一落盘并返回保存路径，其余段只回 part ack。 */
    fun receiveHttpUploadPart(uid: String, name: String, dest: String, rel: String, size: Long,
                              off: Long, end: Long?, part: Int, parts: Int, total: Long,
                              ins: java.io.InputStream, plain: Boolean = false): String {
        fun err(m: String) = JSONObject().put("ok", false).put("err", m).toString()
        if (!Regex("^[A-Za-z0-9_-]{1,48}$").matches(uid)) return err("任务标识异常")
        if (size <= 0 || off < 0 || off >= size || part !in 0 until parts || parts !in 1..8 || total <= 0)
            return err("分片参数异常")
        if (end != null && (end <= off || end > size)) return err("分片区间异常")
        val safeName = name.replace(Regex("[\\\\/]"), "_").ifBlank { "file" }
        // 清理超过 6 小时未完成的残留分片（浏览器崩溃/断电），避免临时目录无限占空间
        if (uploadParts.size > 16) {
            val cutoff = System.currentTimeMillis() - 6 * 60 * 60 * 1000
            for ((oldUid, old) in uploadParts.entries.toList()) {
                if (old.createdAt < cutoff && uploadParts.remove(oldUid) != null) {
                    try { old.temp.delete() } catch (_: Exception) {}
                }
            }
        }
        val job = uploadParts.computeIfAbsent(uid) {
            UploadPart(File(uploadTempDir(), "$uid.part"), safeName, dest, rel, size, parts)
        }
        if (job.size != size || job.parts != parts || job.name != safeName) return err("分片信息不一致")
        synchronized(job) { if (job.finished) return job.result ?: err("已结束") }
        try {
            RandomAccessFile(job.temp, "rw").use { raf ->
                raf.seek(off)
                val din = java.io.DataInputStream(ins)
                val key = sessionKey
                var remaining = total
                var pos = off
                while (remaining > 0) {
                    if (remaining < 4) throw IllegalStateException("帧头不完整")
                    val len = din.readInt().toLong() and 0xffffffffL
                    remaining -= 4
                    if (len <= 0 || len > remaining || len > 8 * 1024 * 1024)
                        throw IllegalStateException("帧长度异常 $len")
                    val enc = ByteArray(len.toInt())
                    din.readFully(enc)
                    remaining -= len
                    val body = if (key != null && !plain) Crypt.decrypt(key, enc) else enc
                    if (pos + body.size > size) throw IllegalStateException("分片超出文件大小")
                    raf.write(body)
                    pos += body.size
                }
                // 网页为每段声明 [off,end)；必须正好写满，提前 EOF 的分片不得标记完成。
                // 旧客户端不传 end 时退化为只检查非空，最终仍有 temp.length()==size 兜底。
                if (end != null && end > off && pos != end)
                    throw IllegalStateException("分片不完整（${pos - off}/${end - off} 字节）")
                if (pos <= off) throw IllegalStateException("分片内容为空")
            }
        } catch (e: Throwable) {
            return err(e.message ?: "写入失败")
        }
        synchronized(job) {
            if (job.finished) return job.result ?: err("已结束")
            job.done[part] = true
            if (job.done.any { !it }) return JSONObject().put("ok", true).put("part", true).toString()
            job.finished = true
            val r = savePartUpload(job)
            job.result = r
            uploadParts.remove(uid)
            try { job.temp.delete() } catch (_: Exception) {}
            return r
        }
    }

    private fun savePartUpload(job: UploadPart): String {
        return try {
            if (job.temp.length() != job.size)
                throw IllegalStateException("文件不完整（${job.temp.length()}/${job.size}）")
            val (relPath, savedPath) = uploadTarget(job.dest, job.rel, job.name)
            if (Build.VERSION.SDK_INT >= 29) {
                val cv = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, job.name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mimeOf(job.name))
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                    ?: throw IllegalStateException("MediaStore 插入失败")
                try {
                    val out = contentResolver.openOutputStream(uri)
                        ?: throw IllegalStateException("打开文件失败")
                    out.use { o -> job.temp.inputStream().use { it.copyTo(o, 256 * 1024) } }
                } catch (e: Throwable) {
                    try { contentResolver.delete(uri, null, null) } catch (_: Exception) {}
                    throw e
                }
            } else {
                val dir = File(android.os.Environment.getExternalStorageDirectory(), relPath)
                dir.mkdirs()
                job.temp.inputStream().use { i -> FileOutputStream(File(dir, job.name)).use { i.copyTo(it, 256 * 1024) } }
            }
            log("文件已保存：$savedPath")
            pushUi("saved", job.name)
            JSONObject().put("ok", true).put("path", savedPath).put("name", job.name).toString()
        } catch (e: Throwable) {
            log("接收文件失败：${e.message}")
            JSONObject().put("ok", false).put("err", e.message ?: "写入失败").toString()
        }
    }

    /** PickerActivity 的 SAF 选择器返回后调用 */
    fun startDownload(uri: Uri) {
        thread {
            val id = ++dlId
            try {
                val name = queryName(uri) ?: "file_${System.currentTimeMillis()}"
                val size = try {
                    contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
                } catch (e: Exception) { -1L }
                broadcastText(
                    JSONObject().put("t", "file-meta").put("id", id)
                        .put("name", name).put("size", size).toString()
                )
                contentResolver.openInputStream(uri)?.use { ins ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        val f = ByteArray(n + 1)
                        f[0] = 0x02
                        System.arraycopy(buf, 0, f, 1, n)
                        val enc = wrapFrameOrNull(f)
                            ?: throw IOException("文件数据加密失败，已中止发送")
                        if (streamClients.isNotEmpty()) streamBroadcast(0x02, enc)
                        else if (!broadcastBinaryFallback(f)) throw IOException("没有可用的主控通道")
                    }
                }
                broadcastText(JSONObject().put("t", "file-end").put("id", id).put("ok", true).toString())
                log("文件已发送：$name")            } catch (e: Throwable) {
                log("发送文件失败：${e.message}")
                broadcastText(JSONObject().put("t", "file-end").put("id", id).put("ok", false).toString())
            }
        }
    }

    // ================= 网页文件管理（手机→主控，借鉴小米妙享：电脑侧浏览手机存储） =================

    private fun fsRoot(): File = android.os.Environment.getExternalStorageDirectory()

    /** 是否拥有「所有文件访问」：Shizuku 桥接已 appops 授予 MANAGE_EXTERNAL_STORAGE（API30+），或旧版已授读权限 */
    private fun hasAllFiles(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) android.os.Environment.isExternalStorageManager()
        else checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    /** 把请求路径限制在 /sdcard 子树内，canonical 化防穿越；越界/非法返回 null */
    private fun resolveFs(path: String): File? = try {
        val rootCanon = fsRoot().canonicalPath
        val c = (if (path.isBlank()) fsRoot() else File(path)).canonicalFile
        if (c.canonicalPath == rootCanon || c.canonicalPath.startsWith(rootCanon + File.separator)) c else null
    } catch (e: Exception) { null }

    /** 专用下载通道：解析 /sdcard 内的单个文件（需「所有文件访问」），非法/越界/非文件返回 null */
    fun fileForDownload(path: String): File? {
        if (!hasAllFiles()) return null
        val f = resolveFs(path) ?: return null
        return if (f.isFile) f else null
    }

    /**
     * 主控点「打开文件保存位置」。
     *
     * 和手机上的通行做法一致：弹系统的「打开方式」选择器，由用户自己选用哪个文件管理器/应用，
     * 不再替用户默认某一个（个别机型的系统文件管理器对无障碍注入的点击没反应）。
     */
    fun openFsDir(path: String) {
        val f = resolveFs(path) ?: run {
            broadcastText(JSONObject().put("t", "open-dir-result").put("ok", false)
                .put("path", path).toString())
            return
        }
        val dir = if (f.isDirectory) f else f.parentFile ?: f
        val file = f.takeIf { it.isFile }
        val absolute = dir.absolutePath
        val reasons = ArrayList<String>()
        // 权限只在真的用到时提醒：发一条可点击的通知，同时告诉主控缺什么；
        // 之后仍照常尝试其它入口，不会因为缺权限就什么都不做。
        val miss = missingPerms()
        if (miss.isNotEmpty()) {
            for (n in miss) notifyPerm(n)
            broadcastPermHint(miss)
            for (n in miss) reasons.add(if (n == "files") "缺少「所有文件访问」" else "缺少「后台弹出界面」")
            log("打开文件位置缺少权限：${miss.joinToString("/")}（已发通知，点通知可直接授权）")
        }
        // 不在应用内时，系统（尤其 MIUI）会静默吞掉启动请求且 startActivity 不抛异常，
        // 结果就是主控提示「已在手机上打开」而手机毫无反应。所以只要不在前台，
        // 就直接把路径交给主控复制到剪贴板，让用户自己粘到文件管理器里定位。
        if (!isAppForeground()) {
            // 主控会把路径复制到自己的剪贴板，手机这边也写一份，两端直接都有
            try {
                lastSelfClip = absolute; lastSelfClipAt = SystemClock.elapsedRealtime()
                ClipboardBridge.write(this, absolute)
            } catch (_: Throwable) {}
            broadcastText(JSONObject().put("t", "open-dir-result").put("ok", false)
                .put("path", absolute).put("clip", true).put("error", "").toString())
            log("不在应用内：路径已复制到两端剪贴板（$absolute）")
            return
        }
        try {
            // 拿到「所有文件访问」不等于能用 externalstorage 的 document URI（系统对这两件事分开授权），
            // 读不到时带上 FLAG_GRANT_READ_URI_PERMISSION 启动会被系统直接抛 SecurityException，
            // 表现就是「怎么点都没反应，只有开着随手控时偶尔有效」。
            val dirUri = if (hasAllFiles()) docUriFor(dir) else null
            val dirIntent = if (dirUri != null && canReadUri(dirUri)) {
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(dirUri, "vnd.android.document/directory")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } else {
                reasons.add("定位文件夹：系统未允许直接打开该目录")
                null
            }
            // 附加入口：用某个应用直接打开这个文件（图片/视频/文本/APK 各自的可选项）
            val fileIntent = file?.let { buildFileIntent(it) }?.also { grantOwnUri(it, allResolvers = true) }
            val target = dirIntent ?: fileIntent
            if (target == null) {
                reasons.add("没有可用的打开方式")
                failOpen(absolute, reasons)
                return
            }
            // 选择器必须显式带上 NEW_TASK：否则从 Service/无障碍上下文启动会直接抛异常（后台尤其明显）
            val chooser = Intent.createChooser(target, "打开方式").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (dirIntent != null && fileIntent != null) {
                    putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(fileIntent))
                }
            }
            if (launchChooser(chooser)) {
                broadcastText(JSONObject().put("t", "open-dir-result").put("ok", true).toString())
                return
            }
            reasons.add("打开方式：${lastChooserError.ifBlank { "系统未允许启动界面" }}")
            // 选择器拉不起来（后台被拦）：退到「用文件本身打开」
            if (fileIntent != null && launchChooser(fileIntent)) {
                broadcastText(JSONObject().put("t", "open-dir-result").put("ok", true).toString())
                return
            }
            // 最后：通知栏留一个手动入口（点一下必定以前台身份打开）+ 主控网页文件面板兜底
            notifyOpenDir(chooser, dir)
            failOpen(absolute, reasons)
        } catch (e: Throwable) {
            log("打开文件位置失败：${e.message}")
            failOpen(absolute, reasons.apply { add(e.message ?: e.javaClass.simpleName) })
        }
    }

    /** 统一回传失败：fb=1 让主控把网页文件面板切到这个目录，至少能看见并下载 */
    private fun failOpen(absolute: String, reasons: List<String>) {
        broadcastText(JSONObject().put("t", "open-dir-result").put("ok", false)
            .put("path", absolute).put("fb", true)
            .put("error", reasons.joinToString("；")).toString())
        log("没有可打开 $absolute 的应用：${reasons.joinToString("；")}")
    }

    private var lastChooserError = ""

    /** 运行期还缺哪些普通权限（全部走系统授予，不依赖 Shizuku） */
    private fun missingPerms(): List<String> {
        val miss = ArrayList<String>()
        if (!hasAllFiles()) miss.add("files")
        try { if (!Settings.canDrawOverlays(this)) miss.add("overlay") } catch (_: Throwable) {}
        return miss
    }

    /** 权限缺失的通知：点开直接回到随手控，由界面弹出带说明的授权对话框。
     *  只在功能真的被用到时发，避免安装完就把用户按在授权页上。 */
    private fun notifyPerm(need: String) {
        val (title, text) = when (need) {
            "files" -> "允许随手控访问手机文件" to "浏览/打开手机文件需要「所有文件访问」，点这里开启"
            else -> "允许随手控在后台弹出界面" to "否则从电脑打开手机界面只会闪一下或变成小窗，点这里开启"
        }
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            val i = Intent(this, MainActivity::class.java)
                .putExtra("perm", need)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val pi = PendingIntent.getActivity(
                this, 1100 + need.hashCode(), i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(1100 + need.hashCode(), n)
        } catch (_: Throwable) {}
    }

    /** 通知主控「手机上还缺权限」，让主控侧给出明确引导，而不是只报一句失败 */
    private fun broadcastPermHint(miss: List<String>) {
        if (miss.isEmpty()) return
        val s = if ("files" in miss) "手机上需要在随手控里开启「所有文件访问」"
        else "手机上需要允许「后台弹出界面」，否则界面只会闪一下或变小窗"
        broadcastText(
            JSONObject().put("t", "perm").put("need", JSONArray(miss)).put("s", s).toString()
        )
    }

    /** 引导用户授予「显示在其他应用上层／后台弹出界面」——从电脑（后台）打开手机界面的前提 */
    private fun notifyOverlayPermission() = notifyPerm("overlay")

    /** 无障碍没连上时给一个可点的入口（系统设置页），比单纯报错有用 */
    private fun notifyAccessibility() {
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            val i = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val pi = PendingIntent.getActivity(
                this, 1007, i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle("请重新打开随手控的无障碍服务")
                .setContentText("在「设置 → 无障碍 → 随手控」关掉再打开，然后重新开始会话")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(1007, n)
        } catch (_: Throwable) {}
    }

    /** 系统自带文件管理器（能正确按目录 URI 定位）；找不到返回 null */
    private fun systemFileManagerComponent(intent: Intent): android.content.ComponentName? = try {
        val known = listOf(
            "com.android.documentsui", "com.google.android.documentsui",
            "com.miui.filemanager", "com.android.fileexplorer", "com.miui.filebrowser"
        )
        packageManager.queryIntentActivities(intent, 0)
            .map { it.activityInfo }
            .firstOrNull { ai -> known.any { ai.packageName == it || ai.packageName.startsWith("$it.") } }
            ?.let { android.content.ComponentName(it.packageName, it.name) }
    } catch (_: Throwable) { null }

    /** 启动界面必须带 NEW_TASK（Service/无障碍上下文启动 Activity 的硬性要求）；后台被拦时逐级回退 */
    private fun launchChooser(chooser: Intent): Boolean {
        try { wakeIfScreenOff() } catch (_: Throwable) {}
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val errs = ArrayList<String>()
        // 1) 无障碍服务：由系统绑定，一般不受「后台启动界面」限制
        RcAccessibilityService.instance?.let { acc ->
            try {
                acc.startActivity(chooser)
                lastChooserError = ""
                return true
            } catch (e: Throwable) {
                errs.add("无障碍：" + (e.message ?: e.javaClass.simpleName))
            }
        }
        // 2) 先挂一个 1x1 透明悬浮窗再启动：Android 10+ 的后台启动限制对「有可见窗口」的应用放行，
        //    远程控制类应用普遍这么做。用完立刻移除，不驻留。
        if (startActivityWithOverlay(chooser)) {
            lastChooserError = ""
            return true
        }
        errs.add("悬浮窗启动失败")
        // 3) 直接启动（应用在前台时可行）
        try {
            startActivity(chooser)
            lastChooserError = ""
            return true
        } catch (e: Throwable) {
            errs.add("后台：" + (e.message ?: e.javaClass.simpleName))
        }
        val overlay = try { Settings.canDrawOverlays(this) } catch (_: Throwable) { false }
        lastChooserError = errs.joinToString("；") + if (overlay) "" else "（未授予「后台打开界面」）"
        log("打开界面失败：$lastChooserError")
        return false
    }

    /** 借助一个瞬时透明悬浮窗拿到「有可见窗口」的身份，从而绕过后台启动界面限制 */
    private fun startActivityWithOverlay(intent: Intent): Boolean {
        val canOverlay = try { Settings.canDrawOverlays(this) } catch (_: Throwable) { false }
        if (!canOverlay) return false
        val wm = getSystemService(WINDOW_SERVICE) as? WindowManager ?: return false
        val v = android.view.View(this)
        val lp = WindowManager.LayoutParams(
            1, 1,
            if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply { gravity = android.view.Gravity.TOP or android.view.Gravity.START }
        val added = try { wm.addView(v, lp); true } catch (_: Throwable) { false }
        if (!added) return false
        return try {
            startActivity(intent)
            mainHandler.postDelayed({ try { wm.removeView(v) } catch (_: Throwable) {} }, 2000)
            true
        } catch (_: Throwable) {
            try { wm.removeView(v) } catch (_: Throwable) {}
            false
        }
    }

    /** /sdcard 下的文件/目录 → externalstorage 文档 URI（系统文件管理器与普通应用都认） */
    private fun docUriFor(f: File): Uri? = try {
        val rel = f.relativeToOrNull(fsRoot())?.invariantSeparatorsPath ?: return null
        val docId = if (rel.isEmpty()) "primary:" else "primary:$rel"
        android.provider.DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents", docId)
    } catch (_: Throwable) { null }

    /** 本应用通过 MediaStore 写入的文件（下载专用通道）的 content URI：
     *  这种 URI 由我们创建，即使没有「所有文件访问」也能读、也能授权给别的应用打开。 */
    private val ownUploads = ConcurrentHashMap<String, Uri>()

    private fun mediaStoreUriFor(file: File): Uri? = try {
        val path = try { file.canonicalPath } catch (_: Throwable) { file.absolutePath }
        ownUploads[path]?.let { if (canReadUri(it)) return it }
        val files = MediaStore.Files.getContentUri("external")
        fun query(sel: String, args: Array<String>): Uri? = contentResolver.query(
            files, arrayOf(MediaStore.MediaColumns._ID), sel, args, null
        )?.use { c -> if (c.moveToFirst()) MediaStore.Files.getContentUri("external", c.getLong(0)) else null }
        // 1) 按绝对路径找（本应用写入的文件 _data 可读）
        query("${MediaStore.MediaColumns.DATA}=?", arrayOf(path))
            // 2) 退到「文件名 + 相对目录」，兼容 /sdcard 与 /storage/emulated/0 两种写法
            ?: run {
                val rel = file.parentFile?.relativeToOrNull(fsRoot())?.invariantSeparatorsPath
                if (rel == null) null
                else query(
                    "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?",
                    arrayOf(file.name, "$rel/")
                )
            }
    } catch (_: Throwable) { null }

    /** 文件 → ACTION_VIEW。APK 必须走 FileProvider 授权给系统安装器：
     *  直接把 Documents URI 交给安装器会读不到文件，提示「没有权限安装」。
     *  没有任何存储权限时 externalstorage 的文档 URI 会被系统拒绝（UID xxx does not have permission），
     *  依次退到 MediaStore（我们自己写入的文件）和缓存副本，保证「打开方式」一定有内容可选。 */
    private fun buildFileIntent(file: File): Intent? {
        val mime = mimeOf(file.name).takeIf { it != "application/octet-stream" } ?: "*/*"
        val apk = file.name.endsWith(".apk", true)
        if (!apk) {
            val docUri = docUriFor(file)
            if (docUri != null && canReadUri(docUri)) {
                return Intent(Intent.ACTION_VIEW)
                    .setDataAndType(docUri, mime)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val mediaUri = mediaStoreUriFor(file)
            if (mediaUri != null && canReadUri(mediaUri)) {
                return Intent(Intent.ACTION_VIEW)
                    .setDataAndType(mediaUri, mime)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        return cacheCopyIntent(file, mime)
    }

    /** 缓存副本 + FileProvider：URI 由本应用持有，能授权给任何目标应用（APK 也走这里，安装器只认它） */
    private fun cacheCopyIntent(file: File, mime: String): Intent? {
        val apk = file.name.endsWith(".apk", true)
        val copy = cacheCopy(file) ?: return null
        val uri = try {
            androidx.core.content.FileProvider.getUriForFile(this, "$packageName.files", copy)
        } catch (_: Throwable) { return null }
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, if (apk) "application/vnd.android.package-archive" else mime)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    /** 本应用能不能真正读到这个 URI（受限模式下 DocumentsProvider 会拒绝） */
    private fun canReadUri(uri: Uri): Boolean = try {
        contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
    } catch (_: Throwable) { false }

    /** 复制到 cache/open/ 供 FileProvider 分享；超过 512MB 不复制，避免白占空间 */
    private fun cacheCopy(file: File): File? = try {
        if (file.length() > 512L * 1024 * 1024) null
        else {
            val dir = File(cacheDir, "open").apply { mkdirs() }
            val dst = File(dir, file.name)
            if (!dst.exists() || dst.length() != file.length() ||
                dst.lastModified() != file.lastModified()) {
                file.inputStream().use { i -> dst.outputStream().use { o -> i.copyTo(o, 256 * 1024) } }
                dst.setLastModified(file.lastModified())
            }
            dst
        }
    } catch (_: Throwable) { null }

    /** FileProvider 的 URI 需要显式授权：shell 没有该文件的读权限，必须由本应用 grant 给目标应用 */
    private fun grantOwnUri(intent: Intent, allResolvers: Boolean = false) {
        val uri = intent.data ?: return
        if (uri.authority?.endsWith(".files") != true) return
        val flag = Intent.FLAG_GRANT_READ_URI_PERMISSION
        try {
            if (allResolvers) {
                packageManager.queryIntentActivities(intent, 0).forEach {
                    try { grantUriPermission(it.activityInfo.packageName, uri, flag) } catch (_: Throwable) {}
                }
            } else {
                packageManager.resolveActivity(intent, 0)?.activityInfo?.packageName?.let {
                    try { grantUriPermission(it, uri, flag) } catch (_: Throwable) {}
                }
            }
        } catch (_: Throwable) {}
    }

    /** 主控点「用其他应用打开」：弹系统选择器，想用哪个应用由用户自己选 */
    fun openFileWith(path: String) {
        val f = resolveFs(path)?.takeIf { it.isFile } ?: run {
            broadcastText(JSONObject().put("t", "toast").put("s", "文件不存在").toString())
            return
        }
        val fi = buildFileIntent(f)
        if (fi == null) {
            broadcastText(JSONObject().put("t", "toast").put("s", "无法打开：${f.name}").toString())
            return
        }
        try { wakeIfScreenOff() } catch (_: Throwable) {}
        // 选择器里每个候选应用都要先拿到读权限（APK 走 FileProvider 时必须）
        grantOwnUri(fi, allResolvers = true)
        // 文件在这台手机上，最终一定由本机应用打开：能用 shell 就交给 shell 弹系统选择器
        val sh = shell
        if (sh != null && sh.alive && sh.startActivity("-", fi.dataString, fi.type)) {
            broadcastText(JSONObject().put("t", "toast").put("s", "已在手机上打开，请选择应用").toString())
            return
        }
        val chooser = Intent.createChooser(fi, "打开方式")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val acc = RcAccessibilityService.instance
        var err = ""
        val ok = try {
            if (acc != null) { acc.startActivity(chooser); true } else { startActivity(chooser); true }
        } catch (e: Throwable) { err = e.message ?: e.javaClass.simpleName; false }
        if (!ok) log("打开失败（${f.name}）：$err")
        broadcastText(JSONObject().put("t", "toast")
            .put("s", if (ok) "已在手机上打开，请选择应用" else "手机未能打开：$err").toString())
    }

    /** 找一个真能定位目录的入口：先查已知系统文件管理器，再退到能处理目录 URI 的系统应用 */
    private fun findDirHandler(base: Intent): String? {
        val pm = packageManager
        for (pkg in KNOWN_FILE_MANAGERS) {
            if (pm.resolveActivity(Intent(base).setPackage(pkg), 0) != null) return pkg
        }
        return pm.queryIntentActivities(base, 0).firstOrNull {
            it.activityInfo.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0
        }?.activityInfo?.packageName
    }

    /** 拉起 Activity：优先走 Shizuku shell（`am start -W`，能判断是否真的启动），
     *  其次走无障碍服务（系统绑定，不受「后台弹出界面」限制），最后才直接 startActivity；
     *  确认不了是否显示（应用在后台）时如实返回 false，不再假报「已打开」。 */
    private fun launchOpen(intent: Intent): Boolean {
        try { wakeIfScreenOff() } catch (_: Throwable) {}   // 息屏时任何界面都看不见，先点亮
        // FileProvider 的 URI 只有本应用能授权：先显式授权给目标应用，再交给 shell / 无障碍打开
        grantOwnUri(intent)
        val sh = shell
        if (sh != null && sh.alive) {
            val comp = try {
                packageManager.resolveActivity(intent, 0)?.activityInfo
                    ?.let { android.content.ComponentName(it.packageName, it.name).flattenToString() }
            } catch (_: Throwable) { null }
            if (comp != null && sh.startActivity(comp, intent.dataString, intent.type)) return true
        }
        val acc = RcAccessibilityService.instance
        if (acc != null) {
            return try { acc.startActivity(intent); true } catch (_: Throwable) { false }
        }
        if (!isAppForeground()) return false
        return try { startActivity(intent); true } catch (_: Throwable) { false }
    }

    private fun isAppForeground(): Boolean = try {
        val mem = android.app.ActivityManager.RunningAppProcessInfo()
        android.app.ActivityManager.getMyMemoryState(mem)
        mem.importance == android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    } catch (_: Throwable) { false }

    /** 后台兜底：通知栏提供一个「打开位置」入口；是否自动弹出由系统决定 */
    private fun notifyOpenDir(intent: Intent, dir: File) {
        try {
            val pi = PendingIntent.getActivity(this, 4, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val n = Notification.Builder(this, PICK_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_fg)
                .setContentTitle(getString(R.string.open_dir_title))
                .setContentText(dir.name.ifBlank { "内部存储" })
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(OPEN_NOTI_ID, n)
        } catch (_: Throwable) {}
    }

    private val KNOWN_FILE_MANAGERS = setOf(
        "com.android.documentsui",
        "com.android.fileexplorer",
        "com.google.android.documentsui",
        "com.mi.android.globalFileexplorer",
        "com.coloros.filemanager",
        "com.oplus.filemanager",
        "com.vivo.filemanager",
        "com.huawei.hidisk",
        "com.honor.filemanager"
    )

    private fun handleFsList(path: String) {
        thread {
            if (!hasAllFiles()) {
                notifyPerm("files")
                broadcastText(JSONObject().put("t", "fs-err").put("code", "noaccess")
                    .put("s", "浏览手机文件需要「所有文件访问」权限：请在手机上给随手控开启后再试").toString())
                return@thread
            }
            val dir = resolveFs(path)
            if (dir == null || !dir.isDirectory) {
                broadcastText(JSONObject().put("t", "fs-err").put("code", "notfound").put("s", "路径不存在：$path").toString())
                return@thread
            }
            val arr = JSONArray()
            val files = dir.listFiles() ?: emptyArray()
            files.sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() }).forEach { f ->
                arr.put(JSONObject()
                    .put("name", f.name)
                    .put("dir", f.isDirectory)
                    .put("size", if (f.isDirectory) 0L else f.length())
                    .put("mtime", f.lastModified()))
            }
            val parent = if (dir.canonicalPath == fsRoot().canonicalPath) "" else (dir.parentFile?.canonicalPath ?: "")
            broadcastText(JSONObject().put("t", "fs-list").put("path", dir.canonicalPath)
                .put("parent", parent).put("entries", arr).toString())
        }
    }

    private fun handleFsGet(path: String) {
        thread {
            if (!hasAllFiles()) {
                broadcastText(JSONObject().put("t", "fs-err").put("code", "noaccess").put("s", "浏览手机文件需要「所有文件访问」权限：请在手机上给随手控开启后再试").toString())
                return@thread
            }
            val f = resolveFs(path)
            if (f == null || !f.isFile) {
                broadcastText(JSONObject().put("t", "fs-err").put("code", "notfound").put("s", "文件不存在或超出范围").toString())
                return@thread
            }
            startDownloadFile(f)
        }
    }

    // ================= 系统分享目录（只记位置，拿不到路径才复制） =================

    /** 分享接收页收完文件后通知主控；正在看分享目录的页面会立即刷新 */
    fun onShareAdded(n: Int) {
        if (!isSessionActive || n <= 0) return
        broadcastText(JSONObject().put("t", "share-changed").put("n", n).toString())
    }

    private fun sendShareList() {
        thread { broadcastText(buildShareListJson()) }
    }

    private fun buildShareListJson(): String = try {
        val entries = JSONArray()
        for (it in ShareStore.list(this)) {
            val ok = try { File(it.path).isFile } catch (_: Throwable) { false }
            entries.put(JSONObject()
                .put("name", it.name).put("path", it.path)
                .put("size", it.size).put("mtime", it.mtime)
                .put("copy", it.copy).put("ok", ok))
        }
        JSONObject().put("t", "share-list")
            .put("dir", ShareStore.inboxPath(this)).put("entries", entries).toString()
    } catch (_: Throwable) {
        JSONObject().put("t", "share-list").put("entries", JSONArray()).toString()
    }

    /** 清空索引并删除我们复制出来的副本；原文件不动 */
    private fun clearShares() {
        thread {
            val n = ShareStore.clear(this)
            log("已清空分享目录（$n 项）")
            broadcastText(buildShareListJson())
        }
    }

    /** 直接把手机本地文件推给主控（复用 file-meta/0x02 二进制/file-end 下载协议） */
    private fun startDownloadFile(f: File) {
        val id = ++dlId
        try {
            broadcastText(JSONObject().put("t", "file-meta").put("id", id)
                .put("name", f.name).put("size", f.length()).toString())
            FileInputStream(f).use { ins ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    val frame = ByteArray(n + 1)
                    frame[0] = 0x02
                    System.arraycopy(buf, 0, frame, 1, n)
                    val enc = wrapFrameOrNull(frame)
                        ?: throw IOException("文件数据加密失败，已中止发送")
                    if (streamClients.isNotEmpty()) streamBroadcast(0x02, enc)
                    else if (!broadcastBinaryFallback(frame)) throw IOException("没有可用的主控通道")
                }
            }
            broadcastText(JSONObject().put("t", "file-end").put("id", id).put("ok", true).toString())
            log("文件已发送：${f.name}")
        } catch (e: Throwable) {
            log("发送文件失败：${e.message}")
            broadcastText(JSONObject().put("t", "file-end").put("id", id).put("ok", false).toString())
        }
    }

    private fun queryName(uri: Uri): String? = try {
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
        }
    } catch (e: Exception) { null }

    private fun mimeOf(name: String): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"

    // ================= 生命周期 =================

    fun log(s: String) { pushUi("log", s) }

    private fun notifyUpdate() {
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTI_ID, buildNotif("PIN $sessionPin · 等待主控连接"))
        } catch (_: Exception) {}
    }

    private fun pushUi(type: String, data: String) {
        mainHandler.post { uiCb?.invoke(type, data) }
    }

    fun stopSession(reason: String) {
        // 之前这里在 isSessionActive=false 时直接返回。系统回收/异常路径下投影可能还活着，
        // 漏掉 projection.stop() 会让手机一直挂「屏幕共享中」。改为只要没拆过就完整拆一次。
        if (tearingDown) return
        tearingDown = true
        isSessionActive = false
        instance = null
        videoHeld = false
        xferCount.set(0)
        try { RcAccessibilityService.instance?.resetTouches() } catch (_: Throwable) {}
        cancelGoneGrace()
        mainHandler.removeCallbacks(imeProbe)
        mainHandler.removeCallbacks(imePoll)
        imeOn = false
        try { broadcastText(JSONObject().put("t", "bye").put("reason", reason).toString()) } catch (_: Exception) {}
        try { server?.stop() } catch (_: Exception) {}
        server = null
        try { encoder?.shutdown() } catch (_: Exception) {}
        encoder = null
        selfStopping = true
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        try { wake?.takeIf { it.isHeld }?.release() } catch (_: Exception) {}
        wake = null
        for (s in streamClients) { try { s.close() } catch (_: Exception) {} }
        streamClients.clear()
        (getSystemService(DISPLAY_SERVICE) as? DisplayManager)
            ?.unregisterDisplayListener(dispListener)
        if (Pref.autoCloseAcc) {
            try { AccessUtil.disable(this) } catch (_: Exception) {}
        }
        stopClipWatch()
        textSender.shutdownNow()   // 停止文本下行线程，避免服务销毁后仍持有 Context
        clipExecutor.shutdownNow()
        cancelClipNotification()
        synchronized(upLock) { closeUploadLocked() }   // 会话结束：关掉未收尾的上传，避免文件句柄泄漏
        synchronized(uploadParts) {
            for (job in uploadParts.values) {
                try { job.temp.delete() } catch (_: Exception) {}
            }
            uploadParts.clear()
        }
        cleanupUploadParts(all = true)
        try { shell?.stop() } catch (_: Exception) {}
        shell = null
        try { stayAwake?.release() } catch (_: Throwable) {}
        stayAwake = null
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        mainHandler.removeCallbacks(pickNotiFallback)
        mainHandler.removeCallbacks(screenWatch)
        lastScreenOn = null
        nm.cancel(PICK_NOTI_ID)
        nm.cancel(NOTI_ID)
        // 清掉本应用的所有通知（会话结束不该残留任何提示）
        try { nm.cancelAll() } catch (_: Throwable) {}
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        // 界面没在前台时直接结束进程：MediaProjection 的 binder 随进程销毁，
        // 系统那条「正在共享屏幕」一定会消失，不会留到下一次
        if (!uiVisible) mainHandler.postDelayed({ killSelf() }, 1500)
        pushUi("stopped", reason)
    }

    private fun realSize(): Pair<Int, Int> {
        val wm = getSystemService(android.content.Context.WINDOW_SERVICE) as? WindowManager ?: return 0 to 0
        return if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            b.width() to b.height()
        } else {
            @Suppress("DEPRECATION")
            val p = android.graphics.Point()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealSize(p)
            p.x to p.y
        }
    }

    // ================= 通知 =================

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(CHANNEL_ID, getString(R.string.notif_channel),
                NotificationManager.IMPORTANCE_LOW)
            ch.setShowBadge(false)
            nm.createNotificationChannel(ch)
            val pch = NotificationChannel(PICK_CHANNEL_ID, getString(R.string.pick_channel),
                NotificationManager.IMPORTANCE_HIGH)
            pch.setShowBadge(false)
            nm.createNotificationChannel(pch)
        }
    }

    private fun buildNotif(text: String): Notification {
        val stopPi = PendingIntent.getService(
            this, 1,
            Intent(this, SessionService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val openPi = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        // Android 10+ 无 Shizuku 时，用户复制完点一下即可短暂聚焦并读取，不必先回电脑点“读取”。
        val syncPi = PendingIntent.getActivity(
            this, 6,
            Intent(this, ClipboardActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val syncIcon = android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_fg)
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_fg)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(Notification.Action.Builder(syncIcon, "同步剪贴板", syncPi).build())
            .addAction(
                Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_fg),
                    getString(R.string.notif_stop), stopPi
                ).build()
            )
            .build()
    }
}
