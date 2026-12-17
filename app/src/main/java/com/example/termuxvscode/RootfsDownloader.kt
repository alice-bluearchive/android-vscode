package com.example.termuxvscode

import android.content.Context
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 从 GitHub Release 下载 rootfs（xfce4-code-arm64.tar.xz）。
 *
 * 走 ghproxy 加速（国内直连 github 往往只有几十 KB/s，400 MB 会下到天荒地老），
 * 失败再逐个回落，直连放最后。
 */
object RootfsDownloader {

    private const val TAG = "RootfsDL"
    private const val TAG_NAME = "rootfs-v1"
    private const val ASSET = "xfce4-code-arm64.tar.xz"

    private const val RAW =
        "https://github.com/alice-bluearchive/android-vscode/releases/download/$TAG_NAME/$ASSET"

    /** 顺序即优先级 */
    private val CANDIDATES = listOf(
        "https://ghproxy.net/$RAW",
        "https://gh-proxy.com/$RAW",
        RAW,
    )

    fun targetFile(ctx: Context): File = File(ctx.cacheDir, ASSET)

    /**
     * 下载到缓存目录，成功返回文件。
     *
     * @param onProgress (已下载字节, 总字节；未知时为 -1)
     */
    fun download(
        ctx: Context,
        onLog: (String) -> Unit = {},
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): File? {
        val dest = targetFile(ctx)
        if (dest.isFile && dest.length() > 0L) {
            onLog("发现已下载的缓存：${dest.length() / 1048576} MB")
            return dest
        }
        for (url in CANDIDATES) {
            try {
                onLog("尝试 $url")
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 20_000
                    readTimeout = 60_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "XFCE4Desktop")
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    onLog("HTTP $code，换下一个源")
                    conn.disconnect()
                    continue
                }
                val total = conn.contentLengthLong
                var done = 0L
                val tmp = File(ctx.cacheDir, "$ASSET.part")
                conn.inputStream.use { input ->
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(1 shl 16)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            onProgress(done, total)
                        }
                    }
                }
                conn.disconnect()
                if (tmp.length() <= 0L) {
                    onLog("下载内容为空，换下一个源")
                    tmp.delete()
                    continue
                }
                if (!tmp.renameTo(dest)) {
                    tmp.copyTo(dest, overwrite = true)
                    tmp.delete()
                }
                onLog("下载完成：${dest.length() / 1048576} MB")
                return dest
            } catch (e: Exception) {
                Log.w(TAG, "下载失败 $url", e)
                onLog("失败：${e.message}")
            }
        }
        return null
    }

    fun clearCache(ctx: Context) {
        runCatching { targetFile(ctx).delete() }
        runCatching { File(ctx.cacheDir, "$ASSET.part").delete() }
    }
}
