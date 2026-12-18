package com.openminis.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.core.content.FileProvider
import com.openminis.app.debug.HeadlessChatRunner
import com.openminis.app.ui.chat.InputAttachment
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * v35: the new Arabic UI is the app. Chat, tabs, voice and attachments stay
 * here; the real nanoMuse model/tools/memory/skills run behind it through
 * [HeadlessChatRunner]. Only deep system screens open natively via the
 * bridge. Sending a message never opens the old home/chat UI.
 */
class WebUiActivity : Activity() {
    private lateinit var web: WebView
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val pendingAttachments = mutableListOf<InputAttachment>()
    private var cameraUri: Uri? = null
    private var speech: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var pendingVoiceSend: Boolean? = null

    private val prefs get() = getSharedPreferences("web_ui", MODE_PRIVATE)

    inner class Bridge {
        /** Deep system screens only; chat/tabs/voice/attach never leave the new UI. */
        @JavascriptInterface
        fun openNative(feature: String = "") {
            runOnUiThread {
                when (feature) {
                    "voice_call" -> startVoice(sendAfter = true)
                    "dictate" -> startVoice(sendAfter = false)
                    "attach_camera" -> openCamera()
                    "attach_media" -> openPicker(media = true)
                    "attach_files" -> openPicker(media = false)
                    "feedback" -> startActivity(
                        Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse("https://github.com/anmeplak-dev/anme-plak-muse/issues/new"),
                        ),
                    )
                    else -> {
                        if (feature == "configaudit") {
                            com.openminis.app.deeplink.DeepLinkCoordinator
                                .setPendingLogsTab("config-audit")
                        }
                        startActivity(
                            Intent(this@WebUiActivity, MainActivity::class.java)
                                .putExtra("feature", feature.take(64)),
                        )
                    }
                }
            }
        }

        /** Send through the real model behind the new UI; reply returns to the page. */
        @JavascriptInterface
        fun openChat(text: String = "") {
            runOnUiThread { sendHeadless(text, speakReply = false) }
        }

        @JavascriptInterface
        fun openVoiceChat(text: String = "") {
            runOnUiThread { sendHeadless(text, speakReply = true) }
        }

        @JavascriptInterface
        fun newChat() {
            runOnUiThread {
                val old = prefs.getString(KEY_SESSION, null)
                prefs.edit().remove(KEY_SESSION).apply()
                synchronized(pendingAttachments) { pendingAttachments.clear() }
                if (old != null) {
                    scope.launch { runCatching { HeadlessChatRunner.cancel(this@WebUiActivity, old) } }
                }
            }
        }

        @JavascriptInterface
        fun loadHistory() {
            runOnUiThread { loadHistoryIntoPage() }
        }

