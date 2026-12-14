package com.example.termuxvscode

import android.content.Context
import android.graphics.Rect
import android.os.Bundle
import android.util.Log
import android.view.HapticFeedbackConstants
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
 *
 * ## 为什么 session 要复用（白屏的根因）
 * 早先每次 onCreate 新建 session、onDestroy 里 close。GeckoRuntime 在**最后一个 session
 * 关闭后会把内容进程收掉**，下次再 open 新 session 时偶尔起不来 —— 界面就是一片白，
 * 连 onPageStop 都不触发，错误框也不会出现。所以改成进程内复用同一个 session：
 * 退出再进来是原来的页面，连终端里跑到一半的进程都还在。
 */
class WebViewActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "GeckoBrowser"
        private const val START_URL = "http://localhost:8080"

        /** 服务可能还在启动中，首次失败后自动重试 */
        private const val MAX_AUTO_RETRY = 3
        private const val RETRY_DELAY_MS = 2000L

        private const val PANEL_HIDE_DELAY = 5000L

        /** 修饰键自动松开的时间（页面侧同样有 8 秒兜底） */
        private const val MOD_AUTO_CLEAR_MS = 8000L

        /** 页面用它把修饰键状态回传给 App，见 [ZoomBridge] 里的注入脚本 */
        private const val TS_MOD_PREFIX = "__tsmod:"

        /** 页面用它报告「没有终端可以聚焦」 */
        private const val TS_FOCUS_PREFIX = "__tsfocus:"

        @Volatile
        private var runtime: GeckoRuntime? = null

        /** 进程级复用的 session，见类注释 */
        @Volatile
        private var sharedSession: GeckoSession? = null

        /**
         * 上一次真正加载过的地址。
         *
         * GeckoSession 没有 getCurrentUri()，只能自己记：非空就说明 session 里已经
         * 有页面了，复用时不能再 loadUri，否则用户一进来就被顶回首页。
         */
        @Volatile
        private var lastVisitedUri: String? = null

        /** 进程级单例：GeckoRuntime 极重，重复 create 会显著拖慢启动 */
        internal fun obtainRuntime(context: Context): GeckoRuntime {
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

        private fun obtainSession(ctx: Context): GeckoSession {
            sharedSession?.let { if (it.isOpen) return it }
            synchronized(WebViewActivity::class.java) {
                sharedSession?.let { if (it.isOpen) return it }
                val s = GeckoSession()
                s.open(obtainRuntime(ctx))
                sharedSession = s
                return s
            }
        }

        /**
         * 服务被重启 / 环境被重置后，session 里那一屏已经连不上了。
         * 下次进编辑器要重新加载，不能直接复用这个死页面。
         *
         * 这里只清标记、不 close session —— close 正是白屏的成因，见类注释。
         */
        fun markStale() {
            lastVisitedUri = null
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

    // 修饰键状态，唯一真相源在 App 侧；页面消费后通过 title 回传
    private val modState = linkedMapOf("ctrl" to false, "alt" to false, "shift" to false)
    private val modViews = mutableMapOf<String, TextView>()
    private val modBackdrops = mutableMapOf<String, android.graphics.drawable.Drawable?>()
    private var modClearTask: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_webview)

        geckoView = findViewById(R.id.geckoView)
        loadProgress = findViewById(R.id.loadProgress)
        errorBox = findViewById(R.id.errorBox)
        errorText = findViewById(R.id.errorText)
        zoomPanel = findViewById(R.id.zoomPanel)
        tvZoomValue = findViewById(R.id.tvZoomValue)

        session = obtainSession(this)
        bindDelegates()

        try {
            geckoView.setSession(session)
            // 首帧之前垫一层底色，别让用户看到刺眼的白
            runCatching { geckoView.coverUntilFirstPaint(0xFF121212.toInt()) }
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
        // 把当前的缩放 / 背景状态推一次给页面：setLayout 在比例没变时会跳过写文件，
        // 但背景开关可能刚改过（比如在设置页换图后直接进来），不推就会读到旧值
        ZoomBridge.pushBackground(this)
        setupZoomControls()
        setupKeyBar()
        setupModKeys()
        setupImeWatcher()

        // 复用 session 时页面已经在那儿了，再 loadUri 会把用户顶回首页
        if (lastVisitedUri.isNullOrBlank()) {
            loadProgress.visibility = View.VISIBLE
            session.loadUri(START_URL)
        } else {
            Log.i(TAG, "复用已有页面 ${lastVisitedUri}")
            loadProgress.visibility = View.GONE
        }
    }

    /**
     * delegate 必须每次 onCreate 重新绑：session 是复用的，旧 delegate 抓着已经销毁的
     * Activity，既漏内存又会在页面事件里碰到空视图。
     */
    private fun bindDelegates() {
        session.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onPageStart(s: GeckoSession, url: String) {
                Log.d(TAG, "onPageStart $url")
                lastVisitedUri = url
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

        // 返回键先退网页历史。这里有现成的 onCanGoBack，比早先自己跟历史游标可靠。
        session.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onCanGoBack(s: GeckoSession, back: Boolean) {
                canGoBack = back
            }
        }

        // 页面靠改 title 把「修饰键被用掉了」告诉 App —— GeckoView 没有 evaluateJS，
        // 这是唯一一条能从页面回传状态的通道，代价是标题会闪一下（脚本 150ms 后复原）。
        session.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onTitleChange(s: GeckoSession, title: String?) {
                if (title == null) return
                if (title.startsWith(TS_FOCUS_PREFIX)) {
                    val ok = title.removePrefix(TS_FOCUS_PREFIX).trim() == "1"
                    runOnUiThread {
                        if (ok) geckoView.postDelayed({ showIme() }, 80)
                        else toast("先打开一个文件或终端")
                    }
                    return
                }
                if (!title.startsWith(TS_MOD_PREFIX)) return
                val mask = title.removePrefix(TS_MOD_PREFIX).trim().toIntOrNull() ?: return
                runOnUiThread { applyModMask(mask) }
            }
        }
    }

    // ── 缩放 ───────────────────────────────────────────────────────────────

    private fun setupZoomControls() {
        findViewById<View>(R.id.btnZoomToggle).setOnClickListener {
            if (zoomPanel.visibility == View.VISIBLE) hideZoomPanel() else showZoomPanel()
        }
        // 长按：兜底菜单。万一页面白屏 / 卡死，靠「重新加载」自救
        findViewById<View>(R.id.btnZoomToggle).setOnLongClickListener {
            showMoreMenu()
            true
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
     * 快捷键条：安卓软键盘没有 Esc / Tab / 方向键，终端里这些是刚需。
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

        // 条子上的空白处当「召回键盘」用：点一下等于双击终端，焦点回到终端、
        // 软键盘自己弹起来。终端面板没开时页面会回 __tsfocus:0，这里提示一句。
        val blank = View.OnClickListener { requestKeyboard() }
        findViewById<View>(R.id.keyBar).setOnClickListener(blank)
        findViewById<View>(R.id.keyBarInner).setOnClickListener(blank)
    }

    private fun requestKeyboard() {
        ZoomBridge.sendCommand(this, "focus")
        geckoView.requestFocus()
        geckoView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    /**
     * 兜底弹输入法。
     *
     * 页面里的 `focus()` 是轮询回调里执行的，不在用户手势上下文，Gecko 有时只给焦点
     * 不弹键盘。页面回传「已聚焦」后，这里再从 App 侧要一次输入法 —— GeckoView 实现了
     * InputConnection，这两条路任意一条成功，键盘就出来了。
     */
    private fun showIme() {
        runCatching {
            val imm = getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            imm?.showSoftInput(geckoView, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
    }

    /**
     * 常驻修饰键：Ctrl / Alt / Shift。
     *
     * 手机上没有物理 Ctrl，而终端里 Ctrl+C 中断、Ctrl+D 退出、Ctrl+Z 挂起、
     * Alt+B/F 按词移动光标、Shift+Tab 反向补全都是刚需。做法是「锁存」：
     * 点一下键位高亮，套到**下一次输入**上再自动松开，和 Termux 的 extra keys 一致。
     *
     * 真正的按键合成在页面里（见 [ZoomBridge]），App 只负责状态和视觉。
     */
    private fun setupModKeys() {
        val ids = mapOf(
            "ctrl" to R.id.btnModCtrl,
            "alt" to R.id.btnModAlt,
            "shift" to R.id.btnModShift
        )
        ids.forEach { (name, id) ->
            val v = findViewById<TextView>(id)
            modViews[name] = v
            modBackdrops[name] = v.background
            v.setOnClickListener { toggleMod(name) }
        }
        renderMods()
    }

    private fun toggleMod(name: String) {
        val on = modState[name] != true
        modState[name] = on
        ZoomBridge.sendCommand(this, "setmod $name ${if (on) 1 else 0}")
        renderMods()
        geckoView.requestFocus()
        geckoView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)

        modClearTask?.let { geckoView.removeCallbacks(it); modClearTask = null }
        if (modState.values.any { it }) {
            val task = Runnable { clearMods() }
            modClearTask = task
            geckoView.postDelayed(task, MOD_AUTO_CLEAR_MS)
        }
    }

    private fun clearMods() {
        if (modState.values.none { it }) return
        modState.keys.forEach { name ->
            modState[name] = false
            ZoomBridge.sendCommand(this, "setmod $name 0")
        }
        renderMods()
    }

    /** 页面消费掉修饰键后会回传掩码：1=Ctrl 2=Alt 4=Shift */
    private fun applyModMask(mask: Int) {
        modState["ctrl"] = mask and 1 != 0
        modState["alt"] = mask and 2 != 0
        modState["shift"] = mask and 4 != 0
        renderMods()
        if (modState.values.none { it }) {
            modClearTask?.let { geckoView.removeCallbacks(it); modClearTask = null }
        }
    }

    private fun renderMods() {
        modViews.forEach { (name, v) ->
            val on = modState[name] == true
            if (on) {
                v.setBackgroundResource(R.drawable.bg_key_mod_on)
                v.setTextColor(0xFFFFFFFF.toInt())
            } else {
                v.background = modBackdrops[name]
                v.setTextColor(0xFFD8D8D8.toInt())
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
     * 快捷键条改成常驻，所以「可用高度」**任何时候**都要减掉它 —— 不是只在键盘
     * 弹起时减。键盘收起时页面也得让出这一条，否则 VS Code 的状态栏被它压住。
     */
    private fun setupImeWatcher() {
        val root = findViewById<View>(R.id.webRoot)
        val dock = findViewById<View>(R.id.zoomDock)
        val keyBar = findViewById<View>(R.id.keyBar)
        val keyGroup = findViewById<View>(R.id.keyGroup)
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

            // 常驻条始终在；键盘弹起时再多露出 Esc / Tab / 方向键那一组
            val wantGroup = if (imeShown) View.VISIBLE else View.GONE
            if (keyGroup.visibility != wantGroup) keyGroup.visibility = wantGroup
            // 键盘浮在窗口上时要自己让开；窗口被顶矮时条子本来就在键盘上方
            val barShift = if (imeShown && !windowHandled) -covered.toFloat() else 0f
            if (keyBar.translationY != barShift) keyBar.translationY = barShift

            // 常驻条的高度直接从 GeckoView 里让出来，**不是**整体平移：
            // 平移会把 VS Code 顶部的标题栏 / 标签栏裁掉一条，常驻条天天都在，
            // 裁掉就回不来了。缩短 View 会让 Gecko 收到 resize 自己重排
            // （横竖屏切换走的就是同一条路，Gecko 认）。
            val barH = keyBarHeightPx()
            val pageH = (rootH - barH).coerceAtLeast(rootH / 2)
            val lp = geckoView.layoutParams
            if (lp.height != pageH) {
                lp.height = pageH
                geckoView.layoutParams = lp
            }

            // 页面 viewport 已经是 pageH，比例也要相对它算，否则闭环对不上
            val usable = when {
                !imeShown -> pageH
                windowHandled -> pageH          // 窗口真被顶矮，页面已自己重排
                else -> pageH - covered         // 键盘浮层：整体上移被遮的高度
            }.coerceAtLeast(rootH / 5)
            val ratio = (usable.toFloat() / pageH).coerceIn(0.2f, 1f)
            // 第二个比例恒为 1：常驻条已经由布局让出，页面只需躲键盘
            ZoomBridge.setLayout(this, ratio, 1f)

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
    }

    /**
     * 从后台回来时个别 ROM 会把 GeckoView 的 surface 丢掉，界面一片白。
     * 重新挂一次 session 会重建 window，代价很小 —— 这是「切出去再回来白屏」的兜底。
     */
    override fun onResume() {
        super.onResume()
        runCatching {
            if (geckoView.session !== session) geckoView.setSession(session)
        }
        baseWindowHeight = 0
    }

    private fun showMoreMenu() {
        val items = arrayOf("重新加载页面", "缩放到 100%", "返回首页")
        AlertDialog.Builder(this)
            .setTitle("编辑器")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        errorBox.visibility = View.GONE
                        autoRetryCount = 0
                        loadProgress.visibility = View.VISIBLE
                        session.reload()
                    }
                    1 -> {
                        ZoomBridge.setFactor(this, 1f)
                        refreshZoomLabel()
                    }
                    else -> finish()
                }
            }
            .setNegativeButton("取消", null)
            .show()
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
        modClearTask?.let { geckoView.removeCallbacks(it) }
        try {
            // 只解绑，不 close：close 会让 runtime 在最后一个 session 结束后收掉
            // 内容进程，下次再进来就是白屏。delegate 也要摘掉，别让页面事件回调到
            // 已经销毁的 Activity。
            session.progressDelegate = null
            session.navigationDelegate = null
            session.contentDelegate = null
            geckoView.releaseSession()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }
}
