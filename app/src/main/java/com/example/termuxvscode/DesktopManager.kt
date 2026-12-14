package com.example.termuxvscode

import android.content.Context
import android.net.Uri
import android.util.Log
import org.tukaani.xz.XZInputStream
import java.io.BufferedInputStream
import java.io.File
import java.util.zip.GZIPInputStream

/**
 * Linux 桌面模式：proot 里跑精简 Ubuntu，里面是**微软官方 deb 的桌面版 code**，
 * 通过 Xvnc 把画面送到 noVNC 网页，交给 GeckoView 显示。
 *
 * ## 为什么不装在 Termux 用户态里
 * 微软的 `.deb` 是 glibc 构建，Termux 是 bionic —— 直接跑必然缺 `ld-linux-aarch64.so.1`。
 * proot 用 ptrace 拦截系统调用模拟 chroot，把一个 arm64 的 Ubuntu rootfs 挂起来，
 * glibc 世界就在里面成立。不需要 root。
 *
 * ## 为什么带一份 proot
 * proot 是 Termux 打的 bionic 构建，本身能在我们 App 里跑（依赖只有 libtalloc 和
 * libandroid-shmem，都是 bionic 库）。它内部写死了 Termux 的 loader 路径，但支持
 * `PROOT_LOADER` 环境变量覆盖；RPATH 里那个不存在的目录会让动态链接器继续按
 * `LD_LIBRARY_PATH` 找。所以三件套复制过来就能用，不用改二进制。
 *
 * ## 显示链
 * ```
 * Ubuntu/rootfs
 *   Xvnc :1        tigervnc，自带 X server，不需要桌面环境
 *   code           Electron，--no-sandbox --disable-gpu
 *   websockify     把 VNC 5901 转成 WebSocket 6080，顺带提供 noVNC 静态页
 * ```
 * 没有窗口管理器时 Electron 窗口可能要 `openbox`（几 MB）才正常全屏，
 * rootfs 里可自行 `apt install openbox`。
 */
object DesktopManager {

    private const val TAG = "Desktop"
    private const val PREFS = "desktop"

    /** VNC 客户端页面端口 */
    const val NOVNC_PORT = 6080

    @Volatile
    private var process: Process? = null

    fun home(ctx: Context): File = File(ctx.filesDir, "desktop")

    fun rootfs(ctx: Context): File = File(home(ctx), "rootfs")

    fun prootHome(ctx: Context): File = File(ctx.filesDir, "proot")

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isProotReady(ctx: Context): Boolean =
        File(prootHome(ctx), "bin/proot").isFile

    fun isRootfsReady(ctx: Context): Boolean =
        File(rootfs(ctx), "usr/bin/code").isFile ||
            File(rootfs(ctx), "usr/share/code/code").isFile ||
            File(rootfs(ctx), "usr/bin/apt").isFile      // 还没装 code 的空容器也认

    fun isRunning(): Boolean = process?.isAlive == true

    /** 桌面画布尺寸。VNC 是像素级传输，给太大反而更卡，1440x900 是折中 */
    fun resolution(ctx: Context): String =
        prefs(ctx).getString("res", "1440x900") ?: "1440x900"

    fun setResolution(ctx: Context, value: String) {
        prefs(ctx).edit().putString("res", value).apply()
    }

    // ── 部署 proot ────────────────────────────────────────────────────────

    /**
     * 把 assets/proot 复制到 files/proot 并补执行位。
     *
     * assets 里不保留 Unix 权限位，所以每次（幂等）复制完都要 chmod：
     * proot、loader 必须可执行，lib 目录下的 so 只需要可读。
     */
    fun deployProot(ctx: Context): Boolean = runCatching {
        val dest = prootHome(ctx)
        copyAssetDir(ctx, "proot", dest)
        File(dest, "bin/proot").setExecutable(true)
        File(dest, "libexec/proot/loader").setExecutable(true)
        File(dest, "bin/proot").isFile &&
            File(dest, "lib/libtalloc.so.2").isFile &&
            File(dest, "libexec/proot/loader").isFile
    }.onFailure { Log.w(TAG, "部署 proot 失败", it) }.getOrDefault(false)

    private fun copyAssetDir(ctx: Context, assetDir: String, target: File) {
        val names = ctx.assets.list(assetDir) ?: return
        if (names.isEmpty()) {
            // 叶子：是文件
            target.parentFile?.mkdirs()
            ctx.assets.open(assetDir).use { input ->
                target.outputStream().use { out -> input.copyTo(out, 1 shl 16) }
            }
            return
        }
        target.mkdirs()
        for (n in names) copyAssetDir(ctx, "$assetDir/$n", File(target, n))
    }

    // ── 导入 rootfs ───────────────────────────────────────────────────────

