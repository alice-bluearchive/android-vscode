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

                // 在启动 node 之前，用 Kotlin 单独处理 Python 软链接
                val pythonBinDir = File(context.filesDir, "langs/python/bin")
                if (pythonBinDir.exists()) {
                    val execBin = File(context.applicationInfo.nativeLibraryDir, "libpython3_exec.so")
                    if (execBin.exists()) {
                        File(pythonBinDir, "python3").delete()
                        ShellRunner.runBash(context, "ln -sf ${execBin.absolutePath} ${File(pythonBinDir, "python3").absolutePath} || true")
                    }
                }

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
                val entryJs = findEntryJs(codeServerDir)
                if (entryJs == null) {
                    error("❌ 未找到 entry.js，请确认 CS.pkg 是否解压成功！", onError)
                    return@thread
                }

                log("4. 启动 Node 进程 (HTTP)...", onLog)
                val finalWorkspace = if (workspace.isBlank()) "/storage/emulated/0/Code" else workspace
                val workspaceDir = File(finalWorkspace)
                if (!workspaceDir.exists()) try { workspaceDir.mkdirs() } catch (_: Exception) {}

                val startScript = """
                    cd ${codeServerDir.absolutePath}
                    export PASSWORD="$password"
                    export SHELL="${File(context.filesDir, "usr/bin/bash").absolutePath}"
                    export EXTENSIONS_GALLERY='{"serviceUrl":"https://open-vsx.org/vscode/gallery","itemUrl":"https://open-vsx.org/vscode/item"}'
                    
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