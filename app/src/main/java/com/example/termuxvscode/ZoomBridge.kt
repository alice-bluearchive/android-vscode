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
    private const val SCRIPT_REV = 9

    private const val PREFS = "zoom_bridge"
    private const val KEY_FACTOR = "factor"

    /**
     * 当前可视区域比例（1 = 键盘收起）。不持久化 —— 每次启动都从「键盘收起」算起，
     * 免得某次异常退出把 0.6 这种值带到下次启动，一进编辑器界面就被推掉半屏。
     */
    @Volatile
    private var viewRatio = 1f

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
                vf.writeText(fmt(savedFactor(ctx)) + ";" + fmt(viewRatio))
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
        writeValue(ctx, f, viewRatio)
        return f
    }

    // ── 可视高度（软键盘） ─────────────────────────────────────────────────

    /**
     * 当前可视区域占整窗的比例，1 = 键盘收起。
     *
     * 这是整套键盘适配的**输入**：页面自己拿不到真实可视高度（GeckoView 在桌面
     * viewport 模式下 `innerHeight` / `visualViewport.height` 都不随软键盘变化，
     * 前几版就是卡在这一步），只有 App 侧能从 window 的可见 frame 算出
     * 「键盘吃掉了多少」，再喂给页面。
     *
     * 只写文件，页面 0.5 秒内自己重排，不刷新、不掉终端会话。
     */
    fun setVisibleRatio(ctx: Context, ratio: Float) {
        val r = ratio.coerceIn(0.15f, 1f)
        if (kotlin.math.abs(r - viewRatio) < 0.002f) return
        viewRatio = r
        if (!isAvailable(ctx)) return
        writeValue(ctx, savedFactor(ctx), r)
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
        writeValue(ctx, savedFactor(ctx), viewRatio)
    }

    private fun writeValue(ctx: Context, factor: Float, ratio: Float) {
        val sb = StringBuilder()
        sb.append(fmt(factor)).append(';').append(fmt(ratio))
        synchronized(pending) { pending.forEach { sb.append('\n').append(it) } }
        runCatching { valueFile(ctx).writeText(sb.toString()) }
            .onFailure { Log.w(TAG, "写显示参数失败", it) }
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
  var ratio = 1;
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

  function applyLayout() {
    var wb = wbEl();
    if (!wb) { return; }
    var ih = window.innerHeight || document.documentElement.clientHeight || 0;
    if (ih < 140) { return; }

    // 不在终端里就当作「没有键盘」：位移归零，页面回到原位
    var eff = terminalFocused() ? effectiveRatio() : 1;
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
    b.textContent = 'r=' + ratio.toFixed(2) + ' v=' + vvRatio().toFixed(2) +
      ' f=' + (terminalFocused() ? 1 : 0) +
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
    try {
      t.value = s;
      t.dispatchEvent(new InputEvent('input', {
        data: s, inputType: 'insertText', bubbles: true
      }));
      t.value = '';
    } catch (e) {}
  }

  function runCmd(name) {
    var t = termTextarea();
    if (!t) { return; }
    try { t.focus(); } catch (e) {}

    var ch = TEXT[name];
    if (ch !== undefined) { inject(t, ch); return; }

    var k = KEYS[name];
    var handled = false;
    if (k) {
      var opt = {
        key: k[0], code: k[1], keyCode: k[2], which: k[2],
        ctrlKey: k[3], bubbles: true, cancelable: true
      };
      // dispatchEvent 返回 false = xterm 调了 preventDefault，说明它认这个按键
      try { handled = !t.dispatchEvent(new KeyboardEvent('keydown', opt)); } catch (e) {}
      try { t.dispatchEvent(new KeyboardEvent('keyup', opt)); } catch (e) {}
    }
    if (!handled && RAW[name] !== undefined) { inject(t, RAW[name]); }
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
  setInterval(function () { applyLayout(); badge(); }, 350);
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
