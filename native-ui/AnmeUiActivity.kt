package com.openminis.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.MenuBook
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.ChevronLeft
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.openminis.app.debug.HeadlessChatRunner
import com.openminis.app.ui.chat.InputAttachment
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray

/**
 * v36: official native Android UI (Jetpack Compose, Material 3), built from
 * scratch. No web shell anywhere in the main UI. Chat/tabs/settings live here;
 * the real model/tools/memory/skills run behind it via [HeadlessChatRunner],
 * and only deep system screens open natively through MainActivity routes.
 */
class AnmeUiActivity : ComponentActivity() {
    private var speech: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private val prefs get() = getSharedPreferences("native_ui", MODE_PRIVATE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                MaterialTheme(colorScheme = AnmeColors) {
                    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        AnmeApp(this)
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        speech?.destroy()
        tts?.shutdown()
        super.onDestroy()
    }

    fun openFeature(feature: String) {
        when (feature) {
            "feedback" -> startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/anmeplak-dev/anme-plak-muse/issues/new")),
            )
            else -> {
                if (feature == "configaudit") {
                    com.openminis.app.deeplink.DeepLinkCoordinator.setPendingLogsTab("config-audit")
                }
                startActivity(Intent(this, MainActivity::class.java).putExtra("feature", feature.take(64)))
            }
        }
    }

    fun sessionId(): String? = prefs.getString(KEY_SESSION, null)

    fun saveSession(id: String?) {
        prefs.edit().apply { if (id == null) remove(KEY_SESSION) else putString(KEY_SESSION, id) }.apply()
    }

    fun toast(message: String) = Toast.makeText(this, message.take(200), Toast.LENGTH_SHORT).show()

    fun share(text: String) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text.take(4000))
        }
        startActivity(Intent.createChooser(send, null))
    }

    fun startVoice(onText: (String) -> Unit, onError: (String) -> Unit) {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            onError("التعرف على الصوت غير متاح على هالجهاز")
            return
        }
        speech?.destroy()
        speech = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = onError("عم بسمعك…")
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onError(error: Int) = onError("ما سمعتك منيح، جرّب كمان مرة")
                override fun onResults(results: Bundle?) {
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull().orEmpty()
                    if (text.isBlank()) onError("ما سمعتك منيح، جرّب كمان مرة") else onText(text)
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

    fun speak(text: String) {
        val clean = text.take(1000)
        if (tts == null) {
            tts = TextToSpeech(this) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    tts?.language = Locale("ar", "JO")
                    tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "native-ui-reply")
                }
            }
        } else {
            tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "native-ui-reply")
        }
    }

    fun attachmentFor(uri: Uri, fallbackName: String, fallbackMime: String): InputAttachment {
        runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val mime = contentResolver.getType(uri) ?: fallbackMime
        var name = fallbackName
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) name = c.getString(0) ?: name
        }
        return InputAttachment(
            fileName = name,
            uri = uri,
            mimeType = mime,
            kind = if (mime.startsWith("image/")) InputAttachment.Kind.IMAGE else InputAttachment.Kind.DOCUMENT,
        )
    }

    companion object { const val KEY_SESSION = "session_id" }
}

private val AnmeColors = lightColorScheme(
    primary = Color(0xFF2563EB),
    onPrimary = Color.White,
    background = Color(0xFFF7F8FA),
    surface = Color.White,
    onSurface = Color(0xFF17202A),
    onSurfaceVariant = Color(0xFF667085),
    outline = Color(0xFFD9DEE7),
    primaryContainer = Color(0xFFE3ECFD),
    onPrimaryContainer = Color(0xFF17202A),
)

private data class Msg(val role: String, val text: String)
private data class Feature(val key: String, val title: String)
private data class TabDef(val id: String, val title: String, val icon: ImageVector)

