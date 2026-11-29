package com.example.termuxvscode

import android.content.Context
import android.os.Bundle
import android.util.Log
import android.view.HapticFeedbackConstants
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoView

/**
 * 内置浏览器：Mozilla GeckoView（Firefox 内核）加载本地 code-server。
 *
 * 缩放策略见 [ZoomBridge]：在 code-server 的 workbench.html 里注入同源脚本，轮询一个
 * 文本文件后把值写到 `document.documentElement.style.zoom`。
 *
 * 之前试过的两条路都不通，记录在此免得再走：
 *   1. GeckoView 153 没有 evaluateJS / setPageZoom / setDisplayDensityOverride，
 *      也没有可用的 WebExtension 桥（实测不通），从外部改页面这条路是死的；
 *   2. 把 Ctrl+= / Ctrl+- 通过 `session.textInput.onKeyDown` 送进内核 —— 按键能不能进去先不说，
 *      code-server 跑的是 VS Code **Web** 版，`workbench.action.zoomIn` 在浏览器环境里
 *      只改内部状态，真正落到界面上的 `webFrame.setZoomLevel` 只有 Electron 才有。
 *      所以即便按键送达，界面也不会变。
 *
 * CSS `zoom` 才是 VS Code 桌面版真正用的缩放机制，字体、行高、控件一起重排而不是位图拉伸。
 */
class WebViewActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "GeckoBrowser"
        private const val START_URL = "http://localhost:8080"

        /** 服务可能还在启动中，首次失败后自动重试 */
        private const val MAX_AUTO_RETRY = 3
        private const val RETRY_DELAY_MS = 2000L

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
    private var canGoBack = false
    private var hidePanelTask: Runnable? = null

    /** 键盘未展开时的窗口高度基准（0 表示还没测到） */
    private var baseWindowHeight = 0

    /** 本次启动刚注入了桥脚本，页面加载完要 reload 一次才吃得到 */
    private var pendingPatchReload = false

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
                    // 桥是这一轮才注入的 → 当前页面里没有那段脚本，静默刷新一次
                    if (pendingPatchReload) {
                        pendingPatchReload = false
                        Log.i(TAG, "桥脚本刚注入，重新加载页面使其生效")
                        s.reload()
                    }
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

        // code-server 已经解压好时才可能注入；刚注入的话首屏加载完会再刷一次
        pendingPatchReload = ZoomBridge.ensurePatched(this)
        setupZoomControls()
        setupImeWatcher()
        session.loadUri(START_URL)
    }

    // ── 缩放 ───────────────────────────────────────────────────────────────

    private fun setupZoomControls() {
        findViewById<View>(R.id.btnZoomToggle).setOnClickListener {
            if (zoomPanel.visibility == View.VISIBLE) hideZoomPanel() else showZoomPanel()
        }
        findViewById<View>(R.id.btnZoomIn).setOnClickListener { applyZoom(up = true) }
        findViewById<View>(R.id.btnZoomOut).setOnClickListener { applyZoom(up = false) }
        findViewById<View>(R.id.btnZoomReset).setOnClickListener {
            ZoomBridge.setFactor(this, 1f)
            refreshZoomLabel()
            geckoView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            scheduleHide()
        }
        // 长按百分比：直接跳常用档位，省得连点
        tvZoomValue.setOnLongClickListener {
            showZoomPresetMenu()
            true
        }
        refreshZoomLabel()
    }

    /**
     * 步进缩放（每级 ×1.2）。
     *
     * 真正干活的是 [ZoomBridge]：写一个文本文件，页面里注入的桥脚本轮询到后
     * 改 `document.documentElement.style.zoom`。来回 0.6 秒，所以这里只更新文案，
     * 不做任何等待，连点也不会卡。
     */
    private fun applyZoom(up: Boolean) {
        if (!ZoomBridge.isAvailable(this)) {
            toast("编辑器还没解压好，稍后再试")
            return
        }
        if (up && !ZoomBridge.canZoomIn(this)) {
            toast("已到最大缩放")
            return
        }
        if (!up && !ZoomBridge.canZoomOut(this)) {
            toast("已到最小缩放")
            return
        }
        ZoomBridge.step(this, up)
        refreshZoomLabel()
        geckoView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        scheduleHide()
    }

    private fun refreshZoomLabel() {
        tvZoomValue.text = "${ZoomBridge.percentOf(ZoomBridge.savedFactor(this))}%"
    }

    /**
     * 软键盘处理。
     *
     * 只靠 manifest 的 `windowSoftInputMode=adjustResize` 不够 —— 实测在某些机器上
     * 窗口根本没缩小（GeckoView 会把 window insets 消费掉，系统的 resize 就不生效了），
     * 页面仍按整屏高度布局，结果键盘只是把终端面板和状态栏「盖」到了屏幕外。
     *
     * 所以这里自己做：用 getWindowVisibleDisplayFrame 算出真正可见的高度，
     * 直接把 GeckoView 的 layoutParams.height 压到那个值。Gecko 收到 onSizeChanged
     * 会重新布局页面，viewport 变矮 → VS Code 重排 → 面板和状态栏回到可视区。
     *
     * 判断键盘是否弹出用「可见高度 vs 初始窗口高度」，不用 insets：adjustResize 真的
     * 生效时窗口本身缩小，IME inset 反而不再上报，靠 insets 判断永远是 false。
     */
    private fun setupImeWatcher() {
        val root = findViewById<View>(R.id.webRoot)
        val dock = findViewById<View>(R.id.zoomDock)
        val frame = Rect()

        root.viewTreeObserver.addOnGlobalLayoutListener {
            root.getWindowVisibleDisplayFrame(frame)
            val visible = frame.height()
            if (visible <= 0) return@addOnGlobalLayoutListener

            if (baseWindowHeight == 0) {
                baseWindowHeight = root.height
                if (baseWindowHeight <= 0) return@addOnGlobalLayoutListener
            }

            // 可见高度少掉 15% 以上就认为键盘展开了
            val imeShown = visible < baseWindowHeight * 0.85f
            val target = if (imeShown) visible else ViewGroup.LayoutParams.MATCH_PARENT
            val lp = geckoView.layoutParams
            if (lp.height != target) {
                lp.height = target
                geckoView.layoutParams = lp
                geckoView.requestLayout()
            }

            // 缩放坞会被顶到输入行正上方，键盘一弹就收起
            val want = if (imeShown) View.GONE else View.VISIBLE
            if (dock.visibility != want) dock.visibility = want
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // 旋转 / 分屏 / 折叠屏形态切换后窗口基准变了，重新测量
        baseWindowHeight = 0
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
     * 长按百分比：直接选常用档位。
     *
     * 这里不再写 settings.json 再 reload —— 那条路两处都不对：
     * 一是 `window.zoomLevel` 属于 User 作用域，写 Machine 目录会被忽略；
     * 二是 code-server 是 Web 版，zoomLevel 本来就不会被应用。
     * 现在统一走 [ZoomBridge]，写完即生效，不用刷新。
     */
    private fun showZoomPresetMenu() {
        val presets = intArrayOf(75, 90, 100, 110, 125, 150, 175, 200)
        AlertDialog.Builder(this)
            .setTitle("缩放")
            .setItems(presets.map { "$it%" }.toTypedArray()) { _, which ->
                ZoomBridge.setFactor(this, presets[which] / 100f)
                refreshZoomLabel()
                hideZoomPanel()
            }
            .setNegativeButton("取消", null)
            .show()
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
