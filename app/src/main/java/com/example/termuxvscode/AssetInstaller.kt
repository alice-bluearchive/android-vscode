package com.example.termuxvscode

import android.content.Context
import java.io.File

object AssetInstaller {
    fun installLibs(context: Context): File {
        val target = File(context.filesDir, "usr/lib").apply { mkdirs() }
        copyAssetDir(context, "usr-lib", target)
        
        // 复制证书
        val certTarget = File(context.filesDir, "certs").apply { mkdirs() }
        copyAssetDir(context, "certs", certTarget)

        installTerminfo(context)

        return target
    }

    /**
     * terminfo 数据库。
     *
     * Termux 的 ncurses 在编译期把搜索路径写死成 `$PREFIX/share/terminfo`
     * （即 /data/data/com.termux/files/usr/share/terminfo）。我们的包名不同，
     * 那个路径根本不存在，于是：
     *
     *     $ clear
     *     terminals database is inaccessible
     *
     * vim / top / less 之类全屏程序也全是同一个错。这里内置一套（40 个常用条目，
     * 约 100 KB，来自 Termux 的 ncurses 包），装到 files/usr/share/terminfo，
     * 再由 ShellRunner 用 TERMINFO_DIRS 指过去。
     */
    fun installTerminfo(context: Context): File {
        val target = File(context.filesDir, "usr/share/terminfo").apply { mkdirs() }
        copyAssetDir(context, "terminfo", target)
        return target
    }

    /**
     * usr/bin 里的命令 ← jniLibs 里的原生产物。
     *
     * 只有「本体就是一个可执行 ELF」的产物才能这样软链：内核 exec 软链时读到的是
     * ELF 头，直接跑起来。反例是 libgunzip.so —— 它其实是 Termux 的 bash 脚本，
     * 首行 shebang 写死 `/data/data/com.termux/files/usr/bin/bash`，在我们的包名里
     * 那个路径不存在，软链成 `usr/bin/gunzip` 只会得到 "No such file or directory"。
     * gunzip 一律交给 gzip 本体按 argv[0] 分流（GNU gzip 自带这个行为）。
     *
     * 这份表漏一条，对应命令就在终端里"凭空消失"——.so 明明在 APK 里，却没人能调用。
     */
    private val TOOL_LINKS = linkedMapOf(
        "bash" to "libbash.so",
        "sh" to "libbash.so",
        "node" to "libnode.so",
        "tar" to "libtar.so",
        "gzip" to "libgzip.so",
        "gunzip" to "libgzip.so",
        "git" to "libgit.so",
        "clear" to "libclear.so",
        "find" to "libfind.so",
        "grep" to "libgrep.so",
        "ps" to "libps.so",
        "sed" to "libsed.so",
        "which" to "libwhich.so",
        "xargs" to "libxargs.so"
    )

    fun createSymlinks(context: Context) {
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val usrBin = File(context.filesDir, "usr/bin").apply { mkdirs() }

        // 上一版可能链过某个产物、这一版又不存在了：先清掉悬空软链，
        // 否则终端里留下一个执行就报 "No such file or directory" 的死命令。
        usrBin.listFiles()?.forEach { f ->
            if (java.nio.file.Files.isSymbolicLink(f.toPath()) && !f.exists()) {
                runCatching { f.delete() }
            }
        }

        // 单引号包裹：nativeLibraryDir 理论上不含空格，但包名/路径出意外时不该炸整条脚本
        val script = TOOL_LINKS.mapNotNull { (cmd, lib) ->
            val src = File(nativeDir, lib)
            if (!src.isFile) return@mapNotNull null
            "ln -sf '${src.absolutePath}' '${File(usrBin, cmd).absolutePath}'"
        }.joinToString("\n")

        if (script.isNotEmpty()) ShellRunner.runBash(context, script)
    }

    private fun copyAssetDir(context: Context, assetDir: String, targetDir: File) {
        val assets = context.assets.list(assetDir) ?: return
        for (name in assets) {
            val src = if (assetDir.isEmpty()) name else "$assetDir/$name"
            val sub = context.assets.list(src)
            val out = File(targetDir, name)
            if (sub != null && sub.isNotEmpty()) {
                out.mkdirs()
                copyAssetDir(context, src, out)
            } else {
                if (out.exists() && out.length() > 0) continue
                context.assets.open(src).use { input ->
                    out.outputStream().use { output -> input.copyTo(output) }
                }
                out.setExecutable(true)
            }
        }
    }
}