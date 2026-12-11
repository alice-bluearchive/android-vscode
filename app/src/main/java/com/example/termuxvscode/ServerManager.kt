package com.example.termuxvscode

import android.content.Context
import android.util.Log
import java.io.File
import java.net.NetworkInterface
import java.net.Socket
import java.util.Collections
import kotlin.concurrent.thread

object ServerManager {
    /** 内核包资源名（xz 压缩的 tar） */
    private const val ASSET_KERNEL = "CS.pkg.xz"

    /** 内核内容版本戳：只有改这个值才会触发重新解压，避免升级时白解 500 MB */
    private const val KERNEL_REV = "code-server-4.145.2-xz"

    private var process: Process? = null
    var isRunning = false
        private set
    var isStarting = false
        private set

    /**
     * 本次启动实际使用的工作区路径（[prepareWorkspace] 可能因为不可写而改道）。
     *
     * 扩展目录是 `{workspace}/.vscode-extensions`，扩展管理页要靠这个值定位，
     * 不能自己再用偏好设置推算一遍 —— 两边一旦不一致，用户装完看不到。
     */
    @Volatile
    var lastWorkspace: String? = null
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

                log("2. 准备检查内核包...", onLog)
                // 内核包改用 xz：tar.gz 200 MB -> xz 125 MB，APK 直接少 67 MB。
                // 旧版本是 files/CS.pkg（gzip），解压成功后会清掉。
                val codeServerDir = File(context.filesDir, "code-server")
                val revFile = File(codeServerDir, ".kernel-rev")
                val rev = runCatching { revFile.readText().trim() }.getOrDefault("")
                val hasContent = codeServerDir.isDirectory &&
                    (codeServerDir.listFiles()?.isNotEmpty() == true)

                // 目录能用、且版本戳与当前内置内核一致，就不重新解压 ——
                // 老用户升级上来目录本来就在，白解 500 MB 纯属浪费。
                //
                // 注意不能用 `rev.isNotEmpty() && rev != KERNEL_REV`：早期版本根本没写
                // 版本戳，rev 为空时那种写法会永远认为"不用解压"，装了新版 APK 也一直
                // 跑旧内核。空戳一律当作"来路不明"，重新解压一次并补写。
                val needExtract = !hasContent || rev != KERNEL_REV

                if (!needExtract) {
                    log("内核已就绪，跳过解压", onLog)
                } else {
                    val pkgFile = File(context.filesDir, ASSET_KERNEL)
                    var assetLength = 0L
                    try {
                        context.assets.openFd(ASSET_KERNEL).use { fd -> assetLength = fd.length }
                    } catch (e: Exception) {
                        error("读取内核包失败: ${e.message}", onError)
                        return@thread
                    }

                    if (!pkgFile.exists() || pkgFile.length() != assetLength) {
                        log("正在复制内核包到私有目录...", onLog)
                        context.assets.open(ASSET_KERNEL).use { input ->
                            pkgFile.outputStream().use { output -> input.copyTo(output) }
                        }
                    }

                    log("正在解压内核（展开后约 500 MB，请稍候）...", onLog)
                    codeServerDir.deleteRecursively()
                    codeServerDir.mkdirs()

                    val code = extractKernel(context, pkgFile, codeServerDir, onLog)
                    if (code != 0) {
                        log("警告：解压可能有部分硬链接失败，检查是否影响运行", onLog)
                    } else {
                        runCatching { revFile.writeText(KERNEL_REV) }
                        // 旧的 gzip 内核包（200 MB）已经没用了
                        runCatching { File(context.filesDir, "CS.pkg").takeIf { it.isFile }?.delete() }
                    }
                }

                log("3. 查找启动入口...", onLog)
                // 缩放桥要在 node 起来之前写好，页面首次加载就能带脚本（幂等，重复调用无副作用）
                ZoomBridge.ensurePatched(context)
                // 背景图放在 code-server 的静态目录里，解压完（或用旧包重启）都要确保在
                if (BackgroundManager.isEnabled(context)) {
                    BackgroundManager.syncToEditor(context)
                }
                // 老版本装的 C 包缺 include/asm（打包时软链目录丢了），这里每次启动补齐
                LanguageInstaller.repairArchIncludes(context)
                val entryJs = findEntryJs(codeServerDir)
                if (entryJs == null) {
                    error("❌ 未找到 entry.js，请确认 CS.pkg 是否解压成功！", onError)
                    return@thread
                }

                log("4. 启动 Node 进程 (HTTP)...", onLog)
                val finalWorkspace = prepareWorkspace(context, workspace, onLog)
                lastWorkspace = finalWorkspace

                // 内置扩展：Open VSX 装不上/下载慢的那些，打进 APK 直接铺到扩展目录。
                // 幂等，已装过的只是几次 stat。
                runCatching {
                    ExtensionInstaller.installBuiltins(
                        context,
                        File(finalWorkspace, ".vscode-extensions"),
                        onLog
                    )
                }.onFailure { Log.w("ServerManager", "内置扩展安装失败", it) }

