package com.example.termuxvscode

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * 语言包配置：对应 assets/languages.json 里的一条记录，也是未来远程清单的 schema。
 *
 * 远程清单地址（预留）：https://raw.githubusercontent.com/alice-bluearchive/android-vscode/main/languages.json
 * 拉不到时一律回退到 assets 内置副本，保证离线可用。
 */
data class LanguageConfig(
    val id: String,
    val name: String,
    val version: String,
    val downloadUrl: String,
    val size: Long,
    val description: String,
    /** core = 随 App 内置（如 Node.js），不可删除、不可下载 */
    val isCore: Boolean,
    val archiveType: String,
    /**
     * 资源类型：
     *   `lang`（默认）= 语言包，解压到 langs/，影响 PATH；
     *   `background`  = 编辑器背景包，解压出图片交给 [BackgroundManager]。
     *
     * 放同一份清单里是为了复用下载、镜像、断点续传那一整套，不用再写一套市场。
     */
    val type: String = "lang"
) {
    /** 是否可下载安装（core 包与空 url 视为不可下载） */
    val canDownload: Boolean get() = !isCore && downloadUrl.isNotBlank()

    val isBackground: Boolean get() = type == "background"

    companion object {
        fun fromJson(o: JSONObject): LanguageConfig? {
            val id = o.optString("id").trim()
            if (id.isEmpty()) return null
            return LanguageConfig(
                id = id,
                name = o.optString("name", id),
                version = o.optString("version", ""),
                downloadUrl = o.optString("downloadUrl", ""),
                size = o.optLong("size", 0L),
                description = o.optString("description", ""),
                isCore = o.optBoolean("core", false),
                archiveType = o.optString("archiveType", "tar.gz"),
                type = o.optString("type", "lang").ifBlank { "lang" }
            )
        }
    }
}

/** 语言包清单加载器：先尝试远程，失败回退 assets。 */
object LanguageCatalog {

    private const val TAG = "LanguageCatalog"
    private const val ASSET_NAME = "languages.json"

    /**
     * 远程清单候选：jsDelivr 在国内通常比 raw.githubusercontent 通得快，
     * 依次尝试，全部失败则用内置副本（离线可用）。
     */
    private val REMOTE_URLS = listOf(
        "https://cdn.jsdelivr.net/gh/alice-bluearchive/android-vscode@main/app/src/main/assets/languages.json",
        "https://raw.githubusercontent.com/alice-bluearchive/android-vscode/main/app/src/main/assets/languages.json"
    )

    /** 内置清单（永远可用，作为兜底） */
    fun loadBundled(context: Context): List<LanguageConfig> =
        runCatching {
            val text = context.assets.open(ASSET_NAME).bufferedReader().use { it.readText() }
            parse(text)
        }.onFailure { Log.w(TAG, "内置清单解析失败: ${it.message}") }
            .getOrDefault(emptyList())

    /**
     * 优先远程、失败回退内置。远程清单允许运营调整下载地址而不发版。
     * 注意：这里刻意**同步**执行，调用方需放在工作线程。
     */
    fun load(context: Context): List<LanguageConfig> {
        for (url in REMOTE_URLS) {
            val remote = runCatching { fetchRemote(url) }.getOrNull()
            if (!remote.isNullOrEmpty()) {
                Log.i(TAG, "使用远程清单（$url），共 ${remote.size} 项")
                return remote
            }
        }
        Log.i(TAG, "远程清单不可用，回退内置副本")
        return loadBundled(context)
    }

    private fun fetchRemote(url: String): List<LanguageConfig>? {
        val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 6000
            readTimeout = 8000
            setRequestProperty("User-Agent", "TermuxVSCode")
        }
        return try {
            if (conn.responseCode != 200) return null
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            parse(text).ifEmpty { null }
        } finally {
            conn.disconnect()
        }
    }

    fun parse(text: String): List<LanguageConfig> {
        val root = JSONObject(text)
        val arr = root.optJSONArray("languages") ?: return emptyList()
        val list = ArrayList<LanguageConfig>(arr.length())
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { LanguageConfig.fromJson(it)?.let(list::add) }
        }
        return list
    }

    /** 本地安装记录（.langpack.json），用于显示已安装版本 */
    fun installedMeta(context: Context, id: String): JSONObject? {
        val f = File(LanguageInstaller.langDir(context, id), LanguageInstaller.META_FILE)
        if (!f.exists()) return null
        return runCatching { JSONObject(f.readText()) }.getOrNull()
    }
}
