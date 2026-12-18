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
                // v34: call/dictation/attach open their real native systems
                // (voice panel, camera, media/file pickers in the composer).
                val action = when (feature) {
                    "voice_call", "dictate" ->
                        com.openminis.app.deeplink.DeepLinkCoordinator.ChatAction.START_VOICE
                    "attach_camera" ->
                        com.openminis.app.deeplink.DeepLinkCoordinator.ChatAction.OPEN_CAMERA
                    "attach_media" ->
                        com.openminis.app.deeplink.DeepLinkCoordinator.ChatAction.OPEN_MEDIA
                    "attach_files" ->
                        com.openminis.app.deeplink.DeepLinkCoordinator.ChatAction.OPEN_FILES
                    else -> null
                }
                if (feature == "configaudit") {
                    // v34: config audit is a tab inside the native logs screen.
                    com.openminis.app.deeplink.DeepLinkCoordinator.setPendingLogsTab("config-audit")
                }
                if (feature == "feedback") {
                    // v34: feedback is the native external bug report, on our own repo.
                    startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://github.com/anmeplak-dev/anme-plak-muse/issues/new")))
                } else if (action != null) {
                    com.openminis.app.deeplink.DeepLinkCoordinator.setPendingChatAction(action)
                    startActivity(Intent(this@WebUiActivity, MainActivity::class.java).putExtra("feature", "chat"))
                } else {
                    startActivity(Intent(this@WebUiActivity, MainActivity::class.java).putExtra("feature", feature.take(64)))
                }
            }
        }

        @JavascriptInterface
        fun openChat(text: String = "") {
            runOnUiThread {
                startActivity(Intent(this@WebUiActivity, MainActivity::class.java)
                    .putExtra("feature", "chat").putExtra("chatText", text.take(4000)))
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
