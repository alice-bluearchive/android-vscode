package com.example.termuxvscode

import android.content.Context
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoView

/**
 * 内置浏览器：Mozilla GeckoView（Firefox 内核）加载本地 code-server。
 *
 * 用途：彻底替代系统 WebView（旧内核 + CSP 会报 "The editor failed to load"）
 * 以及外部浏览器（手势缩放体验差）。
 *
 * 缩放：交给 GeckoView 原生能力——双指捏合 + 双击缩放。
 *   forceUserScalableEnabled(true) 让网页即使声明 user-scalable=no 也允许捏合。
 *   此前基于 WebExtension 的 "底部 -/100%/+ 按钮" 方案已整体移除
 *   （GeckoView 153 无 evaluateJS / setPageZoom，注入型缩放不可靠）。
 *
 * 存储：GeckoView 的非隐私 Session 默认持久化 localStorage / IndexedDB / cookie，
 *   无需额外开关，code-server 的工作区状态、登录 cookie 都会保留。
 */
class WebViewActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "GeckoBrowser"
        private const val START_URL = "http://localhost:8080"

        /** 服务可能还在启动中，首次失败后自动重试 */
        private const val MAX_AUTO_RETRY = 3
        private const val RETRY_DELAY_MS = 2000L

        @Volatile
        private var runtime: GeckoRuntime? = null

        /** 进程级单例：GeckoRuntime 极重，重复 create 会显著拖慢启动 */
        private fun obtainRuntime(context: Context): GeckoRuntime {
            runtime?.let { return it }
            synchronized(WebViewActivity::class.java) {
                runtime?.let { return it }
                val settings = GeckoRuntimeSettings.Builder()
                    .javaScriptEnabled(true)
                    .forceUserScalableEnabled(true)
                    .doubleTapZoomingEnabled(true)
                    .build()
                val created = GeckoRuntime.create(context.applicationContext, settings)
                runtime = created
                return created
            }
        }
    }

    private lateinit var geckoView: GeckoView
    private lateinit var session: GeckoSession
    private lateinit var loadProgress: ProgressBar
    private lateinit var errorBox: View
    private lateinit var errorText: TextView

    private var autoRetryCount = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_webview)

        geckoView = findViewById(R.id.geckoView)
        loadProgress = findViewById(R.id.loadProgress)
        errorBox = findViewById(R.id.errorBox)
        errorText = findViewById(R.id.errorText)
        val btnRetry = findViewById<Button>(R.id.btnRetry)

        session = GeckoSession()
        session.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onPageStart(s: GeckoSession, url: String) {
                Log.d(TAG, "onPageStart $url")
                loadProgress.visibility = View.VISIBLE
                loadProgress.progress = 0
                errorBox.visibility = View.GONE
            }

            override fun onProgressChange(s: GeckoSession, progress: Int) {
                loadProgress.progress = progress.coerceIn(0, 100)
            }

            override fun onPageStop(s: GeckoSession, success: Boolean) {
                loadProgress.visibility = View.GONE
                Log.d(TAG, "onPageStop success=$success retry=$autoRetryCount")
                if (success) {
                    autoRetryCount = 0
                    errorBox.visibility = View.GONE
                } else {
                    handleLoadFailure()
                }
            }
        }

        try {
            session.open(obtainRuntime(this))
            geckoView.setSession(session)
        } catch (t: Throwable) {
            Log.e(TAG, "GeckoView init failed", t)
            showError("GeckoView 初始化失败：${t.message}\n\n设备需为 arm64 架构（本包仅含 arm64-v8a）")
            return
        }

        btnRetry.setOnClickListener {
            autoRetryCount = 0
            errorBox.visibility = View.GONE
            loadProgress.visibility = View.VISIBLE
            session.reload()
        }

        session.loadUri(START_URL)
    }

    /** code-server 可能还在解压/启动，先静默自动重试几次，仍失败才提示 */
    private fun handleLoadFailure() {
        if (autoRetryCount < MAX_AUTO_RETRY) {
            autoRetryCount++
            Log.d(TAG, "auto retry $autoRetryCount/$MAX_AUTO_RETRY in ${RETRY_DELAY_MS}ms")
            geckoView.postDelayed({
                if (!isFinishing) {
                    loadProgress.visibility = View.VISIBLE
                    session.reload()
                }
            }, RETRY_DELAY_MS)
        } else {
            showError(
                "无法连接 code-server（http://localhost:8080）\n\n" +
                    "请返回首页确认服务状态为「运行中」，云端首次解压约需 1-2 分钟。\n" +
                    "若服务已启动，请点下方重试。"
            )
        }
    }

    private fun showError(msg: String) {
        loadProgress.visibility = View.GONE
        errorText.text = msg
        errorBox.visibility = View.VISIBLE
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        finish()
    }

    override fun onDestroy() {
        try {
            geckoView.releaseSession()
            session.close()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }
}
