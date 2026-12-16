package com.pocketcontrol.host

import android.app.Activity
import android.os.Bundle
import android.widget.TextView
import com.pocketcontrol.host.service.SessionService

/**
 * 短暂获得窗口焦点，让系统允许读取当前剪贴板（Android 10+）。
 * 优先透明无动画；部分 ROM 不允许完全无界面启动，因此保留一行明确提示，
 * 读取完成后立即结束，不伪装成“后台自动读取”。
 */
class ClipboardActivity : Activity() {

    private var sent = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val svc = SessionService.instance
        if (svc == null) {
            finish()
            return
        }
        val tip = TextView(this).apply {
            text = "正在同步手机剪贴板…"
            textSize = 14f
            setPadding(48, 36, 48, 36)
            setBackgroundColor(0xF2FFFFFF.toInt())
            setTextColor(0xFF172033.toInt())
        }
        setContentView(tip)
        overridePendingTransition(0, 0)
        window?.setLayout(
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || sent) return
        sent = true
        ClipboardBridge.markForeground(this, true)
        SessionService.instance?.onForegroundClipboard()
        window.decorView.postDelayed({
            finish()
            overridePendingTransition(0, 0)
        }, 250)
    }

    override fun onPause() {
        ClipboardBridge.markForeground(this, false)
        super.onPause()
    }
}
