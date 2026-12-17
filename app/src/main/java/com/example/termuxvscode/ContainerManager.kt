package com.example.termuxvscode

import android.content.Context
import android.net.Uri
import android.util.Log
import org.tukaani.xz.XZInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.util.zip.GZIPInputStream

/**
 * proot 容器管理：部署 proot 三件套、导入 rootfs、起停 XFCE4 桌面会话。
 *
 * 显示链路：
 * ```
 * rootfs (Ubuntu arm64)
 *   Xvnc :1           tigervnc，自带 X server
 *   dbus-launch + xfce4-session
 *   code             微软官方 deb 的 Electron 桌面版
 *   websockify        VNC 5901 → 6080，同时提供 noVNC 静态页
 * ```
 * 没有内置桌面环境之外的东西：音频、GPU、系统服务一概没有。
 */
object ContainerManager {

    private const val TAG = "Container"
    private const val PREFS = "container"

    const val NOVNC_PORT = 6080

    @Volatile
    private var process: Process? = null

    fun home(ctx: Context): File = File(ctx.filesDir, "container")

    fun rootfs(ctx: Context): File = File(home(ctx), "rootfs")

    fun prootHome(ctx: Context): File = File(ctx.filesDir, "proot")

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isProotReady(ctx: Context): Boolean = File(prootHome(ctx), "bin/proot").isFile

    fun isRootfsReady(ctx: Context): Boolean =
        File(rootfs(ctx), "usr/bin/xfce4-session").isFile ||
            File(rootfs(ctx), "usr/bin/code").isFile

    fun isRunning(): Boolean = process?.isAlive == true

    fun resolution(ctx: Context): String =
        prefs(ctx).getString("res", "1440x900") ?: "1440x900"

    fun setResolution(ctx: Context, value: String) {
        prefs(ctx).edit().putString("res", value).apply()
    }

    // ── proot ─────────────────────────────────────────────────────────────

    /** assets/proot → files/proot，并补执行位（assets 不保留权限位，每次幂等做一遍） */
    fun deployProot(ctx: Context): Boolean = runCatching {
        val dest = prootHome(ctx)
        copyAssetDir(ctx, "proot", dest)
        File(dest, "bin/proot").setExecutable(true)
        File(dest, "libexec/proot/loader").setExecutable(true)
        File(dest, "bin/proot").isFile && File(dest, "lib/libtalloc.so.2").isFile
    }.onFailure { Log.w(TAG, "部署 proot 失败", it) }.getOrDefault(false)

    private fun copyAssetDir(ctx: Context, assetDir: String, target: File) {
        val names = ctx.assets.list(assetDir) ?: return
        if (names.isEmpty()) {
            target.parentFile?.mkdirs()
            ctx.assets.open(assetDir).use { input ->
                target.outputStream().use { out -> input.copyTo(out, 1 shl 16) }
            }
            return
        }
        target.mkdirs()
        for (n in names) copyAssetDir(ctx, "$assetDir/$n", File(target, n))
    }

    // ── rootfs ────────────────────────────────────────────────────────────

    /**
     * 导入 rootfs（tar.xz / tar.gz，根目录就是 rootfs 本身）。
     *
     * 为什么用导入而不是内置：带 XFCE4 + 微软 code 的解压约 1 GB，塞进 APK 不现实，
     * 而且只有一部分人用桌面模式。
     */
    fun installRootfs(ctx: Context, uri: Uri, onLog: (String) -> Unit = {}): Boolean =
        runCatching {
            ctx.contentResolver.openInputStream(uri)?.use { installStream(ctx, it, onLog) }
                ?: error("打不开这个文件")
        }.onFailure { Log.w(TAG, "导入 rootfs 失败", it); onLog("失败：${it.message}") }.getOrDefault(false)

