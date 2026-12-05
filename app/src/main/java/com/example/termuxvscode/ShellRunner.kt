package com.example.termuxvscode

import android.content.Context
import android.os.Build
import com.example.termuxvscode.plugin.PluginManager
import java.io.File

/**
 * 终端执行器。
 *
 * 环境变量**每次启动进程时重新扫描** langs/，因此用户装 / 卸语言包后无需改代码：
 *   · PATH             ← 所有 langs/{id}/bin
 *   · LD_LIBRARY_PATH  ← 所有 langs/{id}/lib
 *   · PYTHONHOME       ← 动态识别（lib/python3.x 或 bin/python3*）
 * 唯一需要的是重启 code-server 进程（它 spawn 的终端继承服务进程的环境）。
 */
object ShellRunner {
    data class Result(val exitCode: Int, val output: String)

    /**
     * 列出 langs/ 下所有合格的语言目录（必须含 bin/）。
     * 这是"动态刷新"的唯一事实来源——不硬编码任何语言名。
     */
    fun discoverLangDirs(context: Context): List<File> {
        val langsDir = File(context.filesDir, "langs")
        if (!langsDir.isDirectory) return emptyList()
        return langsDir.listFiles()
            ?.filter { it.isDirectory && File(it, "bin").isDirectory }
            ?.sortedBy { it.name }
            ?: emptyList()
    }

    private fun buildPath(context: Context, nativeDir: String, usrBin: String): String {
        val pathList = mutableListOf<String>()

        // 用户安装的语言包优先，这样 python3 会覆盖系统 /system/bin 里的同名命令
        discoverLangDirs(context).forEach { pathList.add(File(it, "bin").absolutePath) }

        pathList.add(usrBin)
        pathList.add(nativeDir)
        pathList.add("/system/bin")
        pathList.add("/system/xbin")

        return pathList.distinct().joinToString(":")
    }

    private fun buildLdPath(context: Context, nativeDir: String, usrLib: String): String {
        val libPathList = mutableListOf<String>()
        libPathList.add(usrLib)
        libPathList.add(nativeDir)

        discoverLangDirs(context).forEach { langDir ->
            File(langDir, "lib").takeIf { it.isDirectory }?.let { libPathList.add(it.absolutePath) }
        }

        return libPathList.distinct().joinToString(":")
    }

    /**
     * 动态识别 Python 根目录（即 PYTHONHOME）。
     * 判据二选一：
     *   1. lib/python3.x 存在（标准安装布局）
     *   2. bin/python3* 存在（精简包可能没有完整 stdlib 目录）
     */
    private fun detectPythonHome(context: Context): String? {
        for (langDir in discoverLangDirs(context)) {
            val libDir = File(langDir, "lib")
            val hasStdlib = libDir.isDirectory && (libDir.listFiles()?.any {
                it.isDirectory && it.name.startsWith("python3")
            } == true)
            if (hasStdlib) return langDir.absolutePath

            val binDir = File(langDir, "bin")
            val hasPythonBin = binDir.listFiles()?.any {
                it.isFile && it.name.startsWith("python3")
            } == true
            if (hasPythonBin) return langDir.absolutePath
        }
        return null
    }

    /** lib/python3.x/site-packages，装 pip 包后能被直接 import */
    fun buildPythonPath(pythonHome: String): String {
        val libRoot = File(pythonHome, "lib")
        val versioned = libRoot.listFiles()?.firstOrNull {
            it.isDirectory && it.name.startsWith("python3")
        } ?: return libRoot.absolutePath

        val parts = mutableListOf(libRoot.absolutePath, versioned.absolutePath)
        File(versioned, "site-packages").takeIf { it.isDirectory }?.let { parts.add(it.absolutePath) }
        return parts.joinToString(":")
    }

