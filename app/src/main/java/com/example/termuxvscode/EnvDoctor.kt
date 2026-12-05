package com.example.termuxvscode

import android.content.Context
import java.io.File

/**
 * 运行环境自检。
 *
 * 对应 docs/android-linux-runtime-prompt.md 末尾的验收清单：那几条「在真机上一条条敲」
 * 的命令，这里按同样的判据自动跑一遍。手机上没有 adb，排障最缺的就是这个 ——
 * 用户报「clear 报错」「find 找不到」时，先让他跑一次自检，能直接定位到是哪一层坏了：
 *
 *   1. bash 起不来        → jniLibs 没释放 / useLegacyPackaging 没开
 *   2. usr/bin 缺命令     → 软链表漏了（.so 在 APK 里但没人链）
 *   3. terminfo 报错      → TERMINFO_DIRS 没指对 / 条目没解压
 *   4. 私有目录不可执行   → targetSdk 太高，被 SELinux 域禁了 exec
 *   5. 动态链接失败       → LD_LIBRARY_PATH 缺项或 DT_RUNPATH 写死 Termux 路径
 *   6. 环境变量缺项       → PREFIX / LD_LIBRARY_PATH / TERMINFO_DIRS
 *
 * 第 6 条「杀进程重进，文件还在」没法在一次进程里验证，留给用户手动确认。
 */
object EnvDoctor {

    data class Check(val name: String, val ok: Boolean, val detail: String)

    data class Report(val checks: List<Check>, val raw: String) {
        val passed: Int get() = checks.count { it.ok }
        val total: Int get() = checks.size

        fun toText(): String = buildString {
            appendLine("TermuxVSCode 环境自检")
            appendLine("时间：${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())}")
            appendLine("结果：$passed/$total 通过")
            appendLine()
            checks.forEach { c ->
                appendLine("${if (c.ok) "[PASS]" else "[FAIL]"} ${c.name}")
                if (c.detail.isNotBlank()) c.detail.lineSequence().forEach { appendLine("       $it") }
            }
            appendLine()
            appendLine("手动确认：杀掉 App 再进来，${'$'}HOME 里自检时创建的文件是否还在。")
            appendLine()
            appendLine("── 原始输出 ──")
            append(raw)
        }
    }

    /** 自检时写进 $HOME 的探针，顺便验证私有目录可写 */
    private const val EXEC_PROBE = ".doctor-exec.sh"