    /** 从本地文件安装（下载完成后用这个） */
    fun installRootfsFromFile(ctx: Context, file: File, onLog: (String) -> Unit = {}): Boolean =
        runCatching {
            file.inputStream().use { installStream(ctx, it, onLog) }
        }.onFailure { Log.w(TAG, "导入 rootfs 失败", it); onLog("失败：${it.message}") }.getOrDefault(false)

    private fun installStream(ctx: Context, raw: InputStream, onLog: (String) -> Unit): Boolean {
        val target = rootfs(ctx)
        val tmpTar = File(ctx.cacheDir, "rootfs.tmp.tar")
        try {
            target.deleteRecursively()
            target.mkdirs()
            onLog("读取数据…")
            val buffered = BufferedInputStream(raw, 1 shl 16)
            buffered.mark(4)
            val magic = ByteArray(4).also { buffered.read(it) }
            buffered.reset()
            val isXz = magic[0] == 0xFD.toByte() && magic[1] == '7'.code.toByte() &&
                magic[2] == 'z'.code.toByte() && magic[3] == 'X'.code.toByte()
            val isGz = magic[0] == 0x1F.toByte() && magic[1] == 0x8B.toByte()
            when {
                isXz -> {
                    onLog("解压 xz…")
                    xzToTar(buffered, tmpTar)
                    onLog("展开 rootfs（约 1 GB，请耐心）…")
                    onLog("完成：${TarExtractor.extract(tmpTar, target)}")
                }
                isGz -> {
                    onLog("解压 gz…")
                    gzToTar(buffered, tmpTar)
                    onLog("展开 rootfs（约 1 GB，请耐心）…")
                    onLog("完成：${TarExtractor.extract(tmpTar, target)}")
                }
                else -> error("不是 tar.xz / tar.gz（文件头不对）")
            }
        } finally {
            runCatching { tmpTar.delete() }
        }
        return isRootfsReady(ctx)
    }

    private fun xzToTar(input: InputStream, out: File) {
        XZInputStream(input).use { xz ->
            out.outputStream().buffered().use { o -> xz.copyTo(o, 1 shl 20) }
        }
    }

    private fun gzToTar(input: InputStream, out: File) {
        GZIPInputStream(input, 1 shl 16).use { gz ->
            out.outputStream().buffered().use { o -> gz.copyTo(o, 1 shl 20) }
        }
    }

    // ── 启停 ──────────────────────────────────────────────────────────────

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
              /usr/bin/env -i HOME=/root TERM=xterm-256color DISPLAY=:1 LANG=C.UTF-8 \
                PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
              /bin/bash -lc "Xvnc :1 -geometry $res -depth 24 -SecurityTypes None -localhost yes >/tmp/xvnc.log 2>&1 & sleep 2; websockify --web /usr/share/novnc 0.0.0.0:$NOVNC_PORT localhost:5901 >/tmp/ws.log 2>&1 & sleep 1; dbus-launch --exit-with-session xfce4-session >/tmp/xfce.log 2>&1 & sleep 5; exec code --no-sandbox --disable-gpu --disable-dev-shm-usage --user-data-dir=/root/.config/Code"
        """.trimIndent()

        return runCatching {
            // 不需要 bash：proot 本身就是可执行文件，/system/bin/sh 只负责展开脚本
            process = ProcessBuilder("/system/bin/sh", "-c", script)
                .redirectErrorStream(true)
                .start()
            Log.i(TAG, "桌面容器已启动")
            true
        }.onFailure { Log.w(TAG, "启动失败", it) }.getOrDefault(false)
    }

    fun stop(ctx: Context) {
        runCatching { process?.destroy() }
        process = null
        runCatching {
            ProcessBuilder(
                "/system/bin/sh", "-c",
                "pkill -f 'proot.*${rootfs(ctx).absolutePath}' 2>/dev/null; " +
                    "pkill -f 'websockify.*$NOVNC_PORT' 2>/dev/null; true"
            ).start().waitFor()
        }
    }

    fun novncUrl(): String =
        "http://localhost:$NOVNC_PORT/vnc.html?autoconnect=1&resize=scale&reconnect=1"
}