    private fun buildProcessBuilder(context: Context, script: String): ProcessBuilder {
        val nativeDir = context.applicationInfo.nativeLibraryDir
        val prefix    = File(context.filesDir, "usr")
        val usrLib    = File(prefix, "lib").absolutePath
        val usrBin    = File(prefix, "bin").absolutePath
        val bash      = File(nativeDir, "libbash.so").absolutePath

        val pb = ProcessBuilder(bash, "-lc", script)
        pb.directory(context.filesDir)
        pb.redirectErrorStream(true)

        val dynamicPath = buildPath(context, nativeDir, usrBin)
        val dynamicLdPath = buildLdPath(context, nativeDir, usrLib)
        val pythonHome = detectPythonHome(context)

        pb.environment().apply {
            put("LD_LIBRARY_PATH", dynamicLdPath)
            put("HOME", context.filesDir.absolutePath)
            put("PREFIX", prefix.absolutePath)
            put("PATH", dynamicPath)
            put("TMPDIR", context.cacheDir.absolutePath)
            // 终端类型：不设的话部分程序（less / top / git 的分页器）会按 dumb 处理，
            // 退化成一次吐完的纯文本；code-server 自己的终端会再覆盖一遍，这里是兜底。
            put("TERM", "xterm-256color")
            put("GIT_SSL_CAINFO", File(context.filesDir, "etc/cert.pem").absolutePath)
            put("SSL_CERT_FILE", File(context.filesDir, "etc/cert.pem").absolutePath)

            // 编译期搜索路径：装了带 include/ 与 lib/ 的语言包（如 clang 工具链）后，
            // 用户敲 `clang hello.c` 就能直接编，不必自己记 -I/-L。
            buildIncludePath(context).takeIf { it.isNotEmpty() }?.let { put("CPATH", it) }
            buildLibraryPath(context).takeIf { it.isNotEmpty() }?.let { put("LIBRARY_PATH", it) }

            // terminfo：Termux 的 ncurses 把路径写死成 /data/data/com.termux/files/usr/share/terminfo，
            // 我们的包名不同，不告诉它就会 `clear` → "terminals database is inaccessible"。
            put("TERMINFO_DIRS", buildTerminfoDirs(context))

            if (pythonHome != null) {
                put("PYTHONHOME", pythonHome)
                put("PYTHONPATH", buildPythonPath(pythonHome))
            }

            // 插件贡献的环境变量（代理 / TZ / LANG …）。
            // 计算期间设了 guard，插件在 contributeEnv 里再调 runShell 不会无限递归。
            if (!PluginManager.withinEnvComputation()) {
                runCatching { PluginManager.env(context) }
                    .getOrDefault(emptyMap())
                    .forEach { (k, v) -> put(k, v) }
            }
        }
        return pb
    }

    /**
     * 所有语言包的 include/（CPATH）。
     *
     * **顺序是语义的一部分，不能随手调换：`include/c++/v1` 必须排在 `include/` 之前。**
     *
     * libc++ 把每个 C 头都包了一层同名 wrapper（`include/c++/v1/errno.h`、`stdio.h`…），
     * wrapper 用 `_LIBCPP_ERRNO_H` 这类守卫标记自己已被包含，再 `#include_next` 回落到
     * bionic 的真身。`<cerrno>` 之类的头会检查这个守卫：
     *
     *     #ifndef _LIBCPP_ERRNO_H
     *     #   error <cerrno> tried including <errno.h> but didn't find libc++'s <errno.h> ...
     *
     * 一旦 `include/` 排在前面，`<errno.h>` 直接命中 bionic 版本，守卫永远不成立，
     * `#include <iostream>` 就会连锁报出十个 `#error`。
     *
     * 同时 libc++ 的 `__config` 把 C++ 专属内容全包在 `#ifdef __cplusplus` 里，C 模式下
     * 这些 wrapper 退化成纯 `#include_next`，所以前置对 `clang hello.c` 没有副作用。
     */
    fun buildIncludePath(context: Context): String {
        val dirs = discoverLangDirs(context)
        // 两轮拼接而不是逐个语言包交替，避免包 A 的 include/ 插到包 B 的 c++/v1 前面
        val cxx = dirs.map { File(it, "include/c++/v1") }.filter(File::isDirectory)
        // 架构目录排在 include/ 之前：万一 include/asm 还是指错架构的旧软链，也能被盖住
        val arch = dirs.mapNotNull { archIncludeDir(File(it, "include")) }
        val c = dirs.map { File(it, "include") }.filter(File::isDirectory)
        return (cxx + arch + c).map(File::getAbsolutePath).joinToString(":")
    }

