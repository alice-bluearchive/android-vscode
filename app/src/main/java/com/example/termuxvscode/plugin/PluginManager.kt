package com.example.termuxvscode.plugin

import android.content.Context
import android.util.Log
import com.example.termuxvscode.ShellRunner
import dalvik.system.DexClassLoader
import java.io.File
import java.util.zip.ZipFile

/**
 * 插件管理器：注册内置插件、扫描外部插件、维护启用状态。
 *
 * 外部插件放在 files/plugins/ 下的 .jar / .apk，必须包含：
 *   · classes.dex（编译器产物）
 *   · META-INF/plugin.properties，内容 `main=com.example.MyPlugin`
 * 类需继承 [HostPlugin] —— 它由 App 提供，插件的 classloader 以 App 的为父，
 * 所以插件不需要把 SPI 打进自己的包里。
 *
 * 任何插件加载失败都只会让这一条插件不可用，不影响其它插件与宿主。
 */
object PluginManager {

    private const val TAG = "PluginManager"
    private const val PREF = "plugin_prefs"
    private const val DIR_PLUGINS = "plugins"
    private const val DIR_DATA = "plugin-data"

    private val registry = LinkedHashMap<String, HostPlugin>()
    private val loadErrors = mutableListOf<String>()
    private var initialized = false

    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        val app = context.applicationContext

        BuiltinPlugins.all().forEach { registry[it.id] = it }
        scanExternal(app)

