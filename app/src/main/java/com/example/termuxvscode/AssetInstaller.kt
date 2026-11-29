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

    fun createSymlinks(context: Context) {
        val nativeDir = context.applicationInfo.nativeLibraryDir
        val usrBin = File(context.filesDir, "usr/bin").apply { mkdirs() }
        
        val script = """
            ln -sf $nativeDir/libbash.so $usrBin/bash
            ln -sf $nativeDir/libbash.so $usrBin/sh
            ln -sf $nativeDir/libnode.so $usrBin/node
            ln -sf $nativeDir/libtar.so  $usrBin/tar
            ln -sf $nativeDir/libgzip.so $usrBin/gzip
            ln -sf $nativeDir/libgzip.so $usrBin/gunzip
            ln -sf $nativeDir/libgit.so  $usrBin/git
        """.trimIndent()
        ShellRunner.runBash(context, script)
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