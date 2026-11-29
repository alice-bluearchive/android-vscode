package com.example.termuxvscode

import android.content.Context
import android.os.Bundle
import android.util.Log
import android.view.HapticFeedbackConstants
import android.graphics.Rect
import android.view.View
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

    /** 定时复测键盘状态的循环任务 */
    private var imeWatch: Runnable? = null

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
        setupKeyBar()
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

    // ── 终端快捷键 ─────────────────────────────────────────────────────────

    /**
     * 快捷键条：安卓软键盘没有 Esc / Tab / Ctrl / 方向键，终端里这些是刚需。
     *
     * 按键不走系统按键分发（GeckoView 那条路收不到），而是把一个命令名写进
     * [ZoomBridge] 的轮询文件，由页面里的注入脚本合成 keydown / input 事件送到
     * 当前聚焦的终端 —— 和缩放、键盘适配共用同一条已经验证可用的通道。
     */
    private fun setupKeyBar() {
        val map = mapOf(
            R.id.btnKeyEsc to "esc",
            R.id.btnKeyTab to "tab",
            R.id.btnKeyCtrlC to "ctrlc",
            R.id.btnKeyCtrlD to "ctrld",
            R.id.btnKeyCtrlL to "ctrll",
            R.id.btnKeyLeft to "left",
            R.id.btnKeyUp to "up",
            R.id.btnKeyDown to "down",
            R.id.btnKeyRight to "right",
            R.id.btnKeyPipe to "pipe",
            R.id.btnKeyTilde to "tilde",
            R.id.btnKeySlash to "slash",
            R.id.btnKeyDash to "dash"
        )
        map.forEach { (id, cmd) ->
            findViewById<View>(id).setOnClickListener {
                ZoomBridge.sendCommand(this, cmd)
                geckoView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            }
        }
    }

    /** 快捷键条高度（px）。布局里写死 42dp，视图还没量到时用这个兜底 */
    private fun keyBarHeightPx(): Int {
        val bar = findViewById<View>(R.id.keyBar)
        return if (bar.height > 0) bar.height
        else (42 * resources.displayMetrics.density).toInt()
    }

    /**
     * 软键盘处理：只负责**测量**，把「可视高度占整窗的比例」交给页面。
     *
     * 前几版都错在同一处：以为让 GeckoView 变矮（adjustResize / 改 layoutParams）
     * 页面就会重排。实测不是 —— 页面仍然按整屏高度布局，终端面板和状态栏被键盘
     * 盖到屏幕外。根源是 GeckoView 在桌面 viewport 模式下 `innerHeight` /
     * `visualViewport.height` 都不响应软键盘，页面内部无从得知真实可视区域。
     *
     * 所以这里只做一件事：从 window 的可见 frame 和 View 实际高度分别推出
     * 「键盘吃掉了多少」，取较大值，换算成比例写进 [ZoomBridge] 的轮询文件。
     * 页面那边拿到比例后**整体往上移同样多**，不管是编译区、终端还是面板 ——
     * 上移量等于被遮住的高度，界面底边正好贴在键盘（或快捷键条）上沿。
     *
     * 两种 ROM 行为都要照顾：
     *   - 键盘浮在窗口上方（adjustPan / 窗口不变）→ 用 frame 差算；
     *   - 窗口真的被顶矮 → 用 View 高度差算。这时 Gecko 已经拿到更小的 viewport，
     *     页面自己会重排，只需要再让出快捷键条那一条的高度。
     *
     * 快捷键条要贴在键盘正上方，所以「可用高度」还要再减掉它自己 —— 否则页面
     * 会把内容排到条子底下去。
     */
    private fun setupImeWatcher() {
        val root = findViewById<View>(R.id.webRoot)
        val dock = findViewById<View>(R.id.zoomDock)
        val keyBar = findViewById<View>(R.id.keyBar)
        val frame = Rect()

        val evaluate = Runnable {
            val rootH = root.height
            if (rootH <= 0) return@Runnable
            root.getWindowVisibleDisplayFrame(frame)
            val visible = frame.height()
            if (visible <= 0) return@Runnable

            // 基准 = 见过的最大可见高度（键盘收起时）。取 max 而不是首次值：
            // 万一起步就带着键盘，之后收起也能自动纠正
            if (visible > baseWindowHeight) baseWindowHeight = visible
            val base = baseWindowHeight
            if (base <= 0) return@Runnable

            val byFrame = (base - visible).coerceAtLeast(0)   // 键盘浮在窗口上
            val byWindow = (base - rootH).coerceAtLeast(0)    // 窗口真的被顶矮
            val covered = maxOf(byFrame, byWindow)
            val imeShown = covered > base * 0.15f
            val windowHandled = byWindow > base * 0.15f

            // 快捷键条：跟键盘一起出现，并贴到键盘上沿
            if (keyBar.visibility != (if (imeShown) View.VISIBLE else View.GONE)) {
                keyBar.visibility = if (imeShown) View.VISIBLE else View.GONE
            }
            // 键盘浮在窗口上时要自己让开；窗口被顶矮时条子本来就在键盘上方
            val barShift = if (imeShown && !windowHandled) -covered.toFloat() else 0f
            if (keyBar.translationY != barShift) keyBar.translationY = barShift

            // 页面可用高度 = 键盘以上、快捷键条以上那一段
            val barH = if (imeShown) keyBarHeightPx() else 0
            val usable = when {
                !imeShown -> rootH
                windowHandled -> rootH - barH
                else -> (base - covered) - barH
            }.coerceAtLeast(rootH / 5)
            val ratio = (usable.toFloat() / rootH).coerceIn(0.2f, 1f)
            ZoomBridge.setVisibleRatio(this, ratio)

            // 缩放坞会被顶到输入行正上方，键盘一弹就收起
            val want = if (imeShown) View.GONE else View.VISIBLE
            if (dock.visibility != want) dock.visibility = want
        }

        root.viewTreeObserver.addOnGlobalLayoutListener { evaluate.run() }

        // 部分 ROM 上布局不一定变（键盘浮层不动窗口），补一条定时测量兜底
        imeWatch?.let { geckoView.removeCallbacks(it) }
        imeWatch = object : Runnable {
            override fun run() {
                evaluate.run()
                geckoView.postDelayed(this, 220)
            }
        }
        geckoView.postDelayed(imeWatch!!, 220)
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // 旋转 / 分屏 / 折叠屏形态切换后窗口基准变了，重新测量
        baseWindowHeight = 0
        ZoomBridge.setVisibleRatio(this, 1f)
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
        imeWatch?.let { geckoView.removeCallbacks(it) }
        // 退出时恢复成全高，别把比例留给下次进程复用（虽然进程内会重置）
        ZoomBridge.setVisibleRatio(this, 1f)
        try {
            geckoView.releaseSession()
            session.close()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }
}
