package com.example.termuxvscode

import android.content.Context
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
            put("GIT_SSL_CAINFO", File(context.filesDir, "etc/cert.pem").absolutePath)
            put("SSL_CERT_FILE", File(context.filesDir, "etc/cert.pem").absolutePath)

            // 编译期搜索路径：装了带 include/ 与 lib/ 的语言包（如 clang 工具链）后，
            // 用户敲 `clang hello.c` 就能直接编，不必自己记 -I/-L。
            buildIncludePath(context).takeIf { it.isNotEmpty() }?.let { put("CPATH", it) }
            buildLibraryPath(context).takeIf { it.isNotEmpty() }?.let { put("LIBRARY_PATH", it) }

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
     * 除了 `include/` 本身，还要带上 `include/c++/v1` —— Termux 的 clang 把标准库头文件
     * 放在 libc++ 的 v1 目录下，而 CPATH 的语义是「在这里按名字直接找 <iostream>」，
     * 只给 `include/` 的话 `#include <iostream>` 一定 fatal error: file not found。
     */
    fun buildIncludePath(context: Context): String =
        discoverLangDirs(context)
            .flatMap { dir ->
                listOf("include", "include/c++/v1").map { File(dir, it) }
            }
            .filter(File::isDirectory)
            .map(File::getAbsolutePath)
            .joinToString(":")

    /** 所有语言包的 lib/（LIBRARY_PATH） */
    fun buildLibraryPath(context: Context): String =
        discoverLangDirs(context)
            .mapNotNull { File(it, "lib").takeIf(File::isDirectory)?.absolutePath }
            .joinToString(":")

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
