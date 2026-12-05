package com.example.termuxvscode

import android.content.Context
import android.net.Uri
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * 扩展安装器：把 `.vsix` 铺进 code-server 的扩展目录。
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
 * ## 为什么要有「从文件导入」
 * code-server 的市场是 Open VSX：不收录微软独占的扩展（C/C++、C#、Pylance、Remote 系列），
 * CDN 又在境外、国内直连经常超时。真正可靠的路子是：在电脑上把 `.vsix` 下下来，
 * 传到手机，从 App 里选文件装进去 —— 不依赖网络，也不受市场收录限制。
 *
 * 安装是幂等的：目标目录里已经有 package.json 就跳过，只在首次或版本升级时真正解压。
 */
object ExtensionInstaller {

    private const val TAG = "ExtensionInstaller"
    private const val ASSET_DIR = "extensions"
    private const val ENTRY_PREFIX = "extension/"

    /** 扩展目录里 VS Code 自己写的名字，不是扩展 */
    private val NOT_EXTENSIONS = setOf("extensions.json", ".obsolete", "node_modules")

    data class Installed(
        val folder: String,
        val name: String,
        val displayName: String,
        val publisher: String,
        val version: String,
        val sizeBytes: Long,
        /** APK 内置扩展：删了下次启动又会装回来，所以列表里标出来且不允许删 */
        val builtin: Boolean
    ) {
        val label: String get() = displayName.ifBlank { name }
    }

    private data class Meta(
        val folderName: String,
        val name: String,
        val displayName: String,
        val publisher: String,
        val version: String
    )

    private data class InstallResult(val info: Installed, val fresh: Boolean)

    /** 内置扩展的目录名，启动时登记一次 */
    private val builtinFolders = HashSet<String>()

    // ── 安装 ───────────────────────────────────────────────────────────────

    /**
     * 把 assets/extensions 下的所有 .vsix 安装到扩展目录（幂等）。
     *
     * @return 本次新装的数量
     */
    fun installBuiltins(context: Context, extensionsDir: File, onLog: (String) -> Unit): Int {
        val names = runCatching { context.assets.list(ASSET_DIR) }
            .getOrNull()
            ?.filter { it.endsWith(".vsix", ignoreCase = true) }
            ?: return 0

        rememberBuiltins(context)
        if (names.isEmpty()) return 0

        extensionsDir.mkdirs()
        var installed = 0
        for (name in names) {
            val fresh = runCatching {
                installFrom({ context.assets.open("$ASSET_DIR/$name") }, extensionsDir)?.fresh == true
            }.onFailure { Log.w(TAG, "安装 $name 失败", it) }.getOrDefault(false)
            if (fresh) {
                installed++
                onLog("已内置扩展：${name.removeSuffix(".vsix")}")
                if (name.contains("language-pack")) {
                    onLog("   界面语言：命令面板（Ctrl+Shift+P）搜 Configure Display Language")
                }
            }
        }
        return installed
    }

    /**
     * 从本地文件安装。
     *
     * @throws IllegalStateException 文件不存在或不是合法 vsix
     */
    fun installFromFile(vsix: File, extensionsDir: File): Installed {
        if (!vsix.isFile) error("文件不存在：${vsix.name}")
        val r = installFrom({ vsix.inputStream() }, extensionsDir)
            ?: error("不是有效的 .vsix（缺少 extension/package.json）")
        return r.info
    }

