package com.example.termuxvscode

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import kotlin.concurrent.thread

/**
 * 唯一界面：环境状态 + 导入 rootfs + 启动/停止/打开桌面 + 日志。
 *
 * 不做精致 UI —— 这个应用定位是「把原版 Linux 桌面跑起来」。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvLog: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button
    private lateinit var btnOpen: Button
    private lateinit var btnImport: Button
    private lateinit var btnDownload: Button

    private val pickRootfs =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri ?: return@registerForActivityResult
            importRootfs(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvLog = findViewById(R.id.tvLog)
        logScroll = findViewById(R.id.logScroll)
        btnStart = findViewById(R.id.btnStart)
        btnStop = findViewById(R.id.btnStop)
        btnOpen = findViewById(R.id.btnOpen)
        btnImport = findViewById(R.id.btnImport)
        btnDownload = findViewById(R.id.btnDownload)

        // 首次进来自动展开 proot（386 KB，很快）
        thread {
            if (!ContainerManager.isProotReady(this)) {
                ContainerManager.deployProot(this)
            }
            runOnUiThread { refresh() }
        }

        btnDownload.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("下载 rootfs")
                .setMessage("从 GitHub Release 下载 xfce4-code-arm64.tar.xz（约 400 MB），下载后自动解压到应用目录（约 1 GB）。\n\n建议在 Wi-Fi 下进行。")
                .setNegativeButton("取消", null)
                .setPositiveButton("下载") { _, _ -> doDownload() }
                .show()
        }

        btnImport.setOnClickListener {
            runCatching { pickRootfs.launch(arrayOf("*/*")) }
                .onFailure { toast("没有可用的文件选择器") }
        }

        btnStart.setOnClickListener { startDesktop() }
        btnOpen.setOnClickListener { openDesktop() }
        btnStop.setOnClickListener {
            ContainerManager.stop(this)
            log("容器已停止")
            refresh()
        }

        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val proot = ContainerManager.isProotReady(this)
        val rootfs = ContainerManager.isRootfsReady(this)
        val running = ContainerManager.isRunning()
        tvStatus.text = buildString {
            append("proot：").append(if (proot) "已部署" else "未部署").append('\n')
            append("rootfs：").append(if (rootfs) "已就绪" else "未导入").append('\n')
            append("容器：").append(if (running) "运行中" else "已停止").append('\n')
            append("分辨率：").append(ContainerManager.resolution(this@MainActivity))
        }
        btnStart.isEnabled = rootfs && !running
        btnStop.isEnabled = running
        btnOpen.isEnabled = running
        btnImport.isEnabled = !running
        btnDownload.isEnabled = rootfsMode()
    }

    private fun rootfsMode(): Boolean = !ContainerManager.isRunning()

    private fun doDownload() {
        val dlg = AlertDialog.Builder(this)
            .setTitle("下载 rootfs")
            .setMessage("连接中…")
            .setCancelable(false)
            .create()
        dlg.show()
        thread {
            val file = RootfsDownloader.download(
                this,
                onLog = { m -> log(m) },
                onProgress = { done, total ->
                    val msg = if (total > 0) {
                        "${done * 100 / total}%（${done / 1048576} / ${total / 1048576} MB）"
                    } else {
                        "${done / 1048576} MB"
                    }
                    runOnUiThread { runCatching { dlg.setMessage(msg) } }
                }
            )
            if (file == null) {
                runOnUiThread {
                    dlg.dismiss()
                    toast("下载失败，检查网络后重试")
                    refresh()
                }
                return@thread
            }
            runOnUiThread { runCatching { dlg.setMessage("解压 rootfs（约 1 GB，请耐心）…") } }
            val ok = ContainerManager.installRootfsFromFile(this, file) { m -> log(m) }
            runOnUiThread {
                dlg.dismiss()
                if (ok) toast("rootfs 已就绪") else toast("解压失败")
                refresh()
            }
        }
    }

    private fun importRootfs(uri: Uri) {
        val dlg = AlertDialog.Builder(this)
            .setTitle("正在导入 rootfs")
            .setMessage("准备…")
            .setCancelable(false)
            .create()
        dlg.show()
        thread {
            val ok = ContainerManager.installRootfs(this, uri) { msg ->
                runOnUiThread { runCatching { dlg.setMessage(msg) } }
                log(msg)
            }
            runOnUiThread {
                dlg.dismiss()
                if (ok) {
                    log("rootfs 导入完成")
                    toast("rootfs 已就绪")
                } else {
                    AlertDialog.Builder(this)
                        .setTitle("导入失败")
                        .setMessage(
                            "确认它是 rootfs 根目录的 tar.xz / tar.gz —— 包里直接是 bin、usr、etc，" +
                                "不能再多套一层目录。"
                        )
                        .setPositiveButton("好", null)
                        .show()
                }
                refresh()
            }
        }
    }

    private fun startDesktop() {
        if (ContainerManager.isRunning()) {
            openDesktop()
            return
        }
        btnStart.isEnabled = false
        log("正在启动容器（首次约 20–60 秒）…")
        thread {
            val ok = ContainerManager.start(this)
            if (ok) Thread.sleep(5000)
            runOnUiThread {
                refresh()
                if (ok) {
                    log("容器已启动")
                    openDesktop()
                } else {
                    AlertDialog.Builder(this)
                        .setTitle("启动失败")
                        .setMessage(
                            "确认 rootfs 里有：xfce4-session、Xvnc（tigervnc-standalone-server）、" +
                                "websockify、noVNC、微软 code。"
                        )
                        .setPositiveButton("好", null)
                        .show()
                }
            }
        }
    }

    private fun openDesktop() {
        startActivity(Intent(this, DesktopActivity::class.java))
    }

    private fun log(msg: String) {
        runOnUiThread {
            tvLog.append("$msg\n")
            logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