private val Tabs = listOf(
    TabDef("chat", "محادثة", Icons.Filled.Home),
    TabDef("feed", "خلاصة", Icons.Filled.MenuBook),
    TabDef("ideas", "أفكار", Icons.Filled.Lightbulb),
    TabDef("goals", "أهداف", Icons.Filled.Flag),
    TabDef("library", "مكتبة", Icons.Filled.MenuBook),
)

private val FeatureGroups: List<Pair<String, List<Feature>>> = listOf(
    "المحادثة والنماذج" to listOf(
        Feature("chat", "المحادثات"), Feature("all_chats", "كل المحادثات"),
        Feature("models", "النماذج"), Feature("providers", "مزوّدو النماذج ومفاتيح API"),
        Feature("add_provider", "إضافة مزوّد نموذج"), Feature("model_groups", "مجموعات النماذج"),
        Feature("agentloop", "نماذج حلقة الوكيل"),
        Feature("agent_loop_add_models", "إضافة نماذج لحلقة الوكيل"),
        Feature("agent_loop_add_groups", "إضافة مجموعات لحلقة الوكيل"),
        Feature("onboarding_models", "اختيار النماذج"), Feature("media", "نماذج الوسائط"),
        Feature("avatar", "الأفاتار والصوت"), Feature("soul", "الشخصية والروح"),
        Feature("profile", "ملف الوكيل"),
    ),
    "الذاكرة والمهارات" to listOf(
        Feature("memory", "الذاكرة"), Feature("memory_import", "استيراد الذاكرة"),
        Feature("skills", "المهارات"), Feature("skills_browser", "تصفح المهارات"),
        Feature("scheduled", "المهام المجدولة"), Feature("scheduled_new", "إنشاء مهمة مجدولة"),
    ),
    "حاسوب الوكيل" to listOf(
        Feature("sandbox", "حاسوب الوكيل والطرفية"), Feature("files", "ملفات الحاسوب"),
        Feature("sysfiles", "ملفات النظام"), Feature("env", "متغيرات البيئة"),
        Feature("storage", "التخزين وبيئة التشغيل"), Feature("rootfs", "إدارة بيئة لينكس"),
        Feature("mirror", "مرايا الحزم (داخل بيئة لينكس)"),
        Feature("mounted", "المجلدات الموصولة"), Feature("shared", "المجلدات المشتركة"),
        Feature("coding", "البرمجة"), Feature("network", "الشبكة"),
    ),
    "الموصّلات والتحكم" to listOf(
        Feature("connectors", "الروابط والموصّلات"), Feature("browser", "خوادم MCP"),
        Feature("channels", "الأيدي والتحكم بالهاتف"),
        Feature("handsreplay", "إعادة تشغيل خطوات الأيدي (داخل الأيدي)"),
        Feature("computers", "الحواسيب المرتبطة"), Feature("shizuku", "Shizuku والتحكم المتقدم"),
    ),
    "الحساب والنسخ" to listOf(
        Feature("account", "الحساب والمزامنة السحابية"), Feature("cloud_signin", "تسجيل دخول السحابة"),
        Feature("devices", "الأجهزة المسجّلة (داخل الحساب السحابي)"),
        Feature("sync", "مزامنة المحادثات (داخل التحكم بالبيانات)"),
        Feature("backup", "النسخ الاحتياطي والاستعادة"),
        Feature("backup_dest", "وجهات النسخ الاحتياطي"),
        Feature("backup_history", "سجل النسخ الاحتياطي"),
        Feature("backup_browse", "تصفح وجهة النسخ الاحتياطي"),
        Feature("restore_browse", "تصفح الاستعادة"), Feature("restore_servers", "خوادم الاستعادة"),
    ),
    "الحماية والبيانات" to listOf(
        Feature("guard", "الحماية والقفل"), Feature("permissions", "الأذونات"),
        Feature("offload", "إذن التفريغ (داخل الأذونات)"),
        Feature("sysperms", "أذونات النظام وإمكانية الوصول"),
        Feature("data", "التحكم بالبيانات"), Feature("logs", "السجلات"),
        Feature("configaudit", "تدقيق تغييرات الإعدادات (داخل السجلات)"),
    ),
    "المظهر والتطبيق" to listOf(
        Feature("appearance", "المظهر واللغة"), Feature("background", "الخلفية"),
        Feature("chatbg", "خلفية المحادثة (داخل المظهر)"), Feature("usage", "إحصائيات الاستخدام"),
        Feature("announcements", "الإعلانات"), Feature("feedback", "الملاحظات والبلاغات"),
        Feature("about", "حول التطبيق"), Feature("version", "إصدار التطبيق (داخل حول التطبيق)"),
        Feature("tab_feed", "الخلاصة"), Feature("tab_ideas", "الأفكار"),
        Feature("tab_goals", "الأهداف"), Feature("tab_library", "المكتبة"),
        Feature("settings", "كل الإعدادات الأصلية"),
    ),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AnmeApp(activity: AnmeUiActivity) {
    var tab by remember { mutableStateOf("chat") }
    var showSettings by remember { mutableStateOf(false) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (showSettings) "الإعدادات" else "وكيلك", fontWeight = FontWeight.Bold) },
                actions = {
                    IconButton(onClick = { showSettings = !showSettings }) {
                        Icon(Icons.Filled.Settings, contentDescription = "الإعدادات")
                    }
                },
            )
        },
        bottomBar = {
            if (!showSettings) {
                NavigationBar {
                    Tabs.forEach { t ->
                        NavigationBarItem(
                            selected = tab == t.id,
                            onClick = { tab = t.id },
                            icon = { Icon(t.icon, contentDescription = t.title) },
                            label = { Text(t.title) },
                        )
                    }
                }
            }
        },
    ) { padding ->
        BoxWithConstraints(
            modifier = Modifier.fillMaxSize().padding(padding).background(MaterialTheme.colorScheme.background),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(modifier = Modifier.widthIn(max = 760.dp).fillMaxSize()) {
                when {
                    showSettings -> SettingsScreen(activity) { key ->
                        when (key) {
                            "chat" -> { showSettings = false; tab = "chat" }
                            "tab_feed" -> { showSettings = false; tab = "feed" }
                            "tab_ideas" -> { showSettings = false; tab = "ideas" }
                            "tab_goals" -> { showSettings = false; tab = "goals" }
                            "tab_library" -> { showSettings = false; tab = "library" }
                            else -> activity.openFeature(key)
                        }
                    }
                    tab == "chat" -> ChatScreen(activity)
                    tab == "feed" -> SectionScreen(
                        activity, "الخلاصة", "آخر نشاط وإعلانات واستخدام وكيلك.",
                        listOf("announcements" to "الإعلانات", "usage" to "إحصائيات الاستخدام", "logs" to "السجلات"),
                    )
                    tab == "ideas" -> SectionScreen(
                        activity, "الأفكار", "أفكار ومهارات وذاكرة وكيلك.",
                        listOf("skills" to "المهارات", "skills_browser" to "تصفح المهارات", "memory" to "الذاكرة"),
                    )
                    tab == "goals" -> SectionScreen(
                        activity, "الأهداف", "أهدافك ومهامك المجدولة.",
                        listOf("scheduled" to "المهام المجدولة", "scheduled_new" to "إنشاء مهمة مجدولة"),
                    )
                    else -> SectionScreen(
                        activity, "المكتبة", "ملفاتك ومهاراتك ونسخك الاحتياطية.",
                        listOf("files" to "ملفات الحاسوب", "skills" to "المهارات", "backup" to "النسخ الاحتياطي والاستعادة"),
                    )
                }
            }
        }
    }
}

