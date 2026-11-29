package com.example.termuxvscode

import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import com.example.termuxvscode.plugin.HostPlugin
import com.example.termuxvscode.plugin.PluginManager
import com.example.termuxvscode.plugin.PluginSetting
import com.google.android.material.button.MaterialButton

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
