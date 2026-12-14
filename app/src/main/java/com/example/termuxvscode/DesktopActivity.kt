package com.example.termuxvscode

import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoView

/**
 * 桌面模式显示页：GeckoView 加载 noVNC 客户端。
 *
 * 刻意**不复用** [WebViewActivity]：那套逻辑（快捷键条、缩放注入、终端焦点）全都
 * 针对 code-server 的网页，套在 noVNC 上不但没用，还会让人以为按键坏了。
 *
 * session 进程内复用且不 close —— GeckoRuntime 在最后一个 session 关闭后会收掉
 * 内容进程，编辑器那边的 session 也会被连带影响。
 */
class DesktopActivity : AppCompatActivity() {

    companion object {
        @Volatile
        private var session: GeckoSession? = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_desktop)

        val gv = findViewById<GeckoView>(R.id.gvDesktop)
        val s = session?.takeIf { it.isOpen } ?: GeckoSession().also {
            it.open(WebViewActivity.obtainRuntime(this))
            session = it
        }
        gv.setSession(s)
        s.loadUri(DesktopManager.novncUrl())

        findViewById<TextView>(R.id.btnBack).setOnClickListener { finish() }
    }

    override fun onResume() {
        super.onResume()
        // 从后台回来时 noVNC 的连接多半已经断了，重新加载一次比看到一张冻结画面好
        session?.takeIf { it.isOpen }?.loadUri(DesktopManager.novncUrl())
    }
}
