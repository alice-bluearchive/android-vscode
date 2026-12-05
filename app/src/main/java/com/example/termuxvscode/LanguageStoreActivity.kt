package com.example.termuxvscode

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import java.io.File
import kotlin.concurrent.thread

/**
 * 语言包市场。
 *
 * 数据来源：LanguageCatalog（远程清单 → assets 兜底）
 * 安装：LanguageInstaller（镜像加速下载 + 断点续传 + 解压）
 * 状态：安装 / 卸载 / 下载进度实时反映到列表
 *
 * 安装或卸载后写入 SharedPreferences 的 langs_dirty 标记，
 * MainActivity 回到前台会提示重启服务，从而刷新 PATH / PYTHONHOME 等环境变量。
 */
class LanguageStoreActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "LangStore"
        const val PREF_LANGS_DIRTY = "langs_dirty"
    }

    private lateinit var adapter: LanguageAdapter
    private val rows = mutableListOf<LanguageAdapter.RowState>()

    private lateinit var tvStorage: TextView
    private lateinit var tvStorageHint: TextView
    private lateinit var pbStorage: ProgressBar
    private lateinit var pbLoading: ProgressBar
    private lateinit var tvEmpty: TextView

    private val importLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) promptNameAndImport(uri) else pendingImportId = null
        }

    /** 从某一行的「本地导入」进来时记住目标 id，用作目录名默认值 */
    private var pendingImportId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_language_store)

        tvStorage = findViewById(R.id.tvStorage)
        tvStorageHint = findViewById(R.id.tvStorageHint)
        pbStorage = findViewById(R.id.pbStorage)
        pbLoading = findViewById(R.id.pbLoading)
        tvEmpty = findViewById(R.id.tvEmpty)

        adapter = LanguageAdapter { row -> onRowAction(row) }
        findViewById<RecyclerView>(R.id.rvLanguages).apply {
            layoutManager = LinearLayoutManager(this@LanguageStoreActivity)
            adapter = this@LanguageStoreActivity.adapter
        }

        findViewById<MaterialButton>(R.id.btnRefresh).setOnClickListener { loadCatalog(showToast = true) }
        findViewById<MaterialButton>(R.id.btnCleanCache).setOnClickListener { doCleanCache() }
        findViewById<MaterialButton>(R.id.btnImportLocal).setOnClickListener {
            pendingImportId = null
            importLauncher.launch(arrayOf("*/*"))
        }

        loadCatalog(showToast = false)
    }

    // ── 清单加载 ───────────────────────────────────────────────────────────

    private fun loadCatalog(showToast: Boolean) {
        pbLoading.visibility = View.VISIBLE
        thread {
            // 老版本装的语言包可能缺执行位、或软链还指着 Termux 原始路径，
            // 这里每次进页面顺手修一遍（幂等、纯 chmod，开销可忽略）
            LanguageInstaller.langsDir(this).listFiles()
                ?.filter { it.isDirectory }
                ?.forEach { LanguageInstaller.repairPermissions(it) }

            // 同一份清单里还有背景包（type=background），那是设置页的事，
            // 这里只列真正的语言包，免得用户以为背景图能影响 PATH
            val configs = LanguageCatalog.load(this).filter { !it.isBackground }
            runOnUiThread {
                rows.clear()
                configs.forEach { cfg ->
                    val row = LanguageAdapter.RowState(cfg)
                    applyInstalledState(row)
                    rows.add(row)
                }
                adapter.submit(rows.toList())
                pbLoading.visibility = View.GONE
                tvEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
                updateStorageAsync()
                if (showToast) {
                    Toast.makeText(this, "清单已刷新（${rows.size} 项）", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /** 读磁盘真实状态覆盖到 row 上 */
    private fun applyInstalledState(row: LanguageAdapter.RowState) {
        val c = row.config
        when {
            LanguageInstaller.isInstalled(this, c.id) -> {
                row.status = LanguageAdapter.Status.INSTALLED
                row.installedVersion = LanguageInstaller.installedVersion(this, c.id) ?: c.version
                row.sizeOnDisk = LanguageInstaller.installedSize(this, c.id)
            }
            // core 组件（Node.js）随 CS.pkg 内置，天然"已安装"
            c.isCore -> {
                row.status = LanguageAdapter.Status.INSTALLED
                row.installedVersion = c.version
                row.sizeOnDisk = 0L
            }
            else -> {
                row.status = LanguageAdapter.Status.NOT_INSTALLED
                row.installedVersion = null
                row.sizeOnDisk = 0L
            }
        }
    }

    // ── 存储统计 ───────────────────────────────────────────────────────────

    private fun updateStorageAsync() {
        // rows 只在主线程改，这里先取快照，避免后台线程并发读
        val installedCount = rows.count {
            it.status == LanguageAdapter.Status.INSTALLED && !it.config.isCore
        }
        thread {
            val langsSize = LanguageInstaller.totalInstalledSize(this)
            val cacheSize = LanguageInstaller.dirSize(File(cacheDir, "downloads"))
            val free = filesDir.usableSpace
            runOnUiThread {
                tvStorage.text = "📊 存储占用：${formatSize(langsSize)}"
                tvStorageHint.text = "已安装 $installedCount 个语言包 · 下载缓存 ${formatSize(cacheSize)} · 磁盘可用 ${formatSize(free)}"
            }
        }
    }

    private fun doCleanCache() {
        thread {
            val freed = LanguageInstaller.cleanCache(this)
            runOnUiThread {
                if (freed > 0) {
                    Toast.makeText(this, "🧹 已清理 ${formatSize(freed)} 下载缓存", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "没有可清理的缓存", Toast.LENGTH_SHORT).show()
                }
                updateStorageAsync()
            }
        }
    }

    // ── 行点击 ─────────────────────────────────────────────────────────────

    private fun onRowAction(row: LanguageAdapter.RowState) {
        val c = row.config
        when {
            row.isBusy -> {
                if (row.status == LanguageAdapter.Status.DOWNLOADING) {
                    LanguageInstaller.cancel()
                    row.status = LanguageAdapter.Status.NOT_INSTALLED
                    row.progress = 0
                    adapter.refresh(row)
                    Toast.makeText(this, "已取消下载", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "正在解压，请稍候…", Toast.LENGTH_SHORT).show()
                }
            }

            c.isCore -> Toast.makeText(this, "${c.name} 为内置组件，随 App 提供", Toast.LENGTH_SHORT).show()

            row.status == LanguageAdapter.Status.INSTALLED -> showInstalledDialog(row)

            else -> showInstallDialog(row)
        }
    }

    private fun showInstallDialog(row: LanguageAdapter.RowState) {
        val c = row.config
        if (!c.canDownload) {
            // 清单里没有在线地址（例如还没发布的语言包）时，退回本地导入：
            // 直接拉起文件选择器，省得用户自己去找入口再猜目录名
            AlertDialog.Builder(this)
                .setTitle("安装 ${c.name}")
                .setMessage(
                    buildString {
                        appendLine("版本：${c.version}")
                        appendLine("该语言包暂无在线下载地址。")
                        appendLine()
                        append("请选择已下载的 ${c.id}-langpack.tar.gz，将解压到 langs/${c.id}。")
                    }
                )
                .setPositiveButton("选择本地文件") { _, _ ->
                    pendingImportId = c.id
                    importLauncher.launch(arrayOf("*/*"))
                }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        val mirror = DownloadMirror.labelFor(DownloadMirror.primaryUrl(c.downloadUrl))
        AlertDialog.Builder(this)
            .setTitle("安装 ${c.name}")
            .setMessage(
                buildString {
                    appendLine("版本：${c.version}")
                    if (c.size > 0) appendLine("大小：${formatSize(c.size)}")
                    appendLine("下载源：$mirror")
                    appendLine()
                    append("将从加速镜像下载，支持断点续传；中断后可再次点击继续。")
                }
            )
            .setPositiveButton("下载安装") { _, _ -> startDownload(row) }
            // 本地已有压缩包、或网络一直不通时，直接走文件导入，不用等下载
            .setNeutralButton("从本地文件导入") { _, _ ->
                pendingImportId = c.id
                importLauncher.launch(arrayOf("*/*"))
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showInstalledDialog(row: LanguageAdapter.RowState) {
        val c = row.config
        AlertDialog.Builder(this)
            .setTitle(c.name)
            .setMessage(
                buildString {
                    appendLine("已安装版本：${row.installedVersion ?: c.version}")
                    if (row.sizeOnDisk > 0) appendLine("磁盘占用：${formatSize(row.sizeOnDisk)}")
                    append("目录：langs/${c.id}")
                }
            )
            .setItems(arrayOf("重新安装（覆盖）", "重新校准权限并自检", "卸载并删除文件")) { _, which ->
                when (which) {
                    0 -> startDownload(row)
                    1 -> repairAndTest(row)
                    2 -> confirmUninstall(row)
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 重装权限位 + 真跑一次 python，把结论直接摆给用户看 */
    private fun repairAndTest(row: LanguageAdapter.RowState) {
        val c = row.config
        Toast.makeText(this, "正在校准权限并自检…", Toast.LENGTH_SHORT).show()
        thread {
            val fixed = LanguageInstaller.repairPermissions(LanguageInstaller.langDir(this, c.id))
            val st = LanguageInstaller.runSelfTest(this, c.id)
            runOnUiThread {
                AlertDialog.Builder(this)
                    .setTitle(if (st.ok) "✅ 自检通过" else "⚠️ 自检未通过")
                    .setMessage("已校准 $fixed 个文件/目录\n\n${st.detail}")
                    .setPositiveButton("好", null)
                    .show()
                if (st.ok) markLangsDirty()
            }
        }
    }

    private fun confirmUninstall(row: LanguageAdapter.RowState) {
        val c = row.config
        AlertDialog.Builder(this)
            .setTitle("卸载 ${c.name}")
            .setMessage("将删除 langs/${c.id} 目录（${formatSize(row.sizeOnDisk)}），不可恢复。确定吗？")
            .setPositiveButton("卸载") { _, _ ->
                thread {
                    val ok = LanguageInstaller.uninstall(this, c.id)
                    runOnUiThread {
                        if (ok) {
                            applyInstalledState(row)
                            adapter.refresh(row)
                            markLangsDirty()
                            updateStorageAsync()
                            Toast.makeText(this, "${c.name} 已卸载，重启服务后生效", Toast.LENGTH_SHORT).show()
                            askRestart()
                        } else {
                            Toast.makeText(this, "卸载失败，请检查文件占用", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ── 下载 ───────────────────────────────────────────────────────────────

    private fun startDownload(row: LanguageAdapter.RowState) {
        val c = row.config
        row.status = LanguageAdapter.Status.DOWNLOADING
        row.progress = 0
        row.message = ""
        adapter.refresh(row)
        Log.i(TAG, "start download ${c.id} from ${DownloadMirror.primaryUrl(c.downloadUrl)}")

        LanguageInstaller.downloadAndInstall(
            context = this,
            config = c,
            onLog = { msg -> Log.d(TAG, msg) },
            onProgress = { p ->
                runOnUiThread {
                    if (p.total > 0 && p.downloaded >= p.total) {
                        // 字节已下完，接下来是解压
                        row.status = LanguageAdapter.Status.EXTRACTING
                    } else {
                        row.status = LanguageAdapter.Status.DOWNLOADING
                        row.progress = p.percent
                    }
                    adapter.refresh(row)
                }
            },
            onDone = { success, reason ->
                runOnUiThread {
                    if (success) {
                        applyInstalledState(row)
                        markLangsDirty()
                        Toast.makeText(this, "${c.name} 安装完成", Toast.LENGTH_SHORT).show()
                        askRestart()
                    } else {
                        row.status = LanguageAdapter.Status.FAILED
                        row.message = if (reason.isBlank()) "失败，点重试" else "$reason（点重试）"
                        row.progress = 0
                        Toast.makeText(this, reason.ifBlank { "安装失败" }, Toast.LENGTH_LONG).show()
                    }
                    adapter.refresh(row)
                    updateStorageAsync()
                }
            }
        )
    }

    // ── 本地导入 ───────────────────────────────────────────────────────────

    private fun promptNameAndImport(uri: Uri) {
        val input = TextInputEditText(this).apply {
            hint = "例如: python, go"
            setText(pendingImportId.orEmpty())
        }
        val container = android.widget.FrameLayout(this)
        val params = android.widget.FrameLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(60, 20, 60, 20) }
        input.layoutParams = params
        container.addView(input)

        AlertDialog.Builder(this)
            .setTitle("输入语言目录名")
            .setMessage("将解压到 langs/ 下的同名目录")
            .setView(container)
            .setPositiveButton("安装") { _, _ ->
                val name = input.text.toString().trim().lowercase()
                pendingImportId = null
                if (name.isBlank()) {
                    Toast.makeText(this, "名称不能为空", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                pbLoading.visibility = View.VISIBLE
                LanguageInstaller.installFromUri(
                    context = this,
                    uri = uri,
                    langName = name,
                    onLog = { msg -> Log.d(TAG, msg) },
                    onDone = { ok, reason ->
                        runOnUiThread {
                            pbLoading.visibility = View.GONE
                            Toast.makeText(
                                this,
                                if (ok) "$name 安装完成" else "安装失败：${reason.ifBlank { "未知原因" }}",
                                Toast.LENGTH_LONG
                            ).show()
                            if (ok) {
                                markLangsDirty()
                                loadCatalog(showToast = false)
                                askRestart()
                            }
                        }
                    }
                )
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ── 环境变量刷新 ───────────────────────────────────────────────────────

    private fun markLangsDirty() {
        getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit().putBoolean(PREF_LANGS_DIRTY, true).apply()
    }

    /** 装了新语言包，必须重启 code-server 才能把新 PATH 注入所有终端 */
    private fun askRestart() {
        if (!ServerManager.isRunning) {
            toastRestartLater()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("需要重启服务")
            .setMessage("语言包已变更，重启 code-server 后新的 PATH / PYTHONHOME 才会生效。现在重启吗？")
            .setPositiveButton("立即重启") { _, _ ->
                restartServer()
                getSharedPreferences("settings", Context.MODE_PRIVATE)
                    .edit().putBoolean(PREF_LANGS_DIRTY, false).apply()
            }
            .setNegativeButton("稍后", null)
            .show()
    }

    private fun toastRestartLater() {
        Toast.makeText(this, "下次启动服务时自动生效", Toast.LENGTH_SHORT).show()
    }

    private fun restartServer() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        ServerManager.stop()
        stopService(Intent(this, ServerService::class.java))
        val i = Intent(this, ServerService::class.java).apply {
            putExtra("pwd", prefs.getString("pwd", "admin123"))
            putExtra("ws", prefs.getString("ws", WorkspacePaths.default(this@LanguageStoreActivity)))
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i) else startService(i)
        Toast.makeText(this, "服务正在重启…", Toast.LENGTH_SHORT).show()
    }
}
