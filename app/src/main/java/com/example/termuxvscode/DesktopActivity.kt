package com.example.termuxvscode

import android.content.Context
import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoView

/**
 * 桌面画面：GeckoView 加载 noVNC 客户端。
 *
 * session 进程内复用且不 close —— runtime 在最后一个 session 关闭后会收掉内容进程，
 * 下次再开容易起不来（白屏、没有回调）。
 */
class DesktopActivity : AppCompatActivity() {

    companion object {
        @Volatile
        private var runtime: GeckoRuntime? = null

        @Volatile
        private var session: GeckoSession? = null

        private fun obtainRuntime(ctx: Context): GeckoRuntime {
            runtime?.let { return it }
            synchronized(DesktopActivity::class.java) {
                runtime?.let { return it }
                val settings = GeckoRuntimeSettings.Builder()
                    .javaScriptEnabled(true)
                    .forceUserScalableEnabled(true)
                    .build()
                val r = GeckoRuntime.create(ctx.applicationContext, settings)
                runtime = r
                return r
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_desktop)

        val gv = findViewById<GeckoView>(R.id.gvDesktop)
        val s = session?.takeIf { it.isOpen } ?: GeckoSession().also {
            it.open(obtainRuntime(this))
            session = it
        }
        gv.setSession(s)
        s.loadUri(ContainerManager.novncUrl())

        findViewById<TextView>(R.id.btnBack).setOnClickListener { finish() }
    }

    override fun onResume() {
        super.onResume()
        // 从后台回来 noVNC 的连接多半断了，重新加载一次
        session?.takeIf { it.isOpen }?.loadUri(ContainerManager.novncUrl())
    }
}
