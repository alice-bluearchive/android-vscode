package com.example.termuxvscode

import android.content.Context
import android.util.Log
import java.io.File
import java.util.Locale
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 编辑器缩放桥。
 *
 * ## 为什么不能用「送 Ctrl+= 进内核」
 * GeckoView 153 既没有 evaluateJS，也没有 setPageZoom。而 code-server 跑的是 VS Code 的
 * **Web** 版：`workbench.action.zoomIn / zoomOut` 在 web 环境里只更新内部状态，
 * 真正把 `zoomLevel` 落到界面上的 `webFrame.setZoomLevel` 只有 Electron 才有。
 * 所以哪怕按键真的送进去了，编辑器也不会变 —— 这条路的上限就是无效。
 *
 * ## 现在的做法
 * 在 code-server 的 `workbench.html` 里注入一个同源外部脚本：
 *   - CSP 是 `script-src 'self' ... 'nonce-xxx'`，同源脚本被 `'self'` 放行，无需 nonce；
 *   - 脚本轮询 `/static/out/__tszoom.txt`（`/static` 就是 `lib/vscode`），把值写到
 *     `document.documentElement.style.zoom`；
 *   - CSS `zoom` 正是 VS Code 桌面版缩放用的机制，字体、行高、控件一起按比例重排，
 *     不是位图拉伸，所以放大了也不糊。
 *
 * App 侧只需要改一个几字节的文本文件，页面 0.6 秒内自动跟随：不 reload、不掉终端会话、
 * 不打断正在跑的编译。
 */
object ZoomBridge {

    private const val TAG = "ZoomBridge"

    /** 注入锚点，用来判断是否已注入 */
    private const val MARK = "<!--ts-zoom-bridge-->"

    private const val SCRIPT_NAME = "__tszoom.js"
    private const val VALUE_NAME = "__tszoom.txt"

    private const val PREFS = "zoom_bridge"
    private const val KEY_FACTOR = "factor"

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
                vf.writeText(fmt(savedFactor(ctx)))
            }

            val html = workbenchHtml(ctx)
            val text = html.readText()
            if (!text.contains(MARK)) {
                // WORKBENCH_WEB_BASE_URL 是模板自带的占位符（值为 /static），
                // code-server 渲染时会把所有 {{KEY}} 全局替换，所以这里能拿到正确前缀。
                val tag = "$MARK<script src=\"{{WORKBENCH_WEB_BASE_URL}}/out/$SCRIPT_NAME\"></script>"
                val patched = when {
                    text.contains("</head>") -> text.replace("</head>", "$tag</head>")
                    text.contains("</html>") -> text.replace("</html>", "$tag</html>")
                    else -> text + tag
                }
                html.writeText(patched)
                changed = true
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
        runCatching { valueFile(ctx).writeText(fmt(f)) }
            .onFailure { Log.w(TAG, "写 zoom 值失败", it) }
        return f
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
  var cur = -1;
  var LS = '__tsZoomFactor';

  function apply(v) {
    if (!isFinite(v) || v < MIN || v > MAX) { return; }
    if (cur > 0 && Math.abs(v - cur) < 0.004) { return; }
    cur = v;
    var root = document.documentElement;
    try {
      root.style.zoom = String(v);
      root.style.setProperty('--ts-zoom-factor', String(v));
      localStorage.setItem(LS, String(v));
    } catch (e) { /* 隐私模式等场景忽略 */ }
  }

  // 二次进入时先用缓存立刻摆好，避免首帧闪跳
  try {
    var cached = localStorage.getItem(LS);
    if (cached) { apply(parseFloat(cached)); }
  } catch (e) {}

  var el = document.currentScript;
  var base = (el && el.src) ? el.src.replace(/[^\/]*${'$'}/, '') : '/static/out/';
  var url = base + '__tszoom.txt';
  var miss = 0;

  function poll() {
    var x = new XMLHttpRequest();
    x.open('GET', url + '?t=' + Date.now(), true);
    x.timeout = 2000;
    x.onload = function () {
      miss = 0;
      if (x.status === 200) {
        var v = parseFloat(x.responseText);
        if (isFinite(v)) { apply(v); }
      }
      setTimeout(poll, 600);
    };
    x.onerror = x.ontimeout = function () {
      miss = Math.min(miss + 1, 8);
      setTimeout(poll, 300 * miss);
    };
    try { x.send(); } catch (e) { setTimeout(poll, 2000); }
  }

  // ── 软键盘：让 workbench 跟上真实可视高度 ────────────────────────
  // 症状：键盘弹出后，编辑器把整个视口占满，底部状态栏和终端面板都跑到
  // 视口外面去了 —— 说明页面仍按「屏幕高度」在布局，没有跟着窗口缩小。
  //
  // GeckoView 在桌面 viewport 模式下，window.innerHeight 未必随软键盘变化，
  // 但 visualViewport.height 一定反映真实可视区域，用它兜住：
  // 把 .monaco-workbench 的高度钉在可视高度上，VS Code 的 flex 布局会重排，
  // 状态栏和面板自然回到视口内。
  var lastVV = -1;
  function syncViewportHeight() {
    var vv = window.visualViewport;
    var h = Math.round(vv ? vv.height : window.innerHeight);
    if (!h || h < 120) { return; }
    var wb = document.querySelector('.monaco-workbench');
    if (wb && wb.__tsH !== h) {
      wb.__tsH = h;
      wb.style.setProperty('height', h + 'px', 'important');
      wb.style.setProperty('max-height', h + 'px', 'important');
    }

    // 键盘收起/弹出时把终端光标行滚回可视区：xterm 的隐藏 textarea
    // 一直贴在光标位置，对它 scrollIntoView 就等于滚动终端视口。
    if (lastVV > 0 && h < lastVV - 60) {
      var ae = document.activeElement;
      if (ae && ae.closest && ae.closest('.xterm')) {
        try { ae.scrollIntoView({ block: 'nearest' }); } catch (e) {}
      }
    }
    lastVV = h;

    // 调试角标：排查键盘问题时需要知道这两个值到底变没变
    var badge = document.getElementById('__tsvh');
    if (!badge) {
      badge = document.createElement('div');
      badge.id = '__tsvh';
      badge.style.cssText = 'position:fixed;left:6px;bottom:6px;z-index:2147483647;' +
        'font:10px/1.4 monospace;color:#7fb3d5;background:rgba(0,0,0,.45);' +
        'padding:2px 5px;border-radius:4px;pointer-events:none;opacity:.75';
      document.body.appendChild(badge);
    }
    badge.textContent = 'vv=' + h + ' ih=' + window.innerHeight;
  }

  [0, 120, 400, 800].forEach(function (d) { setTimeout(syncViewportHeight, d); });
  if (window.visualViewport) {
    window.visualViewport.addEventListener('resize', syncViewportHeight);
  }
  window.addEventListener('resize', syncViewportHeight);
  setInterval(syncViewportHeight, 500);

  function start() { setTimeout(poll, 350); }
  if (document.readyState === 'complete' || document.readyState === 'interactive') {
    start();
  } else {
    document.addEventListener('DOMContentLoaded', start, { once: true });
  }
})();
""".trimIndent()
}
