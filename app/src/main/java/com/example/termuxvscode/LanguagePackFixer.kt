package com.example.termuxvscode

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * 让语言包在 Web 版工作台里真正生效。
 *
 * ## 为什么铺了目录还是全英文
 * 服务端解析界面语言时读的不是扩展目录，而是 `{userDataPath}/languagepacks.json` ——
 * 一份「哪些语言包可用、翻译文件在哪」的索引。这个文件**只有通过 VS Code 自己的
 * 扩展安装流程**装语言包时才写；我们为了快，直接把 `.vsix` 铺进扩展目录，绕开了
 * 那一步，于是索引是空的。服务端 `resolveNLSConfiguration` 找不到可用语言包，
 * 静默回退 `en`，界面就一直是英文，而扩展页里语言包看着「已安装」。
 *
 * 这里按 VS Code `LanguagePackCache.createLanguagePacksFromExtensions` 的格式，
 * 从扩展的 `contributes.localizations` 把索引补上：
 *
 *     {
 *       "zh-cn": {
 *         "hash": "<md5(id+version)>",
 *         "extensions": [ { "extensionIdentifier": { "id": "MS-CEINTL.xxx" }, "version": "1.148.0" } ],
 *         "translations": { "vscode": "/abs/path/translations/main.i18n.json", ... },
 *         "label": "中文(简体)"
 *       }
 *     }
 *
 * `hash` 在 VS Code 里只是用来给生成的 NLS 缓存目录命名，任意稳定的字符串都行，
 * 但还是按它的算法算，免得以后版本加校验。
 */
object LanguagePackFixer {

    private const val TAG = "LanguagePackFixer"
    private const val INDEX_NAME = "languagepacks.json"

    /**
     * @return true 表示确实写入了索引（= 至少发现一个带翻译的语言包）
     */
    fun ensure(context: Context, extensionsDir: File, userDataDir: File): Boolean {
        val dirs = extensionsDir.listFiles()?.filter { it.isDirectory } ?: return false
        var found = false

        val index = readIndex(userDataDir)
        for (dir in dirs) {
            val pkgFile = File(dir, "package.json")
            if (!pkgFile.isFile) continue
            val pkg = runCatching {
                JSONObject(pkgFile.readText().trimStart('\uFEFF'))
            }.getOrNull() ?: continue
            val locs = pkg.optJSONObject("contributes")
                ?.optJSONArray("localizations")
                ?: continue
            val publisher = pkg.optString("publisher")
            val name = pkg.optString("name")
            val version = pkg.optString("version")
            if (publisher.isBlank() || name.isBlank() || version.isBlank()) continue
            val extId = "$publisher.$name"

            for (i in 0 until locs.length()) {
                val loc = locs.optJSONObject(i) ?: continue
                val langId = loc.optString("languageId")
                if (langId.isBlank()) continue

                // 只收真实存在的翻译文件：路径写错一个，整包都会被服务端判为损坏
                val translations = JSONObject()
                val arr = loc.optJSONArray("translations") ?: JSONArray()
                for (j in 0 until arr.length()) {
                    val t = arr.optJSONObject(j) ?: continue
                    val id = t.optString("id")
                    val path = t.optString("path")
                    if (id.isBlank() || path.isBlank()) continue
                    val file = File(dir, path).normalize()
                    if (file.isFile) translations.put(id, file.absolutePath)
                }
                if (translations.length() == 0) continue

                val entry = JSONObject()
                entry.put("hash", md5(extId + version))
                entry.put("extensions", JSONArray().put(JSONObject().apply {
                    put("extensionIdentifier", JSONObject().put("id", extId))
                    put("version", version)
                }))
                entry.put("translations", translations)
                entry.put(
                    "label",
                    loc.optString("localizedLanguageName", loc.optString("languageName", langId))
                )
                index.put(langId, entry)
                found = true
            }
        }

        if (!found) return false

        return runCatching {
            userDataDir.mkdirs()
            val file = File(userDataDir, INDEX_NAME)
            val text = index.toString(2)
            val same = file.isFile && file.readText() == text
            if (!same) {
                file.writeText(text)
                Log.i(TAG, "写入语言包索引 ${file.absolutePath}（${index.length()} 个语言）")
            }
            true
        }.getOrElse {
            Log.w(TAG, "写语言包索引失败", it)
            false
        }
    }

    /** 已存在的索引要保留：用户可能通过 UI 装过别的语言包，别把人家抹掉 */
    private fun readIndex(userDataDir: File): JSONObject {
        val file = File(userDataDir, INDEX_NAME)
        if (!file.isFile) return JSONObject()
        return runCatching { JSONObject(file.readText()) }.getOrElse { JSONObject() }
    }

    private fun md5(s: String): String {
        val bytes = MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append(String.format("%02x", b.toInt() and 0xff))
        return sb.toString()
    }
}