        @JavascriptInterface
        fun startVoice(sendAfter: Boolean) {
            runOnUiThread { this@WebUiActivity.startVoice(sendAfter) }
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
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                loadHistoryIntoPage()
            }
        }
        web.addJavascriptInterface(Bridge(), "AgentBridge")
        setContentView(web)
        web.loadUrl("file:///android_asset/web-ui/index.html")
    }

    override fun onDestroy() {
        speech?.destroy()
        tts?.shutdown()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    private fun js(call: String) {
        runOnUiThread { if (!isDestroyed) web.evaluateJavascript(call, null) }
    }

    private fun replyToPage(status: String, text: String) {
        js("window.onNativeReply && window.onNativeReply(${JSONObject.quote(status)},${JSONObject.quote(text)})")
    }

    private fun sendHeadless(rawText: String, speakReply: Boolean) {
        val text = rawText.trim().take(4000)
        val attachments = synchronized(pendingAttachments) {
            val copy = pendingAttachments.toList()
            pendingAttachments.clear()
            copy
        }
        if (text.isEmpty() && attachments.isEmpty()) {
            replyToPage("Error", "اكتب رسالة أولاً يا معلم.")
            return
        }
        scope.launch {
            try {
                var sessionId = prefs.getString(KEY_SESSION, null)
                if (sessionId.isNullOrBlank()) {
                    sessionId = HeadlessChatRunner.ensureSession(
                        this@WebUiActivity,
                        source = "web-ui",
                    )
                    prefs.edit().putString(KEY_SESSION, sessionId).apply()
                    HeadlessChatRunner.applyModelOverride(
                        this@WebUiActivity, sessionId, null, null,
                    )
                }
                val result = HeadlessChatRunner.prompt(
                    context = this@WebUiActivity,
                    sessionId = sessionId,
                    text = text.ifEmpty { "شوف المرفق ورد عليّ باختصار." },
                    attachments = attachments,
                    wait = true,
                    timeoutMs = 30 * 60 * 1000L,
                    localComposer = true,
                )
                val reply = when {
                    !result.responseText.isNullOrBlank() -> result.responseText
                    result.status == "Timeout" -> "لسا عم يشتغل يا معلم، ارجع للمحادثة بعد شوي."
                    result.responseText == "no_provider_resolved_in_5s" ->
                        "ما في نموذج مفعّل بعد. افتح مزوّدو النماذج من الإعدادات وفعّل واحداً."
                    result.responseText == "session_not_ready_in_5s" ->
                        "المحادثة لسا عم تجهز، جرّب بعد ثواني."
                    else -> "ما وصل رد هالمرة يا معلم، جرّب كمان مرة."
                }
                replyToPage(result.status, reply)
                if (speakReply) speak(reply)
            } catch (_: Exception) {
                replyToPage("Error", "صار خطأ بالإرسال يا معلم، جرّب كمان مرة.")
            }
        }
    }

    private fun loadHistoryIntoPage() {
        val sessionId = prefs.getString(KEY_SESSION, null) ?: return
        scope.launch {
            val json = withContext(Dispatchers.IO) {
                runCatching {
                    val app = application as? MinisApp ?: return@runCatching "[]"
                    val repo = app.chatRepositoryOrNull ?: return@runCatching "[]"
                    val out = JSONArray()
                    for (msg in repo.dao.loadMessages(sessionId)) {
                        if (msg.role != "user" && msg.role != "assistant") continue
                        val text = extractText(msg.partsJson)
                        if (text.isNotBlank()) {
                            out.put(JSONObject().put("role", msg.role).put("text", text))
                        }
                    }
                    out.toString()
                }.getOrDefault("[]")
            }
            js("window.onNativeHistory && window.onNativeHistory($json)")
        }
    }

    private fun extractText(partsJson: String): String {
        return try {
            val arr = JSONArray(partsJson)
            val sb = StringBuilder()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("type") == "text") sb.append(o.optString("value", ""))
            }
            sb.toString()
        } catch (_: Exception) {
            ""
        }
    }

    private fun openPicker(media: Boolean) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (media) "image/*" else "*/*"
            if (media) putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, if (media) REQ_MEDIA else REQ_FILES)
    }

    private fun openCamera() {
        val dir = File(filesDir, "camera-photos").apply { mkdirs() }
        val file = File(dir, "web-ui-${System.currentTimeMillis()}.jpg")
        cameraUri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
            putExtra(MediaStore.EXTRA_OUTPUT, cameraUri)
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ_CAMERA)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = when (requestCode) {
            REQ_CAMERA -> cameraUri
            REQ_MEDIA, REQ_FILES -> data?.data
            else -> null
        } ?: return
        runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        val mime = contentResolver.getType(uri) ?: if (requestCode == REQ_CAMERA) "image/jpeg" else "application/octet-stream"
        var name = if (requestCode == REQ_CAMERA) "صورة.jpg" else "مرفق"
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) name = c.getString(0) ?: name
        }
        val attachment = InputAttachment(
            fileName = name,
            uri = uri,
            mimeType = mime,
            kind = if (mime.startsWith("image/")) InputAttachment.Kind.IMAGE
            else InputAttachment.Kind.DOCUMENT,
        )
        synchronized(pendingAttachments) { pendingAttachments.add(attachment) }
        js("window.onNativeAttachment && window.onNativeAttachment(${JSONObject.quote(name)})")
    }

    private fun startVoice(sendAfter: Boolean) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingVoiceSend = sendAfter
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(this, "التعرف على الصوت غير متاح على هالجهاز", Toast.LENGTH_SHORT).show()
            return
        }
        speech?.destroy()
        speech = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    js("window.onNativeVoice && window.onNativeVoice('listening','')")
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onError(error: Int) {
                    js("window.onNativeVoice && window.onNativeVoice('error','ما سمعتك منيح، جرّب كمان مرة')")
                }
                override fun onResults(results: Bundle?) {
                    val text = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull().orEmpty()
                    if (text.isBlank()) {
                        js("window.onNativeVoice && window.onNativeVoice('error','ما سمعتك منيح، جرّب كمان مرة')")
                    } else if (sendAfter) {
                        js("window.onNativeVoice && window.onNativeVoice('send',${JSONObject.quote(text)})")
                    } else {
                        js("window.onNativeVoice && window.onNativeVoice('text',${JSONObject.quote(text)})")
                    }
                }
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            startListening(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-JO")
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                },
            )
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_MIC) return
        val sendAfter = pendingVoiceSend
        pendingVoiceSend = null
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED && sendAfter != null) {
            startVoice(sendAfter)
        } else {
            Toast.makeText(this, "بدنا إذن المايك للإملاء والمكالمة", Toast.LENGTH_SHORT).show()
        }
    }

    private fun speak(text: String) {
        val clean = text.take(1000)
        if (tts == null) {
            tts = TextToSpeech(this) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    tts?.language = Locale("ar", "JO")
                    tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "web-ui-reply")
                }
            }
        } else {
            tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "web-ui-reply")
        }
    }

    private companion object {
        const val KEY_SESSION = "session_id"
        const val REQ_CAMERA = 3501
        const val REQ_MEDIA = 3502
        const val REQ_FILES = 3503
        const val REQ_MIC = 3504
    }
}
