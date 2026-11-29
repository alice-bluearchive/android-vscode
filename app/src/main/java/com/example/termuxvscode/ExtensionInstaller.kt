package com.example.termuxvscode

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream

/**
 * 内置扩展安装器。
 *
 * ## 为什么内置
 * code-server 的扩展市场是 Open VSX，它不收录微软独占的扩展（C/C++、C#、Pylance、
 * Remote 系列），而且 CDN 在境外，国内直连经常超时 —— 「能搜到，点了下载失败」。
 * 对真正高频的几个扩展来说，打进 APK 比让用户去市场里碰运气可靠得多。
 *
 * ## 为什么直接解压，而不是 `code-server --install-extension`
 * `.vsix` 本质是 zip：外层是 `extension.vsixmanifest` + `extension/` 子目录，
 * 真正的扩展本体就在 `extension/` 里。VS Code 的扩展目录就长这样：
 *
 *     {extensionsDir}/{publisher}.{name}-{version}/package.json
 *     {extensionsDir}/{publisher}.{name}-{version}/out/...
 *
 * 所以把 `extension/` 里的东西整体铺到目标目录即可，VS Code 启动时扫描目录就能认出来。
 * 走 CLI 安装则要先把 node 拉起来（几秒到几十秒），在启动路径上不可接受。
 *
 * 安装是幂等的：目标目录里已经有 package.json 就跳过，只在首次或版本升级时真正解压。
 */
object ExtensionInstaller {

    private const val TAG = "ExtensionInstaller"
    private const val ASSET_DIR = "extensions"
    private const val ENTRY_PREFIX = "extension/"

    /**
     * 把 assets/extensions 下的所有 .vsix 安装到 code-server 的扩展目录。
     *
     * @param extensionsDir 与 `--extensions-dir` 同一个目录
     * @return 本次新装的数量
     */
    fun installBuiltins(context: Context, extensionsDir: File, onLog: (String) -> Unit): Int {
        val names = runCatching { context.assets.list(ASSET_DIR) }
            .getOrNull()
            ?.filter { it.endsWith(".vsix", ignoreCase = true) }
            ?: return 0
        if (names.isEmpty()) return 0

        extensionsDir.mkdirs()
        var installed = 0
        for (name in names) {
            val ok = runCatching { installOne(context, "$ASSET_DIR/$name", extensionsDir) }
                .onFailure { Log.w(TAG, "安装 $name 失败", it) }
                .getOrDefault(false)
            if (ok) {
                installed++
                onLog("已内置扩展：${name.removeSuffix(".vsix")}")
                if (name.contains("language-pack")) {
                    onLog("   界面语言：命令面板（Ctrl+Shift+P）搜 Configure Display Language")
                }
            }
        }
        return installed
    }

    /** @return true 表示这次真的解压了（首次安装） */
    private fun installOne(context: Context, assetPath: String, dir: File): Boolean {
        val meta = readMeta(context, assetPath) ?: return false
        val folder = File(dir, meta.folderName)
        if (File(folder, "package.json").isFile) return false

        // 先解到临时目录再整体改名，避免中途失败留下半截目录被 VS Code 当成损坏扩展
        val tmp = File(dir, ".tmp-${meta.folderName}")
        tmp.deleteRecursively()
        tmp.mkdirs()

        context.assets.open(assetPath).use { input ->
            ZipInputStream(input.buffered()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val entryName = entry.name
                    if (!entry.isDirectory && entryName.startsWith(ENTRY_PREFIX)) {
                        val rel = entryName.removePrefix(ENTRY_PREFIX)
                        if (rel.isNotEmpty()) {
                            val out = File(tmp, rel)
                            // 防 zip slip：vsix 是外部数据，不能让它写到目录外
                            if (isInside(tmp, out)) {
                                out.parentFile?.mkdirs()
                                out.outputStream().use { o -> copyEntry(zip, o) }
                            }
                        }
                    }
                    zip.closeEntry()
                }
            }
        }

        tmp.renameTo(folder).let { ok ->
            if (!ok) {
                // 个别文件系统上 rename 会失败，退化成拷贝
                tmp.copyRecursively(folder, overwrite = true)
                tmp.deleteRecursively()
            }
        }
        return File(folder, "package.json").isFile
    }

    private data class Meta(val folderName: String)

    /** 读 `extension/package.json` 里的 publisher / name / version */
    private fun readMeta(context: Context, assetPath: String): Meta? = try {
        context.assets.open(assetPath).use { input ->
            ZipInputStream(input.buffered()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.name == "${ENTRY_PREFIX}package.json") {
                        val text = String(readEntry(zip), Charsets.UTF_8)
                        val o = JSONObject(stripBom(text))
                        val publisher = o.optString("publisher").ifBlank { "unknown" }
                        val name = o.optString("name").ifBlank { return null }
                        val version = o.optString("version").ifBlank { "0.0.0" }
                        // VS Code 的目录命名规则：全小写，publisher.name-version
                        val folder = "$publisher.$name-$version".lowercase()
                        return Meta(folder)
                    }
                    zip.closeEntry()
                }
                null
            }
        }
    } catch (t: Throwable) {
        Log.w(TAG, "读 $assetPath 的 package.json 失败", t)
        null
    }

    private fun readEntry(zip: ZipInputStream): ByteArray {
        val buf = ByteArrayOutputStream()
        val chunk = ByteArray(16 * 1024)
        while (true) {
            val n = zip.read(chunk)
            if (n <= 0) break
            buf.write(chunk, 0, n)
        }
        return buf.toByteArray()
    }

    private fun copyEntry(zip: ZipInputStream, out: java.io.OutputStream) {
        val chunk = ByteArray(16 * 1024)
        while (true) {
            val n = zip.read(chunk)
            if (n <= 0) break
            out.write(chunk, 0, n)
        }
    }

    private fun isInside(parent: File, child: File): Boolean =
        runCatching { child.canonicalPath.startsWith(parent.canonicalPath + File.separator) }
            .getOrDefault(false)

    private fun stripBom(s: String): String =
        if (s.isNotEmpty() && s[0] == '\uFEFF') s.substring(1) else s
}
