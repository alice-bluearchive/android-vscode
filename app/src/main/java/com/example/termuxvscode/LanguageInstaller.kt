package com.example.termuxvscode

import android.content.Context
import android.net.Uri
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * 语言包安装引擎。
 *
 * 三条能力：
 *   1. 本地导入（SAF）—— 用户手动选 .tar.gz
 *   2. 网络下载 —— 走 [DownloadMirror] 的加速站，支持断点续传
 *   3. 卸载 / 体积统计 / 缓存清理
 *
 * 安装目录约定：filesDir/langs/{id}/，成功后写入 .langpack.json 记录版本来源。
 * [ShellRunner] 会扫描 langs/{id}/bin 动态拼接 PATH，因此装完只需重启服务即可生效。
 */
object LanguageInstaller {

    private const val TAG = "LangInstaller"
    const val META_FILE = ".langpack.json"

    /** 下载文件放在 cacheDir 下，方便"清理垃圾"一键回收 */
    private const val CACHE_SUBDIR = "downloads"
    private const val BUFFER_SIZE = 64 * 1024

    private val cancelling = AtomicBoolean(false)

    data class Progress(val downloaded: Long, val total: Long) {
        val percent: Int
            get() = if (total > 0) ((downloaded * 100) / total).toInt().coerceIn(0, 100) else 0

        /** 服务端没给 Content-Length 时为 true */
        val indeterminate: Boolean get() = total <= 0
    }

    // ── 路径与状态 ─────────────────────────────────────────────────────────

    fun langsDir(context: Context): File = File(context.filesDir, "langs")

    fun langDir(context: Context, id: String): File = File(langsDir(context), id)

    fun isInstalled(context: Context, id: String): Boolean {
        val d = langDir(context, id)
        if (!d.isDirectory) return false
        val meaningful = File(d, "bin").isDirectory ||
            File(d, "lib").isDirectory ||
            (d.listFiles()?.any { it.name != META_FILE } == true)
        return meaningful
    }

    fun installedVersion(context: Context, id: String): String? =
        LanguageCatalog.installedMeta(context, id)?.optString("version")?.takeIf { it.isNotBlank() }

    fun installedSize(context: Context, id: String): Long = dirSize(langDir(context, id))

    /** 递归统计目录体积 */
    fun dirSize(dir: File?): Long {
        if (dir == null || !dir.exists()) return 0L
        if (dir.isFile) return dir.length()
        var total = 0L
        val stack = ArrayDeque<File>()
        stack.addLast(dir)
        while (stack.isNotEmpty()) {
            val cur = stack.removeLast()
            val children = cur.listFiles() ?: continue
            for (c in children) {
                if (c.isDirectory) stack.addLast(c) else total += c.length()
            }
        }
        return total
    }

    fun totalInstalledSize(context: Context): Long = dirSize(langsDir(context))

    /** 清理 cacheDir 里的下载残留，返回释放的字节数 */
    fun cleanCache(context: Context): Long {
        val dir = File(context.cacheDir, CACHE_SUBDIR)
        var freed = 0L
        dir.listFiles()?.forEach { f ->
            freed += f.length()
            f.delete()
        }
        // 兼容旧版本把临时包丢在 cacheDir 根目录的情况
        context.cacheDir.listFiles()?.forEach { f ->
            val n = f.name
            if (f.isFile && (n.endsWith(".tar.gz") || n.endsWith(".part") || n.endsWith(".tgz"))) {
                freed += f.length()
                f.delete()
            }
        }
        Log.i(TAG, "cleanCache 释放 $freed 字节")
        return freed
    }

    /** 卸载：整目录删除，返回是否成功 */
    fun uninstall(context: Context, id: String): Boolean {
        val d = langDir(context, id)
        if (!d.exists()) return true
        val ok = runCatching { d.deleteRecursively() }.getOrDefault(false)
        Log.i(TAG, "uninstall $id -> $ok")
        return ok && !d.exists()
    }

    /** 中止当前下载（UI 取消按钮用） */
    fun cancel() {
        cancelling.set(true)
    }

    // ── 网络下载 ───────────────────────────────────────────────────────────

