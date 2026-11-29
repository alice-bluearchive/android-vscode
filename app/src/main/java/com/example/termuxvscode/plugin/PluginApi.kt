package com.example.termuxvscode.plugin

import android.content.Context
import java.io.File

/**
 * 插件 SPI（服务提供接口）。
 *
 * 设计目标：让「开发者写一个 jar 丢进 files/plugins/ 就能扩展这个 App」成立，
 * 同时让内置功能也走同一套接口——这样内置插件就是最好的示例代码。
 *
 * 三条硬约束：
 *  1. 插件拿不到任何未在 [PluginContext] 暴露的能力，宿主控制面尽量窄；
 *  2. 所有回调都在主线程或明确的后台线程上调用，插件内部自己负责切线程；
 *  3. 插件抛出的任何异常都被 [PluginManager] 捕获并记日志，不允许拖垮宿主。
 */
interface PluginContext {
    /** Android 上下文（application context） */
    val appContext: Context

    /** 插件私有目录：files/plugin-data/{id}，卸载插件时一并清理 */
    val dataDir: File

    /** 插件日志，会进入宿主「插件」页的日志区 */
    fun log(msg: String)

    /** 轻提示 */
    fun toast(msg: String)

    /** 以宿主的 bash 环境执行一段脚本（PATH / LD_LIBRARY_PATH 与终端一致） */
    fun runShell(script: String): ShellResult

    /** 当前装好的语言包目录 */
    fun langDirs(): List<File>

    /** 读插件自己的配置（按插件 id 隔离） */
    fun getString(key: String, def: String? = null): String?

    /** 写插件自己的配置；value 为 null 表示删除 */
    fun putString(key: String, value: String?)
}

data class ShellResult(val exitCode: Int, val output: String)

/** 插件声明式设置项：由宿主渲染，插件不碰 UI 框架 */
data class PluginSetting(
    val key: String,
    val title: String,
    val summary: String = "",
    val type: Type = Type.TOGGLE,
    val value: String = "",
    val options: List<String> = emptyList()
) {
    enum class Type { TOGGLE, TEXT, CHOICE, ACTION }
}

/**
 * 插件基类。只有 [id] 和 [name] 是必填的，其余按需覆写。
 */
abstract class HostPlugin {
    /** 全局唯一，建议反向域名式：com.example.myplugin */
    abstract val id: String
    abstract val name: String

    open val description: String = ""
    open val version: String = "1.0"
    open val author: String = ""

    /** 随 App 发布的插件（不来自 files/plugins/） */
    open val builtin: Boolean = true

    open fun onLoad(ctx: PluginContext) {}
    open fun onEnable(ctx: PluginContext) {}
    open fun onDisable(ctx: PluginContext) {}

    /** 设置项列表，宿主渲染成「配置」页 */
    open fun settings(ctx: PluginContext): List<PluginSetting> = emptyList()

    /** 设置项变更（TOGGLE / TEXT / CHOICE），插件据此落盘或生效 */
    open fun onSettingChanged(ctx: PluginContext, setting: PluginSetting, value: String) {}

    /** 设置项里 type == ACTION 的按钮被点击 */
    open fun onAction(ctx: PluginContext, key: String) {}

    /**
     * 追加到「宿主启动的所有子进程」的环境变量。
     *
     * 这是插件最有用的一条通道：注入代理、追加 PATH、设置 TZ / LANG 之类，
     * 终端、编译、pip 全部生效，不需要用户自己去改 profile。
     */
    open fun contributeEnv(ctx: PluginContext): Map<String, String> = emptyMap()
}