    /**
     * 从系统文件选择器返回的 uri 安装。
     *
     * content:// 只能顺序读一次，而安装要先读元数据再解压，所以先落到 cache 再读两遍。
     */
    fun installFromUri(context: Context, uri: Uri, extensionsDir: File): Installed {
        val tmp = File(context.cacheDir, "import-${System.currentTimeMillis()}.vsix")
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { out -> input.copyTo(out, 1 shl 16) }
            } ?: error("读不到这个文件（可能是权限不足）")
            return installFromFile(tmp, extensionsDir)
        } finally {
            runCatching { tmp.delete() }
        }
    }

    /** @return null 表示文件不是 vsix */
    private fun installFrom(open: () -> InputStream, extensionsDir: File): InstallResult? {
        val meta = readMeta(open()) ?: return null
        val dir = extensionsDir.apply { mkdirs() }
        val folder = File(dir, meta.folderName)
        val fresh = !File(folder, "package.json").isFile

        if (fresh) {
            // 先解到临时目录再整体改名，避免中途失败留下半截目录被 VS Code 当成损坏扩展
            val tmp = File(dir, ".tmp-${meta.folderName}")
            tmp.deleteRecursively()
            tmp.mkdirs()
            unzipExtension(open(), tmp)
            if (!File(tmp, "package.json").isFile) {
                tmp.deleteRecursively()
                error("解压后没有 package.json，可能不是 .vsix")
            }
            if (!tmp.renameTo(folder)) {
                // 个别文件系统上 rename 会失败，退化成拷贝
                tmp.copyRecursively(folder, overwrite = true)
                tmp.deleteRecursively()
            }

            // 同一个扩展的旧版本目录要清掉：内置包升级（比如语言包 1.131 → 1.148）
            // 会铺出一个新目录，留着旧的 VS Code 会看到两份，容易用到过期的那份。
            val prefix = "${meta.publisher}.${meta.name}-".lowercase()
            dir.listFiles()?.forEach { old ->
                if (old.isDirectory &&
                    old.name.lowercase().startsWith(prefix) &&
                    old.name != meta.folderName
                ) {
                    runCatching { old.deleteRecursively() }
                }
            }
        }

        return InstallResult(
            Installed(
                folder = meta.folderName,
                name = meta.name,
                displayName = meta.displayName,
                publisher = meta.publisher,
                version = meta.version,
                sizeBytes = folderSize(folder),
                builtin = isBuiltin(meta.folderName)
            ),
            fresh
        )
    }

    private fun unzipExtension(input: InputStream, target: File) {
        ZipInputStream(input.buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val entryName = entry.name
                if (!entry.isDirectory && entryName.startsWith(ENTRY_PREFIX)) {
                    val rel = entryName.removePrefix(ENTRY_PREFIX)
                    if (rel.isNotEmpty() && !rel.contains("..")) {
                        val out = File(target, rel)
                        // 防 zip slip：vsix 是外部数据，不能让它写到目录外
                        if (isInside(target, out)) {
                            out.parentFile?.mkdirs()
                            out.outputStream().use { o -> copyEntry(zip, o) }
                        }
                    }
                }
                zip.closeEntry()
            }
        }
    }

    // ── 列表 / 卸载 ────────────────────────────────────────────────────────

    fun listInstalled(extensionsDir: File): List<Installed> {
        val dirs = extensionsDir.listFiles() ?: return emptyList()
        return dirs.asSequence()
            .filter { it.isDirectory && !it.name.startsWith(".") && it.name !in NOT_EXTENSIONS }
            .mapNotNull { readInstalled(it) }
            .sortedBy { it.label.lowercase() }
            .toList()
    }

    private fun readInstalled(folder: File): Installed? {
        val pkg = File(folder, "package.json")
        if (!pkg.isFile) return null
        return runCatching {
            val o = JSONObject(stripBom(pkg.readText()))
            Installed(
                folder = folder.name,
                name = o.optString("name", folder.name),
                displayName = o.optString("displayName"),
                publisher = o.optString("publisher"),
                version = o.optString("version"),
                sizeBytes = folderSize(folder),
                builtin = isBuiltin(folder.name)
            )
        }.getOrNull()
    }

    /** @return false 表示内置扩展不给删，或者目录不存在 */
    fun uninstall(extensionsDir: File, folderName: String, builtin: Boolean): Boolean {
        if (builtin) return false
        val target = File(extensionsDir, folderName)
        if (!isInside(extensionsDir, target) || !target.exists()) return false
        return runCatching { target.deleteRecursively() }.getOrDefault(false)
    }

    // ── 元数据 ─────────────────────────────────────────────────────────────

    private fun readMeta(input: InputStream): Meta? = try {
        ZipInputStream(input.buffered()).use { zip ->
            var meta: Meta? = null
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name == "${ENTRY_PREFIX}package.json") {
                    val o = JSONObject(stripBom(String(readEntry(zip), Charsets.UTF_8)))
                    val publisher = o.optString("publisher").ifBlank { "unknown" }
                    val name = o.optString("name")
                    val version = o.optString("version").ifBlank { "0.0.0" }
                    if (name.isNotBlank()) {
                        meta = Meta(
                            // VS Code 的目录命名规则：全小写，publisher.name-version
                            folderName = "$publisher.$name-$version".lowercase(),
                            name = name,
                            displayName = o.optString("displayName"),
                            publisher = publisher,
                            version = version
                        )
                    }
                    break
                }
                zip.closeEntry()
            }
            meta
        }
    } catch (t: Throwable) {
        Log.w(TAG, "读 package.json 失败", t)
        null
    }

    /** 登记 APK 内置扩展的目录名（读一次 vsix 的 package.json，成本可忽略） */
    fun rememberBuiltins(context: Context) {        val names = runCatching { context.assets.list(ASSET_DIR) }.getOrNull() ?: return
        synchronized(builtinFolders) {
            builtinFolders.clear()
            for (n in names.filter { it.endsWith(".vsix", ignoreCase = true) }) {
                runCatching {
                    context.assets.open("$ASSET_DIR/$n").use { input ->
                        readMeta(input)?.let { builtinFolders.add(it.folderName) }
                    }
                }
            }
        }
    }

    private fun isBuiltin(folderName: String): Boolean =
        synchronized(builtinFolders) { folderName in builtinFolders }

    private fun folderSize(dir: File): Long =
        runCatching { dir.walkTopDown().filter { it.isFile }.sumOf { it.length() } }.getOrDefault(0L)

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

    // ── 预检 / 下载（扩展市场用） ──────────────────────────────────────────

    /**
     * 安装前的「体检」结果。
     *
     * Web 版 code-server 只跑得动带 **browser 入口** 的扩展；只有 `main`（Node 入口）
     * 的扩展需要本地扩展宿主，装了也不会生效 —— C/C++、Pylance、C#、Remote 系列
     * 全是这一类。市场页拿这个结果决定要不要先警告一句。
     */
    data class Inspect(
        val folder: String,
        val name: String,
        val label: String,
        val publisher: String,
        val version: String,
        val browser: String?,
        val main: String?,
        val kind: List<String>
    ) {
        val webCapable: Boolean get() = !browser.isNullOrBlank()
    }

    /** 读 vsix 里的 package.json，不解压整包 */
    fun inspect(vsix: File): Inspect? {
        if (!vsix.isFile) return null
        return runCatching {
            java.util.zip.ZipFile(vsix).use { zip ->
                val entry = zip.getEntry("${ENTRY_PREFIX}package.json") ?: return null
                val text = zip.getInputStream(entry).use { it.readBytes().toString(Charsets.UTF_8) }
                val o = JSONObject(stripBom(text))
                val publisher = o.optString("publisher").ifBlank { "unknown" }
                val name = o.optString("name").ifBlank { return null }
                val version = o.optString("version").ifBlank { "0.0.0" }
                val kind = o.optJSONArray("extensionKind")?.let { arr ->
                    (0 until arr.length()).mapNotNull { arr.optString(it) }
                } ?: emptyList()
                Inspect(
                    folder = "$publisher.$name-$version".lowercase(),
                    name = name,
                    label = o.optString("displayName").ifBlank { name },
                    publisher = publisher,
                    version = version,
                    browser = o.optString("browser").takeIf { it.isNotBlank() },
                    main = o.optString("main").takeIf { it.isNotBlank() },
                    kind = kind
                )
            }
        }.onFailure { Log.w(TAG, "预检 ${vsix.name} 失败", it) }.getOrNull()
    }

    /**
     * 把 vsix 下到本地。
     *
     * 走 App 自己下载而不是让 Gecko 去点市场按钮：浏览器下载没有进度、超时就断，
     * 而且失败原因看不见。这里能报进度、能重试，也能换镜像。
     */
    fun download(url: String, dest: File, onProgress: (Long, Long) -> Unit) {
        val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "TermuxVSCode")
        }
        try {
            conn.connect()
            val code = conn.responseCode
            if (code !in 200..299) error("HTTP $code")
            val total = conn.contentLengthLong
            var done = 0L
            dest.parentFile?.mkdirs()
            conn.inputStream.use { input ->
                dest.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        done += n
                        onProgress(done, total)
                    }
                }
            }
            if (done <= 0L) error("下载到的文件是空的")
        } finally {
            conn.disconnect()
        }
    }

    private fun stripBom(s: String): String =
        if (s.isNotEmpty() && s[0] == '\uFEFF') s.substring(1) else s
}