    /**
     * 下载并安装。全程在后台线程执行，回调都回到 UI 线程由调用方决定。
     *
     * @param onLog      过程日志
     * @param onProgress 下载进度（可高频触发，注意节流后再刷 UI）
     * @param onDone     true=安装成功
     */
    fun downloadAndInstall(
        context: Context,
        config: LanguageConfig,
        onLog: (String) -> Unit,
        onProgress: (Progress) -> Unit,
        onDone: (Boolean) -> Unit
    ) {
        cancelling.set(false)
        thread {
            var success = false
            try {
                if (!config.canDownload) {
                    onLog("❌ 该条目不支持下载（core 包或缺少下载地址）")
                    return@thread
                }
                onLog("开始下载 ${config.name} (${config.version})…")

                val archive = downloadWithMirrors(context, config, onLog, onProgress)
                if (archive == null) {
                    onLog("❌ 所有下载源均失败，请检查网络后重试")
                    return@thread
                }

                onLog("下载完成，开始解压…")
                success = extractArchive(context, archive, config, onLog)

                // 无论成败都清掉下载产物，避免占空间
                archive.delete()
                File(archive.parentFile, "${config.id}.tar.gz.part").delete()

                if (success) onLog("✅ ${config.name} 安装完成（重启服务后生效）")
            } catch (e: Exception) {
                Log.e(TAG, "downloadAndInstall 失败", e)
                onLog("❌ 异常: ${e.message}")
                success = false
            } finally {
                onDone(success)
            }
        }
    }

    /**
     * 依次尝试加速源。
     * @return 下载完成的本地文件；全部失败返回 null
     */
    private fun downloadWithMirrors(
        context: Context,
        config: LanguageConfig,
        onLog: (String) -> Unit,
        onProgress: (Progress) -> Unit
    ): File? {
        val dir = File(context.cacheDir, CACHE_SUBDIR).apply { mkdirs() }
        val target = File(dir, "${config.id}${extOf(config)}")
        val part = File(dir, "${config.id}${extOf(config)}.part")

        // 已完整下载过（大小与清单一致）就直接复用
        if (target.exists() && config.size > 0 && target.length() >= config.size) {
            onLog("发现已下载的安装包，跳过下载")
            return target
        }
        if (target.exists()) target.delete()

        for (candidate in DownloadMirror.candidates(config.downloadUrl)) {
            if (cancelling.get()) {
                onLog("已取消下载")
                return null
            }
            val mirror = DownloadMirror.labelFor(candidate)
            try {
                onLog("连接 $mirror …")
                fetchTo(candidate, part, config, onProgress)
                if (!part.exists() || part.length() == 0L) throw IOException("得到空文件")

                // 大小粗校验：差得太多说明被截断，换源重下
                if (config.size > 0 && part.length() < config.size * 9 / 10) {
                    val got = part.length()
                    part.delete()
                    throw IOException("文件不完整（$got / ${config.size}）")
                }
                if (part.renameTo(target)) return target
                // rename 失败（跨分区等）时退化为复制
                part.copyTo(target, overwrite = true)
                part.delete()
                return target
            } catch (e: Exception) {
                Log.w(TAG, "源 $mirror 失败: ${e.message}")
                onLog("⚠️ $mirror 失败：${e.message}，切换下一个源")
            }
        }
        return null
    }

