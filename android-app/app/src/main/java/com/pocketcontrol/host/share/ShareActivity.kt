package com.pocketcontrol.host.share

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.pocketcontrol.host.service.SessionService

/**
 * 系统分享接收页：透明浮层，收下文件后立即退出。
 * 不依赖会话是否在运行，也不需要 Shizuku；只把文件位置记进分享索引。
 */
class ShareActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var bar: ProgressBar

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val uris = collectUris(intent)
        if (uris.isEmpty()) {
            Toast.makeText(this, "随手控只接收文件", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        buildUi(uris.size)
        receive(uris)
    }

    private fun collectUris(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        val out = LinkedHashSet<String>()
        fun add(u: Uri?) { if (u != null && u.toString().isNotBlank()) out.add(u.toString()) }
        when (intent.action) {
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                add(intent.getParcelableExtra(Intent.EXTRA_STREAM))
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.forEach { add(it) }
            }
        }
        // 部分应用只把 URI 放在 clipData 里
        intent.clipData?.let { cd ->
            for (i in 0 until cd.itemCount) add(cd.getItemAt(i).uri)
        }
        return out.map { Uri.parse(it) }.take(200)
    }

    private fun buildUi(count: Int) {
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(18), dp(22), dp(18))
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(0xFAFFFFFF.toInt())
            }
            elevation = dp(10).toFloat()
        }
        card.addView(TextView(this).apply {
            text = "随手控"
            setTextColor(0xFF7A8699.toInt())
            textSize = 12f
        })
        statusText = TextView(this).apply {
            text = "正在接收 $count 个文件…"
            setTextColor(0xFF1B2433.toInt())
            textSize = 15f
            setPadding(0, dp(6), 0, dp(12))
        }
        card.addView(statusText)
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = android.content.res.ColorStateList.valueOf(0xFF1657FD.toInt())
        }
        card.addView(bar, LinearLayout.LayoutParams(dp(210), dp(6)))

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            addView(card, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER
            ))
        }
        setContentView(root)
    }

    private fun receive(uris: List<Uri>) {
        val app = applicationContext
        Thread {
            var ok = 0
            var copied = 0
            var failed = 0
            var lastError = ""
            uris.forEachIndexed { idx, u ->
                runOnUiThread {
                    if (!isFinishing) {
                        statusText.text = "正在接收 ${idx + 1}/${uris.size}…"
                        bar.progress = idx * 100 / uris.size
                    }
                }
                val r = try {
                    ShareStore.addFromShare(app, u)
                } catch (t: Throwable) {
                    ShareStore.Result(false, false, "", t.message)
                }
                if (r.ok) {
                    ok++
                    if (r.copied) copied++
                } else {
                    failed++
                    lastError = r.error ?: lastError
                }
            }
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                val msg = when {
                    ok == 0 -> "接收失败" + if (lastError.isNotBlank()) "：$lastError" else ""
                    copied > 0 -> "已加入分享目录：$ok 个（$copied 个已保存副本）"
                    else -> "已加入分享目录：$ok 个文件"
                } + if (failed > 0) "，$failed 个失败" else ""
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                if (ok > 0) SessionService.instance?.onShareAdded(ok)
                finish()
            }
        }.start()
    }
}