@Composable
private fun SectionScreen(
    activity: AnmeUiActivity,
    title: String,
    subtitle: String,
    actions: List<Pair<String, String>>,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Text(subtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(8.dp))
        }
        items(actions) { (key, label) ->
            Card(
                modifier = Modifier.fillMaxWidth().clickable { activity.openFeature(key) },
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(label, modifier = Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                    Icon(Icons.Outlined.ChevronLeft, contentDescription = null)
                }
            }
        }
    }
}

@Composable
private fun SettingsScreen(activity: AnmeUiActivity, onFeature: (String) -> Unit) {
    var query by remember { mutableStateOf("") }
    val groups = FeatureGroups.map { (title, features) ->
        title to features.filter { query.isBlank() || it.title.contains(query.trim()) }
    }.filter { it.second.isNotEmpty() }
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("دوّر بالإعدادات والأنظمة…") },
                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                singleLine = true,
            )
            Spacer(Modifier.height(8.dp))
        }
        groups.forEach { (title, features) ->
            item {
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
                )
            }
            items(features) { feature ->
                Card(
                    modifier = Modifier.fillMaxWidth().clickable { onFeature(feature.key) },
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(feature.title, modifier = Modifier.weight(1f))
                        Icon(Icons.Outlined.ChevronLeft, contentDescription = null)
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatScreen(activity: AnmeUiActivity) {
    val messages = remember { mutableStateListOf<Msg>() }
    val attachments = remember { mutableStateListOf<InputAttachment>() }
    var input by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var showAttach by remember { mutableStateOf(false) }
    var cameraUri by remember { mutableStateOf<Uri?>(null) }
    val listState = rememberLazyListState()

    fun addAttachment(uri: Uri, name: String, mime: String) {
        val attachment = activity.attachmentFor(uri, name, mime)
        attachments.add(attachment)
        activity.toast("انضاف المرفق: ${attachment.fileName}")
    }

    val mediaLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri -> if (uri != null) addAttachment(uri, "وسائط", "image/*") }
    val filesLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> if (uri != null) addAttachment(uri, "مرفق", "application/octet-stream") }
    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicture(),
    ) { ok ->
        val uri = cameraUri
        if (ok && uri != null) addAttachment(uri, "صورة.jpg", "image/jpeg")
    }

    fun send(raw: String, speakReply: Boolean = false) {
        val text = raw.trim().take(4000)
        if (busy) return
        if (text.isEmpty() && attachments.isEmpty()) {
            activity.toast("اكتب رسالة أولاً يا معلم.")
            return
        }
        val pending = attachments.toList()
        attachments.clear()
        input = ""
        messages.add(Msg("user", text.ifEmpty { "📎 مرفق" }))
        busy = true
        activity.lifecycleScope.launch {
            try {
                var sessionId = activity.sessionId()
                if (sessionId.isNullOrBlank()) {
                    sessionId = HeadlessChatRunner.ensureSession(activity, source = "native-ui")
                    activity.saveSession(sessionId)
                    HeadlessChatRunner.applyModelOverride(activity, sessionId, null, null)
                }
                val result = HeadlessChatRunner.prompt(
                    context = activity,
                    sessionId = sessionId,
                    text = text.ifEmpty { "شوف المرفق ورد عليّ باختصار." },
                    attachments = pending,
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
                messages.add(Msg("assistant", reply))
                if (speakReply) activity.speak(reply)
            } catch (_: Exception) {
                messages.add(Msg("assistant", "صار خطأ بالإرسال يا معلم، جرّب كمان مرة."))
            } finally {
                busy = false
            }
        }
    }

    var pendingVoiceSend by remember { mutableStateOf<Boolean?>(null) }
    fun voice(sendAfter: Boolean) {
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            pendingVoiceSend = sendAfter
            return
        }
        activity.startVoice(
            onText = { text -> if (sendAfter) send(text, speakReply = true) else input = text },
            onError = { activity.toast(it) },
        )
    }
    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val sendAfter = pendingVoiceSend
        pendingVoiceSend = null
        if (granted && sendAfter != null) voice(sendAfter)
        else if (!granted) activity.toast("بدنا إذن المايك للإملاء والمكالمة")
    }
    fun voiceWithPermission(sendAfter: Boolean) {
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED
        ) voice(sendAfter) else {
            pendingVoiceSend = sendAfter
            micLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    LaunchedEffect(Unit) {
        val sessionId = activity.sessionId() ?: return@LaunchedEffect
        val history = withContext(Dispatchers.IO) {
            runCatching {
                val app = activity.application as? MinisApp ?: return@runCatching emptyList()
                val repo = app.chatRepositoryOrNull ?: return@runCatching emptyList()
                repo.dao.loadMessages(sessionId).mapNotNull { msg ->
                    if (msg.role != "user" && msg.role != "assistant") return@mapNotNull null
                    val text = extractText(msg.partsJson)
                    if (text.isBlank()) null else Msg(msg.role, text)
                }
            }.getOrDefault(emptyList())
        }
        if (messages.isEmpty()) messages.addAll(history)
    }
    LaunchedEffect(messages.size, busy) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.lastIndex)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("المحادثة", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            TextButton(onClick = {
                val old = activity.sessionId()
                activity.saveSession(null)
                messages.clear()
                attachments.clear()
                if (old != null) {
                    activity.lifecycleScope.launch {
                        runCatching { HeadlessChatRunner.cancel(activity, old) }
                    }
                }
            }) {
                Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Text("جديدة")
            }
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (messages.isEmpty()) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        shape = RoundedCornerShape(18.dp),
                    ) {
                        Column(modifier = Modifier.padding(18.dp)) {
                            Text("مرحبا يا معلم 👋", fontWeight = FontWeight.Bold)
                            Text(
                                "اكتب أو املِ أو اتصل، ووكيلك بيرد عليك من هون.",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            items(messages) { msg ->
                val mine = msg.role == "user"
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = if (mine) Arrangement.Start else Arrangement.End,
                ) {
                    Card(
                        modifier = Modifier.widthIn(max = 560.dp).clickable {
                            if (!mine) activity.share(msg.text)
                        },
                        colors = CardDefaults.cardColors(
                            containerColor = if (mine) MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.surface,
                        ),
                        shape = RoundedCornerShape(18.dp),
                    ) {
                        Text(msg.text, modifier = Modifier.padding(14.dp))
                    }
                }
            }
            if (busy) {
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp))
                        Text("  عم يفكّر…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        if (attachments.isNotEmpty()) {
            Text(
                "المرفقات: " + attachments.joinToString("، ") { it.fileName },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(onClick = { showAttach = true }) {
                Icon(Icons.Outlined.AttachFile, contentDescription = "إرفاق")
            }
            IconButton(onClick = { voiceWithPermission(sendAfter = false) }) {
                Icon(Icons.Filled.Mic, contentDescription = "إملاء")
            }
            IconButton(onClick = { voiceWithPermission(sendAfter = true) }) {
                Icon(Icons.Filled.Call, contentDescription = "مكالمة صوتية")
            }
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier.weight(1f),
                placeholder = { Text("اكتب لوكيلك…") },
                maxLines = 5,
            )
            Button(onClick = { send(input) }, enabled = !busy) {
                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "إرسال")
            }
        }
    }

    if (showAttach) {
        AlertDialog(
            onDismissRequest = { showAttach = false },
            title = { Text("إرفاق") },
            text = {
                Column {
                    TextButton(onClick = {
                        showAttach = false
                        val dir = File(activity.filesDir, "camera-photos").apply { mkdirs() }
                        val file = File(dir, "native-ui-${System.currentTimeMillis()}.jpg")
                        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
                        cameraUri = uri
                        cameraLauncher.launch(uri)
                    }) { Text("كاميرا") }
                    TextButton(onClick = {
                        showAttach = false
                        mediaLauncher.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo),
                        )
                    }) { Text("صور وفيديو") }
                    TextButton(onClick = {
                        showAttach = false
                        filesLauncher.launch(arrayOf("*/*"))
                    }) { Text("ملفات") }
                }
            },
            confirmButton = {
                TextButton(onClick = { showAttach = false }) { Text("إلغاء") }
            },
        )
    }
}

private fun extractText(partsJson: String): String = try {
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
