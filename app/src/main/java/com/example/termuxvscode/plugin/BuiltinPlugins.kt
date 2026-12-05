package com.example.termuxvscode.plugin

import com.example.termuxvscode.EnvDoctor
import java.io.File
import kotlin.concurrent.thread

/**
 * 随 App 发布的内置插件。
 *
 * 它们与外部插件走完全相同的接口——既是开箱可用的功能，
 * 也是开发者写自己插件时最短的参考实现（见 docs/plugin-sdk.md）。
 */
object BuiltinPlugins {
    fun all(): List<HostPlugin> = listOf(ProxyPlugin(), GitConfigPlugin(), EnvDoctorPlugin())
}

/**
 * 统一注入代理。
 *
 * 为什么做成插件：国内网络下 pip / git / npm 经常需要走本机代理，
 * 而每个工具认的环境变量名还不一样（大小写各一套）。集中注入一次，
 * 终端里所有命令都跟着生效，用户不用去改 profile。
 */
class ProxyPlugin : HostPlugin() {
    override val id = "builtin.proxy"
    override val name = "网络代理"
    override val description = "给终端、pip、git、code-server 统一注入 HTTP(S)_PROXY"
    override val version = "1.0"

    override fun settings(ctx: PluginContext) = listOf(
        PluginSetting(
            key = "proxy",
            title = "代理地址",
            summary = "例如 http://127.0.0.1:7890，留空表示不使用代理",
            type = PluginSetting.Type.TEXT,
            value = ctx.getString("proxy", "").orEmpty()
        ),
        PluginSetting(
            key = "noproxy",
            title = "直连排除",
            summary = "本机地址默认直连",
            type = PluginSetting.Type.TEXT,
            value = ctx.getString("noproxy", "localhost,127.0.0.1,::1").orEmpty()
        )
    )

    override fun contributeEnv(ctx: PluginContext): Map<String, String> {
        val proxy = ctx.getString("proxy", "")?.trim().orEmpty()
        if (proxy.isEmpty() || !proxy.contains("://")) return emptyMap()
        val no = ctx.getString("noproxy", "localhost,127.0.0.1,::1").orEmpty()
        return mapOf(
            "http_proxy" to proxy,
            "https_proxy" to proxy,
            "HTTP_PROXY" to proxy,
            "HTTPS_PROXY" to proxy,
            "all_proxy" to proxy,
            "ALL_PROXY" to proxy,
            "no_proxy" to no,
            "NO_PROXY" to no
        )
    }

    override fun onSettingChanged(ctx: PluginContext, setting: PluginSetting, value: String) {
        if (value.isNotBlank() && !value.contains("://")) {
            ctx.toast("代理地址需要带协议，例如 http://127.0.0.1:7890")
        } else {
            ctx.toast("已保存，重启服务后对所有终端生效")
        }
    }
}

/**
 * Git 身份一键配置。
 *
 * 手机上没有 ~/.gitconfig，第一次 commit 必定因为 identity 报错，
 * 这里把「名字 / 邮箱 / 默认分支」收成三个输入框 + 一个按钮。
 */
class GitConfigPlugin : HostPlugin() {
    override val id = "builtin.git"
    override val name = "Git 身份"
    override val description = "写入全局 user.name / user.email 与默认分支名"
    override val version = "1.0"

    override fun settings(ctx: PluginContext) = listOf(
        PluginSetting(
            key = "name", title = "用户名", summary = "git commit 的作者名",
            type = PluginSetting.Type.TEXT,
            value = ctx.getString("name", "").orEmpty()
        ),
        PluginSetting(
            key = "email", title = "邮箱", summary = "git commit 的作者邮箱",
            type = PluginSetting.Type.TEXT,
            value = ctx.getString("email", "").orEmpty()
        ),
        PluginSetting(
            key = "branch", title = "默认分支", summary = "新仓库的初始分支名",
            type = PluginSetting.Type.TEXT,
            value = ctx.getString("branch", "main").orEmpty()
        ),
        PluginSetting(
            key = "apply", title = "写入 git 配置",
            summary = "执行 git config --global",
            type = PluginSetting.Type.ACTION
        )
    )

    override fun onAction(ctx: PluginContext, key: String) {
        if (key != "apply") return
        val name = ctx.getString("name", "").orEmpty().trim()
        val email = ctx.getString("email", "").orEmpty().trim()
        val branch = ctx.getString("branch", "main").orEmpty().trim().ifBlank { "main" }
        if (name.isEmpty() || email.isEmpty()) {
            ctx.toast("请先填写用户名和邮箱")
            return
        }
        val script = """
            git config --global user.name ${quote(name)}
            git config --global user.email ${quote(email)}
            git config --global init.defaultBranch ${quote(branch)}
            echo "GITOK $(git config --global user.name) <$(git config --global user.email)> $(git config --global init.defaultBranch)"
        """.trimIndent()

        val r = ctx.runShell(script)
        val out = r.output.trim()
        if (r.exitCode == 0 && out.contains("GITOK")) {
            ctx.toast("已写入：${out.substringAfter("GITOK").trim()}")
        } else {
            ctx.toast("写入失败：" + out.take(160).ifBlank { "退出码 ${r.exitCode}" })
        }
        ctx.log(out)
    }

    /** 单引号包裹，内部单引号按 POSIX 规则转义 */
    private fun quote(s: String): String = "'" + s.replace("'", "'\\''") + "'"
}

/**
 * 运行环境自检。
 *
 * 把 docs/android-linux-runtime-prompt.md 的验收清单做成按钮：手机上没有 adb，
 * 用户遇到「命令找不到」「clear 报错」「Permission denied」时，点一下就能知道
 * 坏在哪一层（jniLibs 释放 / 软链 / terminfo / exec 权限 / 动态链接 / 环境变量）。
 *
 * 结果写进 files/env-doctor.log，方便拷出来贴给开发者；同一条也不断在 logcat 里。
 */
class EnvDoctorPlugin : HostPlugin() {
    override val id = "builtin.doctor"
    override val name = "环境自检"
    override val description = "逐项验证 bash、usr/bin 软链、terminfo、私有目录可执行、动态链接"
    override val version = "1.0"

    override fun settings(ctx: PluginContext) = listOf(
        PluginSetting(
            key = "run",
            title = "运行自检",
            summary = "约 2 秒，结果写入 files/env-doctor.log",
            type = PluginSetting.Type.ACTION
        )
    )

    override fun onAction(ctx: PluginContext, key: String) {
        if (key != "run") return
        ctx.toast("正在自检…")
        // runShell 是阻塞的，插件自己负责切线程（SPI 的约定）
        thread(name = "EnvDoctor") {
            val report = runCatching { EnvDoctor.run(ctx.appContext) }.getOrElse { t ->
                ctx.toast("自检失败：${t.message}")
                return@thread
            }
            val logFile = File(ctx.appContext.filesDir, "env-doctor.log")
            runCatching { logFile.writeText(report.toText()) }

            report.checks.forEach {
                ctx.log("${if (it.ok) "PASS" else "FAIL"} ${it.name} — ${it.detail}")
            }
            ctx.toast("自检 ${report.passed}/${report.total} 通过 · 报告 files/env-doctor.log")
        }
    }
}
