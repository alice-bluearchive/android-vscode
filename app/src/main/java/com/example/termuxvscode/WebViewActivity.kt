package com.example.termuxvscode

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import org.json.JSONObject
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoView
import java.io.File
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 内置浏览器：Mozilla GeckoView（Firefox 内核）加载本地 code-server。
 *
 * 缩放策略：**用 code-server 自己的缩放**。
 *   GeckoView 153 既没有 evaluateJS 也没有 setPageZoom，任何「注入式」缩放都不可靠
 *   （之前 WebExtension 桥接 + 整页缩放的尝试都已失败并回滚）。
 *   这里改为把 Ctrl+= / Ctrl+- / Ctrl+0 直接送进内核：
 *     session.textInput.onKeyDown(keyCode, KeyEvent(meta=CTRL))
 *   VS Code 的 workbench.action.zoomIn / zoomOut / zoomReset 收到后自己改
 *   window.zoomLevel，于是字体、行高、控件一起变大，是「真正的编辑器缩放」，
 *   而不是把整个页面像素级拉伸（那样只会更糊）。
 *   外接实体键盘时同理：Ctrl+= 由 GeckoView 正常转发给网页。
 *
 * 兜底：若某些 ROM 上按键没被消费，长按中间的百分比可走
 *   「写入 window.zoomLevel + 重载页面」这条路，两条腿走路。
 */
class WebViewActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "GeckoBrowser"
        private const val START_URL = "http://localhost:8080"

        /** 服务可能还在启动中，首次失败后自动重试 */
        private const val MAX_AUTO_RETRY = 3
        private const val RETRY_DELAY_MS = 2000L

        /** VS Code 的 zoomLevel 是 1.2 的整数次幂 */
        private const val ZOOM_STEP = 1.2
        private const val ZOOM_MIN = -3
        private const val ZOOM_MAX = 8

        private const val PANEL_HIDE_DELAY = 5000L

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
    private lateinit var zoomPanel: View
    private lateinit var tvZoomValue: TextView

    private var autoRetryCount = 0
    private var zoomLevel = 0
    private var canGoBack = false
    private var hidePanelTask: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_webview)

        geckoView = findViewById(R.id.geckoView)
        loadProgress = findViewById(R.id.loadProgress)
        errorBox = findViewById(R.id.errorBox)
        errorText = findViewById(R.id.errorText)
        zoomPanel = findViewById(R.id.zoomPanel)
        tvZoomValue = findViewById(R.id.tvZoomValue)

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

        // 返回键先退网页历史：GeckoView 没有 canGoBack()，只能自己跟历史游标
        session.historyDelegate = object : GeckoSession.HistoryDelegate {
            override fun onHistoryStateChange(
                s: GeckoSession,
                list: GeckoSession.HistoryDelegate.HistoryList
            ) {
                canGoBack = list.currentIndex > 0
            }
        }

        try {
            session.open(obtainRuntime(this))
            geckoView.setSession(session)
        } catch (t: Throwable) {
            Log.e(TAG, "GeckoView init failed", t)
            showError("GeckoView 初始化失败：${t.message}\n\n本包仅含 arm64-v8a，设备需为 arm64 架构")
            return
        }

        findViewById<MaterialButton>(R.id.btnRetry).setOnClickListener {
            autoRetryCount = 0
            errorBox.visibility = View.GONE
            loadProgress.visibility = View.VISIBLE
            session.reload()
        }
        findViewById<View>(R.id.btnBackHome).setOnClickListener { finish() }

        setupZoomControls()
        session.loadUri(START_URL)
    }

    // ── 缩放 ───────────────────────────────────────────────────────────────

    private fun setupZoomControls() {
        findViewById<View>(R.id.btnZoomToggle).setOnClickListener {
            if (zoomPanel.visibility == View.VISIBLE) hideZoomPanel() else showZoomPanel()
        }
        findViewById<View>(R.id.btnZoomIn).setOnClickListener { applyZoom(+1) }
        findViewById<View>(R.id.btnZoomOut).setOnClickListener { applyZoom(-1) }
        findViewById<View>(R.id.btnZoomReset).setOnClickListener {
            dispatchCtrlKey(KeyEvent.KEYCODE_0)
            zoomLevel = 0
            refreshZoomLabel()
            scheduleHide()
        }
        // 长按百分比：配置文件兜底
        tvZoomValue.setOnLongClickListener {
            showZoomFallbackMenu()
            true
        }
        refreshZoomLabel()
    }

    private fun applyZoom(delta: Int) {
        val next = (zoomLevel + delta).coerceIn(ZOOM_MIN, ZOOM_MAX)
        if (next == zoomLevel) {
            toast(if (delta > 0) "已到最大缩放" else "已到最小缩放")
            return
        }
        // 一次按键 = VS Code 一步缩放，所以按差值连发几次，保证 UI 与实际一致
        val times = kotlin.math.abs(next - zoomLevel)
        repeat(times) {
            dispatchCtrlKey(if (delta > 0) KeyEvent.KEYCODE_EQUALS else KeyEvent.KEYCODE_MINUS)
        }
        zoomLevel = next
        refreshZoomLabel()
        geckoView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        scheduleHide()
    }

    /**
     * 把 Ctrl+<key> 送进内核。
     *
     * 走 [GeckoSession.getTextInput] 而不是 View.dispatchKeyEvent：后者依赖焦点状态，
     * 而这里是在按钮上点击，焦点根本不在网页里。textInput 的 onKeyDown 会直接
     * 把事件派发成 Gecko 的 keydown/keyup，等价于实体键盘按下。
     */
    private fun dispatchCtrlKey(keyCode: Int): Boolean = try {
        geckoView.requestFocus()
        val now = SystemClock.uptimeMillis()
        val meta = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, meta)
        val up = KeyEvent(now, now + 16, KeyEvent.ACTION_UP, keyCode, 0, meta)
        val input = session.textInput
        input.onKeyDown(keyCode, down)
        input.onKeyUp(keyCode, up)
        Log.d(TAG, "dispatched ctrl+$keyCode")
        true
    } catch (t: Throwable) {
        Log.w(TAG, "dispatch ctrl+$keyCode 失败", t)
        false
    }

    private fun refreshZoomLabel() {
        val percent = (100 * ZOOM_STEP.pow(zoomLevel)).roundToInt()
        tvZoomValue.text = "$percent%"
    }

    private fun showZoomPanel() {
        hidePanelTask?.let { geckoView.removeCallbacks(it) }
        zoomPanel.alpha = 0f
        zoomPanel.visibility = View.VISIBLE
        zoomPanel.animate().alpha(1f).setDuration(120).start()
        scheduleHide()
    }

    private fun hideZoomPanel() {
        hidePanelTask?.let { geckoView.removeCallbacks(it); hidePanelTask = null }
        zoomPanel.animate().alpha(0f).setDuration(120).withEndAction {
            zoomPanel.visibility = View.GONE
        }.start()
    }

    private fun scheduleHide() {
        hidePanelTask?.let { geckoView.removeCallbacks(it) }
        val task = Runnable {
            if (zoomPanel.visibility == View.VISIBLE) hideZoomPanel()
        }
        hidePanelTask = task
        geckoView.postDelayed(task, PANEL_HIDE_DELAY)
    }

    /**
     * 兜底：直接写 code-server 的 window.zoomLevel 再重载页面。
     *
     * code-server 的 MACHINE 作用域设置落在 $HOME/.local/share/code-server/Machine/settings.json，
     * 我们进程的 HOME 就是 filesDir，所以路径是可推导的。写完后 reload 一次即可生效。
     */
    private fun showZoomFallbackMenu() {
        val options = arrayOf("100%", "125%", "150%", "175%", "200%")
        AlertDialog.Builder(this)
            .setTitle("按配置设置缩放")
            .setMessage("如果快捷键没有反应，可以写入 window.zoomLevel 并重载页面（会刷新编辑器）。")
            .setItems(options) { _, which ->
                val percent = options[which].removeSuffix("%").toInt()
                writeZoomSetting(percent)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun writeZoomSetting(percent: Int) {
        val level = (ln(percent / 100.0) / ln(ZOOM_STEP)).roundToInt()
        try {
            val dir = File(filesDir, ".local/share/code-server/Machine")
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, "settings.json")
            val json = if (file.isFile) {
                runCatching { JSONObject(file.readText()) }.getOrDefault(JSONObject())
            } else JSONObject()
            json.put("window.zoomLevel", level)
            file.writeText(json.toString(2))
            zoomLevel = level.coerceIn(ZOOM_MIN, ZOOM_MAX)
            refreshZoomLabel()
            toast("已写入 zoomLevel=$level，正在重载…")
            session.reload()
            hideZoomPanel()
        } catch (t: Throwable) {
            Log.w(TAG, "写 zoomLevel 失败", t)
            toast("写入失败：${t.message}")
        }
    }

    // ── 加载失败 ───────────────────────────────────────────────────────────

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
                "http://localhost:8080 没有响应。\n\n" +
                    "请返回首页确认服务状态为「运行中」；首次启动需要解压 code-server，通常 1–2 分钟。"
            )
        }
    }

    private fun showError(msg: String) {
        loadProgress.visibility = View.GONE
        errorText.text = msg
        errorBox.visibility = View.VISIBLE
    }

    private fun toast(msg: String) {
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()
    }

    // ── 生命周期 ───────────────────────────────────────────────────────────

    @Deprecated("GeckoView 自己有历史栈，返回键先退网页")
    override fun onBackPressed() {
        if (canGoBack) {
            session.goBack()
            return
        }
        finish()
    }

    override fun onDestroy() {
        hidePanelTask?.let { geckoView.removeCallbacks(it) }
        try {
            geckoView.releaseSession()
            session.close()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }
}
