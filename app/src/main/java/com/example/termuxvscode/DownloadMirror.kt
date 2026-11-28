package com.example.termuxvscode

import java.net.URLEncoder

/**
 * GitHub 下载加速。
 *
 * 国内直连 github.com/releases 通常只有几十 KB/s，几十 MB 的语言包会下到天荒地老。
 * 这里把真实地址拼到加速站前缀后面，按顺序尝试，任一成功即返回。
 * 直连放最后作为兜底（加速站也可能挂）。
 *
 * 拼接规则（ghproxy 系列的约定）：`https://ghproxy.net/` + 完整原始 URL
 *   → https://ghproxy.net/https://github.com/owner/repo/releases/download/tag/file.tar.gz
 */
object DownloadMirror {

    data class Mirror(val name: String, val prefix: String)

    /** 顺序即优先级 */
    private val MIRRORS = listOf(
        Mirror("ghproxy.net", "https://ghproxy.net/"),
        Mirror("gh-proxy.com", "https://gh-proxy.com/"),
        // 直连兜底
        Mirror("github 直连", "")
    )

    /** 需要走加速的域名 */
    private val GITHUB_HOSTS = listOf("github.com", "objects.githubusercontent.com", "raw.githubusercontent.com")

    fun needsMirror(url: String): Boolean = GITHUB_HOSTS.any { url.contains(it, ignoreCase = true) }

    /** 主用地址：第一个可用的加速链接（用于 UI 展示 / 日志） */
    fun primaryUrl(url: String): String = candidates(url).firstOrNull() ?: url

    /**
     * 生成全部候选地址（按优先级）。
     * 非 GitHub 地址（比如自建 CDN）原样返回，不做任何改写。
     */
    fun candidates(url: String): List<String> {
        val raw = url.trim()
        if (raw.isEmpty()) return emptyList()
        if (!needsMirror(raw)) return listOf(raw)

        val out = LinkedHashSet<String>(MIRRORS.size)
        for (m in MIRRORS) {
            out.add(if (m.prefix.isEmpty()) raw else m.prefix + raw)
        }
        return out.toList()
    }

    fun labelFor(candidate: String): String {
        val m = MIRRORS.firstOrNull { it.prefix.isNotEmpty() && candidate.startsWith(it.prefix) }
        return m?.name ?: "直连"
    }

    /**
     * 把任意文本（文件名、路径）安全转成 URL 片段。
     * 语言包文件名一般很简单，这里主要防止空格 / 中文把 URL 弄坏。
     */
    fun encodePathSegment(s: String): String =
        URLEncoder.encode(s, "UTF-8").replace("+", "%20")
}
