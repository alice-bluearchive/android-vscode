package com.example.termuxvscode

import android.system.Os
import android.util.Log
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.GZIPInputStream

/**
 * 纯 Kotlin 的 .tar.gz 解压器。
 *
 * 为什么不用系统 tar：
 *   Android 的 `tar` 来自 toybox，各版本对 `-z`、长文件名、符号链接的支持不一致，
 *   在部分机型上会静默失败或报出难以理解的错误。语言包必须 100% 可靠地解压，
 *   因此这里自己读 tar 结构，符号链接用 [Os.symlink]（Java 的 File API 做不到）。
 *
 * 支持的 tar 特性：ustar 前缀、GNU 长文件名（L/K）、PAX 扩展头（path/linkpath/size）、
 * 普通文件 / 目录 / 符号链接 / 硬链接。压缩只支持 gzip（语言包统一用 .tar.gz）。
 */
object TarExtractor {

    private const val TAG = "TarExtractor"
    private const val BLOCK = 512

    class ExtractException(message: String, cause: Throwable? = null) : Exception(message, cause)

    data class Stats(val files: Int, val dirs: Int, val links: Int, val bytes: Long) {
        override fun toString() = "$files 个文件 / $dirs 个目录 / $links 个链接，共 ${bytes / 1024 / 1024} MB"
    }

    /**
     * @param onProgress 已解压字节数（每 ~2MB 回调一次，避免刷爆 UI）
     * @throws ExtractException 结构损坏、gzip 异常、路径越界等
     */
    fun extract(archive: File, destDir: File, onProgress: (Long) -> Unit = {}): Stats {
        require(destDir.isDirectory || destDir.mkdirs()) { "无法创建目标目录 ${destDir.absolutePath}" }
        val destRoot = destDir.canonicalFile
        var files = 0
        var dirs = 0
        var links = 0
        var written = 0L
        var lastReport = 0L

        FileInputStream(archive).use { fin ->
            val gz: InputStream = try {
                GZIPInputStream(BufferedInputStream(fin, 1 shl 16), 1 shl 16)
            } catch (e: Exception) {
                throw ExtractException("不是有效的 gzip 文件（可能下载被截断）", e)
            }

            gz.use { input ->
                val header = ByteArray(BLOCK)
                var longName: String? = null
                var longLink: String? = null
                var paxPath: String? = null
                var paxLink: String? = null
                var paxSize: Long? = null

                while (true) {
                    if (!readFully(input, header, BLOCK)) break
                    if (header.all { it == 0.toByte() }) break   // 归档结束

                    verifyChecksum(header)

                    val type = header[156].toInt().toChar()
                    var name = readString(header, 0, 100)
                    val prefix = readString(header, 345, 155)
                    if (prefix.isNotEmpty()) name = "$prefix/$name"
                    var size = readOctal(header, 124, 12)
                    var linkName = readString(header, 157, 100)
                    val mode = readOctal(header, 100, 8).toInt()

                    val dataSize = when (type) {
                        'L', 'K', 'x', 'g' -> size     // 元数据块的载荷
                        else -> size
                    }

                    when (type) {
                        'L' -> { longName = readPayload(input, dataSize).toString(Charsets.UTF_8).trimEnd('\u0000'); skipPadding(input, dataSize); continue }
                        'K' -> { longLink = readPayload(input, dataSize).toString(Charsets.UTF_8).trimEnd('\u0000'); skipPadding(input, dataSize); continue }
                        'x' -> {
                            val pax = parsePax(readPayload(input, dataSize))
                            paxPath = pax["path"] ?: paxPath
                            paxLink = pax["linkpath"] ?: paxLink
                            pax["size"]?.toLongOrNull()?.let { paxSize = it }
                            skipPadding(input, dataSize)
                            continue
                        }
                        'g' -> { skipPayload(input, dataSize); continue }
                    }

                    longName?.let { name = it; longName = null }
                    longLink?.let { linkName = it; longLink = null }
                    paxPath?.let { name = it; paxPath = null }
                    paxLink?.let { linkName = it; paxLink = null }
                    paxSize?.let { size = it; paxSize = null }

                    if (name.isBlank() || name == "./" || name == ".") { skipPayload(input, size); continue }

                    val target = safeResolve(destRoot, name)
                        ?: throw ExtractException("包内路径越界（疑似恶意包）：$name")

                    when (type) {
                        '5' -> {
                            target.mkdirs(); dirs++
                            skipPayload(input, size)
                        }
                        '2' -> {
                            target.parentFile?.mkdirs()
                            if (target.exists() || isSymlink(target)) target.delete()
                            try {
                                Os.symlink(linkName, target.absolutePath)
                                links++
                            } catch (e: Exception) {
                                Log.w(TAG, "symlink 失败 $name -> $linkName，退化为占位", e)
                            }
                            skipPayload(input, size)
                        }
                        '1' -> {
                            target.parentFile?.mkdirs()
                            val src = safeResolve(destRoot, linkName)
                                // 硬链接指向的可能是「归档根目录 + 路径」，去掉首段再试一次
                                ?: linkName.split('/').drop(1).takeIf { it.isNotEmpty() }
                                    ?.let { safeResolve(destRoot, it.joinToString("/")) }
                            if (src != null && src.exists()) {
                                try {
                                    if (target.exists()) target.delete()
                                    Os.link(src.absolutePath, target.absolutePath)
                                    links++
                                } catch (e: Exception) {
                                    src.copyTo(target, overwrite = true)
                                    links++
                                }
                            }
                            skipPayload(input, size)
                        }
                        else -> {   // '0' / '\u0000' / '7' 等按普通文件处理
                            target.parentFile?.mkdirs()
                            FileOutputStream(target).use { out ->
                                val copied = copyExactly(input, out, size)
                                written += copied
                            }
                            applyMode(target, mode)
                            files++
                            skipPadding(input, size)
                            if (written - lastReport > (2 shl 20)) {
                                lastReport = written
                                onProgress(written)
                            }
                        }
                    }
                }
            }
        }
        onProgress(written)
        return Stats(files, dirs, links, written)
    }

