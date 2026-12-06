package com.example.termuxvscode

import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import com.example.termuxvscode.plugin.HostPlugin
import com.example.termuxvscode.plugin.PluginManager
import com.example.termuxvscode.plugin.PluginSetting
import com.google.android.material.button.MaterialButton
import kotlin.concurrent.thread

/**
 * 插件与设置页。
 *
 * 界面完全由 [HostPlugin.settings] 的声明驱动：插件只说「我要一个文本框 / 一个开关」，
 * 宿主负责渲染。好处是外部插件不需要依赖任何 UI 库，也不会把宿主界面改乱。
 */
class PluginsActivity : AppCompatActivity() {

    private lateinit var container: LinearLayout
    private lateinit var tvFooter: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_plugins)

        container = findViewById(R.id.pluginContainer)
        tvFooter = findViewById(R.id.tvPluginFooter)

        PluginManager.init(this)
        render()
    }

    private fun render() {
        container.removeAllViews()
        val plugins = PluginManager.plugins(this)
        val inflater = LayoutInflater.from(this)

        // 编辑器背景：不走插件体系（它需要选图、要写静态目录），单独一张卡片放最上面
        container.addView(buildBackgroundCard(inflater))

        plugins.forEach { plugin ->
            val card = inflater.inflate(R.layout.item_plugin, container, false)
            card.findViewById<TextView>(R.id.tvName).text = plugin.name
            card.findViewById<TextView>(R.id.tvDesc).text =
                plugin.description.ifBlank { "（无描述）" }
            card.findViewById<TextView>(R.id.tvMeta).text = buildString {
                append("v").append(plugin.version)
                append(if (plugin.builtin) " · 内置" else " · 外部")
                if (plugin.author.isNotBlank()) append(" · ").append(plugin.author)
            }

            val sw = card.findViewById<SwitchCompat>(R.id.swEnabled)
            sw.setOnCheckedChangeListener(null)
            sw.isChecked = PluginManager.isEnabled(this, plugin)
            sw.setOnCheckedChangeListener { _, checked ->
                PluginManager.setEnabled(this, plugin, checked)
                Toast.makeText(
                    this,
                    if (checked) "${plugin.name} 已启用" else "${plugin.name} 已停用",
                    Toast.LENGTH_SHORT
                ).show()
                // 环境变量类插件需要重启服务才会进到已开的终端
                tvFooter.text = "已变更，返回首页重启服务后对终端生效"
            }

            val btnConfig = card.findViewById<MaterialButton>(R.id.btnConfig)
            val settings = PluginManager.settings(this, plugin)
            btnConfig.visibility = if (settings.isEmpty()) View.GONE else View.VISIBLE
            btnConfig.setOnClickListener { showSettings(plugin, settings) }

            container.addView(card)
        }

        val errors = PluginManager.loadErrors(this)
        tvFooter.text = if (errors.isEmpty()) {
            "外部插件：把 jar 放进 ${getExternalFilesHint()} 后重启 App"
        } else {
            "加载失败 ${errors.size} 项：" + errors.joinToString("；")
        }
    }

    private fun getExternalFilesHint(): String = "files/plugins/"

    // ── 编辑器背景 ─────────────────────────────────────────────────────────

    private val pickBg = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let { installBgFromUri(it) }
    }

    private fun buildBackgroundCard(inflater: LayoutInflater): View {
        val card = inflater.inflate(R.layout.item_background, container, false)
        val sw = card.findViewById<SwitchCompat>(R.id.swBg)
        val sb = card.findViewById<SeekBar>(R.id.sbBg)
        val tv = card.findViewById<TextView>(R.id.tvBgState)

        // 可见度 0.2~0.95 映射到 0~100
        sb.progress = ((BackgroundManager.opacity(this) - 0.2f) / 0.75f * 100).toInt().coerceIn(0, 100)

        fun refreshState() {
            val has = BackgroundManager.hasImage(this)
            sw.isEnabled = has
            sb.isEnabled = has
            sw.isChecked = BackgroundManager.isEnabled(this)
            tv.text = when {
                !has -> "没设置图片。点「选择图片」，或用「下载背景包」"
                BackgroundManager.isEnabled(this) -> buildString {
                    append("已启用 · ")
                    append(BackgroundManager.packName(this@PluginsActivity).ifBlank { "本地图片" })
                    if (!BackgroundManager.isSyncedToEditor(this@PluginsActivity)) {
                        append("　·　图片还没进编辑器目录，回首页启动一次服务")
                    }
                }
                else -> "已设置图片，当前关闭"
            }
        }
        refreshState()

        sw.setOnCheckedChangeListener { _, checked ->
            BackgroundManager.setEnabled(this, checked)
            ZoomBridge.pushBackground(this)
            refreshState()
        }

        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {}
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {
                val v = 0.2f + (bar?.progress ?: 60) / 100f * 0.75f
                BackgroundManager.setOpacity(this@PluginsActivity, v)
                ZoomBridge.pushBackground(this@PluginsActivity)
            }
        })

        card.findViewById<View>(R.id.btnBgPick).setOnClickListener {
            runCatching { pickBg.launch("image/*") }
                .onFailure { Toast.makeText(this, "没有可用的图片选择器", Toast.LENGTH_SHORT).show() }
        }
        card.findViewById<View>(R.id.btnBgPack).setOnClickListener { showBgPacks() }
        card.findViewById<View>(R.id.btnBgClear).setOnClickListener {
            BackgroundManager.clear(this)
            ZoomBridge.pushBackground(this)
            refreshState()
            Toast.makeText(this, "已移除背景图", Toast.LENGTH_SHORT).show()
        }
        return card
    }

    private fun installBgFromUri(uri: android.net.Uri) {
        Toast.makeText(this, "正在处理图片…", Toast.LENGTH_SHORT).show()
        thread {
            val ok = BackgroundManager.installFromUri(this, contentResolver, uri)
            runOnUiThread {
                if (ok) {
                    ZoomBridge.pushBackground(this)
                    render()
                    Toast.makeText(this, "背景图已应用", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "图片读取失败", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** 从同一份清单里取 type=background 的条目（复用语言包的镜像下载逻辑） */
    private fun showBgPacks() {
        thread {
            val packs = runCatching {
                LanguageCatalog.load(this).filter { it.isBackground && it.canDownload }
            }.getOrDefault(emptyList())
            runOnUiThread {
                if (packs.isEmpty()) {
                    AlertDialog.Builder(this)
                        .setTitle("暂时没有可下载的背景包")
                        .setMessage(
                            "背景包和语言包共用一份清单，目前清单里还没有发布背景包。\n\n" +
                                "可以先点「选择图片」用本地的图 —— 效果一样，还能调浓度。"
                        )
                        .setPositiveButton("好", null)
                        .show()
                    return@runOnUiThread
                }
                val labels = packs.map { "${it.name}  ·  ${formatSize(it.size)}" }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle("下载背景包")
                    .setItems(labels) { _, i -> downloadBg(packs[i]) }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }
    }

    private fun downloadBg(cfg: LanguageConfig) {
        val dlg = AlertDialog.Builder(this)
            .setTitle("正在下载 ${cfg.name}")
            .setMessage("0%")
            .setCancelable(false)
            .create()
        dlg.show()
        thread {
            val file = runCatching {
                LanguageInstaller.downloadOnly(this, cfg, { }, { p ->
                    val pct = if (p.total > 0) (p.downloaded * 100 / p.total).toInt() else 0
                    runOnUiThread { dlg.setMessage("$pct%") }
                })
            }.getOrNull()

            val result: Pair<Boolean, String> = if (file == null) {
                false to "下载失败，换网络再试"
            } else {
                val r = BackgroundManager.installPack(this, file)
                runCatching { file.delete() }
                r
            }

            runOnUiThread {
                dlg.dismiss()
                if (result.first) {
                    ZoomBridge.pushBackground(this)
                    render()
                    Toast.makeText(this, "已应用「${result.second}」", Toast.LENGTH_SHORT).show()
                } else {
                    AlertDialog.Builder(this)
                        .setTitle("安装失败")
                        .setMessage(result.second)
                        .setPositiveButton("好", null)
                        .show()
                }
            }
        }
    }

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1L shl 20 -> String.format(java.util.Locale.US, "%.1f MB", bytes / 1048576.0)
        bytes >= 1L shl 10 -> String.format(java.util.Locale.US, "%d KB", bytes / 1024)
        else -> "$bytes B"
    }

    // ── 设置渲染 ───────────────────────────────────────────────────────────

    private fun showSettings(plugin: HostPlugin, settings: List<PluginSetting>) {
        val ctx = PluginManager.contextFor(this, plugin)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        // 控件 <-> 设置项 的映射，保存时统一读回
        val valueGetters = mutableListOf<Pair<PluginSetting, () -> String>>()
        val actionKeys = mutableListOf<PluginSetting>()

        settings.forEach { s ->
            when (s.type) {
                PluginSetting.Type.TOGGLE -> {
                    val sw = SwitchCompat(this).apply {
                        text = s.title
                        isChecked = s.value == "true"
                        setPadding(0, pad / 3, 0, 0)
                    }
                    root.addView(sw)
                    valueGetters.add(s to { if (sw.isChecked) "true" else "false" })
                    if (s.summary.isNotBlank()) root.addView(hint(s.summary))
                }

                PluginSetting.Type.TEXT -> {
                    root.addView(label(s.title))
                    val et = EditText(this).apply {
                        setText(s.value)
                        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                        setSingleLine(true)
                        setTextColor(getColor(R.color.text_primary))
                        setHintTextColor(getColor(R.color.text_tertiary))
                        hint = s.summary
                    }
                    root.addView(et)
                    valueGetters.add(s to { et.text?.toString().orEmpty().trim() })
                }

                PluginSetting.Type.CHOICE -> {
                    root.addView(label(s.title))
                    var index = s.options.indexOf(s.value).coerceAtLeast(0)
                    val btn = MaterialButton(this).apply {
                        text = s.options.getOrElse(index) { s.value }
                        isAllCaps = false
                    }
                    btn.setOnClickListener {
                        if (s.options.isEmpty()) return@setOnClickListener
                        index = (index + 1) % s.options.size
                        btn.text = s.options[index]
                    }
                    root.addView(btn)
                    valueGetters.add(s to { s.options.getOrElse(index) { s.value } })
                    if (s.summary.isNotBlank()) root.addView(hint(s.summary))
                }

                PluginSetting.Type.ACTION -> {
                    val btn = MaterialButton(this).apply {
                        text = s.title
                        isAllCaps = false
                    }
                    btn.setOnClickListener {
                        PluginManager.action(this@PluginsActivity, plugin, s.key)
                    }
                    root.addView(btn)
                    if (s.summary.isNotBlank()) root.addView(hint(s.summary))
                    actionKeys.add(s)
                }
            }
        }

        val scroll = android.widget.ScrollView(this).apply { addView(root) }
        AlertDialog.Builder(this)
            .setTitle(plugin.name)
            .setView(scroll)
            .setPositiveButton("保存") { _, _ ->
                valueGetters.forEach { (setting, get) ->
                    PluginManager.applySetting(this, plugin, setting, get())
                }
                Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun label(text: String) = TextView(this).apply {
        this.text = text
        setTextColor(getColor(R.color.text_primary))
        textSize = 13f
        setPadding(0, (12 * resources.displayMetrics.density).toInt(), 0, 0)
    }

    private fun hint(text: String) = TextView(this).apply {
        this.text = text
        setTextColor(getColor(R.color.text_tertiary))
        textSize = 11f
        gravity = Gravity.START
        setPadding(0, 0, 0, (8 * resources.displayMetrics.density).toInt())
    }
}
