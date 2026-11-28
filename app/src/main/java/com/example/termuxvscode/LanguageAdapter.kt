package com.example.termuxvscode

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton

/** 人类可读的体积 */
fun formatSize(bytes: Long): String = when {
    bytes <= 0 -> "0 B"
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> String.format("%.1f KB", bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> String.format("%.1f MB", bytes / 1048576.0)
    else -> String.format("%.2f GB", bytes / 1073741824.0)
}

class LanguageAdapter(
    private val onAction: (RowState) -> Unit
) : RecyclerView.Adapter<LanguageAdapter.VH>() {

    enum class Status { NOT_INSTALLED, INSTALLED, DOWNLOADING, EXTRACTING, FAILED }

    class RowState(val config: LanguageConfig) {
        var status: Status = Status.NOT_INSTALLED
        var installedVersion: String? = null
        var sizeOnDisk: Long = 0L
        var progress: Int = 0
        var message: String = ""

        val isBusy: Boolean
            get() = status == Status.DOWNLOADING || status == Status.EXTRACTING
    }

    private val rows = mutableListOf<RowState>()

    fun submit(newRows: List<RowState>) {
        rows.clear()
        rows.addAll(newRows)
        notifyDataSetChanged()
    }

    /** 单行刷新（进度更新走这里，避免整表重绘） */
    fun refresh(row: RowState) {
        val i = rows.indexOfFirst { it === row }
        if (i >= 0) notifyItemChanged(i)
    }

    override fun getItemCount(): Int = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_language, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(rows[position])

    inner class VH(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvName: TextView = itemView.findViewById(R.id.tvName)
        private val tvDesc: TextView = itemView.findViewById(R.id.tvDesc)
        private val tvState: TextView = itemView.findViewById(R.id.tvState)
        private val pbItem: ProgressBar = itemView.findViewById(R.id.pbItem)
        private val btnAction: MaterialButton = itemView.findViewById(R.id.btnAction)

        fun bind(row: RowState) {
            val c = row.config
            tvName.text = c.name
            tvDesc.text = c.description.ifBlank { "　" }

            when (row.status) {
                Status.INSTALLED -> {
                    tvState.text = buildString {
                        append("✅ 已安装")
                        row.installedVersion?.let { append(" v").append(it) }
                        if (row.sizeOnDisk > 0) append(" · 占用 ").append(formatSize(row.sizeOnDisk))
                    }
                    tvState.setTextColor(0xFF4CAF50.toInt())
                    btnAction.text = if (c.isCore) "内置" else "管理"
                    btnAction.isEnabled = !c.isCore
                    btnAction.backgroundTintList =
                        android.content.res.ColorStateList.valueOf(if (c.isCore) 0xFF3C3C3C.toInt() else 0xFF37474F.toInt())
                }

                Status.NOT_INSTALLED -> {
                    tvState.text = if (c.canDownload) {
                        "未安装" + if (c.size > 0) " · 需下载 ${formatSize(c.size)}" else ""
                    } else {
                        "未安装 · 暂无下载源"
                    }
                    tvState.setTextColor(0xFF888888.toInt())
                    btnAction.text = "安装"
                    btnAction.isEnabled = c.canDownload
                    btnAction.backgroundTintList = android.content.res.ColorStateList.valueOf(0xFF0E639C.toInt())
                }

                Status.DOWNLOADING -> {
                    tvState.text = if (row.progress > 0) "下载中 ${row.progress}%" else "下载中…"
                    tvState.setTextColor(0xFF4FC3F7.toInt())
                    btnAction.text = "取消"
                    btnAction.isEnabled = true
                    btnAction.backgroundTintList = android.content.res.ColorStateList.valueOf(0xFFD32F2F.toInt())
                }

                Status.EXTRACTING -> {
                    tvState.text = "正在解压…"
                    tvState.setTextColor(0xFFFFB74D.toInt())
                    btnAction.text = "请稍候"
                    btnAction.isEnabled = false
                    btnAction.backgroundTintList = android.content.res.ColorStateList.valueOf(0xFF3C3C3C.toInt())
                }

                Status.FAILED -> {
                    tvState.text = "❌ " + row.message.ifBlank { "安装失败" }
                    tvState.setTextColor(0xFFEF5350.toInt())
                    btnAction.text = "重试"
                    btnAction.isEnabled = true
                    btnAction.backgroundTintList = android.content.res.ColorStateList.valueOf(0xFF0E639C.toInt())
                }
            }

            pbItem.visibility = if (row.status == Status.DOWNLOADING) View.VISIBLE else View.GONE
            if (row.status == Status.DOWNLOADING) {
                pbItem.isIndeterminate = row.progress <= 0
                if (row.progress > 0) pbItem.progress = row.progress
            }

            btnAction.setOnClickListener { onAction(row) }
            itemView.setOnClickListener { onAction(row) }
        }
    }
}