                // 语言包索引：直接铺扩展目录不会触发 VS Code 的 languagepacks.json 生成，
                // 没有索引服务端就认为没有可用语言包，界面永远回退英文。
                // user-data-dir 显式写出来（值和 code-server 的默认一致），这样索引能落到
                // 它真正会读的位置，不依赖 code-server 内部怎么推算路径。
                val userDataDir = File(context.filesDir, ".local/share/code-server")
                runCatching {
                    LanguagePackFixer.ensure(
                        context,
                        File(finalWorkspace, ".vscode-extensions"),
                        userDataDir
                    )
                }.onFailure { Log.w("ServerManager", "语言包索引写入失败", it) }

                // 免密模式：--auth none，并且不导出 PASSWORD。
                // 只在家用局域网 / 自己一个人用的场景合理，公网可访问时等于裸奔，
                // 所以 UI 上那句话得写清楚。
                val pwdLine = if (password.isBlank()) "" else "export PASSWORD=\"$password\""
                val authArg = if (password.isBlank()) "--auth none" else "--auth password"

                val startScript = """
                    cd ${codeServerDir.absolutePath}
                    $pwdLine
                    export SHELL="${File(context.filesDir, "usr/bin/bash").absolutePath}"
                    export EXTENSIONS_GALLERY='${resolveGallery(context, onLog)}'
                    
                    node ${entryJs.absolutePath} --bind-addr 0.0.0.0:8080 $authArg --disable-workspace-trust${uiLocaleArg(File(finalWorkspace, ".vscode-extensions"))} --user-data-dir "${userDataDir.absolutePath}" --extensions-dir "$finalWorkspace/.vscode-extensions" "$finalWorkspace"
                """.trimIndent()

                log(
                    if (password.isBlank()) "认证：已关闭（--auth none，局域网内无需密码）"
                    else "认证：密码模式",
                    onLog
                )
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
                    // 设置页可能在服务起来之前就改过缩放/背景，服务就绪后再同步一次，
                    // 免得页面读到的是改之前的旧值
                    runCatching { ZoomBridge.pushBackground(context) }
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
     * 解压内核包，返回 tar 的退出码。
     *
     * 包体是 tar，xz / gzip 两种格式都支持。Android 没有 xz 命令，所以先用 Java 的
     * XZInputStream 还原成 tar，再交给系统 tar 展开 —— 符号链接、硬链接、权限位都由
     * tar 自己处理，比手写 tar 解析可靠得多。
     *
     * 临时 tar 落在 files/ 而不是 cache/：cache 可能被系统在低存储时清掉，
     * 而这时正好是解压到一半。解压结束立即删除。
     */
    private fun extractKernel(
        context: Context,
        pkgFile: File,
        dest: File,
        onLog: (String) -> Unit
    ): Int {
        if (!pkgFile.name.endsWith(".xz")) {
            return ShellRunner.runBash(
                context,
                "tar -xzf ${pkgFile.absolutePath} -C ${dest.absolutePath} || true"
            ).exitCode
        }

        val tmpTar = File(context.filesDir, "kernel.tmp.tar")
        return try {
            log("正在解压 xz...", onLog)
            org.tukaani.xz.XZInputStream(pkgFile.inputStream().buffered()).use { input ->
                tmpTar.outputStream().buffered().use { output ->
                    input.copyTo(output, 1 shl 20)
                }
            }
            ShellRunner.runBash(
                context,
                "tar -xf ${tmpTar.absolutePath} -C ${dest.absolutePath} || true"
            ).exitCode
        } catch (t: Throwable) {
            Log.e("ServerManager", "内核包解压失败", t)
            log("❌ 内核包解压失败：${t.message}", onLog)
            -1
        } finally {
            tmpTar.delete()
        }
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
     * 界面语言参数，只在系统语言是中文、且对应语言包确实装着的时候才给。
     *
     * 语言包装了却不生效的根因不是包坏了，而是**没人告诉工作台用哪种语言**：
     * VS Code 在浏览器里默认跟随 `navigator.language`，GeckoView 这里拿到的常常是 en，
     * 于是界面一直是英文，语言包只是躺在扩展目录里。code-server 支持 `--locale`，
     * 会在启动时把 NLS 配置定死，比让用户去命令面板点一遍「Configure Display Language」
     * 可靠得多（那一步在 Web 版还会写浏览器 storage，换个浏览器就失效）。
     */
    private fun uiLocaleArg(extDir: File): String {
        val loc = java.util.Locale.getDefault()
        if (loc.language != "zh") return ""
        val traditional = loc.country.equals("TW", true) ||
            loc.country.equals("HK", true) || loc.country.equals("MO", true)
        val pack = if (traditional) "language-pack-zh-hant" else "language-pack-zh-hans"
        val installed = runCatching {
            extDir.listFiles()?.any { it.name.contains(pack, ignoreCase = true) } == true
        }.getOrDefault(false)
        if (!installed) return ""
        return " --locale " + if (traditional) "zh-tw" else "zh-cn"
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