    // ── 工具 ─────────────────────────────────────────────────────────────

    private fun safeResolve(root: File, name: String): File? {
        val cleaned = name.replace('\\', '/').trimStart('/')
        if (cleaned.split('/').any { it == ".." }) return null
        val f = File(root, cleaned)
        val canonical = try { f.canonicalFile } catch (e: Exception) { return null }
        return if (canonical.path.startsWith(root.path + File.separator) || canonical == root) canonical else null
    }

    private fun readString(buf: ByteArray, off: Int, len: Int): String {
        var end = off
        val max = off + len
        while (end < max && buf[end] != 0.toByte()) end++
        return String(buf, off, end - off, Charsets.UTF_8).trim()
    }

    private fun readOctal(buf: ByteArray, off: Int, len: Int): Long {
        // 有些实现用 base-256 编码大文件
        if (buf[off].toInt() and 0x80 != 0) {
            var v = (buf[off].toInt() and 0x7f).toLong()
            for (i in 1 until len) v = (v shl 8) or (buf[off + i].toInt() and 0xff).toLong()
            return v
        }
        var v = 0L
        var i = off
        val max = off + len
        while (i < max) {
            val c = buf[i].toInt()
            if (c == 0 || c == ' '.code) { i++; if (v != 0L) break else continue }
            if (c < '0'.code || c > '7'.code) { i++; continue }
            v = v * 8 + (c - '0'.code)
            i++
        }
        return v
    }

    private fun verifyChecksum(h: ByteArray) {
        var stored = readOctal(h, 148, 8)
        if (stored == 0L) return
        var sum = 0L
        for (i in h.indices) {
            sum += if (i in 148..155) ' '.code.toLong() else (h[i].toInt() and 0xff).toLong()
        }
        if (sum != stored) throw ExtractException("tar 头校验失败（归档已损坏）")
    }

    private fun parsePax(payload: ByteArray): Map<String, String> {
        val map = HashMap<String, String>()
        var p = 0
        val text = payload
        while (p < text.size) {
            var sp = p
            while (sp < text.size && text[sp] != ' '.code.toByte()) sp++
            if (sp >= text.size) break
            val len = String(text, p, sp - p, Charsets.UTF_8).toIntOrNull() ?: break
            if (len <= 0 || p + len > text.size) break
            val record = String(text, sp + 1, p + len - (sp - p) - 2, Charsets.UTF_8)
            val eq = record.indexOf('=')
            if (eq > 0) map[record.substring(0, eq)] = record.substring(eq + 1)
            p += len
        }
        return map
    }

    private fun readPayload(input: InputStream, size: Long): ByteArray {
        if (size > (16 shl 20)) throw ExtractException("元数据块异常大（$size 字节）")
        val buf = ByteArray(size.toInt())
        if (!readFully(input, buf, buf.size)) throw ExtractException("归档提前结束")
        return buf
    }

    private fun skipPayload(input: InputStream, size: Long) {
        var left = size
        val buf = ByteArray(BLOCK)
        while (left > 0) {
            val n = input.read(buf, 0, minOf(left, BLOCK.toLong()).toInt())
            if (n < 0) return
            left -= n
        }
        skipPadding(input, size)
    }

    private fun skipPadding(input: InputStream, size: Long) {
        val pad = ((size + BLOCK - 1) / BLOCK * BLOCK) - size
        var left = pad
        val buf = ByteArray(BLOCK)
        while (left > 0) {
            val n = input.read(buf, 0, minOf(left, BLOCK.toLong()).toInt())
            if (n < 0) return
            left -= n
        }
    }

    private fun copyExactly(input: InputStream, out: FileOutputStream, size: Long): Long {
        var left = size
        val buf = ByteArray(1 shl 16)
        var total = 0L
        while (left > 0) {
            val n = input.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
            if (n < 0) throw ExtractException("归档提前结束（文件被截断）")
            out.write(buf, 0, n)
            left -= n
            total += n
        }
        return total
    }

    private fun readFully(input: InputStream, buf: ByteArray, len: Int): Boolean {
        var got = 0
        while (got < len) {
            val n = input.read(buf, got, len - got)
            if (n < 0) return false
            got += n
        }
        return true
    }

    private fun applyMode(f: File, mode: Int) {
        val m = mode and 0x1FF
        if (m == 0) return
        try {
            Os.chmod(f.absolutePath, m)
        } catch (e: Exception) {
            // chmod 失败不致命，后面还会对 bin/ 统一补 755
        }
    }

    private fun isSymlink(f: File): Boolean = try {
        Os.lstat(f.absolutePath).st_mode and 0xF000 == 0xA000
    } catch (e: Exception) {
        false
    }
}
