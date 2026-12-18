package com.openminis.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast

/**
 * v32: matched web UI as the entry screen, nanoMuse systems underneath.
 * Local UI functions run in the page (localStorage); real systems open
 * through the bridge into MainActivity. No secrets cross the bridge.
 */
class WebUiActivity : Activity() {
    private lateinit var web: WebView

    inner class Bridge {
        /** Open nanoMuse native systems (chat/models/memory/skills/settings). */
        @JavascriptInterface
        fun openNative(feature: String = "") {
            runOnUiThread {
                startActivity(Intent(this@WebUiActivity, MainActivity::class.java).putExtra("feature", feature.take(64)))
            }
        }

        @JavascriptInterface
        fun toast(message: String) {
            runOnUiThread {
                Toast.makeText(this@WebUiActivity, message.take(200), Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun share(text: String) {
            runOnUiThread {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, text.take(4000))
                }
                startActivity(Intent.createChooser(send, null))
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        web.webViewClient = WebViewClient()
        web.addJavascriptInterface(Bridge(), "AgentBridge")
        setContentView(web)
        web.loadUrl("file:///android_asset/web-ui/index.html")
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }
}
