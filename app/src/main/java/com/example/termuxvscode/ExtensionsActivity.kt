package com.example.termuxvscode

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.termuxvscode.ExtensionInstaller.Installed
import java.io.File
import java.util.Locale
import kotlin.concurrent.thread

/**
 * 扩展管理：导入 `.vsix`、查看已安装、删除。
 *
 * 为什么需要这一页：code-server 的市场是 Open VSX，微软独占的扩展（C/C++、C#、
 * Pylance、Remote 系列）不在里面，境外 CDN 在国内又经常超时。真正可靠的路子是
 * 「电脑上下载 .vsix → 传到手机 → 从这里导入」，完全绕开网络与市场收录限制。
 *
 * 安装细节见 [ExtensionInstaller]：直接把 `extension/` 子目录铺进扩展目录，
 * 不走 `code-server --install-extension`（那要先把 node 拉起来）。
 */
class ExtensionsActivity : AppCompatActivity() {

    companion object {
        private const val PREFS = "settings"

        /**
         * 扩展目录 = 工作区下的 `.vscode-extensions`，必须和 `--extensions-dir` 一致。
         *
         * 优先用服务启动时实际选定的工作区（[ServerManager.lastWorkspace]），
         * 因为工作区不可写时服务会改道，自己按偏好设置推算会和实际不一致。
         */
        fun extensionsDir(context: Context): File {
            val ws = ServerManager.lastWorkspace
                ?: context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString("ws", null)?.takeIf { it.isNotBlank() }
                ?: WorkspacePaths.default(context)
            return File(ws, ".vscode-extensions")
        }
    }

    private lateinit var dir: File
    private lateinit var rv: RecyclerView
    private lateinit var tvEmpty: TextView
    private lateinit var tvSummary: TextView

    private val items = mutableListOf<Installed>()
    private val adapter = ExtAdapter()

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { importing(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_extensions)

        dir = extensionsDir(this)
        rv = findViewById(R.id.rvExtensions)
        tvEmpty = findViewById(R.id.tvEmpty)
        tvSummary = findViewById(R.id.tvSummary)

        rv.layoutManager = LinearLayoutManager(this)
        rv.adapter = adapter

        findViewById<View>(R.id.btnImport).setOnClickListener {
            // .vsix 的 MIME 各家报得不一样（application/octet-stream / zip / 空），
            // 索性放开类型，靠包内容判断是不是合法 vsix
            runCatching { picker.launch(arrayOf("*/*")) }
                .onFailure { toast("没有可用的文件选择器") }
        }

        // 市场页：App 自己下载 vsix，绕开 Gecko 里那个没进度、易超时的下载
        findViewById<View>(R.id.btnMarket).setOnClickListener {
            startActivity(android.content.Intent(this, MarketActivity::class.java))
        }

        // 内置扩展的目录名要先登记，列表里才能标出「内置」并禁止误删
        ExtensionInstaller.rememberBuiltins(this)
        reload()
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    // ── 数据 ───────────────────────────────────────────────────────────────

    private fun reload() {
        thread {
            val list = ExtensionInstaller.listInstalled(dir)
            runOnUiThread {
                items.clear()
                items.addAll(list)
                adapter.notifyDataSetChanged()
                val total = list.sumOf { it.sizeBytes }
                tvSummary.text = if (list.isEmpty()) "已安装" else
                    "已安装 ${list.size} 个 · 共 ${formatSize(total)}"
                val empty = list.isEmpty()
                rv.visibility = if (empty) View.GONE else View.VISIBLE
                tvEmpty.visibility = if (empty) View.VISIBLE else View.GONE
                if (empty) {
                    tvEmpty.text = if (dir.exists()) {
                        "还没有装任何扩展\n点右上角「导入」选择 .vsix"
                    } else {
                        "扩展目录还没生成\n先回首页启动一次服务"
                    }
                }
            }
        }
    }

    // ── 导入 ───────────────────────────────────────────────────────────────

    private fun importing(uri: Uri) {
        val name = displayName(uri)
        toast("正在导入 ${name.take(24)}…")
        thread {
            val result = runCatching { ExtensionInstaller.installFromUri(this, uri, dir) }
            runOnUiThread {
                result.onSuccess { info ->
                    reload()
                    AlertDialog.Builder(this)
                        .setTitle("已导入 ${info.label}")
                        .setMessage(
                            "${info.publisher} · ${info.version}\n\n" +
                                "回到编辑器后按 Ctrl+R 重载页面，扩展才会被加载。"
                        )
                        .setPositiveButton("好", null)
                        .show()
                }.onFailure { e ->
                    AlertDialog.Builder(this)
                        .setTitle("导入失败")
                        .setMessage(e.message ?: "未知错误")
                        .setPositiveButton("好", null)
                        .show()
                }
            }
        }
    }

    private fun displayName(uri: Uri): String {
        val fromProvider = runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()
        return fromProvider ?: uri.lastPathSegment ?: "扩展"
    }

    // ── 卸载 ───────────────────────────────────────────────────────────────

    private fun confirmDelete(item: Installed) {
        if (item.builtin) {
            AlertDialog.Builder(this)
                .setTitle("这是内置扩展")
                .setMessage("它随安装包一起提供，删掉后下次启动服务还会自动装回来。")
                .setPositiveButton("知道了", null)
                .show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("删除 ${item.label}？")
            .setMessage("只删除这一个扩展的目录，工作区文件不受影响。")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                thread {
                    val ok = ExtensionInstaller.uninstall(dir, item.folder, item.builtin)
                    runOnUiThread {
                        if (ok) {
                            reload()
                            toast("已删除 ${item.label}")
                        } else {
                            toast("删除失败，可能已被占用")
                        }
                    }
                }
            }
            .show()
    }

    // ── 列表 ───────────────────────────────────────────────────────────────

    private inner class ExtAdapter : RecyclerView.Adapter<ExtAdapter.VH>() {

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val avatar: TextView = v.findViewById(R.id.tvAvatar)
            val name: TextView = v.findViewById(R.id.tvName)
            val meta: TextView = v.findViewById(R.id.tvMeta)
            val badge: TextView = v.findViewById(R.id.tvBadge)
            val delete: TextView = v.findViewById(R.id.btnDelete)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_extension, parent, false))

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val ext = items[position]
            holder.avatar.text = ext.label.take(1).uppercase(Locale.getDefault())
            holder.name.text = ext.label
            holder.meta.text = buildString {
                if (ext.publisher.isNotBlank()) append(ext.publisher).append(" · ")
                append("v").append(ext.version)
                append(" · ").append(formatSize(ext.sizeBytes))
            }
            holder.badge.visibility = if (ext.builtin) View.VISIBLE else View.GONE
            holder.delete.visibility = if (ext.builtin) View.GONE else View.VISIBLE
            holder.delete.setOnClickListener { confirmDelete(ext) }
        }
    }

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1L shl 20 -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
        bytes >= 1L shl 10 -> String.format(Locale.US, "%d KB", bytes / 1024)
        else -> "$bytes B"
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
