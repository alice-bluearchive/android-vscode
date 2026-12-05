package com.example.termuxvscode

import android.content.Context
import android.net.Uri
import android.system.Os
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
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
        onDone: (Boolean, String) -> Unit
    ) {
        cancelling.set(false)
        thread {
            var success = false
            var reason = ""
            try {
                if (!config.canDownload) {
                    reason = "该条目不支持下载（core 包或缺少下载地址）"
                    onLog("❌ $reason")
                    return@thread
                }
                onLog("开始下载 ${config.name} (${config.version})…")

                val archive = downloadWithMirrors(context, config, onLog, onProgress)
                if (archive == null) {
                    reason = if (cancelling.get()) "已取消" else "下载失败：所有镜像都不可用"
                    onLog("❌ $reason")
                    return@thread
                }

                onLog("下载完成，开始解压…")
                val err = extractArchive(context, archive, config, onLog)
                success = err == null
                if (!success) reason = err ?: "解压失败"

                // 无论成败都清掉下载产物，避免占空间
                runCatching { archive.delete() }

                if (success) {
                    // 立刻补架构头软链，免得用户在终端里撞上 'asm/types.h' not found
                    val patched = repairArchIncludes(context)
                    if (patched > 0) onLog("已补 $patched 个架构头软链（include/asm）")
                    onLog("✅ ${config.name} 安装完成（重启服务后生效）")
                }
            } catch (e: Exception) {
                Log.e(TAG, "downloadAndInstall 失败", e)
                reason = "安装异常：${e.message}"
                onLog("❌ $reason")
                success = false
            } finally {
                onDone(success, reason)
            }
        }
    }

    /**
     * 只下载、不解压。
     *
     * 背景包这类「非语言资源」复用同一套镜像替换与进度回调，但解压目标和安装动作
     * 完全不同（[BackgroundManager] 只从包里取一张图），所以把下载这一步单独开放出来。
     */
    fun downloadOnly(
        context: Context,
        config: LanguageConfig,
        onLog: (String) -> Unit,
        onProgress: (Progress) -> Unit
    ): File? = downloadWithMirrors(context, config, onLog, onProgress)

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
     *   · 修复被剥掉 Termux 前缀后断掉的软链
     *   · 用 Os.chmod 补执行权限（不依赖 shell）
     *   · 修正脚本 shebang（Android 没有 /usr/bin/env，必须改成绝对路径）
     *   · 校验包里确实有可执行文件
     *   · 写 .langpack.json
     *
     * @return null 表示成功；否则返回给用户看的具体失败原因
     */
    private fun extractArchive(
        context: Context,
        archive: File,
        config: LanguageConfig,
        onLog: (String) -> Unit
    ): String? {
        val target = langDir(context, config.id)
        if (target.exists()) target.deleteRecursively()
        if (!target.mkdirs()) {
            onLog("❌ 无法创建目录 ${target.absolutePath}")
            return "无法创建目录 ${target.absolutePath}"
        }

        val sizeMb = archive.length() / 1024.0 / 1024.0
        onLog("解压 ${String.format("%.1f", sizeMb)} MB 到 ${target.name}/ …")

        val stats = try {
            TarExtractor.extract(archive, target) { done ->
                if (done > 0 && done % (16 shl 20) < (1 shl 16)) {
                    onLog("已解压 ${done / 1024 / 1024} MB …")
                }
            }
        } catch (e: TarExtractor.ExtractException) {
            Log.e(TAG, "解压失败", e)
            onLog("❌ 解压失败：${e.message}")
            target.deleteRecursively()
            return "解压失败：${e.message}"
        } catch (e: Exception) {
            Log.e(TAG, "解压异常", e)
            onLog("❌ 解压异常：${e.message}")
            target.deleteRecursively()
            return "解压异常（${e.javaClass.simpleName}）：${e.message}"
        }
        onLog("解压完成：$stats")

        flattenSingleRoot(target)
        normalizeSymlinks(target, onLog)

        // 权限位用 Os.chmod 直接补，不依赖 shell（避免 chmod 静默失败）
        val fixed = repairPermissions(target)
        if (fixed > 0) onLog("已校准 $fixed 个文件/目录的权限位")

        rewriteShebangs(target, onLog)

        val binDir = File(target, "bin")
        val hasBin = binDir.isDirectory
        val hasLib = File(target, "lib").isDirectory
        if (!hasBin && !hasLib) {
            onLog("❌ 包内未找到 bin/ 或 lib/ 目录，不是标准语言包")
            target.deleteRecursively()
            return "包结构不对：缺少 bin/ 与 lib/（这不像语言包）"
        }
        if (hasBin) {
            val exes = binDir.listFiles()?.filter { it.isFile }?.map { it.name } ?: emptyList()
            if (exes.isEmpty()) {
                onLog("❌ bin/ 是空的")
                target.deleteRecursively()
                return "包损坏：bin/ 目录为空"
            }
            onLog("可执行文件：${exes.take(8).joinToString(", ")}${if (exes.size > 8) " …" else ""}")
            if (config.id == "python" && exes.none { it.startsWith("python3") || it == "python" }) {
                target.deleteRecursively()
                return "包里没有 python3 可执行文件"
            }
        }

        writeMeta(context, config, target)
        runSelfTest(context, config.id).let { st ->
            if (st.ok) onLog("✅ 自检通过：${st.detail}") else onLog("⚠️ 自检未通过：${st.detail}")
        }
        return null
    }

    // ── 权限 / 符号链接 / 自检 ─────────────────────────────────────────────

    private const val MODE_DIR = 0b111_101_101    // 0755
    private const val MODE_EXEC = 0b111_101_101   // 0755
    private const val MODE_FILE = 0b110_100_100   // 0644

    /** Termux 的固定前缀：包里残留的绝对链接要按这个剥掉 */
    private const val TERMUX_PREFIX = "/data/data/com.termux/files/usr/"

    /**
     * 补齐权限位。目录 0755，bin/ 下与 .so 一律 0755，其余 0644。
     *
     * 为什么不直接 `chmod -R 755`：那需要 fork 一个进程，慢且失败时被 `|| true` 吞掉，
     * 出问题时完全看不到线索。这里用 [Os.chmod] 同步执行，失败会落到 Log。
     *
     * @return 实际改动的条目数
     */
    fun repairPermissions(root: File): Int {
        if (!root.isDirectory) return 0
        var changed = 0
        val stack = ArrayDeque<File>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val dir = stack.removeLast()
            if (chmod(dir, MODE_DIR)) changed++
            dir.listFiles()?.forEach { f ->
                when {
                    isSymlink(f) -> Unit                       // 链接本身没有权限位，跳过
                    f.isDirectory -> stack.addLast(f)
                    else -> {
                        val mode = if (dir.name == "bin" || f.name.endsWith(".so")) MODE_EXEC else MODE_FILE
                        if (chmod(f, mode)) changed++
                    }
                }
            }
        }
        return changed
    }

    private fun chmod(f: File, mode: Int): Boolean = try {
        Os.chmod(f.absolutePath, mode)
        true
    } catch (e: Exception) {
        Log.w(TAG, "chmod ${Integer.toOctalString(mode)} 失败：${f.absolutePath}（${e.message}）")
        false
    }

    private fun isSymlink(f: File): Boolean = try {
        Os.lstat(f.absolutePath).st_mode and 0xF000 == 0xA000
    } catch (e: Exception) {
        false
    }

    /**
     * 修复解压后断掉的软链。
     *
     * Termux 的 deb 里软链是绝对路径（/data/data/com.termux/files/usr/bin/python3.14），
     * 打包时被剥成 bin/python3.14；如果直接按「相对 bin/」解析就会指向
     * langs/python/bin/bin/python3.14 这种不存在的路径，于是 python 直接 ENOENT。
     * 这里统一重建成指向包内真实文件的绝对链接。
     */
    private fun normalizeSymlinks(root: File, onLog: (String) -> Unit) {
        var fixed = 0
        val stack = ArrayDeque<File>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val dir = stack.removeLast()
            dir.listFiles()?.forEach { f ->
                if (isSymlink(f)) {
                    val link = runCatching { Os.readlink(f.absolutePath) }.getOrNull() ?: return@forEach
                    // 相对链接按所在目录解析；绝对链接按包根解析（剥掉 Termux 前缀）
                    val asRelative = File(f.parentFile, link)
                    if (asRelative.exists()) return@forEach
                    val stripped = if (link.startsWith("/")) link.removePrefix(TERMUX_PREFIX).trimStart('/') else link
                    val asRoot = File(root, stripped)
                    if (!asRoot.exists()) {
                        Log.w(TAG, "软链目标不存在：$link -> $stripped")
                        return@forEach
                    }
                    runCatching {
                        f.delete()
                        Os.symlink(asRoot.absolutePath, f.absolutePath)
                        fixed++
                    }.onFailure { Log.w(TAG, "重建软链失败 ${f.absolutePath}", it) }
                } else if (f.isDirectory) {
                    stack.addLast(f)
                }
            }
        }
        if (fixed > 0) onLog("已修正 $fixed 个符号链接")
    }

    data class SelfTest(val ok: Boolean, val detail: String)

    /**
     * 补齐 bionic 的架构头软链。
     *
     * Termux 的 ndk-sysroot 里 `include/asm` 是指向 `include/aarch64-linux-android/asm`
     * 的**软链目录**，而软链在 deb 转 tar.gz 的流式转写中进不来（Windows 侧建不了 symlink），
     * 结果包里只剩各架构的真实目录。
     *
     * 关键是**必须按当前设备 ABI 挑目录**：包里同时带着 aarch64 / arm / i686 / riscv64 /
     * x86_64 五套 asm 头，随便挑一个会炸在结构体定义上 —— riscv64 的 `asm/ptrace.h`
     * 定义了 `user_regs_struct`，aarch64 的没有，连错就会和 bionic 的 `sys/user.h`
     * 重复定义冲突（"previous definition is here" 指向 asm/ptrace.h:14）。
     *
     * 旧版本曾按 listFiles() 顺序取第一个含 asm/ 的目录，可能连到 riscv64，
     * 所以这里连「已存在但指错」的软链也一并纠正。
     *
     * 装完 / 启动服务前调一次即可，幂等，代价只是几次 stat。
     */
    fun repairArchIncludes(context: Context): Int {
        var fixed = 0
        langsDir(context).listFiles()?.forEach { lang ->
            val inc = File(lang, "include")
            if (!inc.isDirectory) return@forEach
            val arch = ShellRunner.archIncludeDir(inc) ?: return@forEach
            val target = File(arch, "asm")
            if (!target.isDirectory) return@forEach
            val alias = File(inc, "asm")

            if (isSymlink(alias)) {
                val same = runCatching { alias.canonicalPath == target.canonicalPath }
                    .getOrDefault(false)
                if (same) return@forEach
                runCatching { alias.delete() }
                Log.w(TAG, "include/asm 指向了别的架构，重建 (${lang.name})")
            } else if (alias.exists()) {
                // 真实目录（某些打包方式会把软链展开成目录），内容本身就是对的，别动
                return@forEach
            }

            runCatching {
                // 用相对链接，整个 langs 目录被搬动也不会失效
                Os.symlink("${arch.name}/asm", alias.absolutePath)
                fixed++
                Log.i(TAG, "补 include/asm -> ${arch.name}/asm (${lang.name})")
            }.onFailure { Log.w(TAG, "补 include/asm 失败 ${lang.name}", it) }
        }
        return fixed
    }

    /**
     * 装完立刻执行一次，确认「装上」等于「能用」。
     *
     * 直接用 [ProcessBuilder] 起进程而不是套一层 bash，好处是异常能落到我们自己手里：
     * 如果是系统层面拒绝执行（EACCES / error=13），能立刻给用户一句人话，
     * 而不是让他到终端里对着 "Permission denied" 猜。
     */
    fun runSelfTest(context: Context, id: String): SelfTest {
        val target = langDir(context, id)
        if (!target.isDirectory) return SelfTest(false, "未安装")
        return if (id == "c") selfTestC(context, target) else selfTestPython(context, target)
    }

    /**
     * C 工具链自检：真的编一个 hello.c 出来跑一遍。
     *
     * 只验证「clang 能启动」是不够的——真正容易坏的是头文件搜索路径与 -lc 链接
     * （Termux 的前缀被剥掉之后，默认 sysroot 全指空）。所以这里走完整链路：
     * 编译 → 产出可执行文件 → 执行 → 校验输出。
     */
    private fun selfTestC(context: Context, target: File): SelfTest {
        val bin = File(target, "bin")
        val clang = listOf("clang", "clang-21")
            .map { File(bin, it) }
            .firstOrNull { it.isFile || isSymlink(it) }
            ?: return SelfTest(false, "bin/ 下没有 clang")

        val work = File(context.cacheDir, "ctest").apply { mkdirs() }
        val src = File(work, "hello.c")
        src.writeText(
            """
            #include <stdio.h>
            int main(void) {
                printf("COK %d\n", (int)(sizeof(void *) * 8));
                return 0;
            }
            """.trimIndent() + "\n"
        )
        val out = File(work, "hello").apply { delete() }

        val libDir = File(target, "lib").absolutePath
        val env = mapOf(
            "HOME" to context.filesDir.absolutePath,
            "TMPDIR" to work.absolutePath,
            "PATH" to listOf(bin.absolutePath, "/system/bin").joinToString(":"),
            "LD_LIBRARY_PATH" to listOf(
                libDir, context.applicationInfo.nativeLibraryDir, "/system/lib64"
            ).joinToString(":"),
            // 顺序与 ShellRunner.buildIncludePath 必须一致：
            //   c++/v1（libc++ wrapper 必须压过 C 头）→ 架构目录（按 ABI 选）→ include
            "CPATH" to listOfNotNull(
                File(target, "include/c++/v1").absolutePath,
                ShellRunner.archIncludeDir(File(target, "include"))?.absolutePath,
                File(target, "include").absolutePath
            ).joinToString(":"),
            "LIBRARY_PATH" to libDir
        )

        fun run(vararg cmd: String): Pair<Int, String> {
            val pb = ProcessBuilder(*cmd)
            pb.redirectErrorStream(true)
            pb.environment().putAll(env)
            val p = pb.start()
            val text = p.inputStream.bufferedReader().readText()
            if (!p.waitFor(90, TimeUnit.SECONDS)) {
                p.destroy()
                return -1 to text
            }
            return p.exitValue() to text
        }

        return try {
            val (versionCode, versionLog) = run(clang.absolutePath, "--version")
            val version = versionLog.lineSequence().firstOrNull { it.contains("clang version") }
                ?.substringAfter("clang version")?.trim()?.substringBefore(" ") ?: "?"
            if (versionCode != 0) {
                return SelfTest(false, "clang 启动失败：${versionLog.take(300)}")
            }

            val (compileCode, compileLog) = run(
                clang.absolutePath, "-O0", "-o", out.absolutePath, src.absolutePath
            )
            if (compileCode != 0 || !out.isFile) {
                return SelfTest(
                    false,
                    "编译失败（退出码 $compileCode）：\n" + compileLog.takeLast(700)
                )
            }

            val (runCode, runLog) = run(out.absolutePath)
            if (!runLog.contains("COK")) {
                return SelfTest(false, "编译成功但执行异常（退出码 $runCode）：\n" + runLog.takeLast(500))
            }

            // C++ 单独验一遍：实际最常踩的是 libc++ 头路径与 include/asm 软链，
            // 光验 C 通过，用户一写 .cpp 还是会撞墙。
            val clangxx = File(bin, "clang++")
            if (!clangxx.isFile && !isSymlink(clangxx)) {
                return SelfTest(true, "clang $version 编译并运行 C 正常（arm64）；bin/ 无 clang++，C++ 不可用")
            }
            val cppSrc = File(work, "hello.cpp")
            // 头文件故意铺开：libc++ 的每个 C 头（cstdio/cstring/cerrno…）都要回落到
            // bionic 的真身，只验 <iostream> 覆盖不到这条最容易踩的链路。
            cppSrc.writeText(
                """
                #include <iostream>
                #include <sstream>
                #include <string>
                #include <vector>
                #include <map>
                #include <memory>
                #include <algorithm>
                #include <cstdio>
                #include <cstring>
                #include <cerrno>
                int main() {
                    std::vector<std::string> v{"b", "a"};
                    std::sort(v.begin(), v.end());
                    std::map<std::string, int> m;
                    m["x"] = 1;
                    auto p = std::make_unique<int>(7);
                    errno = 0;
                    std::ostringstream os;
                    os << "CPPOK " << (int)(sizeof(void *) * 8) << " "
                       << v.front() << m["x"] << *p << errno
                       << std::strlen("abc");
                    std::cout << os.str() << std::endl;
                    return 0;
                }
                """.trimIndent() + "\n"
            )
            val cppOut = File(work, "hellocpp").apply { delete() }
            val (cppCode, cppLog) = run(
                clangxx.absolutePath, "-O0", "-o", cppOut.absolutePath, cppSrc.absolutePath
            )
            if (cppCode != 0 || !cppOut.isFile) {
                return SelfTest(false, "C 正常，但 C++ 编译失败：\n" + cppLog.takeLast(700))
            }
            val (cppRunCode, cppRunLog) = run(cppOut.absolutePath)
            if (!cppRunLog.contains("CPPOK")) {
                return SelfTest(
                    false,
                    "C++ 编译成功但执行异常（退出码 $cppRunCode）：\n" + cppRunLog.takeLast(500)
                )
            }
            SelfTest(true, "clang $version 编译并运行 C/C++ 正常（arm64，libc++ 可用）")
        } catch (e: Exception) {
            SelfTest(false, explainExecError(e))
        }
    }

    private fun selfTestPython(context: Context, target: File): SelfTest {
        val bin = File(target, "bin")
        val py = bin.listFiles()?.firstOrNull { f ->
            f.getName().let { it == "python3" || it.matches(Regex("python3\\.\\d+")) }
        } ?: return SelfTest(false, "bin/ 下没有 python3")

        val libDir = File(target, "lib").absolutePath
        val nativeDir = context.applicationInfo.nativeLibraryDir
        val env = mapOf(
            "HOME" to context.filesDir.absolutePath,
            "TMPDIR" to context.cacheDir.absolutePath,
            "PREFIX" to File(context.filesDir, "usr").absolutePath,
            "PATH" to listOf(bin.absolutePath, File(context.filesDir, "usr/bin").absolutePath, "/system/bin")
                .joinToString(":"),
            "LD_LIBRARY_PATH" to listOf(libDir, nativeDir).joinToString(":"),
            "PYTHONHOME" to target.absolutePath,
            "PYTHONPATH" to ShellRunner.buildPythonPath(target.absolutePath)
        )

        return try {
            val pb = ProcessBuilder(py.absolutePath, "-c", PY_PROBE)
            pb.redirectErrorStream(true)
            pb.environment().putAll(env)
            val p = pb.start()
            val out = p.inputStream.bufferedReader().readText().trim()
            val finished = p.waitFor(30, TimeUnit.SECONDS)
            if (!finished) {
                p.destroy()
                return SelfTest(false, "执行超时（30s），可能是动态库缺失导致卡住")
            }
            when {
                out.contains("PYOK") ->
                    SelfTest(true, "Python ${out.substringAfter("PYOK").trim()} 可运行（ssl / sqlite3 正常）")
                else -> SelfTest(
                    false,
                    "退出码 ${p.exitValue()}：${out.take(300).ifBlank { "无输出" }}"
                )
            }
        } catch (e: Exception) {
            SelfTest(false, explainExecError(e))
        }
    }

    /** 把 execve 的 errno 翻译成能指导用户排查的话 */
    private fun explainExecError(e: Exception): String {
        val msg = e.message.orEmpty()
        return when {
            msg.contains("error=13") || msg.contains("Permission denied") ->
                "系统拒绝执行该二进制（EACCES）。请确认 App 是最新版本（targetSdk 已锁 28）"
            msg.contains("error=2") || msg.contains("No such file") ->
                "找不到可执行文件或解释器（ENOENT），软链可能仍指向 Termux 原路径"
            msg.contains("error=8") || msg.contains("Exec format error") ->
                "该二进制不是 arm64 架构（EXEC_FORMAT）"
            else -> msg.ifBlank { e.javaClass.simpleName }
        }
    }

    private const val PY_PROBE = "import sys,ssl,sqlite3;print('PYOK',sys.version.split()[0])"

    /**
     * 把 bin/ 里脚本的首行 shebang 改成本机绝对路径。
     *
     * Android 上没有 /usr/bin/env，也没有 Termux 的
     * /data/data/com.termux/files/usr/bin，所以 pip、easy_install 这类脚本
     * 若不改写，直接执行会 "No such file or directory"。
     */
    private fun rewriteShebangs(target: File, onLog: (String) -> Unit) {
        val bin = File(target, "bin")
        if (!bin.isDirectory) return
        var fixed = 0
        bin.listFiles()?.forEach { f ->
            if (!f.isFile || f.length() > (1 shl 20)) return@forEach
            val bytes = runCatching { f.readBytes() }.getOrNull() ?: return@forEach
            if (bytes.size < 3 || bytes[0] != '#'.code.toByte() || bytes[1] != '!'.code.toByte()) return@forEach
            val nl = bytes.indexOfFirst { it == '\n'.code.toByte() }
            if (nl < 0 || nl > 512) return@forEach
            val line = String(bytes, 2, nl - 2, Charsets.UTF_8).trim()
            if (line.isEmpty()) return@forEach
            // 两种形态都要认：
            //   #!/data/data/com.termux/files/usr/bin/python3   → 取第一段
            //   #!/usr/bin/env python3                          → 取 env 后面那个
            val parts = line.split(Regex("\\s+")).filter { it.isNotEmpty() }
            val firstBase = parts.firstOrNull()?.substringAfterLast('/').orEmpty()
            val interpName = if (firstBase == "env") {
                parts.getOrNull(1)?.substringAfterLast('/')
            } else {
                firstBase
            }
            if (interpName.isNullOrBlank()) return@forEach
            val candidate = File(bin, interpName)
            if (!candidate.isFile) return@forEach
            val desired = "#!${candidate.absolutePath}"
            if (line == desired) return@forEach
            val rest = String(bytes, nl, bytes.size - nl, Charsets.UTF_8)
            runCatching { f.writeText(desired + rest) }.onSuccess { fixed++ }
        }
        if (fixed > 0) onLog("已修正 $fixed 个脚本的解释器路径")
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
        onDone: (Boolean, String) -> Unit
    ) {
        cancelling.set(false)
        thread {
            var success = false
            var reason = ""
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
                val err = extractArchive(context, saveFile, cfg, onLog)
                success = err == null
                if (!success) reason = err ?: "解压失败"
                runCatching { saveFile.delete() }
                if (success) onLog("✅ $langName 安装成功（重启服务后生效）")
            } catch (e: Exception) {
                Log.e(TAG, "installFromUri 失败", e)
                reason = "导入异常：${e.message}"
                onLog("❌ $reason")
                success = false
            } finally {
                onDone(success, reason)
            }
        }
    }
}
