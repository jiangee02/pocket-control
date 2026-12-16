package com.pocketcontrol.host

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.text.method.ScrollingMovementMethod
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.pocketcontrol.host.service.RcAccessibilityService
import com.pocketcontrol.host.service.SessionService
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    companion object {
        private const val SHIZUKU_REQ = 7001
        private val QUALITIES = arrayOf("low", "mid", "high", "orig")
    }

    private lateinit var btnShizuku: Button
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button
    private lateinit var btnCopy: Button
    private lateinit var tvShizuku: TextView
    private lateinit var dotShizuku: android.view.View
    private lateinit var boxSession: LinearLayout
    private lateinit var tvUrls: TextView
    private lateinit var tvPin: TextView
    private lateinit var tvLog: TextView
    private lateinit var imgQr: ImageView
    private lateinit var spQuality: Spinner
    private lateinit var etPort: EditText
    private lateinit var swAutoAcc: CheckBox
    private lateinit var etPin: EditText
    private lateinit var btnNewPin: Button
    private lateinit var btnCopyLog: Button
    private lateinit var cardPerms: LinearLayout
    private lateinit var tvPermHint: TextView
    private lateinit var btnPerms: Button

    private var sessionUrls: List<String> = emptyList()

    /** 主控切换画质后，同步手机上的画质下拉框（以被控端设置为准） */
    private val qualityReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            val q = i?.getStringExtra("quality") ?: return
            val pos = QUALITIES.indexOf(q)
            if (pos >= 0 && pos != spQuality.selectedItemPosition) spQuality.setSelection(pos)
        }
    }

    private val reqListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == SHIZUKU_REQ) {
                runOnUiThread {
                    refreshShizuku()
                    if (grantResult == PackageManager.PERMISSION_GRANTED) grantNow(true)
                    else toast("未获得 Shizuku 授权")
                }
            }
        }

    private val projLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val data = res.data
            if (res.resultCode == Activity.RESULT_OK && data != null) {
                appendLog("已获得投屏授权")
                // 同一进程内直接交给 Service，避免经 Intent 二次打包丢失录屏令牌（部分 MIUI 机型）
                SessionService.pendingProjCode = res.resultCode
                SessionService.pendingProjData = data
                val i = Intent(this, SessionService::class.java)
                    .putExtra("code", res.resultCode)
                    .putExtra("data", data)
                try {
                    ContextCompat.startForegroundService(this, i)
                } catch (t: Throwable) {
                    appendLog("启动会话服务失败：${t.message}")
                }
            } else if (res.resultCode == Activity.RESULT_OK) {
                appendLog("投屏授权未完成，请再点一次「开始会话」")
            } else {
                appendLog("未获得投屏授权")
                toast("没有获得投屏授权，无法开始会话")
            }
        }

    private var startAfterNotif = false
    private val notifPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            if (startAfterNotif) {
                startAfterNotif = false
                launchProjection()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Pref.init(this)
        setContentView(R.layout.activity_main)
        // 投屏时本应用界面必须能被采集：任何 FLAG_SECURE 都会让主控看到整块黑屏（系统标记为隐私保护）
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)

        btnShizuku = findViewById(R.id.btnShizuku)
        btnStart = findViewById(R.id.btnStart)
        btnStop = findViewById(R.id.btnStop)
        btnCopy = findViewById(R.id.btnCopy)
        tvShizuku = findViewById(R.id.tvShizuku)
        dotShizuku = findViewById(R.id.dotShizuku)
        boxSession = findViewById(R.id.boxSession)
        tvUrls = findViewById(R.id.tvUrls)
        tvPin = findViewById(R.id.tvPin)
        tvLog = findViewById(R.id.tvLog)
        imgQr = findViewById(R.id.imgQr)
        spQuality = findViewById(R.id.spQuality)
        etPort = findViewById(R.id.etPort)
        swAutoAcc = findViewById(R.id.swAutoAcc)
        etPin = findViewById(R.id.etPin)
        // 安卓 15 起「敏感内容」会在投屏里被系统涂黑。PIN 只是配对码，明确声明不敏感，
        // 否则整个界面在录屏/投屏里会显示成「隐私保护」黑屏（2.0.2 没有这个问题）。
        if (Build.VERSION.SDK_INT >= 35) {
            etPin.contentSensitivity = android.view.View.CONTENT_SENSITIVITY_NOT_SENSITIVE
        }
        btnNewPin = findViewById(R.id.btnNewPin)
        btnCopyLog = findViewById(R.id.btnCopyLog)
        cardPerms = findViewById(R.id.cardPerms)
        tvPermHint = findViewById(R.id.tvPermHint)
        btnPerms = findViewById(R.id.btnPerms)

        tvLog.movementMethod = ScrollingMovementMethod()

        // ---- 设置初始化 ----
        spQuality.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            arrayOf("流畅（省流）", "均衡 720p", "高清 1080p", "原画（最高）")
        )
        spQuality.setSelection(QUALITIES.indexOf(Pref.quality).coerceAtLeast(0))
        spQuality.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: android.widget.AdapterView<*>?, v: android.view.View?, pos: Int, id: Long) {
                val q = QUALITIES[pos]
                val sess = SessionService.instance
                // 会话中修改设置要立即生效并同步给主控；否则只保存，下次会话使用
                if (sess != null && sess.isSessionActive) sess.applyQuality(q) else Pref.quality = q
            }
            override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
        }

        etPort.setText(Pref.port.toString())
        etPort.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) etPort.text.toString().toIntOrNull()?.let {
                if (it in 1024..65535) Pref.port = it
            }
        }

        swAutoAcc.isChecked = Pref.autoCloseAcc
        swAutoAcc.setOnCheckedChangeListener { _, c -> Pref.autoCloseAcc = c }
        etPin.setText(Pref.pin)
        etPin.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) commitPin()
        }
        btnNewPin.setOnClickListener {
            Pref.regenPin()
            etPin.setText(Pref.pin)
            toast("PIN 已更新，下次会话生效：${Pref.pin}")
        }
        btnCopyLog.setOnClickListener {
            val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("随手控日志", tvLog.text))
            toast("运行日志已复制到剪贴板")
        }

        // ---- 按钮 ----
        btnShizuku.setOnClickListener { onShizuku() }
        btnStart.setOnClickListener { onStartSession() }
        btnStop.setOnClickListener {
            startService(Intent(this, SessionService::class.java).setAction(SessionService.ACTION_STOP))
        }
        btnCopy.setOnClickListener {
            val text = sessionUrls.joinToString("\n") + "\nPIN: " + (SessionService.instance?.sessionPin ?: "")
            val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("随手控", text))
            toast("连接地址与 PIN 已复制")
        }

        SessionService.uiCb = { type, data -> runOnUiThread { onUi(type, data) } }

        // ---- Shizuku ----
        Shizuku.addBinderReceivedListenerSticky { runOnUiThread { refreshShizuku() } }
        Shizuku.addRequestPermissionResultListener(reqListener)
        refreshShizuku()

        // ---- 运行权限（全部是系统权限，不需要 Shizuku 常驻） ----
        btnPerms.setOnClickListener { startPermFlow() }
        refreshPerms()
        handlePermIntent(intent)
        // 首次打开就逐项申请；之后仅在功能真的用到时再提醒（通知点进来 / 电脑侧请求）
        if (!Pref.permIntroDone) {
            Pref.permIntroDone = true
            if (missingPerms().isNotEmpty()) android.os.Handler(mainLooper).postDelayed({ showPermIntro() }, 350)
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) handlePermIntent(intent)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        // 获得焦点时 App 可以读剪贴板：后台线程更新统一缓存，不卡 Activity 首帧。
        ClipboardBridge.markForeground(this, true)
        thread { ClipboardBridge.captureForeground(applicationContext) }
    }

    /** 返回键 = 退到后台继续会话；真正结束用「结束会话」，或从最近任务里划掉 */
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        moveTaskToBack(true)
    }

    override fun onResume() {
        super.onResume()
        SessionService.uiVisible = true
        if (hasWindowFocus()) {
            ClipboardBridge.markForeground(this, true)
            thread { ClipboardBridge.captureForeground(applicationContext) }
        }
        refreshPerms()
        // 从系统授权页回来：继续问下一项（已经问过的不会再弹，最多每项一次）
        if (permChain) window.decorView.post { askNextPerm() }
    }

    override fun onPause() {
        SessionService.uiVisible = false
        ClipboardBridge.markForeground(this, false)
        super.onPause()
    }

    override fun onStart() {
        super.onStart()
        try {
            // targetSdk 35：动态注册的非系统广播必须显式声明是否导出，否则 Android 14+ 抛 SecurityException
            androidx.core.content.ContextCompat.registerReceiver(
                this, qualityReceiver, IntentFilter(SessionService.ACTION_QUALITY),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        } catch (_: Throwable) {}
    }

    override fun onStop() {
        try { unregisterReceiver(qualityReceiver) } catch (_: Throwable) {}
        super.onStop()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(reqListener)
        if (isFinishing) SessionService.uiCb = null
        super.onDestroy()
    }

    // ================= 运行权限：通知 / 所有文件访问 / 后台弹出界面 =================
    // 三项都是系统权限（不需要 Shizuku 常驻）：首次打开逐项申请，之后只在真正用到时再提醒。

    private val askedPerms = mutableSetOf<String>()
    private var permChain = false
    /** 同一时间只允许一个授权对话框：避免通知点进来 + onResume 链式询问叠在一起 */
    private var permDialogShowing = false

    private fun missingPerms(): List<String> {
        val miss = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) miss.add("noti")
        if (Build.VERSION.SDK_INT >= 30 && !android.os.Environment.isExternalStorageManager()) miss.add("files")
        if (!android.provider.Settings.canDrawOverlays(this)) miss.add("overlay")
        return miss
    }

    private fun permTitle(need: String) = when (need) {
        "noti" -> "允许通知"
        "files" -> "允许访问手机文件"
        else -> "允许后台打开界面"
    }

    private fun permShort(need: String) = when (need) {
        "noti" -> "通知"
        "files" -> "手机文件"
        else -> "后台打开界面"
    }

    /** 一句话说明，不放长段落 */
    private fun permDesc(need: String) = when (need) {
        "noti" -> "用于显示会话状态和权限提醒。"
        "files" -> "用于在电脑上浏览和打开手机文件。"
        else -> "用于从电脑直接打开手机上的界面。"
    }

    private fun refreshPerms() {
        val miss = missingPerms()
        cardPerms.visibility = if (miss.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
        if (miss.isEmpty()) return
        tvPermHint.text = "未开启：" + miss.joinToString("、") { permShort(it) }
    }

    private fun showPermIntro() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("完成 3 项权限")
            .setMessage("按提示逐项开启即可。")
            .setPositiveButton("开始") { _, _ -> startPermFlow() }
            .setNegativeButton("稍后") { _, _ -> }
            .show()
    }

    private fun startPermFlow() {
        askedPerms.clear()
        permChain = true
        askNextPerm()
    }

    /** 逐项询问还缺的权限：每项只问一次，授权页回来后自动接着问下一项 */
    private fun askNextPerm() {
        val next = missingPerms().firstOrNull { it !in askedPerms }
        if (next == null) {
            permChain = false
            refreshPerms()
            return
        }
        askedPerms.add(next)
        showPermDialog(next)
    }

    private fun showPermDialog(need: String) {
        if (isFinishing || isDestroyed || permDialogShowing) return
        permDialogShowing = true
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(permTitle(need))
            .setMessage(permDesc(need))
            .setPositiveButton("去开启") { _, _ ->
                permDialogShowing = false
                openPermSettings(need)
            }
            .setNegativeButton("以后再说") { _, _ ->
                permDialogShowing = false
                askNextPerm()
            }
            .setOnDismissListener { permDialogShowing = false }
            .show()
    }

    private fun openPermSettings(need: String) {
        try {
            when (need) {
                "noti" -> if (Build.VERSION.SDK_INT >= 33)
                    notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        else toast("当前系统无需单独授予通知权限")
                "files" -> {
                    if (Build.VERSION.SDK_INT < 30) {
                        toast("当前系统无需单独授予所有文件访问")
                        return
                    }
                    val i = Intent(
                        android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        android.net.Uri.parse("package:$packageName")
                    )
                    try {
                        startActivity(i)
                    } catch (_: Throwable) {
                        // 少数 ROM 不支持带包名的入口，退到总开关页面
                        startActivity(Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                    }
                }
                else -> {
                    val i = Intent(
                        android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:$packageName")
                    )
                    try {
                        startActivity(i)
                    } catch (_: Throwable) {
                        startActivity(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
                    }
                }
            }
        } catch (t: Throwable) {
            toast("无法打开系统授权页：${t.message}")
        }
    }

    /** 通知点进来（电脑侧用到某项功能但手机没授权）：直接在手机上弹授权对话框 */
    private fun handlePermIntent(i: Intent) {
        val need = i.getStringExtra("perm") ?: return
        i.removeExtra("perm")
        val valid = when (need) {
            "noti", "files", "overlay" -> true
            else -> false
        }
        if (!valid) return
        askedPerms.clear()
        askedPerms.add(need)   // 这一项现在就问，链式流程里不再重复
        permChain = true
        window.decorView.post { if (need in missingPerms()) showPermDialog(need) else askNextPerm() }
    }

    // ================= Shizuku 授权 =================

    private fun onShizuku() {
        if (AccessUtil.canWrite(this)) {
            toast("已授权，无需重复操作")
            return
        }
        val shizukuOk = try { Shizuku.pingBinder() } catch (e: Throwable) { false }
        if (!shizukuOk) {
            toast("Shizuku 未运行，请打开 Shizuku 并启动服务（无线调试）")
            try {
                packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                    ?.let { startActivity(it) }
            } catch (_: Exception) {}
            return
        }
        if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
            grantNow(true)
        } else {
            try { Shizuku.requestPermission(SHIZUKU_REQ) } catch (e: Throwable) { toast("无法发起授权请求：${e.message}") }
        }
    }

    /**
     * 通过 Shizuku 执行授权，并回读系统真实状态验证：
     * 1) pm grant WRITE_SECURE_SETTINGS
     * 2) appops 放开「受限设置」（安卓13+ 从聊天工具侧载的 App 会被拦无障碍）
     * 3) 轮询 checkSelfPermission 确认真正生效，并收集系统报错原文用于提示
     */
    private fun grantNow(manual: Boolean) {
        thread {
            var exitOk = false
            var granted = false
            var detail = ""
            try {
                val outer = Shizuku.getBinder()
                    ?: throw IllegalStateException("Shizuku Binder 不可用")
                val svc = IShizukuService.Stub.asInterface(ShizukuBinderWrapper(outer))
                val proc = svc.newProcess(
                    arrayOf("pm", "grant", packageName, "android.permission.WRITE_SECURE_SETTINGS"),
                    null, null
                )
                exitOk = proc.waitFor() == 0
                detail = readAll(proc.errorStream) + readAll(proc.inputStream)

                try {
                    val p2 = svc.newProcess(
                        arrayOf("appops", "set", packageName, "ACCESS_RESTRICTED_SETTINGS", "allow"),
                        null, null
                    )
                    p2.waitFor()
                } catch (_: Throwable) {}

                var tries = 0
                granted = AccessUtil.canWrite(this)
                while (!granted && tries < 2) {
                    Thread.sleep(300)
                    // 显式指定用户再授一次，兜底多用户场景
                    try {
                        val p4 = svc.newProcess(
                            arrayOf("pm", "grant", "--user", "0", packageName, "android.permission.WRITE_SECURE_SETTINGS"),
                            null, null
                        )
                        p4.waitFor()
                    } catch (_: Throwable) {}
                    granted = AccessUtil.canWrite(this)
                    tries++
                }
            } catch (t: Throwable) {
                detail = (t.message ?: t.toString()) + " / " + detail
            }
            runOnUiThread {
                refreshShizuku()
                if (granted) {
                    toast(if (manual) "授权成功并已生效，Shizuku 可以关闭"
                    else "权限已修复，请重新点击「开始会话」")
                } else {
                    appendLog("授权未生效${if (detail.isNotBlank()) "：${detail.take(120)}" else ""}")
                    toast(if (exitOk) "授权尚未生效，请完全退出并重新打开随手控后重试"
                    else "授权失败：${detail.take(120)}")
                }
            }
        }
    }

    private fun readAll(pfd: android.os.ParcelFileDescriptor?): String = try {
        if (pfd == null) ""
        else android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().use { it.readText().trim() }
    } catch (t: Throwable) {
        ""
    }

    private fun refreshShizuku() {
        val hasWs = AccessUtil.canWrite(this)
        val shizukuOk = try { Shizuku.pingBinder() } catch (e: Throwable) { false }
        val dot = when {
            hasWs -> R.color.ok_text
            shizukuOk -> R.color.status_warn
            else -> R.color.status_idle
        }
        dotShizuku.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, dot))
        tvShizuku.text = when {
            hasWs -> "已授权"
            shizukuOk -> "待授权"
            else -> "未运行"
        }
        tvShizuku.setTextColor(ContextCompat.getColor(this, if (hasWs) R.color.ok_text else R.color.text_secondary))
        btnShizuku.visibility = if (hasWs) android.view.View.GONE else android.view.View.VISIBLE
    }

    // ================= 开始 / 停止会话 =================

    /** 触摸模式下点按钮不会让输入框失焦，故「开始会话」前必须显式提交 PIN，否则自定义 PIN 不生效 */
    private fun commitPin(): Boolean {
        val v = etPin.text.toString().trim()
        if (!Regex("^\\d{6}$").matches(v)) {
            etPin.setText(Pref.pin)
            toast("PIN 必须为 6 位数字，已恢复为原值")
            return false
        }
        if (v != Pref.pin) {
            Pref.pin = v
            toast("配对 PIN 已保存，将在本次会话生效")
        }
        return true
    }

    @SuppressLint("SetTextI18n")
    private fun onStartSession() {
        if (!AccessUtil.canWrite(this)) {
            // 无障碍已经打开（或已绑定）就不需要 Shizuku：运行时只用系统权限
            val accReady = RcAccessibilityService.instance != null || AccessUtil.isEnabled(this)
            if (!accReady) {
                val shizukuOk = try { Shizuku.pingBinder() } catch (e: Throwable) { false }
                if (shizukuOk) {
                    toast("授权尚未生效，正在自动修复…")
                    grantNow(false)
                    return
                }
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("需要 Shizuku 授权")
                    .setMessage("请先在 Shizuku 中完成授权。")
                    .setPositiveButton("去授权") { _, _ -> onShizuku() }
                    .setNegativeButton("取消") { _, _ -> }
                    .show()
                return
            }
        }
        if (!commitPin()) return
        // 通知权限弹窗和投屏授权弹窗不能同时拉起：MIUI 上后者会被顶掉/直接返回取消。
        // 先等通知权限结果，再申请投屏。
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            startAfterNotif = true
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        launchProjection()
    }

    private fun launchProjection() {
        try {
            val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            // 安卓 14+ 显式指定「整块屏幕」，避免系统弹窗里被切成单应用投屏（部分定制系统会记住该选择）
            val req = if (Build.VERSION.SDK_INT >= 34)
                mpm.createScreenCaptureIntent(
                    android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay()
                )
            else mpm.createScreenCaptureIntent()
            projLauncher.launch(req)
        } catch (t: Throwable) {
            appendLog("无法打开投屏授权弹窗：${t.message}")
            toast("无法打开投屏授权弹窗，请检查系统的权限限制")
        }
    }

    // ================= UI 回调 =================

    @SuppressLint("SetTextI18n")
    private fun onUi(type: String, data: String) {
        when (type) {
            "log" -> appendLog(data)
            "vid" -> appendLog("画面分辨率：$data")
            "starting" -> appendLog(data)
            "direct-ready" -> {
                boxSession.visibility = android.view.View.VISIBLE
                btnStart.isEnabled = false
                btnStop.isEnabled = true
                fillDirectUrls()
            }
            // 连接/断开已由 SessionService 记日志（带 2 秒去抖），这里不再重复追加
            "client", "saved" -> {}
            "stopped" -> {
                boxSession.visibility = android.view.View.GONE
                btnStart.isEnabled = true
                btnStop.isEnabled = false
                appendLog("会话已结束：$data")
            }
        }
    }

    @SuppressLint("SetTextI18n")
    private fun fillDirectUrls() {
        val port = SessionService.instance?.actualPort?.takeIf { it > 0 } ?: Pref.port
        val ips = ArrayList<Pair<Int, String>>()
        try {
            val e = java.net.NetworkInterface.getNetworkInterfaces()
            while (e.hasMoreElements()) {
                val ni = e.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                val ee = ni.inetAddresses
                while (ee.hasMoreElements()) {
                    val a = ee.nextElement()
                    if (a is java.net.Inet4Address && !a.isLoopbackAddress && !a.isLinkLocalAddress) {
                        val h = a.hostAddress ?: continue
                        val score = when {
                            h.startsWith("100.") -> 0        // 虚拟局域网 / CGNAT 网卡（Tailscale、EasyTier 等）
                            h.startsWith("192.168.") -> 1    // 家用 Wi-Fi
                            h.startsWith("10.") -> 2
                            h.startsWith("172.") -> 3
                            else -> 4
                        }
                        ips.add(score to h)
                    }
                }
            }
        } catch (_: Exception) {}
        val pin = SessionService.instance?.sessionPin ?: "------"
        sessionUrls = ips.sortedBy { it.first }.map { "http://${it.second}:$port" }
        tvUrls.text = if (sessionUrls.isEmpty()) "未发现可用网络地址（请确认 Wi-Fi 或虚拟局域网已连接）"
        else sessionUrls.joinToString("\n") { u -> "$u" }
        tvPin.text = "PIN：$pin"
        // 二维码用查询参数带 PIN：有的扫码器会丢掉 # 片段，?pin= 能保留，扫完直接连上
        sessionUrls.firstOrNull()?.let { makeQr("$it/?pin=$pin") }
    }

    private fun makeQr(content: String) {
        try {
            val bits = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 600, 600)
            val bmp = Bitmap.createBitmap(bits.width, bits.height, Bitmap.Config.ARGB_8888)
            for (x in 0 until bits.width) {
                for (y in 0 until bits.height) {
                    bmp.setPixel(x, y, if (bits.get(x, y)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
                }
            }
            imgQr.setImageBitmap(bmp)
        } catch (e: Exception) {
            appendLog("二维码生成失败：${e.message}")
        }
    }

    private val logClock = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())

    private fun appendLog(s: String) {
        val line = logClock.format(java.util.Date()) + "  " + s
        val cur = tvLog.text.toString()
        val lines = (if (cur.isBlank()) line else cur + "\n" + line).split('\n')
        tvLog.text = if (lines.size > 120) lines.takeLast(120).joinToString("\n") else lines.joinToString("\n")
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
