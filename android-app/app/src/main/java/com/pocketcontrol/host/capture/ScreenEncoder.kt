package com.pocketcontrol.host.capture

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.util.Size
import android.view.Surface
import android.view.WindowManager
import com.pocketcontrol.host.service.SessionService

/**
 * 屏幕采集 + H.264 硬编码：
 * MediaProjection → VirtualDisplay → MediaCodec(Surface 输入) → Annex-B 码流回调
 * 支持画质预设（480p/720p/1080p/原画）切换与旋转时重启。
 */
class ScreenEncoder(
    private val projection: MediaProjection,
    private val svc: SessionService,
    @Volatile var preset: String,
    private val onVideo: (ByteArray, Long, Boolean) -> Unit,   // ptsUs（-1=配置包）, isKeyFrame
    private val onConfig: (Int, Int) -> Unit,
    private val onError: (String) -> Unit
) : Thread("pc-encoder") {

    @Volatile private var running = true
    @Volatile private var restartReq = false
    @Volatile private var keyReq = false
    @Volatile private var paused = false
    // 文件传输期间临时压低码率给传输让路（分辨率不变），传输结束恢复
    @Volatile private var transferMode = false
    /** 自动调档的码率系数（0.8~1.0）：只改码率，绝不重建编码器（重建会让主控黑屏一下）。
     *  下限抬到 0.8：再往下压画质明显变糊，主控端还有「只画最新帧」兜底，没必要牺牲清晰度。 */
    /** 令牌桶：静止时省下来的额度存起来，滑动/场景切换时借出去用。
     *  容量 3 秒预算、最多透支 1 秒；长期平均仍受档位约束，只是允许短时借用。 */
    private var tokens = 0L
    private val tokensCapMs = 3_000L
    /** 瞬时倍率（0.85~1.6）：余额越多给编码器的目标越高（动态画面更清楚）。
     *  透支后只轻微回收到 85%，不做 0.6 那种重罚——重罚正好让「滑久了更糊」。 */
    @Volatile private var boost = 1f
    /** 最近一秒实际输出的码流字节数（含 IDR），用于令牌结算 */
    private var outBytes = 0L
    /** 实际输出码率（bps，每秒统计一次） */
    @Volatile var outputBps = 0

    /**
     * 每秒结算一次：先按档位补令牌（静止时输出远低于档位，桶会攒满），
     * 再按余额决定下一段的瞬时目标码率。
     * 滑动时输出大、令牌快速消耗 → 倍率逐级回落；滑完静止后又攒满，下次继续借。
     * 这样「滑动」和「静止」共用同一份平均码率，不从总量上突破限制。
     */
    private fun settleBudget(elapsedMs: Long) {
        val budgetBytes = params(preset) / 8L
        val capBytes = budgetBytes * tokensCapMs / 1000L
        tokens = minOf(capBytes, tokens + budgetBytes * elapsedMs.coerceAtLeast(1L) / 1000L)
        val floor = -budgetBytes
        if (tokens < floor) tokens = floor
        val ratio = if (capBytes > 0) tokens.toFloat() / capBytes else 0f
        // 峰值上限按档位：流畅 2.0（绝对量小，可以激进借）、均衡 1.8、高清 1.4（再高单帧太大，反而卡队列）
        val cap = tier(preset).maxBoost
        val next = when {
            ratio >= 0.9f -> cap
            ratio >= 0.5f -> 1f + (cap - 1f) * 0.55f
            ratio >= 0.15f -> 1f + (cap - 1f) * 0.2f
            ratio >= 0f -> 1.0f
            else -> 0.85f
        }
        if (next != boost) {
            boost = next
            applyBitrate()
        }
    }

    /** 编码器内部异常信息：非空表示需要重建编码器而不是退出线程 */
    private var codecError: String? = null

    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var vd: VirtualDisplay? = null
    private var cfgNalu: ByteArray? = null
    private val info = MediaCodec.BufferInfo()
    private var lagSum = 0L
    private var lagN = 0
    private var fpsCount = 0
    private var fpsAt = System.nanoTime()
    private var resumeAtMs = 0L
    private var lastBacklogFlush = 0L

    /** 采集帧进入编码器 → 输出码流的平均耗时（ms）。偏大说明编码器内部在排队。 */
    @Volatile var encodeLagMs = 0

    /** 实际出帧率（每秒统计一次）：远低于目标帧率说明编码器喂不动，只能降档 */
    @Volatile var outputFps = 0

    /** 目标帧率：镜像管线最高 60fps，固定按 60 配置，有多少帧编多少帧 */
    val targetFps: Int get() = 60

    companion object {
        // MediaCodecInfo.CodecCapabilities.AVCProfileBaseline 恒为 1；本机精简 android.jar 缺该常量
        private const val AVC_PROFILE_BASELINE = 1
        private const val AVC_PROFILE_HIGH = 8
        // 传输期码率上限：介于流畅与均衡之间，画面仍可操控，带宽大头让给文件
        private const val TRANSFER_BITRATE = 4_000_000
    }

    private val dpi by lazy { svc.resources.displayMetrics.densityDpi }

    private fun realSize(): Size {
        val wm = svc.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            ?: return Size(1080, 2400)
        return if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            Size(b.width(), b.height())
        } else {
            @Suppress("DEPRECATION")
            val p = Point()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealSize(p)
            Size(p.x, p.y)
        }
    }

    /** 三档定位不同：流畅优先不卡、均衡平衡、高清优先平稳不花。
     *  所以除了码率，profile / slice / GOP / intra refresh / 峰值倍率都按档位分开。 */
    private data class Tier(
        val bitrate: Int,
        val shortSide: Int,
        val profile: Int,
        val slices: Int,
        val gopSec: Int,
        val intraRefreshSec: Int,
        val maxBoost: Float
    )

    private fun tier(p: String): Tier = when (p) {
        // 流畅：Baseline + 不切 slice，省下的开销全给帧率稳定；糊是预期内的，但不能卡
        "low" -> Tier(1_000_000, 480, AVC_PROFILE_BASELINE, 1, 4, 1, 2.0f)
        // 高清：靠 intra refresh 摊平 IDR 才敢上 4.5M。旧系统没有这个能力，
        // 大 IDR 会撞上发送队列的积压判决、反而更容易花屏，所以回落 3.5M + 4 秒 GOP。
        "high" -> if (Build.VERSION.SDK_INT >= 31)
            Tier(4_500_000, 1080, AVC_PROFILE_HIGH, 4, 4, 2, 1.4f)
        else
            Tier(3_500_000, 1080, AVC_PROFILE_HIGH, 4, 4, 0, 1.4f)
        // 均衡：主力档，2M + 2 条 slice，滑动时允许借到 1.8 倍
        else -> Tier(2_000_000, 720, AVC_PROFILE_HIGH, 2, 4, 1, 1.8f)
    }

    /** 目标码率：VBR 平均值，静止画面几乎不占 */
    private fun params(p: String): Int = tier(p).bitrate

    private fun scale(real: Size, p: String): Pair<Int, Int> {
        // 短边定分辨率（竖屏时短边=宽）：流畅 480 / 均衡 720 / 高清 1080。
        // 2.0.24 的实测档位：高清压到 1080 编码器压力最小，也最不容易掉帧。
        val short = minOf(real.width, real.height)
        val target = tier(p).shortSide
        val s = (target.toFloat() / short).coerceAtMost(1f)
        fun sc(v: Int) = even((v * s).toInt())
        return sc(real.width).coerceAtLeast(160) to sc(real.height).coerceAtLeast(160)
    }

    private fun even(v: Int): Int {
        val x = if (v < 2) 2 else v
        return if (x % 2 == 0) x else x - 1
    }

    override fun run() {
        try { loop() } catch (t: Throwable) { onError(t.message ?: t.toString()) }
    }

    private fun loop() {
        var failCount = 0
        while (running) {
            val (w, h) = scale(realSize(), preset)
            val startedAt = System.nanoTime()
            try {
                startEncoder(w, h)
            } catch (t: Throwable) {
                // 启动失败绝不能让整个采集线程退出：线程一退出，主控那边就是永久黑屏，
                // 只能结束会话重来。按 1s/2s/4s 退避重试 3 次，仍失败才上报放弃。
                stopEncoder()
                failCount++
                if (!running) break
                if (failCount > 3) {
                    onError("编码器启动失败: ${t.message}")
                    return
                }
                val waitMs = 1000L shl (failCount - 1)
                onError("编码器启动失败，${waitMs / 1000} 秒后重试（$failCount/3）：${t.message}")
                try { Thread.sleep(waitMs) } catch (_: Exception) {}
                continue
            }
            while (running && !restartReq) {
                if (paused) {
                    // 暂停期间也要把编码器里残留的帧取走丢掉：不取的话恢复输入时
                    // 队列里全是「暂停前」的旧帧，pts 落后一大截，会被 autoTuneQuality 误判成编码卡顿而降档
                    drainWhilePaused()
                    try { Thread.sleep(30) } catch (_: Exception) {}
                    continue
                }
                resumeInputIfDue()
                dropBacklogIfHopeless()
                if (keyReq) {
                    keyReq = false
                    try {
                        codec?.setParameters(android.os.Bundle().apply {
                            putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                        })
                    } catch (_: Exception) {}
                }
                val c = codec ?: break
                val idx = try { c.dequeueOutputBuffer(info, 50_000) } catch (e: Exception) {
                    // 编码器内部异常（部分机型在旋转/切分辨率时会抛）也要走重建，不能直接退出线程
                    codecError = e.message ?: "dequeue 失败"
                    break
                }
                if (idx >= 0) {
                    val buf = c.getOutputBuffer(idx)
                    if (buf != null && info.size > 0) {
                        val b = ByteArray(info.size)
                        buf.position(info.offset)
                        buf.get(b)
                        val isCfg = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (isCfg) {
                            cfgNalu = b
                        } else {
                            if (info.presentationTimeUs > 0) {
                                // Surface 时间戳与 nanoTime 同一时钟，差值即编码器的排队/出帧耗时
                                val lag = (System.nanoTime() / 1_000_000L - info.presentationTimeUs / 1000L).toInt()
                                if (lag in 0..1000) {
                                    lagSum += lag; lagN++
                                    if (lagN >= 30) { encodeLagMs = (lagSum / lagN).toInt(); lagSum = 0; lagN = 0 }
                                }
                            }
                            fpsCount++
                        }
                        val isKey = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        if (!isCfg) { outBytes += b.size; tokens -= b.size }
                        try { onVideo(b, if (isCfg) -1L else info.presentationTimeUs, isCfg || isKey) } catch (_: Exception) {}
                    }
                    c.releaseOutputBuffer(idx, false)
                }
                val now = System.nanoTime()
                if (now - fpsAt >= 1_000_000_000L) {
                    val elapsedMs = (now - fpsAt) / 1_000_000L
                    outputFps = (fpsCount * 1_000_000_000L / (now - fpsAt)).toInt()
                    outputBps = (outBytes * 8_000_000L / elapsedMs.coerceAtLeast(1L)).toInt()
                    fpsCount = 0
                    outBytes = 0
                    fpsAt = now
                    settleBudget(elapsedMs)
                }
            }
            stopEncoder()
            // 编码器稳定跑过 3 秒才算「真的能跑」：否则一崩一重建会把失败计数清零，永远退不出去
            if (System.nanoTime() - startedAt > 3_000_000_000L) failCount = 0
            // 编码器自己抛异常（旋转/切分辨率/驱动崩）时同样要重建，不能直接结束线程
            val err = codecError
            codecError = null
            if (err != null && running) {
                failCount++
                if (failCount > 3) {
                    onError("编码器异常退出: $err")
                    return
                }
                val waitMs = 300L shl (failCount - 1)
                onError("编码器异常（$err），${waitMs}ms 后重建（$failCount/3）")
                try { Thread.sleep(waitMs) } catch (_: Exception) {}
                restartReq = true
            }
            if (!restartReq || !running) break
            restartReq = false
        }
    }

    /**
     * 暂停期间把编码器里残留的帧取走丢掉。
     * 之前暂停时直接 sleep 不取帧，恢复输入后队列里全是暂停前的旧帧，
     * 计算出的 lag 是「暂停时长」量级，会让上层 autoTuneQuality 误判编码跟不上而降档。
     */
    private fun drainWhilePaused() {
        val c = codec ?: return
        var guard = 0
        while (guard++ < 8) {
            val idx = try { c.dequeueOutputBuffer(info, 0) } catch (_: Exception) { return }
            if (idx < 0) return
            try { c.releaseOutputBuffer(idx, false) } catch (_: Exception) {}
        }
    }

    /**
     * 编码器内部排了几百毫秒的帧时，画面已经是「过去的录播」：
     * 逐帧追是追不回来的（输入还在按屏幕刷新率涌进来）。只能掐断输入一小段，
     * 让队列排空后再接上——主控看到的是短暂顿一下，随后立刻回到实时。
     * 支持 PARAMETER_KEY_SUSPEND 的编码器才有效，否则静默跳过（降档兜底）。
     */
    private fun dropBacklogIfHopeless() {
        if (encodeLagMs < 250 || resumeAtMs != 0L) return
        val now = System.nanoTime() / 1_000_000L
        if (now - lastBacklogFlush < 6000) return
        val c = codec ?: return
        try {
            c.setParameters(android.os.Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_SUSPEND, 1) })
            lastBacklogFlush = now
            // 排空时间约等于当前积压；留 80ms 余量，最多停 600ms 免得看起来像卡死
            resumeAtMs = now + (encodeLagMs - 80).coerceIn(80, 600)
        } catch (_: Exception) {}
    }

    private fun resumeInputIfDue() {
        if (resumeAtMs == 0L) return
        if (System.nanoTime() / 1_000_000L < resumeAtMs) return
        resumeAtMs = 0L
        try {
            codec?.setParameters(android.os.Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_SUSPEND, 0) })
            keyReq = true   // 断开期间丢了参考帧，恢复后立刻给主控一个关键帧
        } catch (_: Exception) {}
    }

    private fun startEncoder(w: Int, h: Int) {
        try {
            startEncoderWith(w, h, tuned = true)
        } catch (t: Throwable) {
            stopEncoder()
            onError("编码参数不兼容，已切换兼容配置")
            startEncoderWith(w, h, tuned = false)
        }
    }

    private fun startEncoderWith(w: Int, h: Int, tuned: Boolean) {
        val fps = 60
        val bitrate = params(preset)
        val startBitrate = ((if (transferMode) minOf(bitrate, TRANSFER_BITRATE) else bitrate) * boost)
            .toInt().coerceAtLeast(400_000)
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, startBitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            // 关键帧间隔按档位（统一 4 秒，靠 intra refresh 兜细节）：丢帧/花屏后不靠周期 IDR 恢复
            // （发送队列一丢视频段就立刻要关键帧），所以周期放长，把 IDR 那一大帧的预算让给运动画面。
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, tier(preset).gopSec)
            // 浏览器 MSE 对 Baseline/High 都能解；High 在同码率下细节更好（文字更实）
            setInteger(MediaFormat.KEY_PROFILE, if (tuned) tier(preset).profile else AVC_PROFILE_BASELINE)
            if (tuned) {
                // LATENCY=1 减少编码器内部排队；PRIORITY=0 实时优先
                setInteger(MediaFormat.KEY_LATENCY, 1)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                // 告诉编码器「按这个帧率消费」：120Hz 屏幕送帧时，支持的编码器会主动丢帧，
                // 而不是让输入队列越排越深（不支持的机型会忽略此参数）。
                setInteger(MediaFormat.KEY_OPERATING_RATE, fps)
                // VBR：静止画面几乎不占码率（CBR 会一直按满码率发，用户看到「静止也满速」），
                // 动态画面允许临时借码率出细节；长期超预算由 settleBudget 的令牌桶结算。
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                // intra refresh：每 N 秒把整屏逐条刷新一遍，代替周期性的大 IDR。
                // IDR 一帧顶十几帧，撞上滑动就是「糊一下」；条带刷新把这份开销摊平到每帧。
                // 需要 Android 12+，编码器不支持会直接忽略（仍由上面的 I 帧间隔兜底）。
                val intraSec = tier(preset).intraRefreshSec
                if (Build.VERSION.SDK_INT >= 31 && intraSec > 0) {
                    try { setInteger(MediaFormat.KEY_INTRA_REFRESH_PERIOD, fps * intraSec) } catch (_: Throwable) {}
                }
                // 每帧切成多条 slice：真丢包/丢帧时只花一条带，不会整屏花；流畅档不切（省开销）。
                // "max-slice-count" 是编码器的事实标准键，不支持的机型会直接忽略。
                val slices = tier(preset).slices
                if (slices > 1) {
                    try { setInteger("max-slice-count", slices) } catch (_: Throwable) {}
                }
            }
        }
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec = c
        c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val input = c.createInputSurface()   // 必须在 Configured 状态创建、start 之前
        c.start()
        surface = input
        // 安卓 14+ 一个 MediaProjection 只允许创建一次 VirtualDisplay：
        // 首次创建后一直复用，切画质/旋转只换 Surface + 改尺寸，绝不 release 重建
        val display = vd
        if (display == null) {
            vd = projection.createVirtualDisplay(
                "pc-cast", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                input, null, null
            )
        } else {
            display.setSurface(input)
            display.resize(w, h, dpi)
        }
        if (paused) { try { vd?.setSurface(null) } catch (_: Exception) {} }
        cfgNalu = null
        // 编码器刚起来时 codec 之前是 null，传输期压码率可能被跳过了：这里按当前状态补下发一次
        applyBitrate()
        onConfig(w, h)
    }

    private fun stopEncoder() {
        try { vd?.setSurface(null) } catch (_: Exception) {}
        try { codec?.signalEndOfInputStream() } catch (_: Exception) {}
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        codec = null
        try { surface?.release() } catch (_: Exception) {}
        surface = null
    }

    fun cachedConfig(): ByteArray? = cfgNalu

    fun requestKeyframe() { keyReq = true }

    /** 文件传输开始/结束：不重启编码器，动态把码率压到 4Mbps / 恢复原档。
     *  个别机型不支持运行时改码率时静默忽略（传输仍可用，只是不让路）。 */
    fun setTransferMode(on: Boolean) {
        // 不能因为状态相同就直接返回：上一次调用时编码器可能还没起来（codec==null），
        // 只记下了标志没真正下发，之后再也不会重试 → 传输结束后码率永远停在低档。
        transferMode = on
        applyBitrate()
    }

    /** 按当前 preset + 传输状态把码率下发给编码器；编码器不在就跳过（启动时会按 transferMode 初始化）。 */
    private fun applyBitrate() {
        val c = codec ?: return
        val bitrate = params(preset)
        val base = if (transferMode) minOf(bitrate, TRANSFER_BITRATE) else bitrate
        val target = (base * boost).toInt().coerceAtLeast(400_000)
        try {
            c.setParameters(android.os.Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, target)
            })
        } catch (_: Exception) {}
    }


    /** 无主控观看时暂停编码省电：摘掉 VirtualDisplay 的 Surface（不 release，安卓14+ 允许复用），
     *  恢复时重新挂回并请求关键帧。 */
    fun setPaused(p: Boolean) {
        if (paused == p) return
        paused = p
        try {
            if (p) vd?.setSurface(null)
            else {
                vd?.setSurface(surface); keyReq = true
                // 恢复瞬间把 lag 统计清零：暂停期间的积压已经丢掉，不能拿来当「编码跟不上」的证据
                lagSum = 0; lagN = 0; encodeLagMs = 0
                resumeAtMs = 0L
                lastBacklogFlush = System.nanoTime() / 1_000_000L
            }
        } catch (_: Exception) {}
    }

    fun requestRestart(newPreset: String? = null) {
        if (newPreset != null) preset = newPreset
        restartReq = true
    }

    fun shutdown() {
        running = false
        restartReq = false
        try { interrupt() } catch (_: Exception) {}
        try { join(2500) } catch (_: Exception) {}
        stopEncoder()
        try { vd?.release() } catch (_: Exception) {}
        vd = null
    }
}
