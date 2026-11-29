# 插件 SDK

插件就是一个 `.jar`，丢进 `files/plugins/`（App 私有目录下的 `plugins/`）后重启 App 即生效。
内置的「网络代理」「Git 身份」两个模块走的是完全相同的接口，可以直接当示例读。

## 1. 最小插件

```kotlin
package com.example.hello

import com.example.termuxvscode.plugin.HostPlugin
import com.example.termuxvscode.plugin.PluginContext
import com.example.termuxvscode.plugin.PluginSetting

class HelloPlugin : HostPlugin() {
    override val id      = "com.example.hello"   // 全局唯一
    override val name    = "示例插件"
    override val version = "1.0"
    override val description = "在终端里注入一个环境变量"
    override val builtin = false                  // 外部插件必须写 false

    override fun settings(ctx: PluginContext) = listOf(
        PluginSetting(
            key = "greeting",
            title = "问候语",
            summary = "会以 HELLO 环境变量注入终端",
            type = PluginSetting.Type.TEXT,
            value = ctx.getString("greeting", "hi").orEmpty()
        )
    )

    override fun contributeEnv(ctx: PluginContext): Map<String, String> =
        mapOf("HELLO" to ctx.getString("greeting", "hi").orEmpty())
}
```

打包要求：

1. 编译成 `classes.dex`（`d8 --output . HelloPlugin.class ...`，或直接把 jar 里的 class 用 d8 转成 dex）；
2. jar 根目录放 `META-INF/plugin.properties`：

```
main=com.example.hello.HelloPlugin
```

3. 不要把 SPI 打进自己的包里——宿主的 classloader 是父加载器，`HostPlugin` 由 App 提供。

## 2. 能拿到什么（`PluginContext`）

| 成员 | 说明 |
| --- | --- |
| `appContext` | application context |
| `dataDir` | `files/plugin-data/{id}`，插件私有目录，卸载即删 |
| `log(msg)` | 写 logcat + 宿主插件页日志 |
| `toast(msg)` | 主线程轻提示 |
| `runShell(script)` | 用宿主 bash 跑脚本，`PATH`/`LD_LIBRARY_PATH` 与终端一致 |
| `langDirs()` | 当前已安装的语言包目录 |
| `getString/putString` | 插件自己的配置（`SharedPreferences` 按 id 隔离） |

## 3. 生命周期

```
onLoad(ctx)          加载后立即调用（此时可能还没启用）
onEnable(ctx)        启用时
onDisable(ctx)       停用时
contributeEnv(ctx)   每次启动子进程时调用，返回要注入的环境变量
settings(ctx)        返回设置项声明，宿主负责渲染
onSettingChanged()   用户改设置
onAction()           ACTION 型设置（按钮）被点击
```

所有回调都在宿主捕获异常的 `runCatching` 里跑，插件抛错只会让自己不可用，不会拖垮 App。
`contributeEnv` 内部再调 `runShell` 会被递归护栏拦掉一层（返回空表），需要外部命令时请在
`onEnable` 里跑。

## 4. 设置项渲染

`PluginSetting.Type`：

- `TOGGLE` —— 开关，值 `"true"` / `"false"`
- `TEXT` —— 单行文本框
- `CHOICE` —— 点击轮换 `options`，值为当前项字符串
- `ACTION` —— 按钮，点击走 `onAction(ctx, key)`

宿主不提供自定义 View 通道：界面统一，插件只提供语义。这样系统升级时插件不会碎。

## 5. 已内置的插件

- `builtin.proxy` 网络代理：一次注入 `HTTP(S)_PROXY` / `all_proxy` / `no_proxy`，pip、git、npm 全部受益
- `builtin.git` Git 身份：写入 `user.name` / `user.email` / `init.defaultBranch`，手机上没有 `~/.gitconfig` 时省事
