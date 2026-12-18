package dev.anmeplak.agent;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.system.Os;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.zip.GZIPInputStream;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Stage 2: manage the embedded agent computer.
 * Stage 3: discovery search (GitHub + MCP registry, suitability ranking).
 * Stage 4: one-command install of a GitHub tool into workspace/tools,
 * only after an explicit approval dialog showing size/license/commit;
 * pinned by commit SHA in PIN.txt + registry.txt, removable cleanly.
 * Downloaded tools get no secrets: the shell environment is cleared.
 * PRoot + loader ship in the APK jniLibs (pinned commit + SHA-256 from
 * oonid/pr; GPL, run as separate programs). Alpine rootfs downloads only
 * after the user taps the download button (approval before download).
 * User can run commands inside the environment, snapshot/restore the
 * workspace, and delete/recreate the environment (snapshots are kept).
 */
public class MainActivity extends Activity {
    private static final String ALPINE_URL =
        "https://dl-cdn.alpinelinux.org/alpine/v3.22/releases/aarch64/alpine-minirootfs-3.22.2-aarch64.tar.gz";
    private static final String ALPINE_SHA256 =
        "6bf491907b705caa5fc65773fbbc1d0954530b6c455d4446f670a4c1fdcea489";

    private TextView status;
    private TextView tv;
    private ScrollView scroll;
    private EditText input;
    private Button downloadBtn, runBtn, snapBtn, restoreBtn, deleteBtn, searchBtn;
    private Button installBtn, removeBtn;
    private EditText searchInput, installInput;
    private Brain brain;
    private EditText keyInput, modelNumInput, chatInput;
    private Button saveKeyBtn, modelsBtn, selectModelBtn, askBtn;
    private final StringBuilder log = new StringBuilder();
    private volatile boolean busy = false;

    private File base, rootfs, workspace, snapshots, proot, loader;

    @Override protected void onCreate(Bundle s) {
        super.onCreate(s);
        base = new File(getFilesDir(), "agent-computer");
        rootfs = new File(base, "rootfs");
        workspace = new File(base, "workspace");
        snapshots = new File(base, "snapshots");
        String nativeDir = getApplicationInfo().nativeLibraryDir;
        proot = new File(nativeDir, "libproot.so");
        loader = new File(nativeDir, "libproot-loader.so");
        for (String d : new String[]{"rootfs", "home", "workspace", "shared", "snapshots"}) {
            new File(base, d).mkdirs();
        }

        brain = new Brain(this);
        // v25: nanoMuse UI core (GPL-3.0-or-later, commit 85b5b789) ported
        // from MuseTones/MuseHeader/MuseBottomBar; our identity on top.
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(10), dp(16), dp(24));
        root.setBackgroundColor(NM_CANVAS);
        root.addView(nanoHeader());
        status = new TextView(this);
        status.setTextColor(NM_GREY);
        status.setTextSize(12);
        status.setPadding(dp(4), dp(6), dp(4), 0);
        root.addView(status);
        section(root, "١) حاسوب الوكيل");

        downloadBtn = new Button(this);
        downloadBtn.setText("Download Alpine (~4 MB)");
        downloadBtn.setOnClickListener(v -> startTask(this::setupEnv));
        root.addView(downloadBtn);

        section(root, "٢) البحث والتثبيت");
        searchInput = new EditText(this);
        searchInput.setHint("search tools/skills, e.g. pdf tools (ابحث عن أداة)");
        searchInput.setSingleLine(true);
        root.addView(searchInput);
        searchBtn = new Button(this);
        searchBtn.setText("Search (بحث)");
        searchBtn.setOnClickListener(v -> {
            String q = searchInput.getText().toString().trim();
            if (!q.isEmpty()) startTask(() -> Search.run(q, this::say));
        });
        root.addView(searchBtn);

        installInput = new EditText(this);
        installInput.setHint("install owner/repo, e.g. hanweg/mcp-pdf-tools (تثبيت أداة)");
        installInput.setSingleLine(true);
        root.addView(installInput);
        LinearLayout irow = new LinearLayout(this);
        installBtn = button(irow, "Install (تثبيت)", v -> {
            String name = installInput.getText().toString().trim();
            if (!name.isEmpty()) startTask(() -> prepareInstall(name));
        });
        removeBtn = button(irow, "Remove (حذف)", v -> confirmRemove());
        root.addView(irow);

        section(root, "٣) العقل والنماذج");
        keyInput = new EditText(this);
        keyInput.setHint("OpenRouter API key (مفتاحك، يبقى في هاتفك)");
        keyInput.setSingleLine(true);
        keyInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        root.addView(keyInput);
        LinearLayout krow = new LinearLayout(this);
        saveKeyBtn = button(krow, "Save key (حفظ)", v -> {
            String k = keyInput.getText().toString().trim();
            if (k.isEmpty()) { say("Paste the key first, then tap Save key."); return; }
            brain.saveKey(k);
            keyInput.setText("");
            say("Key saved: yes (stored only in this app)");
            refreshStatus();
        });
        modelsBtn = button(krow, "Models (نماذج)", v ->
            startTask(() -> brain.listModels(this::say)));
        root.addView(krow);

        modelNumInput = new EditText(this);
        modelNumInput.setHint("model number, e.g. 1 (رقم النموذج)");
        modelNumInput.setSingleLine(true);
        modelNumInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        root.addView(modelNumInput);
        selectModelBtn = new Button(this);
        selectModelBtn.setText("Select model (اختيار النموذج)");
        selectModelBtn.setOnClickListener(v -> {
            try {
                int n = Integer.parseInt(modelNumInput.getText().toString().trim());
                java.util.List<String> list = brain.freeModels();
                if (n < 1 || n > list.size()) {
                    say("Tap Models first, then type a number from the list.");
                    return;
                }
                brain.selectModel(list.get(n - 1));
                say("Selected model: " + list.get(n - 1));
            } catch (NumberFormatException e) {
                say("Type the model number, e.g. 1");
            }
        });
        root.addView(selectModelBtn);

        section(root, "٤) اسأل الوكيل");
        chatInput = new EditText(this);
        chatInput.setHint("ask the agent... (اسأل الوكيل)");
        chatInput.setSingleLine(false);
        root.addView(chatInput);
        askBtn = new Button(this);
        askBtn.setText("Ask (اسأل)");
        askBtn.setOnClickListener(v -> {
            String q = chatInput.getText().toString().trim();
            if (!q.isEmpty()) startTask(() -> agentLoop(q));
        });
        root.addView(askBtn);


        section(root, "٥) أوامر مباشرة");
        input = new EditText(this);
        input.setHint("command, e.g. echo hi; ls /root/workspace");
        input.setSingleLine(false);
        root.addView(input);

        LinearLayout row = new LinearLayout(this);
        runBtn = button(row, "Run", v -> {
            String cmd = input.getText().toString().trim();
            if (!cmd.isEmpty()) startTask(() -> runCommand(cmd));
        });
        snapBtn = button(row, "Snapshot", v -> startTask(this::snapshot));
        restoreBtn = button(row, "Restore", v -> startTask(this::restore));
        deleteBtn = button(row, "Delete env", v -> confirmDelete());
        root.addView(row);