    /**
     * 导入一个 rootfs 压缩包（tar.xz / tar.gz）到 files/desktop/rootfs。
     *
     * 为什么让用户导入而不是内置：一个带 code + Xvnc 的 Ubuntu 解压后约 650 MB，
     * 塞进 APK 会让安装包到 700 MB，而且只有一小部分人用桌面模式。
     * 打包方式见 README「桌面模式」一节。
     */
    fun installRootfs(ctx: Context, uri: Uri, onLog: (String) -> Unit = {}): Boolean {
        val target = rootfs(ctx)
        val tmpTar = File(ctx.cacheDir, "rootfs.tmp.tar")
        return runCatching {
            target.deleteRecursively()
            target.mkdirs()
            onLog("读取压缩包…")
            ctx.contentResolver.openInputStream(uri)?.use { raw ->
                val buffered = BufferedInputStream(raw, 1 shl 16)
                buffered.mark(4)
                val magic = ByteArray(4).also { buffered.read(it) }
                buffered.reset()
                val isXz = magic[0] == 0xFD.toByte() && magic[1] == '7'.code.toByte() &&
                    magic[2] == 'z'.code.toByte() && magic[3] == 'X'.code.toByte()
                val isGz = magic[0] == 0x1F.toByte() && magic[1] == 0x8B.toByte()

                if (isXz) {
                    onLog("解压 xz…")
                    XZInputStream(buffered).use { xz ->
                        tmpTar.outputStream().buffered().use { out -> xz.copyTo(out, 1 shl 20) }
                    }
                    onLog("展开 rootfs…")
                    val stats = TarExtractor.extract(tmpTar, target)
                    onLog("完成：$stats")
                } else if (isGz) {
                    onLog("解压 gz…")
                    GZIPInputStream(buffered, 1 shl 16).use { gz ->
                        tmpTar.outputStream().buffered().use { out -> gz.copyTo(out, 1 shl 20) }
                    }
                    onLog("展开 rootfs…")
                    val stats = TarExtractor.extract(tmpTar, target)
                    onLog("完成：$stats")
                } else {
                    error("不是 tar.xz / tar.gz（魔数不对）")
                }
            } ?: error("打不开这个文件")
            isRootfsReady(ctx)
        }.onFailure { Log.w(TAG, "导入 rootfs 失败", it); onLog("失败：${it.message}") }
            .getOrDefault(false)
            .also { runCatching { tmpTar.delete() } }
    }

    // ── 启停 ──────────────────────────────────────────────────────────────

    /**
     * 启动容器并拉起 Xvnc + websockify + code。
     *
     * `-b <home>/root:/root` 把 VS Code 的配置、扩展、工作区记录放在 Android 侧，
     * 这样重新导入 rootfs 也不会丢设置。
     */
    fun start(ctx: Context): Boolean {
        if (isRunning()) return true
        if (!deployProot(ctx)) { Log.w(TAG, "proot 未就绪"); return false }
        if (!isRootfsReady(ctx)) { Log.w(TAG, "rootfs 未就绪"); return false }

        val proot = prootHome(ctx)
        val homeDir = home(ctx)
        val tmp = File(homeDir, "tmp").apply { mkdirs() }
        File(tmp, "l2s").mkdirs()
        File(homeDir, "root").mkdirs()

        val res = resolution(ctx)
        val script = """
            export PROOT_LOADER=${proot.absolutePath}/libexec/proot/loader
            export PROOT_TMP_DIR=${tmp.absolutePath}
            export PROOT_L2S_DIR=${File(tmp, "l2s").absolutePath}
            export LD_LIBRARY_PATH=${proot.absolutePath}/lib:${'$'}LD_LIBRARY_PATH
            exec ${proot.absolutePath}/bin/proot --link2symlink -0 \
              -r ${rootfs(ctx).absolutePath} \
              -b /dev -b /proc -b /sys -b /dev/urandom:/dev/random \
              -b ${File(homeDir, "root").absolutePath}:/root \
              -w /root \
              /usr/bin/env -i HOME=/root TERM=xterm-256color DISPLAY=:1 \
                PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
              /bin/bash -lc "Xvnc :1 -geometry $res -depth 24 -SecurityTypes None -localhost yes >/tmp/xvnc.log 2>&1 & sleep 2; websockify --web /usr/share/novnc 0.0.0.0:$NOVNC_PORT localhost:5901 >/tmp/ws.log 2>&1 & sleep 1; exec code --no-sandbox --disable-gpu --disable-dev-shm-usage --user-data-dir=/root/.config/Code"
        """.trimIndent()

        return runCatching {
            process = ShellRunner.runBashBackground(ctx, script)
            Log.i(TAG, "桌面容器已启动（proot 前台进程已派生）")
            true
        }.onFailure { Log.w(TAG, "启动桌面容器失败", it) }.getOrDefault(false)
    }

    fun stop(ctx: Context) {
        runCatching { process?.destroy() }
        process = null
        // proot 起了子进程树，光 destroy 父进程收不干净
        runCatching {
            ShellRunner.runBash(
                ctx,
                "pkill -f 'proot.*${rootfs(ctx).absolutePath}' 2>/dev/null; " +
                    "pkill -f 'websockify.*$NOVNC_PORT' 2>/dev/null; true"
            )
        }
    }

    fun novncUrl(): String =
        "http://localhost:$NOVNC_PORT/vnc.html?autoconnect=1&resize=scale&reconnect=1"
}