    /**
     * 单源下载，支持断点续传：
     *   · .part 已存在 → 带 Range 头请求剩余部分，服务端回 206 则追加写
     *   · 回 200 说明对方不支持 Range → 清空重下
     */
    private fun fetchTo(
        url: String,
        part: File,
        config: LanguageConfig,
        onProgress: (Progress) -> Unit
    ) {
        var existing = if (part.exists()) part.length() else 0L
        var conn = openConnection(url, existing)
        var code = conn.responseCode

        if (code == 416 && existing > 0) {
            // Range 越界：本地残留不可信，从头来
            part.delete()
            existing = 0L
            conn.disconnect()
            conn = openConnection(url, 0)
            code = conn.responseCode
        }

        if (code !in intArrayOf(200, 206)) {
            val msg = "HTTP $code"
            conn.disconnect()
            throw IOException(msg)
        }

        // 服务器忽略 Range 直接给了整包
        if (code == 200 && existing > 0) {
            existing = 0L
            part.delete()
        }

        val remaining = conn.contentLengthLong
        val total = if (remaining > 0) existing + remaining else config.size
        if (existing > 0) {
            Log.i(TAG, "续传：已有 $existing 字节，剩余 $remaining")
        }

        try {
            conn.inputStream.use { input ->
                FileOutputStream(part, existing > 0).use { out ->
                    val buf = ByteArray(BUFFER_SIZE)
                    var written = existing
                    var lastNotify = 0L
                    while (true) {
                        if (cancelling.get()) throw IOException("已取消")
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        written += n
                        val now = System.currentTimeMillis()
                        if (now - lastNotify > 180L) {
                            lastNotify = now
                            onProgress(Progress(written, total))
                        }
                    }
                    out.flush()
                    onProgress(Progress(written, total))
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun openConnection(url: String, from: Long): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", "TermuxVSCode/2.1 (Android)")
        c.setRequestProperty("Accept", "*/*")
        // 关掉协商压缩，否则 Content-Length 与落盘字节数对不上，进度会算错
        c.setRequestProperty("Accept-Encoding", "identity")
        if (from > 0) c.setRequestProperty("Range", "bytes=$from-")
        return c
    }

    private fun extOf(config: LanguageConfig): String =
        if (config.archiveType.contains("tgz") || config.archiveType.contains("tar.gz")) ".tar.gz"
        else "." + config.archiveType

    // ── 解压 ──────────────────────────────────────────────────────────────

    /**
     * 解压到 langs/{id}，随后：
     *   · 若包内只有一层同名根目录（如 python/bin/...），提级到 langs/{id}/bin
     *   · 补 bin 目录执行权限
     *   · 写 .langpack.json
     */
    private fun extractArchive(
        context: Context,
        archive: File,
        config: LanguageConfig,
        onLog: (String) -> Unit
    ): Boolean {
        val target = langDir(context, config.id)
        if (target.exists()) target.deleteRecursively()
        if (!target.mkdirs()) {
            onLog("❌ 无法创建目录 ${target.absolutePath}")
            return false
        }

        val cmd = "tar -xzf '${archive.absolutePath}' -C '${target.absolutePath}'"
        val result = ShellRunner.runBash(context, cmd)
        if (result.exitCode != 0) {
            onLog("❌ 解压失败（exit=${result.exitCode}）:\n${result.output.take(600)}")
            target.deleteRecursively()
            return false
        }

        flattenSingleRoot(target)

        // 语言包的 bin 需要可执行位
        ShellRunner.runBash(context, "chmod -R 755 '${File(target, "bin").absolutePath}' 2>/dev/null || true")

        val hasBin = File(target, "bin").isDirectory
        val hasLib = File(target, "lib").isDirectory
        if (!hasBin && !hasLib) {
            onLog("⚠️ 包内未找到 bin/ 或 lib/ 目录，可能不是标准语言包")
        }

        writeMeta(context, config, target)
        return true
    }

    /** 解压后常见形态：langs/python/python/bin/… → 需要把多余那层消掉 */
    private fun flattenSingleRoot(target: File) {
        if (File(target, "bin").isDirectory || File(target, "lib").isDirectory) return
        val children = target.listFiles()?.filter { it.name != META_FILE } ?: return
        if (children.size != 1) return
        val only = children[0]
        if (!only.isDirectory) return

        only.listFiles()?.forEach { f ->
            val dest = File(target, f.name)
            if (dest.exists()) dest.deleteRecursively()
            if (!f.renameTo(dest)) {
                // 极少数情况 rename 失败，退化为复制
                if (f.isDirectory) f.copyRecursively(dest, overwrite = true) else f.copyTo(dest, overwrite = true)
                f.deleteRecursively()
            }
        }
        only.deleteRecursively()
        Log.i(TAG, "已提级单层根目录 ${only.name}")
    }

    private fun writeMeta(context: Context, config: LanguageConfig, target: File) {
        val meta = JSONObject()
            .put("id", config.id)
            .put("name", config.name)
            .put("version", config.version)
            .put("source", config.downloadUrl)
            .put("installedAt", System.currentTimeMillis())
            .put("sizeOnDisk", dirSize(target))
        runCatching { File(target, META_FILE).writeText(meta.toString(2)) }
    }

    // ── 本地导入（SAF）─────────────────────────────────────────────────────

    fun installFromUri(
        context: Context,
        uri: Uri,
        langName: String,
        onLog: (String) -> Unit,
        onDone: (Boolean) -> Unit
    ) {
        cancelling.set(false)
        thread {
            var success = false
            try {
                onLog("正在读取本地文件…")
                val cacheDir = File(context.cacheDir, CACHE_SUBDIR).apply { mkdirs() }
                val saveFile = File(cacheDir, "$langName-import.tar.gz")
                if (saveFile.exists()) saveFile.delete()

                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(saveFile).use { output -> input.copyTo(output, BUFFER_SIZE) }
                } ?: run {
                    onLog("❌ 无法读取文件流")
                    return@thread
                }

                onLog("已读取 ${saveFile.length() / 1024 / 1024} MB，开始解压…")
                val cfg = LanguageConfig(
                    id = langName,
                    name = langName,
                    version = "local",
                    downloadUrl = "",
                    size = saveFile.length(),
                    description = "本地导入",
                    isCore = false,
                    archiveType = "tar.gz"
                )
                success = extractArchive(context, saveFile, cfg, onLog)
                saveFile.delete()
                if (success) onLog("✅ $langName 安装成功（重启服务后生效）")
            } catch (e: Exception) {
                Log.e(TAG, "installFromUri 失败", e)
                onLog("❌ 异常: ${e.message}")
                success = false
            } finally {
                onDone(success)
            }
        }
    }
}
