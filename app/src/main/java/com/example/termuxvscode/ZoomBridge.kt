package com.example.termuxvscode

import android.content.Context
import android.util.Log
import java.io.File
import java.util.Locale
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 编辑器「显示桥」：缩放 + 软键盘光标跟随。
 *
 * ## 为什么不能用「送 Ctrl+= 进内核」
 * GeckoView 153 既没有 evaluateJS，也没有 setPageZoom。而 code-server 跑的是 VS Code 的
 * **Web** 版：`workbench.action.zoomIn / zoomOut` 在浏览器环境里只更新内部状态，
 * 真正把 `zoomLevel` 落到界面上的 `webFrame.setZoomLevel` 只有 Electron 才有。
 * 所以哪怕按键真的送进去了，编辑器也不会变 —— 这条路的上限就是无效。
 *
 * ## 现在的做法
 * 在 code-server 的 `workbench.html` 里注入一个同源外部脚本：
 *   - CSP 是 `script-src 'self' ... 'nonce-xxx'`，同源脚本被 `'self'` 放行，无需 nonce；
 *   - 脚本轮询 `/static/out/__tszoom.txt`（`/static` 就是 `lib/vscode`），文件内容是
 *     `缩放倍率;可视比例`，例如 `1.2000;0.6800`；
 *   - 缩放写到 `document.documentElement.style.zoom`（CSS `zoom` 正是 VS Code 桌面版
 *     用的机制，字体、行高、控件一起重排，不是位图拉伸）；
 *   - 可视比例用来算出键盘遮住了多高，**键盘一出现就把整个界面往上移同样多**，
 *     编译区、终端、面板一视同仁（不做按光标位置的精细计算 —— 那需要页面知道
 *     光标在屏幕上的确切位置，一旦某一层没跟上就整条链路失效）。
 *
 * ## 为什么可视高度必须由 App 给
 * 软键盘这条路前几版全错在这里：GeckoView 在桌面 viewport 模式下，
 * `window.innerHeight` 和 `visualViewport.height` 都**不随软键盘变化**，
 * 页面里怎么读都是整屏高，于是任何「按可视高度重排」的做法都毫无效果。
 * 只有 App 侧能从 window 的可见 frame 算出键盘吃掉了多少，再喂进页面。
 *
 * ## 为什么是「推」而不是「压缩高度」
 * 试过把 `.monaco-workbench` 高度压到可视高度：VS Code 的终端面板不会跟着重排行数，
 * 结果下半截被裁掉，压多少就裁多少，下方还留一条空白。整体平移则没有这些副作用 ——
 * 布局、行数、滚动位置全都不动，只是整体挪一段距离。
 *
 * 唯一的例外是**常驻快捷键条**：它在 App 层把 GeckoView 缩短，让页面自己按新
 * viewport 重排。平移会把顶部标题栏裁掉一条，而常驻条天天都在，裁掉就回不来。
 *
 * App 侧只需要改一个几字节的文本文件，页面 0.5 秒内自动跟随：不 reload、不掉终端会话、
 * 不打断正在跑的编译。
 */
object ZoomBridge {

    private const val TAG = "ZoomBridge"

    /** 注入锚点，用来判断是否已注入 */
    private const val MARK = "<!--ts-zoom-bridge-->"

    private const val SCRIPT_NAME = "__tszoom.js"
    private const val VALUE_NAME = "__tszoom.txt"

    /**
     * 注入脚本的版本号，**改了 [BRIDGE_JS] 就必须 +1**。
     *
     * code-server 给 /static 下的文件下发 `Cache-Control: public, max-age=31536000`
     * （一年）。脚本用固定 URL 加载的话，第一次之后 Gecko 再也不会重新拉取 ——
     * 于是磁盘上的 __tszoom.js 明明更新了，页面里跑的永远是那份老脚本。
     * 之前几版键盘适配和快捷键「怎么改都没反应」就是这个原因（缩放能一直正常，
     * 因为那是最早那版脚本本来就有的功能）。
     *
     * 带 ?v=N 就换了个 URL，缓存失效。
     */
    private const val SCRIPT_REV = 22

    private const val PREFS = "zoom_bridge"
    private const val KEY_FACTOR = "factor"

    /**
     * 当前可视区域比例（1 = 键盘收起）。不持久化 —— 每次启动都从「键盘收起」算起，
     * 免得某次异常退出把 0.6 这种值带到下次启动，一进编辑器界面就被推掉半屏。
     */
    @Volatile
    private var viewRatio = 1f

    /**
     * 「只让出常驻快捷键条」时的比例。
     *
     * 快捷键条已经改成常驻（Ctrl / Alt / Shift 一直在），页面即便键盘收着也得
     * 让出这条的高度，否则 VS Code 状态栏被它压住。键盘弹起时用 [viewRatio]，
     * 平时用这个值，两者都由 App 算好一起写进文件。
     */
    @Volatile
    private var idleRatio = 1f

    /** 与 VS Code 的 window.zoomLevel 一致：每级 1.2 倍 */
    const val STEP = 1.2f
    const val MIN_LEVEL = -3
    const val MAX_LEVEL = 8

    private val MIN_FACTOR = STEP.toDouble().pow(MIN_LEVEL).toFloat()
    private val MAX_FACTOR = STEP.toDouble().pow(MAX_LEVEL).toFloat()

    // ── 路径 ───────────────────────────────────────────────────────────────

    private fun outDir(ctx: Context) =
        File(ctx.filesDir, "code-server/lib/vscode/out")

    private fun workbenchHtml(ctx: Context) =
        File(outDir(ctx), "vs/code/browser/workbench/workbench.html")

    private fun scriptFile(ctx: Context) = File(outDir(ctx), SCRIPT_NAME)

    private fun valueFile(ctx: Context) = File(outDir(ctx), VALUE_NAME)

    /** code-server 是否已经解压好（没解压时谈不上注入） */
    fun isAvailable(ctx: Context): Boolean = workbenchHtml(ctx).isFile

    // ── 注入 ───────────────────────────────────────────────────────────────

