package com.example.termuxvscode

import android.content.Context
import android.net.Uri
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.InputStream

/**
 * 编辑器背景图。
 *
 * ## 为什么不用 background 扩展
 * `shalldie.background` 靠修改 VS Code 的 workbench 文件来注入样式，是纯桌面实现，
 * 需要 Node 扩展宿主和文件系统写权限 —— code-server 的 Web 版跑不了它，装了也没反应。
 *
 * 但我们的条件其实更好：本来就往 `workbench.html` 里注入脚本（缩放、快捷键都走这条），
 * 所以直接由注入脚本渲染一段 CSS 就行，不依赖扩展框架，随时可关。
 *
 * ## 图片为什么放在 code-server 的 out 目录
 * 页面从 `/static/out/__tsbg.img` 取图，这个目录就是 `lib/vscode` 下的静态资源根，
 * 同源、不需要额外路由。每次更换图片 copy 一次（几百 KB），成本可忽略。
 *
 * 状态存 SharedPreferences，图片存 `files/background/current.img`，
 * [ZoomBridge] 把「开/关 + 遮罩浓度 + 图片版本」写进轮询文件，页面 0.2 秒内跟上。
 */
object BackgroundManager {

    private const val TAG = "Background"
    private const val PREFS = "background"
    private const val K_ENABLED = "enabled"
    private const val K_OPACITY = "opacity"
    private const val K_PACK = "pack"

    /** 图片在编辑器静态目录里的文件名（不带扩展名，浏览器按内容识别格式） */
    const val EDITOR_FILE = "__tsbg.img"

    fun dir(ctx: Context): File = File(ctx.filesDir, "background")

    fun imageFile(ctx: Context): File = File(dir(ctx), "current.img")

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun hasImage(ctx: Context): Boolean = imageFile(ctx).let { it.isFile && it.length() > 0L }

    fun isEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(K_ENABLED, false) && hasImage(ctx)

    fun setEnabled(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(K_ENABLED, on && hasImage(ctx)).apply()
    }

    /** 背景图可见度：1 表示原图，越小遮罩越厚 */
    fun opacity(ctx: Context): Float =
        prefs(ctx).getFloat(K_OPACITY, 0.6f).coerceIn(0.2f, 0.95f)

    fun setOpacity(ctx: Context, v: Float) {
        prefs(ctx).edit().putFloat(K_OPACITY, v.coerceIn(0.2f, 0.95f)).apply()
    }

    fun packName(ctx: Context): String = prefs(ctx).getString(K_PACK, "").orEmpty()

    /** 图片版本（mtime），页面用它给 CSS 的 url 换 query，避免浏览器缓存旧图 */
    fun imageVersion(ctx: Context): Long = imageFile(ctx).lastModified()

    // ── 安装 ───────────────────────────────────────────────────────────────

    fun installFromStream(ctx: Context, input: InputStream, pack: String? = null): Boolean {
        dir(ctx).mkdirs()
        val tmp = File(dir(ctx), "incoming.tmp")
        return runCatching {
            tmp.outputStream().use { out -> input.copyTo(out, 1 shl 16) }
            if (tmp.length() <= 0L) error("图片是空的")
            if (!tmp.renameTo(imageFile(ctx))) {
                tmp.copyTo(imageFile(ctx), overwrite = true)
                tmp.delete()
            }
            prefs(ctx).edit()
                .putBoolean(K_ENABLED, true)
                .putString(K_PACK, pack.orEmpty())
                .apply()
            syncToEditor(ctx)
            true
        }.onFailure { Log.w(TAG, "安装背景图失败", it) }.getOrDefault(false)
    }

    fun installFromUri(ctx: Context, resolver: android.content.ContentResolver, uri: Uri): Boolean =
        runCatching {
            resolver.openInputStream(uri)?.use { installFromStream(ctx, it) } ?: false
        }.getOrDefault(false)

    /**
     * 安装一个背景包（tar.gz，内含 `pack.json` + 图片）。
     *
     * 包里只需要两样东西：
     *   { "id": "aurora", "name": "极光", "version": "1.0", "image": "bg.jpg", "opacity": 0.55 }
     */
    fun installPack(ctx: Context, archive: File): Pair<Boolean, String> {
        val tmp = File(ctx.cacheDir, "bgpack")
        tmp.deleteRecursively()
        tmp.mkdirs()
        return try {
            TarExtractor.extract(archive, tmp)
            val meta = File(tmp, "pack.json")
            if (!meta.isFile) return false to "包里没有 pack.json"
            val o = JSONObject(meta.readText().trimStart('\uFEFF'))
            val imageName = o.optString("image", "")
            val img = if (imageName.isNotBlank()) File(tmp, imageName) else
                tmp.walkTopDown().firstOrNull { it.isFile && it.name != "pack.json" }
            if (img == null || !img.isFile) return false to "包里没有图片"

            val name = o.optString("name", o.optString("id", "背景包"))
            val opacity = o.optDouble("opacity", 0.6).toFloat()
            val ok = img.inputStream().use { installFromStream(ctx, it, name) }
            if (ok) setOpacity(ctx, opacity)
            ok to (if (ok) name else "写入失败，检查存储空间")
        } catch (t: Throwable) {
            Log.w(TAG, "背景包安装失败", t)
            false to (t.message ?: "解压失败")
        } finally {
            tmp.deleteRecursively()
        }
    }

    fun clear(ctx: Context) {
        prefs(ctx).edit().putBoolean(K_ENABLED, false).remove(K_PACK).apply()
        runCatching { File(editorOutDir(ctx), EDITOR_FILE).delete() }
        runCatching { imageFile(ctx).delete() }
    }

    // ── 与编辑器同步 ───────────────────────────────────────────────────────

    fun editorOutDir(ctx: Context): File =
        File(ctx.filesDir, "code-server/lib/vscode/out")

    /**
     * 给页面看的状态码，直接拼在 badge 上。
     *
     * 光一个 `bg=0` 分不出是「没选图」「开关关了」还是「图没同步进编辑器目录」，
     * 排查时全靠猜。这里把三种情况编码出来：n / o / s。
     */
    fun stateCode(ctx: Context): String = when {
        !hasImage(ctx) -> "n"
        !prefs(ctx).getBoolean(K_ENABLED, false) -> "o"
        !isSyncedToEditor(ctx) -> "s"
        else -> ""
    }

    /** 图片是否已经复制进编辑器的静态目录（没同步的话页面请求会 404） */
    fun isSyncedToEditor(ctx: Context): Boolean {
        val src = imageFile(ctx)
        val dest = File(editorOutDir(ctx), EDITOR_FILE)
        return src.isFile && dest.isFile && dest.length() == src.length() && dest.length() > 0L
    }

    /** 把当前图片复制进编辑器的静态目录；code-server 还没解压时静默跳过 */
    fun syncToEditor(ctx: Context): Boolean {
        val out = editorOutDir(ctx)
        if (!out.isDirectory) return false
        val src = imageFile(ctx)
        if (!src.isFile) return false
        return runCatching {
            val dest = File(out, EDITOR_FILE)
            src.copyTo(dest, overwrite = true)
            true
        }.onFailure { Log.w(TAG, "同步背景图失败", it) }.getOrDefault(false)
    }
}