    /**
     * 设备 ABI 对应的 bionic 架构头目录前缀。
     *
     * 语言包里同时带着 aarch64 / arm / i686 / riscv64 / x86_64 五套内核 uapi 头，
     * 只能按当前设备挑一套 —— 挑错了会直接炸在结构体定义上：
     * riscv64 的 `asm/ptrace.h` 定义 `user_regs_struct`，aarch64 的没有，
     * 拿错了就会和 bionic 的 `sys/user.h` 重复定义冲突。
     */
    private fun abiPrefixes(): List<String> = Build.SUPPORTED_ABIS.mapNotNull {
        when (it) {
            "arm64-v8a" -> "aarch64"
            "armeabi-v7a", "armeabi" -> "arm"
            "x86" -> "i686"
            "x86_64" -> "x86_64"
            "riscv64" -> "riscv64"
            else -> null
        }
    }

    /** include/ 下与当前设备 ABI 匹配的架构头目录（`include/aarch64-linux-android/` 这种） */
    fun archIncludeDir(include: File): File? {
        if (!include.isDirectory) return null
        val subs = include.listFiles()
            ?.filter { it.isDirectory && it.name.endsWith("-linux-android") }
            ?: return null
        for (p in abiPrefixes()) {
            subs.firstOrNull { it.name.startsWith("$p-") }?.let { return it }
        }
        return null
    }

    /** 所有语言包的 lib/（LIBRARY_PATH） */
    fun buildLibraryPath(context: Context): String =
        discoverLangDirs(context)
            .mapNotNull { File(it, "lib").takeIf(File::isDirectory)?.absolutePath }
            .joinToString(":")

    /**
     * terminfo 搜索路径（TERMINFO_DIRS）。
     *
     * ncurses 编译期把默认路径写死成 Termux 的 `$PREFIX/share/terminfo`。我们包名不同，
     * 那个目录不存在，于是 `clear` 直接报 "terminals database is inaccessible"，
     * vim / top / less 这些全屏程序同理。
     *
     * 注意语义：**一旦设置了 TERMINFO_DIRS，编译期的默认路径会被整体替换**，
     * 所以要把所有可能的位置一并列出来，而不是只给一个。
     */
    fun buildTerminfoDirs(context: Context): String = buildList {
        // 1. App 内置（assets/terminfo → files/usr/share/terminfo），保证基本可用
        add(File(context.filesDir, "usr/share/terminfo").absolutePath)
        // 2. 语言包自带的
        discoverLangDirs(context).forEach { add(File(it, "share/terminfo").absolutePath) }
        // 3. 少数 ROM 会给系统自带一份
        add("/system/usr/share/terminfo")
    }.joinToString(":")

    fun runBash(context: Context, script: String): Result {
        val pb = buildProcessBuilder(context, script)
        return try {
            val p = pb.start()
            val out = p.inputStream.bufferedReader().readText()
            Result(p.waitFor(), out)
        } catch (e: Exception) {
            Result(-1, "EXCEPTION: ${e.message}\n${e.stackTraceToString()}")
        }
    }

    fun runBashBackground(context: Context, script: String): Process {
        val pb = buildProcessBuilder(context, script)
        return pb.start()
    }

    /** 供 UI 展示当前注入的语言环境（调试用） */
    fun envSummary(context: Context): String {
        val dirs = discoverLangDirs(context)
        if (dirs.isEmpty()) return "langs/ 下暂无语言包"
        val py = detectPythonHome(context)
        return buildString {
            append("语言包 ${dirs.size} 个：")
            append(dirs.joinToString(", ") { it.name })
            if (py != null) append("（PYTHONHOME=${File(py).name}）")
        }
    }
}
