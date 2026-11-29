package com.example.termuxvscode

import android.content.Context
import android.util.Log
import java.io.File
import java.net.NetworkInterface
import java.net.Socket
import java.util.Collections
import kotlin.concurrent.thread

object ServerManager {
    private var process: Process? = null
    var isRunning = false
        private set
    var isStarting = false
        private set
        
    var lastError: String = ""
        private set
    var lastLog: String = ""
        private set

    fun start(
        context: Context, 
        password: String, 
        workspace: String, 
        onLog: (String) -> Unit, 
        onReady: () -> Unit, 
        onError: (String) -> Unit
    ) {
        if (isRunning || isStarting) return
        isStarting = true
        isRunning = false
        lastError = ""
        lastLog = ""

        thread(name = "ServerManager") {
            try {
                log("1. 检查并复制依赖库...", onLog)
                AssetInstaller.installLibs(context)
                AssetInstaller.createSymlinks(context)

                // 注：这里曾经把 langs/python/bin/python3 软链到 jniLibs/libpython3_exec.so。
                // 那个存根只有 4.6 KB，内部 rpath 仍指向 /data/data/com.termux/files/usr/lib，
                // 永远不可能加载成功，反而会把真实的 python3 覆盖掉，故已删除。

                log("2. 准备检查并解压 CS.pkg...", onLog)
                val pkgFile = File(context.filesDir, "CS.pkg")
                
                var assetLength = 0L
                try {
                    context.assets.openFd("CS.pkg").use { fd ->
                        assetLength = fd.length
                    }
                } catch (e: Exception) {
                    error("读取 CS.pkg 大小失败: ${e.message}", onError)
                    return@thread
                }

                var needExtract = false
                if (!pkgFile.exists() || pkgFile.length() != assetLength) {
                    log("发现新的 CS.pkg，正在复制到私有目录...", onLog)
                    context.assets.open("CS.pkg").use { input ->
                        pkgFile.outputStream().use { output -> input.copyTo(output) }
                    }
                    needExtract = true
                }

                val codeServerDir = File(context.filesDir, "code-server")
                if (needExtract || !codeServerDir.exists() || codeServerDir.listFiles()?.isEmpty() == true) {
                    log("正在清空旧文件并重新解压...", onLog)
                    codeServerDir.deleteRecursively()
                    codeServerDir.mkdirs()
                    
                    val untar = ShellRunner.runBash(context, "tar -xzf ${pkgFile.absolutePath} -C ${codeServerDir.absolutePath} || true")
                    if (untar.exitCode != 0) {
                        log("警告：解压可能有部分硬链接失败，检查是否影响运行", onLog)
                    }
                }

                log("3. 查找启动入口...", onLog)
                // 缩放桥要在 node 起来之前写好，页面首次加载就能带脚本（幂等，重复调用无副作用）
                ZoomBridge.ensurePatched(context)
                // 老版本装的 C 包缺 include/asm（打包时软链目录丢了），这里每次启动补齐
                LanguageInstaller.repairArchIncludes(context)
                val entryJs = findEntryJs(codeServerDir)
                if (entryJs == null) {
                    error("❌ 未找到 entry.js，请确认 CS.pkg 是否解压成功！", onError)
                    return@thread
                }

                log("4. 启动 Node 进程 (HTTP)...", onLog)
                val finalWorkspace = prepareWorkspace(context, workspace, onLog)

                // 内置扩展：Open VSX 装不上/下载慢的那些，打进 APK 直接铺到扩展目录。
                // 幂等，已装过的只是几次 stat。
                runCatching {
                    ExtensionInstaller.installBuiltins(
                        context,
                        File(finalWorkspace, ".vscode-extensions"),
                        onLog
                    )
                }.onFailure { Log.w("ServerManager", "内置扩展安装失败", it) }

                val startScript = """
                    cd ${codeServerDir.absolutePath}
                    export PASSWORD="$password"
                    export SHELL="${File(context.filesDir, "usr/bin/bash").absolutePath}"
                    export EXTENSIONS_GALLERY='${resolveGallery(context, onLog)}'
                    
                    node ${entryJs.absolutePath} --bind-addr 0.0.0.0:8080 --auth password --disable-workspace-trust --extensions-dir "$finalWorkspace/.vscode-extensions" "$finalWorkspace"
                """.trimIndent()

                process = ShellRunner.runBashBackground(context, startScript)

                // 增加：实时读取 node 的输出日志（解决如果你不读，它卡在缓冲区导致超时的问题）
                val logThread = thread {
                    try {
                        process?.inputStream?.bufferedReader()?.forEachLine { line ->
                            lastLog = line
                            onLog(line)
                            Log.d("NodeServer", line)
                        }
                    } catch (_: Exception) {}
                }

                log("5. 等待 8080 端口响应...", onLog)
                var ready = false
                for (i in 1..30) {
                    Thread.sleep(1000)
                    if (process?.isAlive == false) {
                        // 等一小会，让读取日志的线程把剩余报错打完
                        Thread.sleep(500)
                        error("Node 启动崩溃！请查看上方日志。", onError)
                        return@thread
                    }
                    try {
                        val socket = Socket("127.0.0.1", 8080)
                        socket.close()
                        ready = true
                        break
                    } catch (_: Exception) {}
                }

                if (ready) {
                    log("✅ 服务已成功启动！", onLog)
                    isRunning = true
                    onReady()
                } else {
                    error("启动超时，端口未响应。请检查上方日志。", onError)
                }

            } catch (e: Throwable) {
                error("异常:\n${e.message}", onError)
            } finally {
                isStarting = false
            }
        }
    }

