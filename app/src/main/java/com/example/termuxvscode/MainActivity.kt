package com.example.termuxvscode

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import java.io.File
import java.net.Socket
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQ_STORAGE = 1002
        private const val REQ_NOTIFICATION = 1003
    }

    private lateinit var tvStatus: TextView
    private lateinit var tvIpAddress: TextView
    private lateinit var tvLog: TextView
    private lateinit var tvVersion: TextView
    private lateinit var statusDot: View
    private lateinit var etPassword: TextInputEditText
    private lateinit var swNoPassword: androidx.appcompat.widget.SwitchCompat
    private lateinit var etWorkspace: TextInputEditText
    private lateinit var btnOpen: MaterialButton
    private lateinit var btnRestart: MaterialButton
    private lateinit var btnReset: MaterialButton
    private lateinit var btnLangStore: View
    private lateinit var btnMarket: View
    private lateinit var tvDesktopHint: TextView
    private lateinit var logScroll: ScrollView

    private var localIp = ""
    private lateinit var prefs: android.content.SharedPreferences

    // 文件选择器回调
    private val openFileLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            showLanguageNameDialog(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvIpAddress = findViewById(R.id.tvIpAddress)
        tvLog = findViewById(R.id.tvLog)
        tvVersion = findViewById(R.id.tvVersion)
        statusDot = findViewById(R.id.statusDot)
        etPassword = findViewById(R.id.etPassword)
        swNoPassword = findViewById(R.id.swNoPassword)
        etWorkspace = findViewById(R.id.etWorkspace)
        btnOpen = findViewById(R.id.btnOpen)
        btnRestart = findViewById(R.id.btnRestart)
        btnReset = findViewById(R.id.btnReset)
        btnLangStore = findViewById(R.id.btnLangStore)
        btnMarket = findViewById(R.id.btnMarket)
        tvDesktopHint = findViewById(R.id.tvDesktopHint)
        logScroll = findViewById(R.id.logScroll)

        tvVersion.text = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull()?.let { "v$it" } ?: "v—"

        findViewById<TextView>(R.id.btnCopyLog).setOnClickListener {
            val clip = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clip.setPrimaryClip(ClipData.newPlainText("log", tvLog.text))
            Toast.makeText(this, "日志已复制", Toast.LENGTH_SHORT).show()
        }
        findViewById<TextView>(R.id.btnClearLog).setOnClickListener {
            tvLog.text = "日志已清空…"
        }

        prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        etPassword.setText(prefs.getString("pwd", "admin123"))
        swNoPassword.isChecked = prefs.getBoolean("nopwd", false)
        etPassword.isEnabled = !swNoPassword.isChecked
        swNoPassword.setOnCheckedChangeListener { _, checked ->
            etPassword.isEnabled = !checked
            prefs.edit().putBoolean("nopwd", checked).apply()
            // 免密是启动参数决定的，不重启服务等于没改 —— 直接问一句，别让用户以为按钮坏了
            if (ServerManager.isRunning || ServerManager.isStarting) {
                AlertDialog.Builder(this)
                    .setTitle(if (checked) "关闭密码验证？" else "恢复密码验证？")
                    .setMessage(
                        if (checked) "重启服务后，同一局域网内任何人打开 http://IP:8080 都能直接进入，无需密码。\n\n现在重启吗？"
                        else "重启服务后需要密码登录。\n\n现在重启吗？"
                    )
                    .setNegativeButton("稍后", null)
                    .setPositiveButton("现在重启") { _, _ -> restartService() }
                    .show()
            }
        }

        // 旧版本默认把工作区放在 /storage/emulated/0/Code，那是 noexec 挂载点：
        // clang 编译正常，但产物执行时报 Permission denied 且 chmod +x 无效。
        // 只在「用户从没改过、还停在旧默认值」时切换一次，旧目录本身不动。
        val defaultWs = WorkspacePaths.default(this)
        val savedWs = prefs.getString("ws", null)
        val ws = when {
            savedWs.isNullOrBlank() -> defaultWs
            savedWs == WorkspacePaths.LEGACY_DEFAULT && !prefs.getBoolean("ws_migrated", false) -> {
                prefs.edit().putString("ws", defaultWs).putBoolean("ws_migrated", true).apply()
                defaultWs
            }
            else -> savedWs
        }
        etWorkspace.setText(ws)
        if (ws == defaultWs && savedWs == WorkspacePaths.LEGACY_DEFAULT) {
            setLog(
                "工作区已切到私有目录（共享存储不可执行编译产物）。\n" +
                    "旧文件仍在 ${WorkspacePaths.LEGACY_DEFAULT}，需要的话在终端里拷过来：\n" +
                    "cp -r ${WorkspacePaths.LEGACY_DEFAULT}/. $ws/"
            )
        }

        tvIpAddress.setOnClickListener {
            if (localIp.isNotEmpty()) {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("IP", "http://$localIp:8080"))
                Toast.makeText(this,
                    if (swNoPassword.isChecked) "链接已复制，免密模式直接打开"
                    else "链接已复制，密码是 ${etPassword.text}", Toast.LENGTH_LONG).show()
            }
        }

        btnOpen.setOnClickListener {
            if (!btnOpen.isEnabled) return@setOnClickListener
            btnOpen.isEnabled = false
            thread {
                var isAlive = false
                try {
                    val socket = Socket("127.0.0.1", 8080)
                    socket.close()
                    isAlive = true
                } catch (_: Exception) {}

                runOnUiThread {
                    btnOpen.isEnabled = true
                    if (isAlive) {
                        openBrowser()
                    } else {
                        Toast.makeText(this, "检测到服务已停止，正在重启...", Toast.LENGTH_SHORT).show()
                        appendLog("[警告] 服务已断开，正在重启…")
                        restartService()
                    }
                }
            }
        }

        btnRestart.setOnClickListener { restartService() }

        btnReset.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("重置环境")
                .setMessage("将删除所有已解压的 code-server 和环境依赖，下次启动会重新初始化。确定吗？")
                .setPositiveButton("确定") { _, _ ->
                    ServerManager.stop()
                    stopService(Intent(this, ServerService::class.java))
                    WebViewActivity.markStale()
                    File(filesDir, "code-server").deleteRecursively()
                    Toast.makeText(this, "环境已重置", Toast.LENGTH_SHORT).show()
                    setStatus("等待启动", 0xFFD29922.toInt())
                    setLog("环境已重置…")
                    btnOpen.isEnabled = false
                    btnRestart.isEnabled = true
                }
                .setNegativeButton("取消", null)
                .show()
        }

        btnLangStore.setOnClickListener {
            openFileLauncher.launch(arrayOf("*/*"))
        }

        btnMarket.setOnClickListener {
            startActivity(Intent(this, LanguageStoreActivity::class.java))
        }

        findViewById<View>(R.id.btnExtensions).setOnClickListener {
            startActivity(Intent(this, ExtensionsActivity::class.java))
        }

        findViewById<View>(R.id.btnDesktop).setOnClickListener {
            when {
                !DesktopManager.isRootfsReady(this) || !DesktopManager.isProotReady(this) -> {
                    AlertDialog.Builder(this)
                        .setTitle("还没有 Linux 容器")
                        .setMessage(
                            "桌面模式在 proot 里跑一个精简 Ubuntu，里面装的是微软官方 deb 的桌面版 code，" +
                                "通过 VNC 显示。\n\n需要一个 rootfs 压缩包（tar.xz / tar.gz，解压后约 650 MB），" +
                                "打包方法见 README「桌面模式」一节。\n\n现在去选文件？"
                        )
                        .setNegativeButton("取消", null)
                        .setPositiveButton("导入 rootfs") { _, _ ->
                            runCatching { pickRootfs.launch(arrayOf("*/*")) }
                                .onFailure { Toast.makeText(this, "没有可用的文件选择器", Toast.LENGTH_SHORT).show() }
                        }
                        .show()
                }
                DesktopManager.isRunning() -> openDesktop()
                else -> {
                    Toast.makeText(this, "正在启动容器（首次约 20–40 秒）…", Toast.LENGTH_LONG).show()
                    thread {
                        val ok = DesktopManager.start(this)
                        if (ok) Thread.sleep(4000)
                        runOnUiThread {
                            if (ok) {
                                updateDesktopHint()
                                openDesktop()
                            } else {
                                AlertDialog.Builder(this)
                                    .setTitle("启动失败")
                                    .setMessage("看首页运行日志里 proot 的报错。常见原因：rootfs 不完整，或里面没装 tigervnc / websockify / code。")
                                    .setPositiveButton("好", null)
                                    .show()
                            }
                        }
                    }
                }
            }
        }

        findViewById<View>(R.id.btnPlugins).setOnClickListener {
            startActivity(Intent(this, PluginsActivity::class.java))
        }

        if (ServerManager.isRunning) updateUiRunning()
        else if (!ServerManager.isStarting) checkPermissionsAndStart()

        // 从文件管理器「用其他应用打开 .vsix」进来的
        handleIncomingVsix(intent)
    }

    /**
     * 文件管理器里点 .vsix → 选本应用 → 直接装。
     *
     * 只认扩展名：MIME 报的是 zip，而所有 zip 文件都会匹配到本应用，
     * 光看类型会把普通压缩包也当扩展装。装法与扩展页导入完全一致。
     */
    private fun handleIncomingVsix(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        val uri = intent.data ?: return
        val name = runCatching {
            contentResolver.query(
                uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull() ?: uri.lastPathSegment ?: ""

        if (!name.endsWith(".vsix", ignoreCase = true)) {
            Toast.makeText(this, "这不是 .vsix 文件", Toast.LENGTH_SHORT).show()
            return
        }

        val dir = ExtensionsActivity.extensionsDir(this)
        Toast.makeText(this, "正在安装 ${name.take(20)}…", Toast.LENGTH_LONG).show()
        thread {
            val result = runCatching { ExtensionInstaller.installFromUri(this, uri, dir) }
            runOnUiThread {
                result.onSuccess { info ->
                    AlertDialog.Builder(this)
                        .setTitle("已安装 ${info.label}")
                        .setMessage(
                            "${info.publisher} · ${info.version}\n\n" +
                                "回到编辑器后按 Ctrl+R 重载页面，扩展才会被加载。"
                        )
                        .setPositiveButton("好", null)
                        .show()
                }.onFailure { e ->
                    AlertDialog.Builder(this)
                        .setTitle("安装失败")
                        .setMessage(e.message ?: "未知错误")
                        .setPositiveButton("好", null)
                        .show()
                }
            }
        }
    }

    private fun showLanguageNameDialog(uri: Uri) {
        val input = TextInputEditText(this)
        input.hint = "例如: python, go"
        
        val container = android.widget.FrameLayout(this)
        val params = android.widget.FrameLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        )
        params.setMargins(60, 20, 60, 20)
        input.layoutParams = params
        container.addView(input)

        AlertDialog.Builder(this)
            .setTitle("输入语言目录名")
            .setMessage("请为这个语言包起个简短的英文名 (将作为解压目录名):")
            .setView(container)
            .setPositiveButton("安装") { _, _ ->
                val langName = input.text.toString().trim().lowercase()
                if (langName.isNotBlank()) {
                    setLog("准备安装 $langName…")
                    LanguageInstaller.installFromUri(
                        context = this,
                        uri = uri,
                        langName = langName,
                        onLog = { msg -> runOnUiThread { appendLog(msg) } },
                        onDone = { success, reason ->
                            runOnUiThread {
                                if (success) {
                                    Toast.makeText(this, "$langName 安装成功！正在重启服务...", Toast.LENGTH_LONG).show()
                                    btnRestart.performClick()
                                } else {
                                    Toast.makeText(
                                        this,
                                        "$langName 安装失败：${reason.ifBlank { "未知原因" }}",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                        }
                    )
                } else {
                    Toast.makeText(this, "名称不能为空", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private val pickRootfs = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@registerForActivityResult
        val dlg = AlertDialog.Builder(this)
            .setTitle("正在导入 rootfs")
            .setMessage("准备…")
            .setCancelable(false)
            .create()
        dlg.show()
        thread {
            val ok = DesktopManager.installRootfs(this, uri) { msg ->
                runOnUiThread { runCatching { dlg.setMessage(msg) } }
            }
            runOnUiThread {
                dlg.dismiss()
                if (ok) {
                    Toast.makeText(this, "rootfs 已导入", Toast.LENGTH_SHORT).show()
                    updateDesktopHint()
                } else {
                    AlertDialog.Builder(this)
                        .setTitle("导入失败")
                        .setMessage("确认它是 rootfs 根目录的 tar.xz / tar.gz —— 包里直接是 bin、usr、etc，不能再套一层目录。")
                        .setPositiveButton("好", null)
                        .show()
                }
            }
        }
    }

    private fun openDesktop() {
        startActivity(Intent(this, DesktopActivity::class.java))
    }

    private fun updateDesktopHint() {
        tvDesktopHint.text = when {
            !DesktopManager.isProotReady(this) -> "proot 未部署（首次启动自动展开）"
            !DesktopManager.isRootfsReady(this) -> "未导入 rootfs · 点这里导入"
            DesktopManager.isRunning() -> "容器运行中 · 点击打开桌面"
            else -> "已就绪 · 点击启动容器"
        }
    }

    private fun restartService() {
        val pwd = if (swNoPassword.isChecked) "" else etPassword.text.toString().ifBlank { "admin123" }
        val ws = etWorkspace.text.toString().ifBlank { WorkspacePaths.default(this) }
        prefs.edit().putString("pwd", pwd).putString("ws", ws).apply()

        setLog("正在重启服务…")
        ServerManager.stop()
        stopService(Intent(this, ServerService::class.java))
        // 编辑器里复用的那一屏已经连不上了，下次进去重新加载
        WebViewActivity.markStale()
        checkPermissionsAndStart()
    }

    private fun checkPermissionsAndStart() {
        // Android 13+ 通知权限。targetSdk 28 时系统会随通知渠道自动授予，这里只做兜底，
        // 用户拒绝也不影响 code-server 启动。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATION)
        }

        // 共享存储：targetSdk 28 → legacy 存储模型，MANAGE_EXTERNAL_STORAGE 不适用
        // （那是 targetSdk>=30 才可授予的），只能靠运行时申请 READ/WRITE_EXTERNAL_STORAGE。
        // 这两个权限一拿到，Android 11~16 上都能直接读写 /sdcard 任意路径。
        val needStorage = ContextCompat.checkSelfPermission(
            this, Manifest.permission.WRITE_EXTERNAL_STORAGE
        ) != PackageManager.PERMISSION_GRANTED
        if (needStorage) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                ),
                REQ_STORAGE
            )
            return
        }
        startBackgroundService()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_STORAGE) return
        val granted = grantResults.isNotEmpty() &&
            grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        if (!granted) {
            // 没有存储权限时工作区无法落到 /sdcard，ServerManager 会自动退到私有目录
            Toast.makeText(
                this,
                "未授予存储权限，工作区将退回 App 私有目录",
                Toast.LENGTH_LONG
            ).show()
        }
        startBackgroundService()
    }

    private fun startBackgroundService() {
        updateUiStarting()
        val serviceIntent = Intent(this, ServerService::class.java).apply {
            putExtra("pwd", if (swNoPassword.isChecked) "" else etPassword.text.toString())
            putExtra("ws", etWorkspace.text.toString())
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(serviceIntent)
        else startService(serviceIntent)

        Thread {
            var lastStarting = true
            while (lastStarting) {
                Thread.sleep(1000)
                lastStarting = ServerManager.isStarting
                if (ServerManager.isRunning) {
                    runOnUiThread { updateUiRunning() }
                    break
                } else if (!ServerManager.isStarting) {
                    runOnUiThread {
                        setStatus("启动失败或已停止", 0xFFF85149.toInt())
                        btnOpen.isEnabled = false
                        btnRestart.isEnabled = true
                        if (ServerManager.lastError.isNotEmpty()) appendLog(ServerManager.lastError)
                    }
                    break
                }
            }
        }.start()
    }

    /** 状态文字与左侧圆点同色，避免两个色系打架 */
    private fun setStatus(text: String, color: Int) {
        tvStatus.text = text
        tvStatus.setTextColor(color)
        statusDot.backgroundTintList = android.content.res.ColorStateList.valueOf(color)
    }

    private fun setLog(text: String) {
        tvLog.text = text
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun appendLog(line: String) {
        tvLog.append("$line\n")
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun updateUiStarting() {
        setStatus("正在启动…", 0xFFD29922.toInt())
        btnOpen.isEnabled = false
        btnRestart.isEnabled = false
    }

    private fun updateUiRunning() {
        localIp = ServerManager.getLocalIpAddress() ?: "未知 IP"
        setStatus("运行中", 0xFF3FB950.toInt())
        tvIpAddress.text = "http://$localIp:8080"
        btnOpen.isEnabled = true
        btnRestart.isEnabled = true
    }

    private fun openBrowser() {
        // 使用内置 GeckoView 浏览器，不再跳转外部浏览器
        try {
            startActivity(Intent(this, WebViewActivity::class.java))
        } catch (e: Exception) {
            Toast.makeText(this, "打开内置浏览器失败: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        promptRestartIfLangsChanged()
        runCatching { updateDesktopHint() }
    }

    /** 语言包市场里装 / 卸过包 → 提示重启，否则新的 PATH 进不了终端 */
    private fun promptRestartIfLangsChanged() {
        if (!prefs.getBoolean(LanguageStoreActivity.PREF_LANGS_DIRTY, false)) return
        if (!ServerManager.isRunning) {
            // 服务没跑，下次启动自然带上新环境变量，直接消标记
            prefs.edit().putBoolean(LanguageStoreActivity.PREF_LANGS_DIRTY, false).apply()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("语言包已变更")
            .setMessage("检测到语言包安装 / 卸载操作，需要重启服务才能让新的 PATH、PYTHONHOME 生效。现在重启吗？")
            .setPositiveButton("立即重启") { _, _ ->
                prefs.edit().putBoolean(LanguageStoreActivity.PREF_LANGS_DIRTY, false).apply()
                restartService()
            }
            .setNegativeButton("稍后", null)
            .show()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1001) startBackgroundService()
    }
}