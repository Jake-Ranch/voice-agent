package io.github.jakeranch.voiceagent

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject

/**
 * 交互式时间轴：本地 HTML（assets/timeline/index.html）+ WebView，
 * 样式取自「拾刻」那套纸感配色；数据从 NotesStore 来，点卡片能看截图、删记录。
 */
class TimelineActivity : Activity() {

    private lateinit var web: WebView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#FBF8F3"))
        web.layoutParams = ViewGroup.LayoutParams(-1, -1)
        web.settings.apply {
            javaScriptEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            domStorageEnabled = true
        }
        web.addJavascriptInterface(Bridge(), "Bridge")
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                pushData(view)
            }
        }
        setContentView(web)
        web.loadUrl("file:///android_asset/timeline/index.html")
    }

    private fun pushData(view: WebView?) {
        val json = NotesStore.json(this)
        view?.evaluateJavascript("renderTimeline(" + JSONObject.quote(json) + ")", null)
    }

    inner class Bridge {
        @JavascriptInterface
        fun notes(): String = NotesStore.json(this@TimelineActivity)

        @JavascriptInterface
        fun imageFor(at: Long): String = NotesStore.dataUrl(this@TimelineActivity, at)

        @JavascriptInterface
        fun delete(at: Long) {
            NotesStore.remove(this@TimelineActivity, at)
            LogBus.log("时间轴删除记录：" + at)
        }
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }
}