    private fun log(msg: String, onLog: (String) -> Unit) {
        lastLog = msg
        onLog(msg)
    }

    /**
     * 扩展市场配置。
     *
     * 默认走 Open VSX（code-server 的官方推荐源），但它有两个现实问题：
     *   1. 微软独占的扩展（C/C++、C#、Pylance、Remote 系列）不在上面，搜不到也装不了；
     *   2. CDN 在境外，国内直连经常超时 —— 表现就是「能搜到，点了下载转圈然后失败」。
     *
     * 允许用户覆盖：把自定义源写进 files/etc/gallery.json，格式与 EXTENSIONS_GALLERY 一致
     *   {"serviceUrl":"...","itemUrl":"...","resourceUrlTemplate":"..."}
     * 重启服务生效。配置文件写坏了不会导致起不来，校验不过就回退默认。
     */
    private fun resolveGallery(context: Context, onLog: (String) -> Unit): String {
        val default = """{"serviceUrl":"https://open-vsx.org/vscode/gallery",""" +
            """"itemUrl":"https://open-vsx.org/vscode/item",""" +
            """"resourceUrlTemplate":"https://open-vsx.org/vscode/universe/{publisher}/{name}/{version}/{path}"}"""

        val custom = File(context.filesDir, "etc/gallery.json")
        if (custom.isFile) {
            val raw = runCatching { custom.readText() }.getOrNull()?.trim()
            if (!raw.isNullOrBlank()) {
                val valid = runCatching {
                    org.json.JSONObject(raw).getString("serviceUrl").isNotBlank()
                }.getOrDefault(false)
                if (valid) {
                    log("扩展源：自定义（${custom.absolutePath}）", onLog)
                    // 启动脚本里用单引号包裹，JSON 里出现单引号会把 shell 弄乱
                    return raw.replace("'", "")
                }
                log("⚠️ gallery.json 缺少 serviceUrl 字段，已回退 Open VSX", onLog)
            }
        }
        log("扩展源：Open VSX（微软独占扩展不在此源，可自定义 files/etc/gallery.json）", onLog)
        return default
    }

    /**
     * 挑一个真正可写的工作区目录。
     *
     * targetSdk 28 走 legacy 存储模型，正常情况 /storage/emulated/0/Code 直接可写；
     * 但用户可能拒绝了存储权限，或者部分 ROM 策略更严，这里落盘写一个探针文件确认，
     * 失败就逐级后退，最后退到 App 私有目录，避免 code-server 起来了却建不了文件。
     */
    private fun prepareWorkspace(context: Context, requested: String, onLog: (String) -> Unit): String {
        // 默认落在私有目录：共享存储是 noexec 挂载，编译产物在那里根本跑不起来，
        // 而 clang 编译本身完全正常，报错只出现在执行那一刻，非常有迷惑性。
        val privateWs = WorkspacePaths.privateDir(context)
        val candidates = buildList {
            if (requested.isNotBlank()) add(requested.trim())
            add(privateWs)
            add("/storage/emulated/0/Code")
        }.distinct()

        candidates.forEachIndexed { index, path ->
            val dir = File(path)
            try {
                if (!dir.exists() && !dir.mkdirs()) throw IllegalStateException("mkdirs 失败")
                val probe = File(dir, ".write_probe")
                probe.writeText("ok")
                probe.delete()
                if (index > 0) onLog("⚠️ 原工作区不可写，改用 $path")
                if (WorkspacePaths.isNoExec(path)) {
                    onLog("⚠️ 工作区位于共享存储，该挂载点禁止执行程序（noexec）")
                    onLog("   现象：clang 编译成功，但 ./程序 报 Permission denied，且 chmod +x 无效")
                    onLog("   如需直接运行编译产物，请把工作区改为：$privateWs")
                }
                return dir.absolutePath
            } catch (e: Exception) {
                onLog("⚠️ 工作区 $path 不可用：${e.message}")
            }
        }
        // 连私有目录都写不了就没什么可退的了，仍返回路径让 node 自己报错
        return privateWs
    }

    private fun error(msg: String, onError: (String) -> Unit) {
        lastError = msg
        onError(msg)
    }

    fun stop() {
        process?.destroy()
        process = null
        isRunning = false
        isStarting = false
    }

    private fun findEntryJs(dir: File): File? {
        val files = dir.listFiles() ?: return null
        for (f in files) {
            if (f.isDirectory) {
                val found = findEntryJs(f)
                if (found != null) return found
            } else if (f.name == "entry.js") {
                return f
            }
        }
        return null
    }

    fun getLocalIpAddress(): String? {
        try {
            val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            for (intf in interfaces) {
                if (intf.isLoopback || !intf.isUp) continue
                val addrs = Collections.list(intf.inetAddresses)
                for (addr in addrs) {
                    if (!addr.isLoopbackAddress) {
                        val sAddr = addr.hostAddress ?: continue
                        if (sAddr.indexOf(':') < 0) return sAddr
                    }
                }
            }
        } catch (_: Exception) {}
        return null
    }
}