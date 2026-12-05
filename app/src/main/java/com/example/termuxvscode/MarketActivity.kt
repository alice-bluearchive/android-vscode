package com.example.termuxvscode

import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlin.concurrent.thread

/**
 * 扩展市场：搜 Open VSX，**App 自己下载** vsix，再交给 [ExtensionInstaller] 铺进扩展目录。
 *
 * ## 为什么不直接用编辑器里的市场面板
 * code-server 自带的市场跑在 GeckoView 里：下载没有进度、超时即断、失败原因看不到，
 * 而且它的「安装」要经由 VS Code 的扩展管理服务，最后仍然落在 node 上。
 * 这里改由 App 用 [HttpURLConnection] 拉包，进度、重试、超时都能自己控制，
 * 装法与「导入 .vsix」完全一致（同一个 [ExtensionInstaller.installFromFile]）。
 *
 * ## Web 版的硬限制
 * 扩展必须有 `browser` 入口才能跑在 Web worker 里。只有 `main`（Node 入口）的扩展
 * —— C/C++、Pylance、C#、Remote 系列全是这一类 —— 装了也不会生效，VS Code 会标成
 * 不支持的扩展。所以下载完先 `inspect()` 一遍，这类包弹窗问一句再装。
 */
class MarketActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MarketActivity"
        private const val HOST = "https://open-vsx.org"
        private const val PAGE_SIZE = 30
    }

    private lateinit var dir: File
    private lateinit var rv: RecyclerView
    private lateinit var tvStatus: TextView
    private lateinit var tvEmpty: TextView
    private lateinit var etQuery: EditText
    private lateinit var loading: ProgressBar

    private val items = mutableListOf<MarketItem>()
    private val adapter = MarketAdapter()

    /** 已安装的目录名（全小写 publisher.name-version），用来把按钮标成「已装」 */
    private val installedFolders = HashSet<String>()

    /** 搜索请求序号：慢的旧请求回来时直接丢掉，避免覆盖新结果 */
    private var reqSeq = 0

    private enum class State { IDLE, BUSY, INSTALLED }

    private class MarketItem(
        val namespace: String,
        val name: String,
        val version: String,
        val label: String,
        val description: String,
        val downloads: Long,
        val url: String
    ) {
        var state: State = State.IDLE
        var progress: Int = 0
        val folderGuess: String get() = "$namespace.$name-$version".lowercase(Locale.US)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_market)

        dir = ExtensionsActivity.extensionsDir(this)
        rv = findViewById(R.id.rvMarket)
        tvStatus = findViewById(R.id.tvStatus)
        tvEmpty = findViewById(R.id.tvEmpty)
        etQuery = findViewById(R.id.etQuery)
        loading = findViewById(R.id.loading)

        rv.layoutManager = LinearLayoutManager(this)
        rv.adapter = adapter

        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<MaterialButton>(R.id.btnSearch).setOnClickListener {
            search(etQuery.text.toString())
        }
        etQuery.setOnEditorActionListener { _, actionId, event ->
            val isEnter = event?.keyCode == KeyEvent.KEYCODE_ENTER
            if (actionId == EditorInfo.IME_ACTION_SEARCH || isEnter) {
                search(etQuery.text.toString())
                true
            } else false
        }

        // 已装列表在后台读，读完把按钮状态刷一遍
        thread {
            val set = ExtensionInstaller.listInstalled(dir).map { it.folder.lowercase(Locale.US) }
            runOnUiThread {
                installedFolders.clear()
                installedFolders.addAll(set)
                items.forEach { if (installedFolders.contains(it.folderGuess)) it.state = State.INSTALLED }
                adapter.notifyDataSetChanged()
            }
        }

        search("")
    }

    // ── 搜索 ───────────────────────────────────────────────────────────────

    private fun search(query: String) {
        val q = query.trim()
        val seq = ++reqSeq
        loading.visibility = View.VISIBLE
        tvStatus.text = if (q.isEmpty()) "热门扩展（按下载量）" else "搜索「$q」…"

        thread {
            val result = runCatching { fetch(q) }
            runOnUiThread {
                if (seq != reqSeq || isFinishing) return@runOnUiThread
                loading.visibility = View.GONE
                result.onSuccess { list ->
                    items.clear()
                    items.addAll(list)
                    list.forEach {
                        if (installedFolders.contains(it.folderGuess)) it.state = State.INSTALLED
                    }
                    adapter.notifyDataSetChanged()
                    tvStatus.text = when {
                        list.isEmpty() -> "没有结果"
                        q.isEmpty() -> "热门扩展 · ${list.size} 个"
                        else -> "「$q」· ${list.size} 个结果"
                    }
                    if (list.isEmpty()) {
                        tvEmpty.visibility = View.VISIBLE
                        tvEmpty.text = "没搜到匹配的扩展\n换个关键词，或者用「导入 .vsix」"
                    } else {
                        tvEmpty.visibility = View.GONE
                    }
                }.onFailure { e ->
                    Log.w(TAG, "搜索失败", e)
                    items.clear()
                    adapter.notifyDataSetChanged()
                    tvStatus.text = "网络错误"
                    tvEmpty.visibility = View.VISIBLE
                    tvEmpty.text = buildString {
                        append("连不上 Open VSX\n")
                        append(e.message ?: "未知错误")
                        append("\n\n可以先回扩展页用「导入 .vsix」，")
                        append("或检查网络后重试。")
                    }
                }
            }
        }
    }

    private fun fetch(query: String): List<MarketItem> {
        val qs = buildString {
            append("?size=").append(PAGE_SIZE).append("&offset=0")
            append("&sortBy=downloadCount&sortOrder=desc")
            // 只要通用包：平台变体（@alpine-arm64 之类）是给原生扩展宿主用的，
            // Web 版装了也没意义，还会拖一份几十 MB 的无用二进制
            append("&targetPlatform=universal")
            if (query.isNotEmpty()) {
                append("&query=").append(URLEncoder.encode(query, "UTF-8"))
            }
        }
        val body = httpGet("$HOST/api/-/search$qs")
        val arr = JSONObject(body).optJSONArray("extensions") ?: JSONArray()
        val out = ArrayList<MarketItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val files = o.optJSONObject("files")
            val dl = files?.optString("download").orEmpty()
            if (dl.isBlank()) continue
            // targetPlatform 过滤不总是生效，URL 里带 @ 的一律跳过
            if (dl.contains("@")) continue
            val ns = o.optString("namespace")
            val name = o.optString("name")
            if (ns.isBlank() || name.isBlank()) continue
            out.add(
                MarketItem(
                    namespace = ns,
                    name = name,
                    version = o.optString("version", "0.0.0"),
                    label = o.optString("displayName").ifBlank { name },
                    description = o.optString("description"),
                    downloads = o.optLong("downloadCount"),
                    url = if (dl.startsWith("http")) dl else HOST + dl
                )
            )
        }
        return out
    }

    private fun httpGet(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("User-Agent", "TermuxVSCode")
            setRequestProperty("Accept", "application/json")
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) error("HTTP $code")
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    // ── 安装 ───────────────────────────────────────────────────────────────

    private fun install(item: MarketItem, pos: Int) {
        if (item.state == State.BUSY || item.state == State.INSTALLED) return
        item.state = State.BUSY
        item.progress = 0
        refresh(pos, item)

        thread {
            val tmp = File(cacheDir, "market-${System.currentTimeMillis()}.vsix")
            try {
                val lastPct = intArrayOf(-1)
                ExtensionInstaller.download(item.url, tmp) { done, total ->
                    if (total > 0) {
                        val pct = ((done * 100) / total).toInt()
                        if (pct != lastPct[0]) {
                            lastPct[0] = pct
                            runOnUiThread {
                                item.progress = pct
                                refresh(pos, item)
                            }
                        }
                    }
                }

                // 兼容性预检：只有 Node 入口的扩展在 Web 版跑不起来
                val info = ExtensionInstaller.inspect(tmp)
                if (info != null && !info.webCapable && info.main != null) {
                    runOnUiThread { askIncompatible(item, pos, info, tmp) }
                    return@thread
                }

                doInstall(item, pos, tmp)
            } catch (t: Throwable) {
                Log.w(TAG, "下载 ${item.name} 失败", t)
                runCatching { tmp.delete() }
                runOnUiThread {
                    item.state = State.IDLE
                    refresh(pos, item)
                    toast("下载失败：${t.message ?: "网络错误"}")
                }
            }
        }
    }

    private fun doInstall(item: MarketItem, pos: Int, tmp: File) {
        thread {
            val result = runCatching { ExtensionInstaller.installFromFile(tmp, dir) }
            runCatching { tmp.delete() }
            runOnUiThread {
                result.onSuccess { info ->
                    installedFolders.add(info.folder.lowercase(Locale.US))
                    item.state = State.INSTALLED
                    refresh(pos, item)
                    toast("已安装 ${info.label}")
                }.onFailure { e ->
                    item.state = State.IDLE
                    refresh(pos, item)
                    AlertDialog.Builder(this)
                        .setTitle("安装失败")
                        .setMessage(e.message ?: "未知错误")
                        .setPositiveButton("好", null)
                        .show()
                }
            }
        }
    }

    private fun askIncompatible(item: MarketItem, pos: Int, info: ExtensionInstaller.Inspect, tmp: File) {
        item.state = State.IDLE
        refresh(pos, item)
        AlertDialog.Builder(this)
            .setTitle("这个扩展可能装了也没用")
            .setMessage(
                "${info.label} 只有 Node 入口（main），没有 browser 入口。\n\n" +
                    "Web 版 code-server 跑不了这类扩展 —— C/C++、Pylance、C#、Remote 系列" +
                    "都是这样，装上之后 VS Code 会标成「不支持的扩展」。\n\n仍要安装吗？"
            )
            .setNegativeButton("算了") { _, _ -> runCatching { tmp.delete() } }
            .setPositiveButton("仍要安装") { _, _ ->
                item.state = State.BUSY
                refresh(pos, item)
                doInstall(item, pos, tmp)
            }
            .show()
    }

    /** 列表可能已经被新一次搜索换掉了，pos 要先校验 */
    private fun refresh(pos: Int, item: MarketItem) {
        if (pos in items.indices && items[pos] === item) {
            adapter.notifyItemChanged(pos)
        }
    }

    // ── 列表 ───────────────────────────────────────────────────────────────

    private inner class MarketAdapter : RecyclerView.Adapter<MarketAdapter.VH>() {

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val avatar: TextView = v.findViewById(R.id.tvAvatar)
            val name: TextView = v.findViewById(R.id.tvName)
            val meta: TextView = v.findViewById(R.id.tvMeta)
            val desc: TextView = v.findViewById(R.id.tvDesc)
            val action: TextView = v.findViewById(R.id.btnAction)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_market, parent, false))

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.avatar.text = item.label.take(1).uppercase(Locale.getDefault())
            holder.name.text = item.label
            holder.meta.text = buildString {
                append(item.namespace).append(" · v").append(item.version)
                if (item.downloads > 0) append(" · ⬇ ").append(fmtCount(item.downloads))
            }
            holder.desc.text = item.description.ifBlank { "（没有简介）" }

            when (item.state) {
                State.INSTALLED -> {
                    holder.action.text = "已装"
                    holder.action.setTextColor(0xFF6B6B6B.toInt())
                    holder.action.isEnabled = false
                }
                State.BUSY -> {
                    holder.action.text = if (item.progress > 0) "${item.progress}%" else "…"
                    holder.action.setTextColor(0xFF9A9A9A.toInt())
                    holder.action.isEnabled = false
                }
                State.IDLE -> {
                    holder.action.text = "安装"
                    holder.action.setTextColor(0xFF3B9EE0.toInt())
                    holder.action.isEnabled = true
                }
            }

            val tap = View.OnClickListener { install(item, holder.bindingAdapterPosition) }
            holder.action.setOnClickListener(tap)
            holder.itemView.setOnClickListener(tap)
        }
    }

    private fun fmtCount(n: Long): String = when {
        n >= 1_000_000 -> String.format(Locale.US, "%.1fM", n / 1_000_000.0)
        n >= 1_000 -> String.format(Locale.US, "%.1fK", n / 1_000.0)
        else -> n.toString()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