    /**
     * 幂等地把桥脚本写进 code-server。
     *
     * @return true 表示这次刚刚完成注入 —— 已经打开的页面需要 reload 一次才会加载到脚本。
     */
    fun ensurePatched(ctx: Context): Boolean {
        if (!isAvailable(ctx)) return false
        var changed = false
        try {
            val js = scriptFile(ctx)
            // 内容不一致就重写：脚本升级（比如新增键盘跟随）能自动同步到已安装的机器，
            // 不必等用户重装语言包或手动删文件
            if (!js.isFile || js.readText() != BRIDGE_JS) {
                js.writeText(BRIDGE_JS)
                changed = true
            }

            val vf = valueFile(ctx)
            if (!vf.isFile || vf.length() == 0L) {
                vf.writeText(header(ctx, savedFactor(ctx), viewRatio, idleRatio))
            }

            val html = workbenchHtml(ctx)
            val text = html.readText()
            // WORKBENCH_WEB_BASE_URL 是模板自带的占位符（值为 /static），
            // code-server 渲染时会把所有 {{KEY}} 全局替换，所以这里能拿到正确前缀。
            val tag = "$MARK<script src=\"{{WORKBENCH_WEB_BASE_URL}}/out/$SCRIPT_NAME?v=$SCRIPT_REV\"></script>"
            if (!text.contains(tag)) {
                // 先剪掉旧版本注入（包括没有 ?v= 的老格式），再插新的
                val stripped = text.replace(
                    Regex(Regex.escape(MARK) + "<script[^>]*></script>"),
                    ""
                )
                val patched = when {
                    stripped.contains("</head>") -> stripped.replace("</head>", "$tag</head>")
                    stripped.contains("</html>") -> stripped.replace("</html>", "$tag</html>")
                    else -> stripped + tag
                }
                if (patched != text) {
                    html.writeText(patched)
                    changed = true
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "注入缩放桥失败", t)
            return false
        }
        if (changed) Log.i(TAG, "缩放桥已注入 ${workbenchHtml(ctx).absolutePath}")
        return changed
    }

    // ── 缩放值 ─────────────────────────────────────────────────────────────

    fun savedFactor(ctx: Context): Float =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getFloat(KEY_FACTOR, 1f)
            .coerceIn(MIN_FACTOR, MAX_FACTOR)

    fun percentOf(factor: Float): Int = (factor * 100f).roundToInt()

    /** 按 1.2 的一级步进；返回落定后的倍率 */
    fun step(ctx: Context, up: Boolean): Float {
        val next = savedFactor(ctx) * (if (up) STEP else 1f / STEP)
        return setFactor(ctx, next)
    }

    fun setFactor(ctx: Context, factor: Float): Float {
        val f = factor.coerceIn(MIN_FACTOR, MAX_FACTOR)
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putFloat(KEY_FACTOR, f).apply()
        // 页面轮询这个文件，写完即生效；解压目录丢了也不过是 no-op
        writeValue(ctx, f, viewRatio, idleRatio)
        return f
    }

    // ── 可视高度（软键盘） ─────────────────────────────────────────────────

    /**
     * 页面布局的两个输入：键盘弹出后的可用比例，以及「只让出常驻快捷键条」的比例。
     *
     * 两个都要传：快捷键条改成常驻之后，键盘收着时页面也得让出那一条，
     * 否则 VS Code 的状态栏会被条子压住。分开传才能让页面按焦点选择用哪个 ——
     * 焦点在终端就用键盘比例（躲键盘），在编辑区就用常驻条比例（只躲条子），
     * 正常写代码时界面不会被键盘推走。
     */
    fun setLayout(ctx: Context, ratio: Float, idle: Float) {
        val r = ratio.coerceIn(0.15f, 1f)
        val d = idle.coerceIn(0.15f, 1f)
        val same = kotlin.math.abs(r - viewRatio) < 0.002f &&
            kotlin.math.abs(d - idleRatio) < 0.002f
        viewRatio = r
        idleRatio = d
        if (same) return
        if (!isAvailable(ctx)) return
        writeValue(ctx, savedFactor(ctx), r, d)
    }

    /** 页面读不到文件时，用来判断「是不是根本没轮到 App 传值」 */
    fun currentVisibleRatio(): Float = viewRatio

    // ── 快捷键命令 ─────────────────────────────────────────────────────────

    /**
     * 待执行命令队列，每项形如 `序号 命令名`。
     *
     * 用队列而不是「最后一次命令」：连点方向键时 250ms 一轮的轮询会漏掉中间几次，
     * 队列 + 单调递增的序号让页面能一次把新命令全执行掉，还不重复执行。
     */
    private val pending = ArrayList<String>()
    private var cmdSeq = 0

    /** 把一条按键命令送给页面（页面侧合成 keydown / input 事件给终端） */
    fun sendCommand(ctx: Context, cmd: String) {
        synchronized(pending) {
            cmdSeq++
            pending.add("$cmdSeq $cmd")
            while (pending.size > 24) pending.removeAt(0)
        }
        if (!isAvailable(ctx)) return
        writeValue(ctx, savedFactor(ctx), viewRatio, idleRatio)
    }

    private fun writeValue(ctx: Context, factor: Float, ratio: Float, idle: Float) {
        val sb = StringBuilder()
        sb.append(header(ctx, factor, ratio, idle))
        synchronized(pending) { pending.forEach { sb.append('\n').append(it) } }
        runCatching { valueFile(ctx).writeText(sb.toString()) }
            .onFailure { Log.w(TAG, "写显示参数失败", it) }
    }

    /**
     * 值文件的首行。
     *
     * 现在是六段：`缩放;键盘比例;常驻条比例;背景开关;遮罩浓度;图片版本`。
     * 背景相关的三段由 [BackgroundManager] 提供 —— 页面拿到后直接重绘 CSS，
     * 不需要刷新页面，也不会掉终端会话。
     */
    private fun header(ctx: Context, factor: Float, ratio: Float, idle: Float): String = buildString {
        append(fmt(factor)).append(';').append(fmt(ratio)).append(';').append(fmt(idle))
        append(';').append(if (BackgroundManager.isEnabled(ctx)) "1" else "0")
        append(';').append(fmt(1f - BackgroundManager.opacity(ctx)))
        append(';').append(BackgroundManager.imageVersion(ctx))
        // 第 7 段：背景为什么没开，页面直接挂在 badge 上（n 无图 / o 关着 / s 未同步）
        append(';').append(BackgroundManager.stateCode(ctx))
    }

    /** 背景图设置变更后立刻推一次，页面 0.2 秒内生效 */
    fun pushBackground(ctx: Context) {
        if (!isAvailable(ctx)) return
        writeValue(ctx, savedFactor(ctx), viewRatio, idleRatio)
    }

    fun canZoomOut(ctx: Context): Boolean = savedFactor(ctx) > MIN_FACTOR + 0.001f

    fun canZoomIn(ctx: Context): Boolean = savedFactor(ctx) < MAX_FACTOR - 0.001f

    private fun fmt(f: Float): String = String.format(Locale.US, "%.4f", f)

    // ── 注入的 JS ──────────────────────────────────────────────────────────

    private val BRIDGE_JS = """
(function () {
  'use strict';
  if (window.__tsZoom) { return; }
  window.__tsZoom = true;

  var MIN = 0.45, MAX = 4.6;
  var curZoom = -1;
  var LS = '__tsZoomFactor';

  // ── 缩放 ─────────────────────────────────────────────────────────────
  function applyZoom(v) {
    if (!isFinite(v) || v < MIN || v > MAX) { return; }
    if (curZoom > 0 && Math.abs(v - curZoom) < 0.004) { return; }
    curZoom = v;
    try {
      document.documentElement.style.zoom = String(v);
      document.documentElement.style.setProperty('--ts-zoom-factor', String(v));
      localStorage.setItem(LS, String(v));
    } catch (e) { /* 隐私模式等场景忽略 */ }
  }

  // 二次进入时先用缓存立刻摆好，避免首帧闪跳
  try {
    var cached = localStorage.getItem(LS);
    if (cached) { applyZoom(parseFloat(cached)); }
  } catch (e) {}

  // ── 键盘弹起：整体上移 ───────────────────────────────────────────────
  // ratio 由 App 提供（页面自己读不到真实可视高度）。
  //   ratio = 键盘以上、快捷键条以上的可用高度 ÷ 整窗高度
  //
  // 不做「按光标位置」的精细计算：键盘一出现就整体让位，编译区、终端、面板
  // 一视同仁。上移量用闭环方式算 —— 量出页面底边现在在哪，让它落在
  // 「键盘顶边（有快捷键条时是条子上沿）」上，所以底边一定对齐，不留白不重叠。
  var ratio = 1;      // 键盘弹出后的可用比例（躲避键盘 + 常驻条）
  var idle = 1;       // 键盘收起时的可用比例（只躲常驻快捷键条）
  var lastShift = -1;
  var styleEl = null;

  function wbEl() { return document.querySelector('.monaco-workbench'); }

  function layoutStyle() {
    if (styleEl && styleEl.isConnected) { return styleEl; }
    styleEl = document.getElementById('__ts_layout');
    if (!styleEl) {
      styleEl = document.createElement('style');
      styleEl.id = '__ts_layout';
      (document.head || document.documentElement).appendChild(styleEl);
    }
    return styleEl;
  }

  // 第二来源：万一 App 侧没测到键盘（部分 ROM 的 frame 不反映 IME），
  // 而 visualViewport 又恰好会缩，就用它兜。双指缩放时 scale > 1，跳过以免误判。
  function vvRatio() {
    var vv = window.visualViewport;
    var ih = window.innerHeight || 0;
    if (!vv || ih < 140 || !vv.height) { return 1; }
    if (vv.scale > 1.05) { return 1; }
    return Math.max(0.15, Math.min(1, vv.height / ih));
  }

  // rect 空间 -> CSS px 的系数。zoom 生效时 getBoundingClientRect() 与 offsetHeight
  // 不是同一尺度。
  function pxScale(wb) {
    var r = wb.getBoundingClientRect();
    return (wb.offsetHeight > 0 && r.height > 0) ? (r.height / wb.offsetHeight) : 1;
  }

  function cssFor(s) {
    return s > 0.5
      ? '.monaco-workbench{transform:translateY(-' + s.toFixed(1) + 'px)!important;}'
      : '';
  }

  // 键盘到底有没有弹出来：两个来源取更小的那个（只要有一个说收起了才算收起）。
  function effectiveRatio() { return Math.min(ratio, vvRatio()); }

  // 焦点是不是在终端里。只有终端才需要让位 —— 正常写代码时把整个界面推上去，
  // 反而看不到上面正在编辑的那几行。
  function terminalFocused() {
    var ae = document.activeElement;
    return !!(ae && ae.closest && ae.closest('.xterm'));
  }

  // ── 背景图 ──────────────────────────────────────────────────────────
  // background 扩展在 Web 版跑不了（它要改 workbench 文件），但注入样式本来就是
  // 我们这条通道的强项：一张图铺在工作台底下，编辑器内容区透明，
  // 侧栏 / 面板 / 状态栏压一层浓度可调的遮罩，保证文字仍然看得清。
  var bgOn = 0, bgVeil = 0.4, bgVer = 0, bgEl = null;
  var bgImgState = 0, bgImgVer = -1;     // 0 未探测 / 1 能加载 / -1 加载失败
  var bgCode = '';                       // n 无图 / o 关着 / s 未同步

  function bgCss() {
    var url = base + '__tsbg.img?v=' + bgVer;
    var veil = 'rgba(18,18,18,' + bgVeil.toFixed(2) + ')';
    return '.monaco-workbench{background-image:url("' + url + '")!important;' +
      'background-size:cover!important;background-position:center center!important;' +
      'background-repeat:no-repeat!important;background-attachment:fixed!important;}' +
      // 编辑器这一条链路全都要透明：VS Code 1.9x 把底色画在 editor-group-container 上，
      // 只放开 monaco-editor 是看不到图的
      '.monaco-workbench .part.editor,' +
      '.monaco-workbench .part.editor>.content,' +
      '.monaco-workbench .editor-group-container,' +
      '.monaco-workbench .editor-container,' +
      '.monaco-workbench .monaco-editor,' +
      '.monaco-workbench .monaco-editor-background,' +
      '.monaco-workbench .monaco-editor .margin{background-color:transparent!important;}' +
      '.monaco-workbench .part.sidebar,' +
      '.monaco-workbench .part.activitybar,' +
      '.monaco-workbench .part.panel,' +
      '.monaco-workbench .part.statusbar,' +
      '.monaco-workbench .titlebar{background-color:' + veil + '!important;}';
  }

  // 图片到底能不能加载，光看 CSS 是看不出来的（404 时样式生效但画面没变化），
  // 用一张 Image 探一次，结果挂到 badge 上，排查时一眼能分清是图没送到还是样式没覆盖
  function probeBg(url) {
    if (bgImgVer === bgVer && bgImgState !== 0) { return; }
    bgImgVer = bgVer;
    bgImgState = 0;
    var im = new Image();
    im.onload = function () { bgImgState = 1; };
    im.onerror = function () { bgImgState = -1; };
    im.src = url;
  }

  function applyBg() {
    if (!bgOn) {
      if (bgEl && bgEl.textContent) { bgEl.textContent = ''; }
      applyBgInline();
      return;
    }
    probeBg(base + '__tsbg.img?v=' + bgVer);
    if (!bgEl || !bgEl.isConnected) {
      bgEl = document.getElementById('__ts_bg');
      if (!bgEl) {
        bgEl = document.createElement('style');
        bgEl.id = '__ts_bg';
        (document.head || document.documentElement).appendChild(bgEl);
      }
    }
    var css = bgCss();
    if (bgEl.textContent !== css) { bgEl.textContent = css; }
    applyBgInline();
  }

  // ── 内联注入（真正管用的那一路）────────────────────────────────────
  // 只写 <style> 是不够的：工作台的层级和类名会随版本变，选择器一旦没命中选择器，
  // 样式就是"写了但没生效"。这里不猜类名 —— 从 .monaco-editor 往上一直走到 body，
  // 沿途每个祖先都强制 background-color: transparent，编辑器内部那两层也单独处理，
  // 图一定透得出来。
  var bgInlined = false, bgKey = '', bgComputed = false;

  // GeckoView 对「只改了 background-image」这种情况有时候不重绘整屏 —— 尤其是
  // 一层铺在 html/body 上、上面还压着透明工作台的时候。用一个独立的 fixed 图层
  // 承载图片更稳：插入 DOM 节点本身就会触发一次重绘，而且它和 VS Code 的层叠无关。
  function bgLayer() {
    var el = document.getElementById('__ts_bg_layer');
    if (el) { return el; }
    el = document.createElement('div');
    el.id = '__ts_bg_layer';
    el.style.cssText = 'position:fixed;left:0;top:0;right:0;bottom:0;z-index:-1;' +
      'pointer-events:none;background-size:cover;background-position:center center;' +
      'background-repeat:no-repeat;';
    (document.body || document.documentElement).appendChild(el);
    return el;
  }

  function applyBgInline() {
    var wb = document.querySelector('.monaco-workbench');
    if (!wb) { return; }
    var html = document.documentElement;
    var body = document.body;
    var targets = [html, body, wb];

    if (!bgOn) {
      if (!bgInlined) { return; }
      targets.forEach(function (el) {
        if (!el) { return; }
        ['background-image', 'background-size', 'background-position', 'background-repeat']
          .forEach(function (p) { el.style.removeProperty(p); });
        if (el === wb) { el.style.removeProperty('background-color'); }
      });
      var offLayer = document.getElementById('__ts_bg_layer');
      if (offLayer) { offLayer.style.removeProperty('background-image'); }
      var ed0 = document.querySelector('.monaco-workbench .monaco-editor');
      var n0 = ed0;
      while (n0 && n0 !== document.body) {
        n0.style.removeProperty('background-color');
        n0 = n0.parentElement;
      }
      bgInlined = false;
      bgKey = '';
      bgComputed = false;
      return;
    }

    var key = bgVer + '|' + bgVeil.toFixed(2);
    if (bgInlined && key === bgKey && wb.style.backgroundImage.indexOf('__tsbg') >= 0) {
      // 只做字符串比较就返回。
      // 这里千万别调 getComputedStyle：applyBg 跟着 220ms 的轮询跑，
      // 每次强制同步布局，GeckoView 上会直接把界面拖到打字都没反应。
      return;
    }
    bgKey = key;

    var url = 'url("' + base + '__tsbg.img?v=' + bgVer + '")';
    var veil = 'rgba(18,18,18,' + bgVeil.toFixed(2) + ')';

    // 三处一起铺：html / body / 工作台。任何一层被别的层挡住，另外两层还能透出来；
    // 工作台自己设成透明，否则它那块不透明底色会把下面两层的图全挡掉
    targets.forEach(function (el) {
      if (!el) { return; }
      el.style.setProperty('background-image', url, 'important');
      el.style.setProperty('background-size', 'cover', 'important');
      el.style.setProperty('background-position', 'center center', 'important');
      el.style.setProperty('background-repeat', 'no-repeat', 'important');
    });
    wb.style.setProperty('background-color', 'transparent', 'important');

    // 独立图层再铺一份：和 html/body 的背景互为保险，并且新插入节点一定会触发重绘
    var layer = bgLayer();
    layer.style.setProperty('background-image', url, 'important');
    // 摸一次 offsetHeight 逼 Gecko 立刻重排重绘，只在设置时做，不进轮询
    try { void wb.offsetHeight; } catch (e) {}

    // 编辑器到 body 的整条链路透明 —— 哪一层画了底色都挡不住图
    var ed = wb.querySelector('.monaco-editor');
    var n = ed;
    while (n && n !== document.body) {
      n.style.setProperty('background-color', 'transparent', 'important');
      n = n.parentElement;
    }
    // 没开文件时（欢迎页）没有 .monaco-editor，编辑器分区自己也得透明
    var part = wb.querySelector('.part.editor');
    if (part) {
      part.style.setProperty('background-color', 'transparent', 'important');
      var content = part.querySelector(':scope > .content');
      if (content) { content.style.setProperty('background-color', 'transparent', 'important'); }
    }
    if (ed) {
      var layer = ed.querySelector('.monaco-editor-background');
      if (layer) { layer.style.setProperty('background-color', 'transparent', 'important'); }
      var margin = ed.querySelector('.margin');
      if (margin) { margin.style.setProperty('background-color', 'transparent', 'important'); }
    }

    // 侧栏 / 面板 / 状态栏压遮罩，保证文字可读；浓度跟着滑杆走
    ['.part.sidebar', '.part.activitybar', '.part.panel', '.part.statusbar', '.titlebar']
      .forEach(function (sel) {
        var el = wb.querySelector(sel);
        if (el) { el.style.setProperty('background-color', veil, 'important'); }
      });

    bgComputed = false;
    var cs = getComputedStyle(wb);
    bgComputed = !!(cs && cs.backgroundImage && cs.backgroundImage !== 'none');

    bgInlined = true;
  }

  function applyLayout() {
    var wb = wbEl();
    if (!wb) { return; }
    var ih = window.innerHeight || document.documentElement.clientHeight || 0;
    if (ih < 140) { return; }

    // 不在终端里就只让出常驻快捷键条，别被键盘推走 —— 正常写代码时把界面
    // 整块推上去反而看不到正在编辑的几行。
    var eff = terminalFocused() ? effectiveRatio() : Math.min(1, idle);
    var shift = 0;

    if (eff < 0.995) {
      // 闭环：先量出页面底边现在在哪，还原成「没位移时」的位置，再让它正好落到
      // 键盘（或快捷键条）上沿。不依赖「innerHeight 一定等于窗口高度」这种假设 ——
      // 差几个像素也能自己修回来，状态栏不会被条子压住。
      var scale = pxScale(wb) || 1;
      var bottomNow = wb.getBoundingClientRect().bottom / scale;   // 含当前位移
      var applied = layoutStyle().textContent.indexOf('translateY') >= 0 ? lastShift : 0;
      var baseBottom = bottomNow + Math.max(0, applied);           // 还原成无位移
      shift = baseBottom - ih * eff;
      if (shift < 1) { shift = 0; }
    }

    var css = cssFor(shift);
    // 值没变就不写；但 VS Code 重建 DOM 时样式表可能被清掉，内容对不上要补写
    if (Math.abs(shift - lastShift) < 1 && layoutStyle().textContent === css) { return; }
    lastShift = shift;
    layoutStyle().textContent = css;
  }

  // 调试角标：键盘弹出时截一张图就能看出卡在哪一层
  //   r  = App 给的可视比例（一直是 1.00 → App 侧没测到键盘）
  //   v  = visualViewport 的第二来源
  //   f  = 焦点是否在终端（0 时不上移）
  //   dy = 界面往上移了多少
  function badge() {
    var b = document.getElementById('__tsvh');
    if (!b) {
      b = document.createElement('div');
      b.id = '__tsvh';
      b.style.cssText = 'position:fixed;left:4px;top:2px;z-index:2147483647;' +
        'font:10px/1.3 monospace;color:#7fb3d5;background:rgba(0,0,0,.5);' +
        'padding:2px 5px;border-radius:4px;pointer-events:none;opacity:.8';
      (document.body || document.documentElement).appendChild(b);
    }
    b.textContent = 'r=' + ratio.toFixed(2) + ' i=' + idle.toFixed(2) +
      ' v=' + vvRatio().toFixed(2) +
      ' f=' + (terminalFocused() ? 1 : 0) +
      ' m=' + modMask() + ' bg=' + bgOn + bgCode + (bgInlined ? 'i' : '') + (bgComputed ? '' : 'N') + (bgImgState === -1 ? 'E' : '') +
      ' dy=' + Math.round(lastShift) + ' ih=' + window.innerHeight;
  }

  // ── 快捷键：App 把命令名写进同一个文件，这里合成事件送到终端 ──────
  // 安卓软键盘没有 Esc / Tab / Ctrl / 方向键，终端里这些是刚需。
  // GeckoView 那条「送按键进内核」的路走不通，但页面里自己造事件是可靠的：
  // 控制键走 keydown（xterm 的 _keyDown 不看 isTrusted），
  // 可见字符走 input 事件（xterm 读 textarea.value）。
  function termTextarea() {
    var f = document.querySelector('.xterm.focus .xterm-helper-textarea');
    return f || document.querySelector('.xterm-helper-textarea');
  }

  // 终端面板被关掉时 DOM 还留着，所以按「真正在屏幕上」来判断
  function visibleTermTextarea() {
    var boxes = document.querySelectorAll('.xterm');
    for (var i = 0; i < boxes.length; i++) {
      var r = boxes[i].getBoundingClientRect();
      if (r.width > 40 && r.height > 20) {
        var ta = boxes[i].querySelector('.xterm-helper-textarea');
        if (ta) { return ta; }
      }
    }
    return null;
  }

  // 编辑器的隐藏 textarea：Monaco 靠它接键盘输入，聚焦它就等于把光标放进编辑器。
  // 命令面板 / 搜索框那种真正的 input 要优先原样返回，别把按键抢回编辑器。
  function editorTextarea() {
    var ae = document.activeElement;
    if (ae) {
      var tag = (ae.tagName || '').toUpperCase();
      if (tag === 'INPUT' || tag === 'TEXTAREA') { return ae; }
      if (ae.closest && ae.closest('.monaco-editor')) { return ae; }
    }
    return document.querySelector('.monaco-editor textarea.inputarea') ||
           document.querySelector('.monaco-workbench .editor-instance textarea') ||
           document.querySelector('.monaco-editor textarea');
  }

  // 现在焦点在哪一类控件上：终端 / 编辑器（含命令面板的输入框）/ 都没有
  function focusKind() {
    var ae = document.activeElement;
    if (!ae) { return 'none'; }
    if (ae.closest) {
      if (ae.closest('.xterm')) { return 'terminal'; }
      if (ae.closest('.monaco-editor') || ae.closest('.quick-input-widget')) { return 'editor'; }
    }
    var tag = (ae.tagName || '').toUpperCase();
    if (tag === 'INPUT' || tag === 'TEXTAREA') { return 'editor'; }
    return 'none';
  }

  function codeOf(k) {
    var u = k.toUpperCase();
    if (u >= 'A' && u <= 'Z') { return 'Key' + u; }
    if (k >= '0' && k <= '9') { return 'Digit' + k; }
    if (k === ' ') { return 'Space'; }
    return '';
  }

  // `new KeyboardEvent(type, {keyCode: 88})` 的 keyCode 永远是 0 —— keyCode / which
  // 是 legacy 只读属性，不在 KeyboardEventInit 里，构造时被规范明确忽略。
  // 而 VS Code 的快捷键匹配恰恰看 keyCode（Monaco 的 _computeKeybinding 只取它），
  // 所以 keyCode 补不上，合成出来的按键对 VS Code 就是「空键」，一个都匹配不上。
  //
  // Gecko 把 keyCode 定义在实例上且不可配置，`Object.defineProperty` 会直接抛错
  // （上一版就是这么把快捷键彻底弄哑的）。Gecko 另留了 createEvent + initKeyEvent
  // 这个后门，能真正把 keyCode 写进去，`key` 由 keyCode 推导（88 → X，80+shift → P）。
  function makeKey(type, opt) {
    try {
      if (document.createEvent) {
        var ev = document.createEvent('KeyboardEvent');
        if (ev && typeof ev.initKeyEvent === 'function') {
          ev.initKeyEvent(type, true, true, window,
            !!opt.ctrlKey, !!opt.altKey, !!opt.shiftKey, !!opt.metaKey, opt.keyCode, 0);
          return ev;
        }
      }
    } catch (e) {}

    var ev2;
    try { ev2 = new KeyboardEvent(type, opt); } catch (e) { return null; }
    try {
      Object.defineProperty(ev2, 'keyCode', { get: function () { return opt.keyCode; } });
      Object.defineProperty(ev2, 'which', { get: function () { return opt.keyCode; } });
      Object.defineProperty(ev2, 'charCode', { get: function () { return 0; } });
    } catch (e) {}
    return ev2;
  }

  // 这次按键该送给谁：终端、编辑器，或者都没有。
  // 触摸点 Monaco 的 canvas 时 DOM 焦点不一定落到它的 textarea 上（用户明明在
  // 编辑区按的键，activeElement 却是 body），这时主动补一次聚焦，按编辑器处理 ——
  // 否则「点编辑区弹出的键盘」下，快捷键条和修饰键全都判成「没有焦点」。
  function resolveTarget() {
    var kind = focusKind();
    var el = null;
    if (kind === 'terminal') { el = termTextarea() || visibleTermTextarea(); }
    if (!el && kind === 'editor') { el = editorTextarea(); }
    if (el) { return { kind: kind, el: el }; }

    el = editorTextarea();
    if (el) {
      try { el.focus(); } catch (e) {}
      return { kind: 'editor', el: el };
    }
    el = visibleTermTextarea();
    if (el) { return { kind: 'terminal', el: el }; }
    return null;
  }

  var KEYS = {
    esc:   ['Escape', 'Escape', 27, false],
    tab:   ['Tab', 'Tab', 9, false],
    up:    ['ArrowUp', 'ArrowUp', 38, false],
    down:  ['ArrowDown', 'ArrowDown', 40, false],
    left:  ['ArrowLeft', 'ArrowLeft', 37, false],
    right: ['ArrowRight', 'ArrowRight', 39, false],
    ctrlc: ['c', 'KeyC', 67, true],
    ctrld: ['d', 'KeyD', 68, true],
    ctrll: ['l', 'KeyL', 76, true],
    ctrlz: ['z', 'KeyZ', 90, true]
  };
  var TEXT = { pipe: '|', tilde: '~', slash: '/', dash: '-', underscore: '_' };

  // 兜底用的原始字节：xterm 的 input 事件会把 textarea.value 原样送进 pty，
  // 这条路完全不依赖按键映射，合成 KeyboardEvent 没被接住时用它。
  var RAW = {
    esc: '\u001b', tab: '\t',
    ctrlc: '\u0003', ctrld: '\u0004', ctrll: '\u000c', ctrlz: '\u001a',
    up: '\u001b[A', down: '\u001b[B', right: '\u001b[C', left: '\u001b[D'
  };

  function inject(t, s) {
    if (!t) { return; }
    try {
      t.value = s;
      t.dispatchEvent(new InputEvent('input', {
        data: s, inputType: 'insertText', bubbles: true
      }));
      t.value = '';
    } catch (e) {}
  }

  // ── 常驻修饰键：Ctrl / Alt / Shift ──────────────────────────────────
  // 手机上没有物理 Ctrl，而终端里 Ctrl+C/D/Z、Alt+B/F、Shift+Tab 都是刚需。
  // App 侧点一下 = 锁存（sticky），页面把它套到**下一次输入**上再自动松开：
  //   Ctrl+x → x 的 ASCII 减 64（Ctrl+C = 0x03）
  //   Alt+x  → ESC 前缀（readline 的 meta 键）
  //   Shift  → 只影响 Tab（反向补全 ^[[Z）和字符大小写
  // 消费完通过改 document.title 回传一次，App 的 NavigationDelegate 收得到，
  // 借它把按钮高亮熄掉 —— GeckoView 没有 evaluateJS，这是唯一可用的反向通道。
  var mods = { ctrl: false, alt: false, shift: false };
  var modTimer = 0;

  function modMask() {
    return (mods.ctrl ? 1 : 0) | (mods.alt ? 2 : 0) | (mods.shift ? 4 : 0);
  }

  function notifyApp() {
    try {
      var keep = document.title;
      document.title = '__tsmod:' + modMask();
      setTimeout(function () {
        if (document.title.indexOf('__tsmod:') === 0) { document.title = keep; }
      }, 150);
    } catch (e) {}
  }

  function clearMods() {
    if (!mods.ctrl && !mods.alt && !mods.shift) { return; }
    mods.ctrl = mods.alt = mods.shift = false;
    clearTimeout(modTimer);
    notifyApp();
  }

  function setMod(name, on) {
    if (!(name in mods)) { return; }
    mods[name] = !!on;
    clearTimeout(modTimer);
    if (mods.ctrl || mods.alt || mods.shift) {
      // 页面侧兜底：App 那边也有 8 秒，这里再兜一层，免得某次通知丢了按钮一直亮
      modTimer = setTimeout(clearMods, 8000);
    }
    notifyApp();
  }

  function anyMod() { return mods.ctrl || mods.alt || mods.shift; }

  function translate(ch) {
    var seq = ch;
    if (mods.ctrl) {
      var code = ch.toUpperCase().charCodeAt(0);
      if (ch === ' ') { seq = '\u0000'; }                       // Ctrl+Space
      else if (code >= 64 && code <= 95) { seq = String.fromCharCode(code - 64); }
      else { return null; }                                     // 非 ASCII 不拦，别吃掉输入法
    }
    if (mods.shift && seq.length === 1) { seq = seq.toUpperCase(); }
    if (mods.alt) { seq = '\u001b' + seq; }
    return seq;
  }

  // 先手：软键盘在 Gecko 上通常也会派发 keydown，key 值基本准。
  // 分两路走，因为终端和编辑器的期望完全不同：
  //   · 终端 —— 把「修饰键 + 字符」翻成控制字节直接灌进去（Ctrl+C = 0x03）
  //   · 编辑器 —— 合成一次带 ctrlKey/shiftKey 的 keydown，交给 VS Code 自己的
  //     快捷键系统处理（Ctrl+Shift+P 打开命令面板就是这条路）
  window.addEventListener('keydown', function (ev) {
    if (!anyMod()) { return; }
    var r = resolveTarget();
    if (!r) { clearMods(); return; }
    var kind = r.kind;
    var key = ev.key || '';

    if (kind === 'terminal') {
      var seq = null;
      if (key.length === 1) {
        seq = translate(key);
      } else if (key === 'Tab' && mods.shift) {
        seq = '\u001b[Z';
      } else if (key === 'Enter' && mods.alt) {
        seq = '\u001b\r';
      }
      if (seq === null) { return; }
      var t = termTextarea();
      if (!t) { clearMods(); return; }
      ev.preventDefault();
      ev.stopPropagation();
      clearMods();          // 必须在 inject 之前清，否则合成出来的 input 会被自己接住
      inject(t, seq);
      return;
    }

    if (kind === 'editor') {
      if (key.length !== 1 && key !== 'Tab' && key !== 'Enter' && key !== 'Backspace') { return; }
      var k = key.length === 1 ? (mods.shift ? key.toUpperCase() : key) : key;
      var kc = key.length === 1
        ? k.toUpperCase().charCodeAt(0)
        : (key === 'Tab' ? 9 : key === 'Enter' ? 13 : 8);
      var opt = {
        key: k, code: key.length === 1 ? codeOf(k) : key, keyCode: kc, which: kc,
        ctrlKey: mods.ctrl, altKey: mods.alt, shiftKey: mods.shift,
        bubbles: true, cancelable: true
      };
      ev.preventDefault();
      ev.stopPropagation();
      clearMods();
      var target = r.el || document.activeElement || document.body;
      var down = makeKey('keydown', opt);
      var up = makeKey('keyup', opt);
      try {
        if (down) { target.dispatchEvent(down); }
        if (up) { target.dispatchEvent(up); }
      } catch (e) {}
      return;
    }

    clearMods();
  }, true);

  // 兜底：走 IME / 组合输入时只有 input 事件，没有可用的 keydown。
  // 编辑器里这条路会先把字符落进文档再触发快捷键，所以只在带 Ctrl / Alt 时走 ——
  // 单独 Shift 在编辑器里意义不大，别为了它破坏正常输入。
  window.addEventListener('input', function (ev) {
    if (!anyMod()) { return; }
    var r2 = resolveTarget();
    if (!r2) { clearMods(); return; }
    var kind = r2.kind;
    var d = ev.data;
    if (!d) { return; }
    var ch = d.charAt(d.length - 1);
    var t = ev.target || r2.el;

    if (kind === 'terminal') {
      var seq = translate(ch);
      if (seq === null) { return; }
      ev.preventDefault();
      ev.stopPropagation();
      clearMods();
      try { if (t) { t.value = ''; } } catch (e) {}
      inject(t || termTextarea(), seq);
      return;
    }

    if (!mods.ctrl && !mods.alt) { return; }
    var k2 = mods.shift ? ch.toUpperCase() : ch;
    var kc2 = k2.toUpperCase().charCodeAt(0);
    var opt2 = {
      key: k2, code: codeOf(k2), keyCode: kc2, which: kc2,
      ctrlKey: mods.ctrl, altKey: mods.alt, shiftKey: mods.shift,
      bubbles: true, cancelable: true
    };
    ev.preventDefault();
    ev.stopPropagation();
    clearMods();
    try { if (t) { t.value = ''; } } catch (e) {}
    var target2 = t || document.activeElement || document.body;
    var down2 = makeKey('keydown', opt2);
    var up2 = makeKey('keyup', opt2);
    try {
      if (down2) { target2.dispatchEvent(down2); }
      if (up2) { target2.dispatchEvent(up2); }
    } catch (e) {}
  }, true);

  function runCmd(name) {
    var parts = name.split(' ');
    if (parts[0] === 'setmod') {         // 修饰键不要求终端已聚焦
      setMod(parts[1], parts[2] === '1');
      return;
    }
    // 点快捷键条空白处 = 把软键盘叫出来。
    // **不是**「必须打开终端」：终端在屏幕上就进终端，否则进当前编辑器 ——
    // 用户要的是键盘本身，编辑器里也要能敲字母（比如 Ctrl+Shift+P 打开命令面板）。
    // 回 1 表示已经聚焦到某个可编辑控件，App 收到后再补一次 showSoftInput：
    // 轮询触发的 focus() 不在用户手势上下文里，Gecko 有时不会主动弹输入法。
    if (parts[0] === 'focus') {
      var ft = visibleTermTextarea() || editorTextarea();
      var ok = false;
      if (ft) {
        try { ft.focus(); } catch (e) {}
        var ae2 = document.activeElement;
        ok = ae2 === ft || !!(ae2 && ae2.closest && ae2.closest('.monaco-editor'));
      }
      try {
        var keepT = document.title;
        document.title = '__tsfocus:' + (ok ? 1 : 0);
        setTimeout(function () {
          if (document.title.indexOf('__tsfocus:') === 0) { document.title = keepT; }
        }, 150);
      } catch (e) {}
      return;
    }

    var target = resolveTarget();
    if (!target) { return; }
    var t = target.el;
    var kind = target.kind;
    try { t.focus(); } catch (e) {}

    var ch = TEXT[name];
    if (ch !== undefined) { inject(t, ch); return; }

    // 终端只吃原始字节。
    // 2.5.4 试过让终端也走合成键盘事件，结果整条快捷键条全哑：keyCode 补上之后
    // xterm 确实 preventDefault 了，但它对非可信事件的处理并不一致 —— 有时候
    // 认了键却不发数据，而我们已经因为「它认了」跳过了字节兜底。
    // 转义序列这条路在 vim / top / ssh 里都验证过，别再绕。
    // 编辑器里不能发这些序列（ESC 会被当成字符插进文档），所以只在终端用。
    if (kind === 'terminal' && RAW[name] !== undefined) { inject(t, RAW[name]); return; }

    var k = KEYS[name];
    if (!k) { return; }
    var opt = {
      key: k[0], code: k[1], keyCode: k[2], which: k[2],
      ctrlKey: k[3], bubbles: true, cancelable: true
    };
    var down = makeKey('keydown', opt);
    var up = makeKey('keyup', opt);
    try { if (down) { t.dispatchEvent(down); } } catch (e) {}
    try { if (up) { t.dispatchEvent(up); } } catch (e) {}
  }

  // ── 终端：双击才输入 ─────────────────────────────────────────────────
  // 单击只是看输出，不该把键盘弹出来（一弹画面就变）。判据用 App 给的可视比例：
  // ratio ≈ 1 就是键盘收起。键盘已经开着时单击照常，不然改不了光标位置。
  var lastTap = 0;
  document.addEventListener('pointerdown', function (ev) {
    var t = ev.target;
    if (!t || !t.closest || !t.closest('.xterm')) { return; }
    var now = Date.now();
    if (now - lastTap < 380) {
      lastTap = 0;
      var ta = termTextarea();          // 双击 → 明确拿到焦点，键盘弹起
      if (ta) { try { ta.focus(); } catch (e) {} }
      return;
    }
    lastTap = now;
    if (effectiveRatio() < 0.995) { return; }   // 键盘已经开着，正常交互
    setTimeout(function () {
      var ae = document.activeElement;
      if (ae && ae.closest && ae.closest('.xterm')) { try { ae.blur(); } catch (e) {} }
    }, 0);
  }, true);

  // ── 取值轮询 ─────────────────────────────────────────────────────────
  var el = document.currentScript;
  var base = (el && el.src) ? el.src.replace(/[^\/]*${'$'}/, '') : '/static/out/';
  var url = base + '__tszoom.txt';
  var miss = 0;
  var lastSeq = 0;

  function poll() {
    var x = new XMLHttpRequest();
    x.open('GET', url + '?t=' + Date.now(), true);
    x.timeout = 2000;
    x.onload = function () {
      miss = 0;
      if (x.status === 200) {
        var lines = String(x.responseText || '').split('\n');
        var head = lines[0].trim().split(';');
        var z = parseFloat(head[0]);
        if (isFinite(z)) { applyZoom(z); }
        var r = parseFloat(head[1]);
        if (isFinite(r)) { ratio = Math.max(0.15, Math.min(1, r)); }
        var i2 = parseFloat(head[2]);
        if (isFinite(i2)) { idle = Math.max(0.15, Math.min(1, i2)); }
        var b1 = parseFloat(head[3]);
        if (isFinite(b1)) { bgOn = b1 > 0.5 ? 1 : 0; }
        var b2 = parseFloat(head[4]);
        if (isFinite(b2)) { bgVeil = Math.max(0, Math.min(0.95, b2)); }
        var b3 = parseInt(head[5], 10);
        if (isFinite(b3)) { bgVer = b3; }
        bgCode = (typeof head[6] === 'string') ? head[6].trim() : '';

        for (var i = 1; i < lines.length; i++) {
          var line = lines[i].trim();
          if (!line) { continue; }
          var sp = line.indexOf(' ');
          if (sp < 0) { continue; }
          var seq = parseInt(line.slice(0, sp), 10);
          if (!isFinite(seq) || seq <= lastSeq) { continue; }
          lastSeq = seq;
          runCmd(line.slice(sp + 1).trim());
        }

        applyLayout();
        applyBg();
        badge();
      }
      setTimeout(poll, 220);            // 按键手感优先，本地请求代价可忽略
    };
    x.onerror = x.ontimeout = function () {
      miss = Math.min(miss + 1, 8);
      setTimeout(poll, 300 * miss);
    };
    try { x.send(); } catch (e) { setTimeout(poll, 2000); }
  }

  // 轮询之外再兜一层：打字时光标一直在动，350ms 复查一次（值没变就不写）
  setInterval(function () { applyLayout(); applyBg(); badge(); }, 350);
  window.addEventListener('resize', function () { setTimeout(applyLayout, 60); });

  function start() { setTimeout(poll, 300); }
  if (document.readyState === 'complete' || document.readyState === 'interactive') {
    start();
  } else {
    document.addEventListener('DOMContentLoaded', start, { once: true });
  }
})();
""".trimIndent()
}