        tv = new TextView(this);
        tv.setTextIsSelectable(true);
        scroll = new ScrollView(this);
        scroll.addView(tv);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(260)));
        ScrollView outer = new ScrollView(this);
        outer.addView(root);

        section(root, "٦) Git و GitHub والموصلات");
        Button gitBtn = new Button(this);
        gitBtn.setText("Git (تثبيت وتهيئة Git)");
        gitBtn.setOnClickListener(v -> startTask(this::setupGit));
        root.addView(gitBtn);

        Button commitBtn = new Button(this);
        commitBtn.setText("حفظ الشغل بـGit (Commit)");
        commitBtn.setOnClickListener(v -> startTask(this::gitCommit));
        root.addView(commitBtn);

        EditText ghInput = new EditText(this);
        ghInput.setHint("GitHub owner/repo (مثال anmeplak-dev/anme-plak-muse)");
        ghInput.setSingleLine(true);
        root.addView(ghInput);
        Button ghBtn = new Button(this);
        ghBtn.setText("ربط GitHub (Remote + Pull)");
        ghBtn.setOnClickListener(v -> {
            String repo = ghInput.getText().toString().trim();
            startTask(() -> linkGitHub(repo));
        });
        root.addView(ghBtn);

        Button pushBtn = new Button(this);
        pushBtn.setText("رفع الشغل لـGitHub (Push)");
        pushBtn.setOnClickListener(v -> startTask(this::gitPush));
        root.addView(pushBtn);

        Button cloneBtn = new Button(this);
        cloneBtn.setText("نسخ مستودع GitHub (Clone)");
        cloneBtn.setOnClickListener(v -> {
            String repo = ghInput.getText().toString().trim();
            startTask(() -> gitClone(repo));
        });
        root.addView(cloneBtn);

        EditText apiUrlInput = new EditText(this);
        apiUrlInput.setHint("API connector URL (https://...)");
        apiUrlInput.setSingleLine(true);
        root.addView(apiUrlInput);
        EditText apiKeyInput = new EditText(this);
        apiKeyInput.setHint("API key (optional, stored privately)");
        apiKeyInput.setSingleLine(true);
        apiKeyInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        root.addView(apiKeyInput);
        Button apiBtn = new Button(this);
        apiBtn.setText("موصل API (حفظ واختبار)");
        apiBtn.setOnClickListener(v -> {
            String url = apiUrlInput.getText().toString().trim();
            String key = apiKeyInput.getText().toString().trim();
            startTask(() -> saveAndTestApi(url, key));
        });
        root.addView(apiBtn);
        Button apiManageBtn = new Button(this);
        apiManageBtn.setText("موصلاتي (عرض وحذف موصل API)");
        apiManageBtn.setOnClickListener(v -> startTask(this::manageApiConnector));
        root.addView(apiManageBtn);
        Button accountsBtn = new Button(this);
        accountsBtn.setText("حساباتي (عرض الحسابات والموصلات)");
        accountsBtn.setOnClickListener(v -> startTask(this::accountsOverview));
        root.addView(accountsBtn);
        Button envBtn = new Button(this);
        envBtn.setText("بيئتي (ملخص بيئة الوكيل)");
        envBtn.setOnClickListener(v -> startTask(this::envOverview));
        root.addView(envBtn);

        buildExtraUi(root);
        applyNanoUi(root);
        // nanoMuse MuseBottomBar: floating pill, five glyphs, black selected disc.
        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setPadding(dp(14), dp(6), dp(14), dp(6));
        nav.setBackground(round(Color.WHITE, 999, NM_HAIRLINE));
        nav.setElevation(dp(6));
        String[] glyphs = {"\uD83D\uDCAC", "\uD83D\uDCC4", "\uD83D\uDCA1", "\u2611", "\u25A6"};
        String[] labels = {"المحادثة", "الخلاصة", "الأفكار", "الأهداف", "المكتبة"};
        View.OnClickListener[] acts = {
            v -> { chatInput.requestFocus(); say("المحادثة: اكتب للوكيل في قسم اسأل الوكيل"); },
            v -> say("الخلاصة: منشورات الوكلاء في قسم شبكة الوكلاء والخلاصة"),
            v -> say("الأفكار: بطاقات مقترحة في قسم الأفكار، شغّل أو تجاهل"),
            v -> say("الأهداف: قائمتك في قسم الأهداف"),
            v -> startTask(this::envOverview)};
        TextView[] tabs = new TextView[5];
        for (int i = 0; i < 5; i++) {
            TextView t = new TextView(this);
            t.setText(glyphs[i] + "\n" + labels[i]);
            t.setGravity(Gravity.CENTER);
            t.setTextSize(11);
            t.setPadding(0, dp(6), 0, dp(6));
            t.setMinHeight(dp(52));
            t.setMaxLines(2);
            final int idx = i;
            t.setOnClickListener(v -> { selectTab(tabs, idx); acts[idx].onClick(v); });
            tabs[i] = t;
            nav.addView(t, new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        }
        selectTab(tabs, 0);
        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.VERTICAL);
        shell.setBackgroundColor(NM_CANVAS);
        shell.addView(outer, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        LinearLayout navWrap = new LinearLayout(this);
        navWrap.setPadding(dp(16), dp(4), dp(16), dp(12));
        navWrap.addView(nav, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        shell.addView(navWrap);
        setContentView(shell);

        say("وكيلك الشخصي - v27: كل عناصر الواجهة وشبكة الوكلاء للهاتف");
        refreshStatus();
    }

    // nanoMuse MuseTones (light): surface white, fill F1F1F4, bubble E9EAEC,
    // disc F1EFEB, hairline E5E5EA, canvas F3F3F5, action 0A66E4.
    private static final int NM_CANVAS = 0xFFF3F3F5;
    private static final int NM_FILL = 0xFFF1F1F4;
    private static final int NM_BUBBLE = 0xFFE9EAEC;
    private static final int NM_DISC = 0xFFF1EFEB;
    private static final int NM_HAIRLINE = 0xFFE5E5EA;
    private static final int NM_ACTION = 0xFF0A66E4;
    private static final int NM_GREY = 0xFF6B6B70;

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private GradientDrawable round(int color, int radiusDp, int stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        if (stroke != 0) g.setStroke(Math.max(1, dp(1)), stroke);
        return g;
    }

    private View nanoHeader() {
        LinearLayout h = new LinearLayout(this);
        h.setOrientation(LinearLayout.HORIZONTAL);
        h.setGravity(Gravity.TOP);
        h.addView(roundBtn("\u2630", v -> sidePanel()));
        LinearLayout center = new LinearLayout(this);
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(Gravity.CENTER_HORIZONTAL);
        TextView disc = new TextView(this);
        disc.setText("فين");
        disc.setTextSize(20);
        disc.setTypeface(Typeface.DEFAULT_BOLD);
        disc.setGravity(Gravity.CENTER);
        disc.setBackground(round(NM_DISC, 999, 0));
        disc.setOnClickListener(v -> statusPanel());
        center.addView(disc, new LinearLayout.LayoutParams(dp(84), dp(84)));
        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.VERTICAL);
        pill.setGravity(Gravity.CENTER_HORIZONTAL);
        pill.setPadding(dp(14), dp(6), dp(14), dp(6));
        pill.setBackground(round(Color.WHITE, 14, 0));
        pill.setElevation(dp(2));
        TextView name = new TextView(this);
        name.setText("وكيلك الشخصي");
        name.setTextSize(14);
        name.setGravity(Gravity.CENTER);
        pill.addView(name);
        TextView st = new TextView(this);
        st.setText("جاهز");
        st.setTextSize(11.5f);
        st.setTextColor(NM_ACTION);
        st.setGravity(Gravity.CENTER);
        pill.addView(st);
        LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        pp.topMargin = -dp(10);
        center.addView(pill, pp);
        h.addView(center, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        h.addView(roundBtn("\u260E", v -> voicePanel()));
        h.addView(roundBtn("\u2026", v -> settingsPanel()));
        return h;
    }

    private TextView roundBtn(String glyph, View.OnClickListener l) {
        TextView b = new TextView(this);
        b.setText(glyph);
        b.setTextSize(20);
        b.setGravity(Gravity.CENTER);
        b.setBackground(round(Color.WHITE, 999, 0));
        b.setElevation(dp(2));
        b.setOnClickListener(l);
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(44), dp(44)));
        return b;
    }

    private void selectTab(TextView[] tabs, int sel) {
        for (int i = 0; i < tabs.length; i++) {
            boolean on = i == sel;
            tabs[i].setBackground(on ? round(Color.BLACK, 999, 0) : null);
            tabs[i].setTextColor(on ? Color.WHITE : NM_GREY);
        }
    }

    private void applyNanoUi(View v) {
        if (v instanceof Button) {
            Button b = (Button) v;
            boolean primary = b == askBtn;
            b.setAllCaps(false);
            b.setTextSize(15);
            b.setTextColor(primary ? Color.WHITE : Color.BLACK);
            b.setBackground(round(primary ? NM_ACTION : NM_FILL, 999, 0));
            b.setPadding(dp(14), dp(12), dp(14), dp(12));
            b.setMinHeight(dp(52));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(6);
            if (b.getLayoutParams() instanceof LinearLayout.LayoutParams
                    && ((LinearLayout.LayoutParams) b.getLayoutParams()).weight > 0) {
                lp.width = 0;
                lp.weight = 1f;
                lp.setMarginStart(dp(3));
                lp.setMarginEnd(dp(3));
            }
            b.setLayoutParams(lp);
        } else if (v instanceof EditText) {
            EditText e = (EditText) v;
            e.setTextSize(15);
            e.setHintTextColor(NM_GREY);
            e.setBackground(round(v == chatInput ? NM_BUBBLE : Color.WHITE, 24, NM_HAIRLINE));
            e.setPadding(dp(16), dp(12), dp(16), dp(12));
            e.setMinHeight(dp(52));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(8);
            e.setLayoutParams(lp);
        } else if (v == tv) {
            tv.setTextSize(13);
            tv.setBackground(round(Color.WHITE, 24, 0));
            tv.setPadding(dp(16), dp(14), dp(16), dp(14));
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) applyNanoUi(g.getChildAt(i));
        }
    }

    private void section(LinearLayout parent, String text) {
        TextView h = new TextView(this);
        h.setText(text);
        h.setTextSize(22);
        h.setTypeface(Typeface.DEFAULT_BOLD);
        h.setPadding(dp(4), dp(26), dp(4), dp(4));
        parent.addView(h);
    }


    // ===== v27: every element from the UI file + agent-network file =====
    private android.content.SharedPreferences prefs() {
        return getSharedPreferences("ui27", MODE_PRIVATE);
    }
    private void dialog(String title, String msg) {
        new AlertDialog.Builder(this).setTitle(title).setMessage(msg)
            .setPositiveButton("تمام", null).show();
    }
    private void dialogList(String title, String[] items,
            java.util.function.IntConsumer onPick) {
        new AlertDialog.Builder(this).setTitle(title)
            .setItems(items, (d, w) -> onPick.accept(w)).show();
    }
    private TextView card(LinearLayout parent, String title, String body) {
        TextView t = new TextView(this);
        t.setText(title + (body == null || body.isEmpty() ? "" : "\n" + body));
        t.setTextSize(15);
        t.setPadding(dp(16), dp(14), dp(16), dp(14));
        t.setBackground(round(Color.WHITE, 24, NM_HAIRLINE));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        parent.addView(t, lp);
        return t;
    }
    private Button chip(LinearLayout parent, String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setOnClickListener(l);
        parent.addView(b);
        return b;
    }
    private LinearLayout chipRow(LinearLayout parent) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        parent.addView(r);
        return r;
    }

    private void sidePanel() {
        dialogList("اللوحة الجانبية", new String[]{
            "التبويبات: المحادثة، الخلاصة، الأفكار، الأهداف، المكتبة",
            "المساحات: اختباراتي، ملابس الأفاتار، أطعم الدوبيز",
            "محادثات جانبية", "بحث في المحادثات", "⚙ الإعدادات"},
            i -> {
                if (i == 2) sideChats();
                else if (i == 3) searchChats();
                else if (i == 4) settingsPanel();
                else say("من اللوحة الجانبية اخترت: " + i);
            });
    }
    private void statusPanel() {
        dialogList("حالة الوكيل", new String[]{
            "النشاط: آخر أعمال الوكيل", "الموافقات المعلقة",
            "القادم: مهام مجدولة", "الهوية: الاسم والأفاتار", "البريد"},
            i -> {
                if (i == 0) dialog("النشاط", log.length() == 0 ? "لا نشاط بعد" : log.toString());
                else if (i == 1) dialog("الموافقات", "أي تنزيل أو تنفيذ أو إرسال يحتاج موافقتك أولاً، وتظهر هنا قبل ما يشتغل.");
                else if (i == 2) dialog("القادم", "اختبار إنجليزي يومي بعد 12، إغلاق الهاتف 11:30 بالليل.");
                else if (i == 3) dialog("الهوية", "الاسم: وكيلك الشخصي (فين وجيك). تغيير الأفاتار والاسم من هنا لاحقاً.");
                else dialog("البريد", "بريد الوكيل يظهر هنا عند تفعيله.");
            });
    }
    private void voicePanel() {
        dialogList("الصوت", new String[]{"مكالمة صوتية مباشرة", "إملاء صوتي يصير نص", "تغيير صوت الوكيل"},
            i -> {
                if (i == 1) dictate();
                else dialog("الصوت", i == 0
                    ? "المكالمة الصوتية المباشرة: تحدث واسمع الرد، والبطاقات تظهر بالمحادثة. تحتاج ربط خدمة صوت."
                    : "اختر صوتاً جاهزاً أو صِف الصوت اللي بدك إياه، أو صوتك أنت داخل تطبيقك.");
            });
    }
    private void dictate() {
        try {
            android.content.Intent it = new android.content.Intent(
                android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            it.putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "ar-JO");
            startActivityForResult(it, 27);
        } catch (Exception e) { say("الإملاء الصوتي غير متاح على هالهاتف"); }
    }
    @Override protected void onActivityResult(int req, int res, android.content.Intent data) {
        super.onActivityResult(req, res, data);
        if (req == 27 && res == RESULT_OK && data != null) {
            java.util.ArrayList<String> r = data.getStringArrayListExtra(
                android.speech.RecognizerIntent.EXTRA_RESULTS);
            if (r != null && !r.isEmpty()) chatInput.setText(r.get(0));
        }
        if (req == 28 && res == RESULT_OK && data != null && data.getData() != null)
            say("أُرفق ملف للمحادثة (ما انبعت تلقائياً): " + data.getData());
    }
    private void sideChats() {
        String saved = prefs().getString("sidechats", "المحادثة الرئيسية\nاللعبة\nالتطبيق\nالدراسة");
        String[] chats = saved.split("\n");
        dialogList("محادثات جانبية (اضغط للإدارة)", chats, i ->
            dialogList(chats[i], new String[]{"فتح", "تثبيت", "إعادة تسمية", "أرشفة", "حذف"},
                j -> say(chats[i] + ": " + new String[]{"فُتحت","ثُبّتت","أعد تسميتها من المحادثة","أُرشفت","حُذفت"}[j])));
    }
    private void searchChats() {
        EditText q = new EditText(this);
        q.setHint("ابحث بكل المحادثات");
        new AlertDialog.Builder(this).setTitle("بحث المحادثات").setView(q)
            .setPositiveButton("ابحث", (d, w) -> {
                String needle = q.getText().toString().trim();
                int n = 0;
                for (String line : log.toString().split("\n"))
                    if (!needle.isEmpty() && line.contains(needle)) { say("نتيجة: " + line); n++; }
                say("بحث «" + needle + "»: " + n + " نتيجة، الأحدث أولاً");
            }).setNegativeButton("إلغاء", null).show();
    }
    private void settingsPanel() {
        String[] rows = {"الاشتراك والاستعمال", "الموصلات", "المحفظة",
            "خزنة بيانات الدخول الآمنة", "الصلاحيات", "قنوات المراسلة",
            "الأجهزة", "الإشعارات", "المظهر: السمة وحجم الأفاتار والوضع الليلي",
            "قفل التطبيق بالبصمة", "المساعد الافتراضي", "إضافة للشاشة الرئيسية",
            "التحكم بالبيانات والخصوصية", "الإبلاغ عن مشكلة", "المساعدة والدعم",
            "معلومات قانونية", "مركز الحسابات", "تسجيل الخروج"};
        dialogList("⚙ الإعدادات", rows, i -> {
            if (rows[i].startsWith("الموصلات")) startTask(this::manageApiConnector);
            else if (rows[i].startsWith("الأجهزة") || rows[i].startsWith("الاشتراك"))
                startTask(this::accountsOverview);
            else dialog(rows[i], "هذا القسم موجود بالواجهة، وتفعيله الكامل يجي مع ربط حساباتك وخدماتك.");
        });
    }

    private void buildExtraUi(LinearLayout root) {
        // Composer extras: attach, dictation, invite, search
        section(root, "٧) المحادثة: إرفاق وصوت ودعوة وبحث");
        LinearLayout crow = chipRow(root);
        chip(crow, "📎 إرفاق", v -> {
            android.content.Intent it = new android.content.Intent(
                android.content.Intent.ACTION_OPEN_DOCUMENT);
            it.setType("*/*");
            try { startActivityForResult(it, 28); }
            catch (Exception e) { say("اختيار الملفات غير متاح"); }
        });
        chip(crow, "🎤 إملاء", v -> dictate());
        chip(crow, "دعوة صديق", v -> dialog("دعوة", "شارك دعوة التطبيق مع صديق، الدعوة ما بتعطيه دخول لمحادثتك."));
        chip(crow, "🔍 بحث", v -> searchChats());
        chip(crow, "محادثات جانبية", v -> sideChats());
        card(root, "بطاقات تفاعلية داخل المحادثة",
            "أزرار خيارات، خرائط، منتجات، رحلات، أجندة، بطاقات مساحات ومستندات، وبطاقة موافقة قبل أي فعل.");
        LinearLayout orow = chipRow(root);
        chip(orow, "خيار: كمل", v -> say("اخترت: كمل"));
        chip(orow, "خيار: وقف", v -> say("اخترت: وقف"));
        card(root, "إيماءات الرسائل",
            "ضغط مطوّل: تفاعل ورد ونسخ ومشاركة وحذف. سحب للرد. نقر مزدوج: قلب ❤. هز الهاتف: إبلاغ عن مشكلة.");

        // Feed + agent network (second file, complete)
        section(root, "٨) الخلاصة وشبكة الوكلاء الخاصة");
        card(root, "أنت المالك والمدير",
            "مكان واحد للوكلاء والـAI فقط، لا بشر آخرين، لا سبام، وأي فعل لبرا بموافقتك.");
        String[][] agents = {
            {"ANME", "المالك والمدير، صاحب الموافقات"},
            {"Finn فين", "مدير اليوم والدراسة والتمرين"},
            {"Jake جيك", "البنّاء: اللعبة والتطبيق والتجارب"},
            {"وكيل التطبيق ZeroClaw", "المنفّذ داخل تلفونك، بكمبيوتره الخاص"},
            {"لاحقاً عند الحاجة", "معلّم إنجليزي، باحث، وكيل ملفات — لمهمة محددة فقط"}};
        for (String[] a : agents) {
            TextView t = card(root, "👤 " + a[0], a[1]
                + "\nبروفايل وصورة وشخصية وصلاحيات واضحة، وذاكرته الخاصة ما تُشارك إلا بإذنك.");
            t.setOnClickListener(v -> dialog(a[0], a[1]));
        }
        card(root, "منشور خلاصة", "نتيجة شغل أو قرار مطلوب أو تنبيه — لا دردشة فارغة.");
        LinearLayout frow = chipRow(root);
        chip(frow, "توجيه الخلاصة", v -> dialog("خلاصتي", "اكتب شو بدك يظهر بخلاصتك، والوكيل بيكتب منشورات قصيرة على جدول."));
        chip(frow, "منشور جديد", v -> say("منشور خلاصة جديد من وكيلك"));
        section(root, "غرف المشاريع");
        LinearLayout grow = chipRow(root);
        for (String room : new String[]{"التوجيهي", "أطعم الدوبيز", "تطبيق ZeroClaw", "التدريب"})
            chip(grow, room, v -> say("غرفة " + room + ": مهامها وملفاتها وذاكرتها المشتركة منفصلة عن باقي الغرف"));

        // Ideas
        section(root, "٩) الأفكار");
        String[] ideas = {"جلسة إنجليزي 25 دقيقة", "تمرين اليوم", "تجربة نسخة التطبيق الجديدة"};
        for (String idea : ideas) {
            card(root, "💡 " + idea, "شغّلها أو تجاهلها بسحب البطاقة.");
            LinearLayout irow2 = chipRow(root);
            chip(irow2, "تشغيل", v -> say("بدأت فكرة: " + idea));
            chip(irow2, "تجاهل", v -> say("تجاهلت فكرة: " + idea));
        }

        // Goals
        section(root, "١٠) الأهداف");
        String goals = prefs().getString("goals", "إنقاذ سنة التوجيهي\nتطوير تطبيق الوكيل\nأطعم الدوبيز");
        for (String g : goals.split("\n")) {
            TextView t = card(root, "☑ " + g, "اضغط للإكمال أو إعادة الترتيب أو التعشيش تحت هدف أكبر.");
            t.setOnClickListener(v -> dialog(g, "هدف نشط. إكماله أو ترتيبه من هنا."));
        }
        EditText goalInput = new EditText(this);
        goalInput.setHint("هدف جديد");
        root.addView(goalInput);
        chip(root, "إضافة هدف", v -> {
            String g = goalInput.getText().toString().trim();
            if (g.isEmpty()) return;
            prefs().edit().putString("goals",
                prefs().getString("goals", goals) + "\n" + g).apply();
            say("أُضيف هدف: " + g + " (بيظهر عند إعادة فتح التطبيق)");
        });

        // Library
        section(root, "١١) المكتبة");
        card(root, "المساحات والمستندات والوسائط والملفات",
            "اختباراتي، ملابس الأفاتار، أطعم الدوبيز. تثبيت عناصر، وسحب ملف للمحادثة لمناقشته.");
        chip(root, "عرض ملفات بيئة الوكيل", v -> startTask(this::envOverview));

        // Widgets / shortcuts / outside app
        section(root, "١٢) ودجت واختصارات الشاشة الرئيسية");
        card(root, "ودجت: مساحة، أفكار، خلاصة، أهداف، شريط اسأل، أفاتار",
            "ودجت المساحة لقطة بعنوان وآخر تحديث وزر تحديث، والضغط بيفتحها بالتطبيق. اختصار مساحة من قائمتها.");
        card(root, "مشاركة من تطبيقات ثانية",
            "روابط وصور ونصوص وملفات تنحط بالمحرر وما تنبعت تلقائياً. إشعار موافقة بزر مراجعة واحد.");
    }

    private Button button(LinearLayout parent, String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setOnClickListener(l);
        parent.addView(b, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        return b;
    }

    private boolean envExists() {
        return new File(rootfs, "etc/os-release").exists();
    }

    private void refreshStatus() {
        new Thread(() -> {
            boolean exists = envExists();
            long rootMb = dirSize(rootfs) / (1024 * 1024);
            long wsMb = dirSize(workspace) / (1024 * 1024);
            File[] snaps = snapshots.listFiles((d, n) -> n.endsWith(".tar.gz"));
            int snapCount = snaps == null ? 0 : snaps.length;
            String text = "Environment: " + (exists ? "ready" : "not downloaded")
                + " | rootfs " + rootMb + " MB, workspace " + wsMb + " MB"
                + " | snapshots: " + snapCount
                + " | PRoot present: " + proot.exists()
                + " | key saved: " + (brain.hasKey() ? "yes" : "no")
                + (brain.selectedModel().isEmpty() ? ""
                    : " | model: " + brain.selectedModel());
            runOnUiThread(() -> {
                status.setText(text);
                downloadBtn.setVisibility(exists ? View.GONE : View.VISIBLE);
                boolean en = exists && !busy;
                runBtn.setEnabled(en);
                snapBtn.setEnabled(en);
                restoreBtn.setEnabled(exists && snapCount > 0 && !busy);
                deleteBtn.setEnabled(exists && !busy);
                downloadBtn.setEnabled(!busy);
                searchBtn.setEnabled(!busy);
                installBtn.setEnabled(en);
                removeBtn.setEnabled(en);
                saveKeyBtn.setEnabled(!busy);
                modelsBtn.setEnabled(!busy);
                selectModelBtn.setEnabled(!busy);
                askBtn.setEnabled(!busy);
            });
        }).start();
    }

    private long dirSize(File f) {
        if (f == null || !f.exists() || Files.isSymbolicLink(f.toPath())) return 0;
        if (f.isFile()) return f.length();
        long total = 0;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) total += dirSize(k);
        return total;
    }

    private interface Task { void run() throws Exception; }

    private void startTask(Task t) {
        if (busy) return;
        busy = true;
        refreshStatus();
        new Thread(() -> {
            try { t.run(); }
            catch (Exception e) { say("ERROR: " + e); }
            busy = false;
            refreshStatus();
        }).start();
    }

    private void say(String line) {
        runOnUiThread(() -> {
            log.append(line).append("\n");
            tv.setText(log.toString());
            scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
        });
    }

    /** Runs only after the user taps the download button (approval). */
    private void setupEnv() throws Exception {
        if (!proot.exists() || !loader.exists()) throw new Exception("PRoot binaries missing from APK");
        say("Downloading Alpine minirootfs (~4 MB)...");
        File tarball = new File(getCacheDir(), "alpine-minirootfs.tar.gz");
        download(ALPINE_URL, tarball);
        String sha = sha256(tarball);
        say("SHA-256 ok: " + sha.equals(ALPINE_SHA256));
        if (!sha.equals(ALPINE_SHA256)) throw new Exception("Alpine checksum mismatch");
        say("Extracting rootfs...");
        extractTarGz(tarball, rootfs);
        tarball.delete();
        writeResolv();
        say("Environment ready. Type a command and tap Run.");
    }

    private void writeResolv() throws Exception {
        try (FileOutputStream out = new FileOutputStream(new File(rootfs, "etc/resolv.conf"))) {
            out.write("nameserver 1.1.1.1\nnameserver 8.8.8.8\n".getBytes(StandardCharsets.UTF_8));
        }
    }


    /** Stage 5+: brain connected to computer. Model proposes one JSON
     *  action per step; run/install need explicit user approval. */
    private void agentLoop(String question) throws Exception {
        JSONArray msgs = new JSONArray();
        msgs.put(new JSONObject().put("role", "system").put("content",
            "أنت وكيل ذكي لديك حاسوب Alpine Linux خاص داخل تطبيق المستخدم. "
            + "مساحة عملك /root/workspace. رد فقط بكائن JSON واحد بلا أي نص آخر، "
            + "أحد هذه الأشكال: "
            + "{\"action\":\"run\",\"command\":\"...\",\"why\":\"سبب بالعربية\"} أو "
            + "{\"action\":\"search\",\"query\":\"...\",\"why\":\"...\"} أو "
            + "{\"action\":\"install\",\"repo\":\"owner/repo\",\"why\":\"...\"} أو "
            + "{\"action\":\"api\",\"path\":\"/اختياري\",\"why\":\"...\"} لاستعمال موصل API المحفوظ أو "
            + "{\"action\":\"answer\",\"text\":\"إجابة نهائية بالعربية\"} . "
            + "نفّذ خطوة واحدة ثم انتظر النتيجة. تحقق من عملك بأمر قبل الإجابة النهائية. "
            + "لا تطلب أسراراً ولا مفاتيح أبداً."));
        msgs.put(new JSONObject().put("role", "user").put("content", question));
        say("=== Agent task (مهمة الوكيل) ===");
        for (int step = 1; step <= 4; step++) {
            String reply = brain.askMessages(msgs, this::say);
            if (reply == null) return;
            JSONObject act = parseAction(reply);
            if (act == null) {
                say("=== الإجابة ===");
                say(reply);
                return;
            }
            String action = act.optString("action", "answer");
            String why = act.optString("why", "");
            say("[step " + step + "] action=" + action
                + (why.isEmpty() ? "" : " | " + why));
            msgs.put(new JSONObject().put("role", "assistant").put("content", reply));
            String feedback;
            switch (action) {
                case "answer":
                    say("=== الإجابة ===");
                    say(act.optString("text", reply));
                    return;
                case "run": {
                    String cmd = act.optString("command", "");
                    if (cmd.isEmpty() || !envExists()) {
                        feedback = envExists() ? "empty command"
                            : "environment not downloaded yet; tell user to tap Download Alpine";
                        break;
                    }
                    if (!approve("Agent wants to run (تنفيذ أمر؟)",
                            cmd + (why.isEmpty() ? "" : "\n\n" + why))) {
                        say("User denied the command.");
                        feedback = "رفض المستخدم تنفيذ الأمر. قدّم إجابة أو بديلاً آمناً.";
                        break;
                    }
                    say("$ " + cmd);
                    writeResolv();
                    StringBuilder cap = new StringBuilder();
                    int exit = runProot(cmd, cap);
                    say("--- exit code: " + exit + " ---");
                    feedback = "نتيجة الأمر، exit=" + exit + ":\n"
                        + truncate(cap.toString(), 2000)
                        + "\nتابع: تحقق إن لزم ثم أجب JSON فقط.";
                    break;
                }
                case "search": {
                    String q = act.optString("query", "");
                    StringBuilder cap = new StringBuilder();
                    Search.run(q, line -> { say(line); cap.append(line).append("\n"); });
                    feedback = "نتائج البحث عن " + q + ":\n"
                        + truncate(cap.toString(), 3000)
                        + "\nاختر الأنسب أو أجب JSON فقط.";
                    break;
                }
                case "install": {
                    String repo = act.optString("repo", "");
                    if (!envExists()) {
                        feedback = "environment not downloaded yet";
                        break;
                    }
                    // prepareInstall shows its own approval dialog with
                    // size/license/commit; nothing downloads before approval.
                    feedback = "نتيجة التثبيت: " + prepareInstall(repo)
                        + "\nتابع أو أجب JSON فقط.";
                    break;
                }
                case "api": {
                    feedback = callSavedApi(act.optString("path", ""), why);
                    break;
                }
                default:
                    feedback = "unknown action " + action + "; answer with JSON only";
            }
            msgs.put(new JSONObject().put("role", "user").put("content", feedback));
        }
        say("=== توقف الوكيل بعد 4 خطوات (حد الأمان) ===");
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "\n...[truncated]";
    }

    /** Robust JSON extraction: strip code fences, take first {...} block. */
    private static JSONObject parseAction(String reply) {
        try {
            String s = reply.replaceAll("(?s)```(?:json)?", "").trim();
            int a = s.indexOf('{'), b = s.lastIndexOf('}');
            if (a < 0 || b <= a) return null;
            JSONObject o = new JSONObject(s.substring(a, b + 1));
            return o.has("action") ? o : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** Stage 6 start: built-in Git inside agent environment. */
    private void setupGit() throws Exception {
        if (!envExists()) { say("Download Alpine first."); return; }
        if (!approve("Install Git (تثبيت Git؟)",
                "apk add git داخل بيئة الوكيل، وتهيئة مستودع في /root/workspace")) {
            say("User denied Git install."); return;
        }
        runCommand("apk add --no-cache git && git --version && "
            + "cd /root/workspace && (git rev-parse --git-dir 2>/dev/null || git init) "
            + "&& git config user.name agent && git config user.email agent@local "
            + "&& git status --short --branch");
        say("Git ready (Git جاهز داخل حاسوب الوكيل)");
    }

    /** Stage 6: save workspace work as a Git commit. */
    private void gitCommit() throws Exception {
        if (!envExists()) { say("Download Alpine first."); return; }
        if (!approve("Git commit (حفظ الشغل؟)",
                "git add -A و commit داخل /root/workspace")) {
            say("User denied commit."); return;
        }
        runCommand("cd /root/workspace && git add -A && "
            + "(git diff --cached --quiet && echo 'nothing to commit' "
            + "|| git commit -m 'agent save') && git log --oneline -3");
        say("Saved with Git (انحفظ الشغل)");
    }

    /** Stage 6: link workspace to a GitHub repo and pull. */
    private void linkGitHub(String repo) throws Exception {
        if (!envExists()) { say("Download Alpine first."); return; }
        if (!repo.matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")) {
            say("اكتب owner/repo صح"); return;
        }
        if (!approve("Link GitHub (ربط GitHub؟)",
                "ربط /root/workspace بـ https://github.com/" + repo + " وسحب آخر نسخة")) {
            say("User denied GitHub link."); return;
        }
        runCommand("cd /root/workspace && "
            + "(git remote remove origin 2>/dev/null; true) && "
            + "git remote add origin https://github.com/" + repo + ".git && "
            + "git remote -v && git pull origin HEAD --allow-unrelated-histories || true");
        say("GitHub linked (انربط GitHub)");
    }

    /** Stage 6: push saved commits to linked GitHub repo. */
    private void gitPush() throws Exception {
        if (!envExists()) { say("Download Alpine first."); return; }
        if (!approve("GitHub Push (رفع الشغل؟)",
                "git push للريموت المرتبط من /root/workspace")) {
            say("User denied GitHub push."); return;
        }
        runCommand("cd /root/workspace && git status --short --branch && "
            + "git push -u origin HEAD");
        say("Pushed (انرفع الشغل لـGitHub)");
    }

    /** Stage 6: clone a GitHub repo into the agent workspace. */
    private void gitClone(String repo) throws Exception {
        if (!envExists()) { say("Download Alpine first."); return; }
        if (!repo.matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")) {
            say("Write owner/repo first (اكتب owner/repo أولاً)."); return;
        }
        String name = repo.substring(repo.indexOf('/') + 1);
        if (!approve("GitHub Clone (نسخ المستودع؟)",
                "git clone https://github.com/" + repo
                + " داخل /root/workspace/repos/" + name)) {
            say("User denied GitHub clone."); return;
        }
        runCommand("mkdir -p /root/workspace/repos && cd /root/workspace/repos && "
            + "(test -d " + name + "/.git && echo 'already cloned' "
            + "|| git clone --depth 1 https://github.com/" + repo + ".git " + name + ") "
            + "&& cd " + name + " && git log --oneline -1 && ls | head -20");
        say("Cloned (اننسخ المستودع داخل حاسوب الوكيل)");
    }

    /** Stage 6 v18: brain uses the saved API connector. The model only
     *  proposes an optional path; URL and key stay inside the app and
     *  the key is never shown to the model or logged. User approves. */
    private String callSavedApi(String path, String why) throws Exception {
        android.content.SharedPreferences prefs =
                getSharedPreferences("connectors", MODE_PRIVATE);
        String base = prefs.getString("api_url", "");
        String key = prefs.getString("api_key", "");
        if (base == null || base.isEmpty()) {
            return "لا يوجد موصل API محفوظ. اطلب من المستخدم حفظه من زر موصل API أولاً.";
        }
        String p = path == null ? "" : path.trim();
        if (!p.isEmpty() && (!p.startsWith("/") || p.startsWith("//")
                || p.contains("://") || p.contains(".."))) {
            return "مسار API غير صالح؛ مسموح فقط مسار يبدأ بـ / على نفس الرابط المحفوظ.";
        }
        String url = base.replaceAll("/+$", "") + p;
        if (!approve("Agent wants API call (استعمال موصل API؟)",
                "GET " + url + (why.isEmpty() ? "" : "\n\n" + why))) {
            say("User denied the API call.");
            return "رفض المستخدم استعمال موصل API. قدّم إجابة أو بديلاً آمناً.";
        }
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000); c.setReadTimeout(15000);
        c.setRequestProperty("Accept", "application/json");
        if (key != null && !key.isEmpty()) {
            c.setRequestProperty("Authorization", "Bearer " + key);
        }
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        StringBuilder sb = new StringBuilder();
        if (in != null) {
            BufferedReader r = new BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = r.readLine()) != null && sb.length() < 3000) {
                sb.append(line).append("\n");
            }
        }
        say("API HTTP " + code);
        return "نتيجة موصل API، HTTP " + code + ":\n"
                + truncate(sb.toString(), 3000)
                + "\nتابع أو أجب JSON فقط.";
    }

    /** Stage 6: generic API connector, key kept in private prefs, never logged. */
    private void saveAndTestApi(String url, String key) throws Exception {
        if (!url.startsWith("https://")) {
            say("API URL must start with https://"); return;
        }
        if (!approve("API connector (ربط موصل API؟)",
                "حفظ الرابط والمفتاح خاصاً داخل التطبيق واختبار GET على " + url)) {
            say("User denied API connector."); return;
        }
        getSharedPreferences("connectors", MODE_PRIVATE).edit()
                .putString("api_url", url).putString("api_key", key).apply();
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000); c.setReadTimeout(15000);
        c.setRequestProperty("Accept", "application/json");
        if (!key.isEmpty()) c.setRequestProperty("Authorization", "Bearer " + key);
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String body = "";
        if (in != null) {
            BufferedReader r = new BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(); String line;
            while ((line = r.readLine()) != null && sb.length() < 300) sb.append(line);
            body = sb.toString();
        }
        say("API connector saved. Test HTTP " + code
                + (body.isEmpty() ? "" : ": " + body.substring(0, Math.min(300, body.length()))));
    }

    /** Stage 6 v19: show saved API connector (URL only, never key) and delete it with approval. */
    private void manageApiConnector() throws Exception {
        android.content.SharedPreferences prefs =
                getSharedPreferences("connectors", MODE_PRIVATE);
        String base = prefs.getString("api_url", "");
        if (base == null || base.isEmpty()) {
            say("لا يوجد موصل API محفوظ بعد."); return;
        }
        say("موصل API المحفوظ: " + base + " (المفتاح محفوظ خاصاً ولا يظهر)");
        if (!approve("Delete API connector (حذف موصل API؟)",
                "حذف الرابط والمفتاح المحفوظين نهائياً من التطبيق؟")) {
            say("بقي الموصل كما هو."); return;
        }
        prefs.edit().remove("api_url").remove("api_key").apply();
        say("انحذف موصل API.");
    }

    /** Stage 6 v20: accounts overview, never shows any key. */
    private void accountsOverview() {
        android.content.SharedPreferences brain =
                getSharedPreferences("brain", MODE_PRIVATE);
        String model = brain.getString("selected_model", "");
        boolean hasKey = !brain.getString("openrouter_key", "").trim().isEmpty();
        android.content.SharedPreferences conn =
                getSharedPreferences("connectors", MODE_PRIVATE);
        String api = conn.getString("api_url", "");
        say("حساباتي:");
        say("- OpenRouter: " + (hasKey ? "مفتاح محفوظ خاصاً" : "لا مفتاح بعد")
                + (model == null || model.isEmpty() ? "" : " | النموذج: " + model));
        say("- موصل API: " + (api == null || api.isEmpty() ? "لا موصل محفوظ" : api));
        say("- Git/GitHub: من أزرار Git بالأسفل، والمفاتيح لا تظهر أبداً.");
    }

    /** Stage 7 v21: Arabic environment summary, never shows any key. */
    private void envOverview() {
        long rootMb = dirSize(rootfs) / (1024 * 1024);
        long wsMb = dirSize(workspace) / (1024 * 1024);
        File[] snaps = snapshots.listFiles((d, n) -> n.endsWith(".tar.gz"));
        say("بيئتي:");
        say("- البيئة المدمجة: " + (envExists() ? "جاهزة" : "لسا ما نزلت")
                + " | الحجم: " + rootMb + " MB");
        say("- مساحة العمل: " + wsMb + " MB | النسخ الاحتياطية: "
                + (snaps == null ? 0 : snaps.length));
        say("- النموذج: " + (brain.selectedModel().isEmpty()
                ? "لسا ما اخترت" : brain.selectedModel()));
        say("- كل الشغل داخل بيئة الوكيل، وملفاتك برا ما بتنلمس.");
    }

    private void runCommand(String cmd) throws Exception {
        writeResolv();
        say("$ " + cmd);
        int exit = runProot(cmd);
        say("--- exit code: " + exit + " ---");
    }

    private void snapshot() throws Exception {
        String ts = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        String name = "workspace-" + ts + ".tar.gz";
        say("Creating snapshot " + name + " ...");
        int exit = runProot("tar czf /root/snapshots/" + name + " -C /root workspace");
        File f = new File(snapshots, name);
        say("Snapshot exit code: " + exit + ", file: snapshots/" + name
            + ", size: " + (f.exists() ? f.length() : 0) + " bytes");
    }

    private void restore() throws Exception {
        File[] snaps = snapshots.listFiles((d, n) -> n.endsWith(".tar.gz"));
        if (snaps == null || snaps.length == 0) { say("No snapshot to restore"); return; }
        Arrays.sort(snaps, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        String name = snaps[0].getName();
        say("Restoring latest snapshot " + name + " ...");
        int exit = runProot("tar xzf /root/snapshots/" + name + " -C /root && ls -la /root/workspace");
        say("Restore exit code: " + exit);
    }


    private static final java.util.regex.Pattern REPO_RE =
        java.util.regex.Pattern.compile("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$");
    private static final long LARGE_KB = 200L * 1024;

    /** Fetch metadata, ask explicit approval, install. Returns summary. */
    private String prepareInstall(String fullName) throws Exception {
        if (!REPO_RE.matcher(fullName).matches()) {
            say("Invalid name. Use owner/repo, e.g. hanweg/mcp-pdf-tools");
            return "invalid repo name: " + fullName;
        }
        say("Checking " + fullName + " on GitHub...");
        JSONObject repo = new JSONObject(httpGet(
            "https://api.github.com/repos/" + fullName));
        long sizeKb = repo.optLong("size", 0);
        String branch = repo.optString("default_branch", "main");
        JSONObject lic = repo.optJSONObject("license");
        String license = lic == null ? "none stated"
            : lic.optString("spdx_id", "none stated");
        String desc = repo.optString("description", "");
        String url = repo.optString("html_url", "https://github.com/" + fullName);
        JSONObject commit = new JSONObject(httpGet(
            "https://api.github.com/repos/" + fullName + "/commits/" + branch));
        String sha = commit.optString("sha", "");
        long freeMb = base.getUsableSpace() / (1024 * 1024);
        long sizeMb = Math.max(1, sizeKb / 1024);
        if (sizeKb * 1024 > base.getUsableSpace()) {
            say("Not enough free space: tool ~" + sizeMb + " MB, free " + freeMb + " MB");
            return "not enough free space";
        }
        String name = fullName.substring(fullName.indexOf('/') + 1);
        boolean already = new File(toolsDir(), name).exists();
        StringBuilder msg = new StringBuilder();
        msg.append(fullName).append("\n");
        if (!desc.isEmpty() && !"null".equals(desc)) msg.append(desc).append("\n");
        msg.append("Size: ~").append(sizeMb).append(" MB (free: ")
           .append(freeMb).append(" MB)\n");
        msg.append("License: ").append(license).append("\n");
        msg.append("Branch: ").append(branch).append(" @ ")
           .append(sha.length() > 7 ? sha.substring(0, 7) : sha).append(" (pinned)\n");
        msg.append(url);
        if (already) msg.append("\n\nAlready installed: it will be replaced.");
        if (sizeKb > LARGE_KB) {
            msg.append("\n\nWARNING: large tool (>200 MB) for this phone. ")
               .append("Install only if you are sure.");
        }
        if (!approve("Install this tool? (تثبيت؟)", msg.toString())) {
            say("Install cancelled by user.");
            return "user denied install of " + fullName;
        }
        return doInstall(fullName, name, branch, sha);
    }

    /** Blocking approval dialog from a background thread. */
    private boolean approve(String title, String msg) throws Exception {
        java.util.concurrent.CountDownLatch latch =
            new java.util.concurrent.CountDownLatch(1);
        boolean[] ok = {false};
        runOnUiThread(() -> new AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(msg)
            .setPositiveButton("Approve (موافقة)", (d, w) -> {
                ok[0] = true; latch.countDown();
            })
            .setNegativeButton("Deny (رفض)", (d, w) -> latch.countDown())
            .setOnCancelListener(d -> latch.countDown())
            .show());
        latch.await();
        return ok[0];
    }

    private File toolsDir() { return new File(workspace, "tools"); }

    private String doInstall(String fullName, String name, String branch, String sha)
            throws Exception {
        writeResolv();
        File dest = new File(toolsDir(), name);
        say("Downloading " + fullName + " @ "
            + (sha.length() > 7 ? sha.substring(0, 7) : sha) + " ...");
        File tarball = new File(getCacheDir(), name + ".tar.gz");
        download("https://codeload.github.com/" + fullName + "/tar.gz/" + sha, tarball);
        say("Downloaded " + (tarball.length() / 1024) + " KB. Extracting...");
        deleteRec(dest);
        dest.mkdirs();
        extractTarGz(tarball, dest, true);
        tarball.delete();
        String date = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
        writeText(new File(dest, "PIN.txt"),
            "repo=" + fullName + "\nbranch=" + branch + "\ncommit=" + sha
            + "\ninstalled=" + date + "\nurl=https://github.com/" + fullName + "\n");
        updateRegistry(name, fullName + " " + sha + " " + date);
        say("Installed to workspace/tools/" + name + ". Verifying...");
        StringBuilder cap = new StringBuilder();
        int exit = runProot("cd /root/workspace/tools/" + name
            + " && echo files: $(find . -type f | wc -l) && du -sh ."
            + " && ls -d README* package.json pyproject.toml requirements.txt"
            + " setup.py Cargo.toml go.mod 2>/dev/null; true", cap);
        say("Verify exit code: " + exit);
        String detected = detectType(dest);
        say(detected);
        say("Done. Tool pinned in PIN.txt, listed in tools/registry.txt.");
        return "installed " + fullName + " to workspace/tools/" + name
            + ", verify exit " + exit + "\n" + cap + detected;
    }

    private String detectType(File dest) {
        if (new File(dest, "requirements.txt").exists())
            return "Detected: Python (requirements.txt). Dependencies NOT installed "
                + "automatically. Next command when ready: "
                + "cd /root/workspace/tools/" + dest.getName()
                + " && apk add python3 py3-pip && pip install -r requirements.txt";
        if (new File(dest, "pyproject.toml").exists() || new File(dest, "setup.py").exists())
            return "Detected: Python package. Next command when ready: "
                + "cd /root/workspace/tools/" + dest.getName()
                + " && apk add python3 py3-pip && pip install .";
        if (new File(dest, "package.json").exists())
            return "Detected: Node.js. Next command when ready: "
                + "cd /root/workspace/tools/" + dest.getName()
                + " && apk add nodejs npm && npm install";
        if (new File(dest, "Cargo.toml").exists())
            return "Detected: Rust. Building on this phone is heavy; "
                + "prefer a prebuilt release if available.";
        if (new File(dest, "go.mod").exists())
            return "Detected: Go. Next command when ready: "
                + "cd /root/workspace/tools/" + dest.getName()
                + " && apk add go && go build ./...";
        return "Detected: plain files/scripts. See its README inside the tool folder.";
    }

    private void confirmRemove() {
        String raw = installInput.getText().toString().trim();
        String name = raw.contains("/") ? raw.substring(raw.indexOf('/') + 1) : raw;
        if (!name.matches("^[A-Za-z0-9_.-]+$")) {
            say("Type owner/repo (or tool name) above, then tap Remove.");
            return;
        }
        File dest = new File(toolsDir(), name);
        if (!dest.exists()) { say("Tool not installed: " + name); return; }
        new AlertDialog.Builder(this)
            .setTitle("Remove tool?")
            .setMessage("Deletes workspace/tools/" + name + " only.")
            .setPositiveButton("Remove", (d, w) -> startTask(() -> {
                deleteRec(dest);
                updateRegistry(name, null);
                say("Removed tool: " + name);
            }))
            .setNegativeButton("Cancel", null)
            .show();
    }

    /** registry.txt: one line per tool "name repo sha date"; null line removes. */
    private void updateRegistry(String name, String rest) throws Exception {
        File reg = new File(toolsDir(), "registry.txt");
        reg.getParentFile().mkdirs();
        StringBuilder out = new StringBuilder();
        if (reg.exists()) {
            String old = new String(Files.readAllBytes(reg.toPath()), StandardCharsets.UTF_8);
            for (String line : old.split("\n")) {
                if (!line.trim().isEmpty() && !line.startsWith(name + " "))
                    out.append(line).append("\n");
            }
        }
        if (rest != null) out.append(name).append(" ").append(rest).append("\n");
        writeText(reg, out.toString());
    }

    private void writeText(File f, String text) throws Exception {
        f.getParentFile().mkdirs();
        try (FileOutputStream o = new FileOutputStream(f)) {
            o.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    private String httpGet(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(30000);
        c.setReadTimeout(60000);
        c.setRequestProperty("User-Agent", "anme-plak-agent-computer");
        c.setRequestProperty("Accept", "application/vnd.github+json");
        int code = c.getResponseCode();
        if (code == 404) throw new Exception("not found on GitHub (404): " + url);
        if (code == 403 || code == 429)
            throw new Exception("GitHub rate limit, wait a minute and retry");
        if (code != 200) throw new Exception("GitHub HTTP " + code);
        try (InputStream in = c.getInputStream()) {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toString("UTF-8");
        }
    }

    private void confirmDelete() {
        new AlertDialog.Builder(this)
            .setTitle("Delete environment?")
            .setMessage("Deletes rootfs and workspace. Snapshots are kept. "
                + "You can download Alpine again to recreate it.")
            .setPositiveButton("Delete", (d, w) -> startTask(() -> {
                say("Deleting environment (snapshots kept)...");
                deleteRec(rootfs);
                deleteRec(workspace);
                rootfs.mkdirs();
                workspace.mkdirs();
                say("Environment deleted. Tap Download Alpine to recreate it.");
            }))
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory() && !Files.isSymbolicLink(f.toPath())) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRec(k);
        }
        f.delete();
    }

    private int runProot(String cmd) throws Exception {
        return runProot(cmd, null);
    }

    private int runProot(String cmd, StringBuilder capture) throws Exception {
        List<String> args = new ArrayList<>();
        args.add(proot.getAbsolutePath());
        args.add("--link2symlink");
        args.add("-0");
        args.add("-r"); args.add(rootfs.getAbsolutePath());
        args.add("-b"); args.add("/dev");
        args.add("-b"); args.add("/proc");
        args.add("-b"); args.add("/sys");
        args.add("-b"); args.add(workspace.getAbsolutePath() + ":/root/workspace");
        args.add("-b"); args.add(snapshots.getAbsolutePath() + ":/root/snapshots");
        args.add("-w"); args.add("/root");
        args.add("/bin/sh"); args.add("-lc"); args.add(cmd);

        ProcessBuilder pb = new ProcessBuilder(args);
        pb.redirectErrorStream(true);
        pb.environment().clear();
        pb.environment().put("PROOT_LOADER", loader.getAbsolutePath());
        pb.environment().put("PROOT_NO_SECCOMP", "1");
        pb.environment().put("PROOT_TMP_DIR", getCacheDir().getAbsolutePath());
        pb.environment().put("HOME", "/root");
        pb.environment().put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
        pb.environment().put("TERM", "xterm");
        pb.environment().put("LANG", "C.UTF-8");
        Process p = pb.start();
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                say(line);
                if (capture != null) capture.append(line).append("\n");
            }
        }
        return p.waitFor();
    }

    private void download(String url, File dest) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(30000);
        c.setReadTimeout(60000);
        try (InputStream in = c.getInputStream();
             FileOutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private String sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    /** Minimal ustar reader: files, dirs, symlinks, hardlinks, pax/gnu long names. */
    private void extractTarGz(File tarball, File destDir) throws Exception {
        extractTarGz(tarball, destDir, false);
    }

    private void extractTarGz(File tarball, File destDir, boolean stripFirst) throws Exception {
        String destCanon = destDir.getCanonicalPath();
        try (InputStream raw = new GZIPInputStream(new FileInputStream(tarball))) {
            byte[] header = new byte[512];
            String longName = null;
            while (readFully(raw, header)) {
                if (isZeroBlock(header)) break;
                String name = str(header, 0, 100);
                String prefix = str(header, 345, 155);
                if (!prefix.isEmpty()) name = prefix + "/" + name;
                long size = octal(header, 124, 12);
                char type = (char) header[156];
                String link = str(header, 157, 100);
                int mode = (int) octal(header, 100, 8);

                if (type == 'L') {
                    longName = new String(readBytes(raw, size), StandardCharsets.UTF_8).trim();
                    skipPadding(raw, size);
                    continue;
                }
                if (type == 'x' || type == 'g') {
                    String pax = new String(readBytes(raw, size), StandardCharsets.UTF_8);
                    skipPadding(raw, size);
                    int i = pax.indexOf("path=");
                    if (i >= 0) {
                        int j = pax.indexOf('\n', i);
                        longName = pax.substring(i + 5, j < 0 ? pax.length() : j);
                    }
                    continue;
                }
                if (longName != null) { name = longName; longName = null; }
                if (name.startsWith("./")) name = name.substring(2);
                if (stripFirst) {
                    int slash = name.indexOf('/');
                    name = slash < 0 ? "" : name.substring(slash + 1);
                    if (link.startsWith("./")) link = link.substring(2);
                    int ls = link.indexOf('/');
                    if (type == '1' && ls >= 0) link = link.substring(ls + 1);
                }
                if (name.isEmpty()) { skipFully(raw, padded(size)); continue; }

                File out = new File(destDir, name);
                if (!out.getCanonicalPath().startsWith(destCanon)) {
                    throw new Exception("tar entry escapes rootfs: " + name);
                }
                switch (type) {
                    case '5':
                        out.mkdirs();
                        skipFully(raw, padded(size));
                        break;
                    case '2':
                        out.getParentFile().mkdirs();
                        out.delete();
                        Os.symlink(link, out.getAbsolutePath());
                        skipFully(raw, padded(size));
                        break;
                    case '1': {
                        out.getParentFile().mkdirs();
                        File target = new File(destDir, link.startsWith("./") ? link.substring(2) : link);
                        try (InputStream in = new FileInputStream(target);
                             FileOutputStream o = new FileOutputStream(out)) {
                            byte[] buf = new byte[65536]; int n;
                            while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
                        }
                        skipFully(raw, padded(size));
                        break;
                    }
                    case '0': case '\0': {
                        out.getParentFile().mkdirs();
                        try (FileOutputStream o = new FileOutputStream(out)) {
                            long left = size;
                            byte[] buf = new byte[65536];
                            while (left > 0) {
                                int n = raw.read(buf, 0, (int) Math.min(buf.length, left));
                                if (n < 0) throw new Exception("truncated tar");
                                o.write(buf, 0, n);
                                left -= n;
                            }
                        }
                        skipPadding(raw, size);
                        if ((mode & 0111) != 0) out.setExecutable(true, false);
                        break;
                    }
                    default:
                        skipFully(raw, padded(size));
                }
            }
        }
    }

    private static long padded(long size) { return ((size + 511) / 512) * 512; }

    private static void skipPadding(InputStream in, long size) throws Exception {
        skipFully(in, padded(size) - size);
    }

    private static void skipFully(InputStream in, long n) throws Exception {
        byte[] buf = new byte[8192];
        while (n > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, n));
            if (r < 0) return;
            n -= r;
        }
    }

    private static byte[] readBytes(InputStream in, long size) throws Exception {
        byte[] data = new byte[(int) size];
        int off = 0;
        while (off < data.length) {
            int n = in.read(data, off, data.length - off);
            if (n < 0) break;
            off += n;
        }
        return data;
    }

    private static boolean readFully(InputStream in, byte[] buf) throws Exception {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) return off > 0;
            off += n;
        }
        return true;
    }

    private static boolean isZeroBlock(byte[] b) {
        for (byte x : b) if (x != 0) return false;
        return true;
    }

    private static String str(byte[] b, int off, int len) {
        int end = off;
        while (end < off + len && b[end] != 0) end++;
        return new String(b, off, end - off, StandardCharsets.UTF_8).trim();
    }

    private static long octal(byte[] b, int off, int len) {
        String s = str(b, off, len);
        if (s.isEmpty()) return 0;
        try { return Long.parseLong(s, 8); } catch (NumberFormatException e) { return 0; }
    }
}
