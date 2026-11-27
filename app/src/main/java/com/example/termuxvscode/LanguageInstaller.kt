package com.example.termuxvscode

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import kotlin.concurrent.thread

object LanguageInstaller {

    fun installFromUri(
        context: Context,
        uri: Uri,
        langName: String,
        onLog: (String) -> Unit,
        onDone: (Boolean) -> Unit
    ) {
        thread {
            try {
                onLog("正在读取本地文件...")
                val saveFile = File(context.cacheDir, "temp_lang.tar.gz")
                if (saveFile.exists()) saveFile.delete()

                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(saveFile).use { output ->
                        input.copyTo(output)
                    }
                } ?: run {
                    onLog("❌ 无法读取文件流")
                    onDone(false)
                    return@thread
                }

                onLog("文件读取成功，正在解压到 $langName 目录...")
                val targetDir = File(context.filesDir, "langs/$langName")
                // 如果已存在同名语言，先清空
                if (targetDir.exists()) targetDir.deleteRecursively()
                targetDir.mkdirs()

                // 使用 tar 解压
                val untar = ShellRunner.runBash(context, "tar -xzf ${saveFile.absolutePath} -C ${targetDir.absolutePath} || true")
                
                // 确保 bin 目录下的文件有执行权限
                ShellRunner.runBash(context, "chmod -R +x ${targetDir.absolutePath}/bin || true")
                
                saveFile.delete()

                if (untar.exitCode == 0 || untar.output.contains("error")) {
                    onLog("✅ $langName 安装成功！")
                    onDone(true)
                } else {
                    onLog("❌ 解压失败:\n${untar.output}")
                    onDone(false)
                }
            } catch (e: Exception) {
                onLog("❌ 异常: ${e.message}")
                onDone(false)
            }
        }
    }
}