    fun run(context: Context): Report {
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val prefix = File(context.filesDir, "usr")
        val usrBin = File(prefix, "bin")
        val checks = mutableListOf<Check>()
        val raw = StringBuilder()

        fun shell(script: String): ShellRunner.Result =
            ShellRunner.runBash(context, script).also {
                raw.appendLine("$ $script")
                raw.appendLine(it.output.trimEnd())
                raw.appendLine("(exit ${it.exitCode})")
                raw.appendLine()
            }

        // 1. bash 本体：三条路径（jniLibs 释放、exec 权限、PATH）一次全覆盖
        val bash = shell("echo DOCTOR_BASH_OK")
        checks += Check(
            "bash 可执行",
            bash.exitCode == 0 && bash.output.contains("DOCTOR_BASH_OK"),
            bash.output.trim().take(300)
        )

        // 2. usr/bin 软链：每个 .so 都要有对应命令，缺一个就是终端里少一条命令
        val expected = listOf(
            "bash", "sh", "node", "tar", "gzip", "gunzip", "git",
            "clear", "find", "grep", "ps", "sed", "which", "xargs"
        )
        val ls = shell("ls '${usrBin.absolutePath}'")
        val present = ls.output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val missing = expected.filterNot { it in present }
        checks += Check(
            "usr/bin 软链齐全",
            ls.exitCode == 0 && missing.isEmpty(),
            if (missing.isEmpty()) "共 ${present.size} 条：${present.sorted().joinToString(" ")}"
            else "缺少：${missing.joinToString(" ")}"
        )

        // 3. terminfo：clear 是这条链路上最敏感的程序（ncurses 编译期路径写死）
        val clear = shell("clear >/dev/null 2>&1; echo DOCTOR_CLEAR_STATUS=${'$'}?")
        val clearStatus = clear.output.substringAfter("DOCTOR_CLEAR_STATUS=", "?").trim()
        val clearOk = clearStatus == "0"
        checks += Check(
            "terminfo 可用（clear）",
            clearOk,
            if (clearOk) "退出码 0" else "退出码 $clearStatus；报 terminals database is inaccessible 即 TERMINFO_DIRS 未命中"
        )

        // 4. 私有目录可执行：targetSdk>=29 时 files/ 被 SELinux 禁 exec，chmod 也救不回来
        val probe = File(context.filesDir, EXEC_PROBE)
        val probeWrite = runCatching {
            probe.writeText("#!/system/bin/sh\necho DOCTOR_EXEC_OK\n")
            probe.setExecutable(true)
        }
        val exec = if (probeWrite.isSuccess) {
            shell("'${probe.absolutePath}'")
        } else {
            ShellRunner.Result(-1, "写入探针失败：${probeWrite.exceptionOrNull()?.message}")
        }
        probe.delete()
        checks += Check(
            "私有目录可执行",
            exec.exitCode == 0 && exec.output.contains("DOCTOR_EXEC_OK"),
            exec.output.trim().take(300).ifBlank { "退出码 ${exec.exitCode}" }
        )

        // 5. 动态链接：直接 exec 一个 ELF（不经过 bash 解释），能跑说明 .so 依赖解析成功
        val grep = shell("'${File(usrBin, "grep").absolutePath}' --version 2>&1 | head -1")
        val linkOk = grep.exitCode == 0 && grep.output.contains("grep", ignoreCase = true) &&
            !grep.output.contains("CANNOT LINK EXECUTABLE")
        checks += Check(
            "原生二进制动态链接",
            linkOk,
            grep.output.trim().take(300)
        )

        // 6. 环境变量：缺 PREFIX 会找不到 Termux 布局，缺 LD_LIBRARY_PATH 会加载不到库
        val envScript = """
            echo "DOCTOR_PREFIX=${'$'}PREFIX"
            echo "DOCTOR_LDP=${'$'}LD_LIBRARY_PATH"
            echo "DOCTOR_TERMDIRS=${'$'}TERMINFO_DIRS"
            echo "DOCTOR_HOME=${'$'}HOME"
        """.trimIndent()
        val env = shell(envScript)
        val prefixOut = env.output.lineSequence().firstOrNull { it.startsWith("DOCTOR_PREFIX=") }
            ?.removePrefix("DOCTOR_PREFIX=")?.trim().orEmpty()
        val ldp = env.output.lineSequence().firstOrNull { it.startsWith("DOCTOR_LDP=") }
            ?.removePrefix("DOCTOR_LDP=")?.trim().orEmpty()
        val termdirs = env.output.lineSequence().firstOrNull { it.startsWith("DOCTOR_TERMDIRS=") }
            ?.removePrefix("DOCTOR_TERMDIRS=")?.trim().orEmpty()
        val home = env.output.lineSequence().firstOrNull { it.startsWith("DOCTOR_HOME=") }
            ?.removePrefix("DOCTOR_HOME=")?.trim().orEmpty()
        val envProblems = buildList {
            if (prefixOut != prefix.absolutePath) add("PREFIX=$prefixOut（应为 ${prefix.absolutePath}）")
            if (!ldp.contains(File(prefix, "lib").absolutePath)) add("LD_LIBRARY_PATH 缺 ${prefix}/lib")
            if (!ldp.contains(nativeDir.absolutePath)) add("LD_LIBRARY_PATH 缺 nativeLibraryDir")
            if (!termdirs.contains(File(prefix, "share/terminfo").absolutePath)) {
                add("TERMINFO_DIRS 缺 ${prefix}/share/terminfo")
            }
            if (home != context.filesDir.absolutePath) add("HOME=$home")
        }
        checks += Check(
            "环境变量",
            envProblems.isEmpty(),
            if (envProblems.isEmpty()) "PREFIX / LD_LIBRARY_PATH / TERMINFO_DIRS / HOME 均正确"
            else envProblems.joinToString("；")
        )

        return Report(checks, raw.toString())
    }
}