        registry.values.forEach { p ->
            val ctx = contextFor(app, p)
            runCatching { p.onLoad(ctx) }
                .onFailure { Log.w(TAG, "onLoad 失败：${p.id}", it) }
            if (isEnabled(app, p)) {
                runCatching { p.onEnable(ctx) }
                    .onFailure { Log.w(TAG, "onEnable 失败：${p.id}", it) }
            }
        }
        initialized = true
    }

    fun plugins(context: Context): List<HostPlugin> {
        init(context)
        return registry.values.sortedBy { if (it.builtin) 0 else 1 }
    }

    fun loadErrors(context: Context): List<String> {
        init(context)
        return loadErrors.toList()
    }

    fun isEnabled(context: Context, p: HostPlugin): Boolean =
        prefs(context).getBoolean("enabled_${p.id}", p.builtin)

    fun setEnabled(context: Context, p: HostPlugin, enabled: Boolean) {
        prefs(context).edit().putBoolean("enabled_${p.id}", enabled).apply()
        val ctx = contextFor(context, p)
        runCatching { if (enabled) p.onEnable(ctx) else p.onDisable(ctx) }
            .onFailure { Log.w(TAG, "切换 ${p.id} 失败", it) }
    }

    /** 设置项（带上插件当前的取值） */
    fun settings(context: Context, p: HostPlugin): List<PluginSetting> =
        runCatching { p.settings(contextFor(context, p)) }.getOrDefault(emptyList())

    fun applySetting(context: Context, p: HostPlugin, setting: PluginSetting, value: String) {
        val ctx = contextFor(context, p)
        ctx.putString(setting.key, value)
        runCatching { p.onSettingChanged(ctx, setting, value) }
            .onFailure { Log.w(TAG, "设置 ${p.id}/${setting.key} 失败", it) }
    }

    fun action(context: Context, p: HostPlugin, key: String) {
        runCatching { p.onAction(contextFor(context, p), key) }
            .onFailure { Log.w(TAG, "动作 ${p.id}/$key 失败", it) }
    }

    /**
     * 递归护栏：ShellRunner 组装环境时会调用 [env]，而插件的 [HostPlugin.contributeEnv]
     * 里若恰好调了 runShell，就会再次触发 [env]。用 ThreadLocal 标记当前的这层计算，
     * 嵌套调用直接跳过插件环境，避免栈溢出。
     */
    private val envGuard = ThreadLocal.withInitial { false }

    fun withinEnvComputation(): Boolean = envGuard.get() == true

    /** 所有启用插件贡献的环境变量，后注册的覆盖先注册的 */
    fun env(context: Context): Map<String, String> {
        init(context)
        if (withinEnvComputation()) return emptyMap()
        envGuard.set(true)
        try {
            val out = LinkedHashMap<String, String>()
            plugins(context).forEach { p ->
                if (!isEnabled(context, p)) return@forEach
                runCatching { p.contributeEnv(contextFor(context, p)) }
                    .onSuccess { out.putAll(it) }
                    .onFailure { Log.w(TAG, "contributeEnv 失败：${p.id}", it) }
            }
            return out
        } finally {
            envGuard.set(false)
        }
    }

    fun contextFor(context: Context, p: HostPlugin): PluginContext =
        PluginContextImpl(context.applicationContext, p)

    // ── 外部插件 ───────────────────────────────────────────────────────────

    private fun scanExternal(context: Context) {
        val dir = File(context.filesDir, DIR_PLUGINS)
        if (!dir.isDirectory && !dir.mkdirs()) {
            Log.w(TAG, "无法创建插件目录 ${dir.absolutePath}")
            return
        }
        val dexOut = File(context.codeCacheDir, "plugin-dex").apply { mkdirs() }

        dir.listFiles { f -> f.isFile && (f.name.endsWith(".jar") || f.name.endsWith(".apk")) }
            ?.sortedBy { it.name }
            ?.forEach { file ->
                try {
                    val main = readMainClass(file)
                        ?: throw IllegalStateException("缺少 META-INF/plugin.properties（main=类名）")
                    val loader = DexClassLoader(
                        file.absolutePath, dexOut.absolutePath, null, javaClass.classLoader
                    )
                    val instance = loader.loadClass(main).getDeclaredConstructor().newInstance()
                    val plugin = instance as? HostPlugin
                        ?: throw IllegalStateException("$main 没有继承 HostPlugin")
                    if (registry.containsKey(plugin.id)) {
                        loadErrors.add("${file.name}：id ${plugin.id} 与已有插件冲突")
                    } else {
                        registry[plugin.id] = plugin
                        Log.i(TAG, "已加载外部插件 ${plugin.id} (${file.name})")
                    }
                } catch (t: Throwable) {
                    loadErrors.add("${file.name}：${t.message ?: t.javaClass.simpleName}")
                    Log.w(TAG, "外部插件加载失败：${file.name}", t)
                }
            }
    }

    private fun readMainClass(file: File): String? = try {
        ZipFile(file).use { zip ->
            val entry = zip.getEntry("META-INF/plugin.properties") ?: return null
            val props = java.util.Properties()
            zip.getInputStream(entry).use { props.load(it) }
            props.getProperty("main")?.trim()?.takeIf { it.isNotEmpty() }
        }
    } catch (t: Throwable) {
        null
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    // ── 上下文实现 ─────────────────────────────────────────────────────────

    private class PluginContextImpl(
        private val app: Context,
        private val plugin: HostPlugin
    ) : PluginContext {

        override val appContext: Context get() = app

        override val dataDir: File
            get() = File(app.filesDir, "$DIR_DATA/${plugin.id}").apply { mkdirs() }

        override fun log(msg: String) {
            Log.i("Plugin/${plugin.id}", msg)
        }

        override fun toast(msg: String) {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                android.widget.Toast.makeText(app, msg, android.widget.Toast.LENGTH_SHORT).show()
            }
        }

        override fun runShell(script: String): ShellResult {
            val r = ShellRunner.runBash(app, script)
            return ShellResult(r.exitCode, r.output)
        }

        override fun langDirs(): List<File> = ShellRunner.discoverLangDirs(app)

        private fun store() = app.getSharedPreferences(
            "plugin_data_${plugin.id}", Context.MODE_PRIVATE
        )

        override fun getString(key: String, def: String?): String? =
            store().getString(key, def)

        override fun putString(key: String, value: String?) {
            store().edit().apply {
                if (value == null) remove(key) else putString(key, value)
            }.apply()
        }
    }
}
