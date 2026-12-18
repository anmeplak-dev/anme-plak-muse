package dev.anmeplak.agent;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Stage 5: the brain begins. Free models via OpenRouter + chat.
 * The API key lives only in app-private SharedPreferences and is sent
 * only as the Authorization header to openrouter.ai. It is never logged,
 * never put in the agent-computer environment, never given to tools.
 */
public class Brain {
    public interface Say { void say(String line); }

    private static final String PREFS = "brain";
    private static final String KEY_API = "openrouter_key";
    private static final String KEY_MODEL = "selected_model";
    private static final String MODELS_URL = "https://openrouter.ai/api/v1/models";
    private static final String CHAT_URL = "https://openrouter.ai/api/v1/chat/completions";

    private final SharedPreferences prefs;
    private final List<String> freeModels = new ArrayList<>();

    public Brain(Context ctx) {
        prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public boolean hasKey() {
        String k = prefs.getString(KEY_API, "");
        return k != null && !k.trim().isEmpty();
    }

    public void saveKey(String key) {
        prefs.edit().putString(KEY_API, key.trim()).apply();
    }

    public String selectedModel() {
        return prefs.getString(KEY_MODEL, "");
    }

    public void selectModel(String id) {
        prefs.edit().putString(KEY_MODEL, id).apply();
    }

    public List<String> freeModels() { return freeModels; }

    /** Fetch free text-chat models, rank, print numbered list, remember ids. */
    public void listModels(Say say) throws Exception {
        say.say("Fetching free models from OpenRouter...");
        JSONObject root = new JSONObject(http("GET", MODELS_URL, null, null));
        JSONArray data = root.optJSONArray("data");
        List<JSONObject> cand = new ArrayList<>();
        if (data != null) {
            for (int i = 0; i < data.length(); i++) {
                JSONObject m = data.optJSONObject(i);
                if (m == null) continue;
                String id = m.optString("id", "");
                JSONObject pricing = m.optJSONObject("pricing");
                boolean freePrice = pricing != null
                    && isZero(pricing.optString("prompt", ""))
                    && isZero(pricing.optString("completion", ""));
                if (!id.endsWith(":free") && !freePrice) continue;
                if (!isTextChat(m)) continue;
                cand.add(m);
            }
        }
        cand.sort((a, b) -> Double.compare(score(b), score(a)));
        freeModels.clear();
        List<String> lines = new ArrayList<>();
        for (JSONObject m : cand) {
            if (freeModels.size() >= 15) break;
            String id = m.optString("id", "");
            long ctx = m.optLong("context_length", 0);
            freeModels.add(id);
            lines.add(freeModels.size() + ". " + id
                + (ctx > 0 ? "  (context " + (ctx / 1000) + "k)" : ""));
        }
        if (freeModels.isEmpty()) {
            say.say("No free text models returned. Try again later.");
            return;
        }
        // If previous selection is unsuitable/filtered out, auto-select first.
        String sel = selectedModel();
        if (sel.isEmpty() || !freeModels.contains(sel)) {
            selectModel(freeModels.get(0));
            sel = freeModels.get(0);
            say.say("Auto-selected first suitable model: " + sel);
        }
        say.say("=== Free text models (النماذج المجانية) ===");
        for (String l : lines) say.say(l);
        say.say("Selected now: " + sel);
    }

    /** Text-chat only: output must be text alone; exclude non-chat ids. */
    private static boolean isTextChat(JSONObject m) {
        String id = m.optString("id", "").toLowerCase();
        for (String bad : new String[]{"lyria", "toolcall", "audio", "image",
                "embed", "rerank", "whisper", "tts", "music", "video-gen"})
            if (id.contains(bad)) return false;
        JSONObject arch = m.optJSONObject("architecture");
        if (arch != null) {
            JSONArray out = arch.optJSONArray("output_modalities");
            if (out != null && out.length() > 0) {
                // require text output and nothing else (no audio/image out)
                return out.length() == 1 && "text".equals(out.optString(0));
            }
            String modality = arch.optString("modality", "");
            if (!modality.isEmpty()) return modality.endsWith("->text");
        }
        return true; // no architecture info: id heuristics above already applied
    }

    /** Rank: known chat families first, then larger context. */
    private static double score(JSONObject m) {
        String id = m.optString("id", "").toLowerCase();
        double s = Math.log10(Math.max(1000, m.optLong("context_length", 0)));
        for (String fam : new String[]{"glm", "gemma", "nemotron", "llama",
                "qwen", "deepseek", "mistral", "flint", "lfm", "gpt-oss"})
            if (id.contains(fam)) { s += 3; break; }
        if (id.startsWith("openrouter/free")) s += 1;
        return s;
    }

    private static boolean isZero(String s) {
        try { return Double.parseDouble(s) == 0.0; }
        catch (Exception e) { return false; }
    }

    public void ask(String question, Say say) throws Exception {
        JSONArray msgs = new JSONArray();
        msgs.put(new JSONObject().put("role", "system").put("content",
            "أنت وكيل مساعد ذكي يعمل داخل تطبيق على هاتف المستخدم. "
            + "أجب بالعربية ببساطة واختصار ما لم يطلب المستخدم غير ذلك."));
        msgs.put(new JSONObject().put("role", "user").put("content", question));
        String reply = askMessages(msgs, say);
        if (reply != null) say.say(reply);
    }

    /** Chat with fallback across free models (max 6). Returns reply text or null. */
    public String askMessages(JSONArray msgs, Say say) throws Exception {
        if (!hasKey()) {
            say.say("No API key saved. Paste your OpenRouter key above and tap Save key.");
            return null;
        }
        if (freeModels.isEmpty()) listModels(say);
        if (freeModels.isEmpty()) return null;
        String key = prefs.getString(KEY_API, "").trim();

        List<String> order = new ArrayList<>();
        String sel = selectedModel();
        if (!sel.isEmpty() && freeModels.contains(sel)) order.add(sel);
        for (String id : freeModels) if (!order.contains(id)) order.add(id);

        Exception last = null;
        int attempts = Math.min(6, order.size());
        for (int i = 0; i < attempts; i++) {
            String model = order.get(i);
            try {
                say.say("Asking " + model + " ...");
                String reply = chat(key, model, msgs);
                say.say("--- reply from " + model + " ---");
                if (!model.equals(sel)) {
                    selectModel(model);
                    say.say("(switched to this model; it answered)");
                }
                return reply;
            } catch (Exception e) {
                last = e;
                say.say("Model failed (" + e.getMessage() + ")"
                    + (i + 1 < attempts ? ", trying next free model..." : ""));
            }
        }
        if (last != null) throw last;
        return null;
    }

    private String chat(String key, String model, JSONArray msgs) throws Exception {
        JSONObject body = new JSONObject();
        body.put("model", model);
        body.put("messages", msgs);
        String resp = http("POST", CHAT_URL, key, body.toString());
        JSONObject root = new JSONObject(resp);
        JSONArray choices = root.optJSONArray("choices");
        if (choices == null || choices.length() == 0) {
            JSONObject err = root.optJSONObject("error");
            throw new Exception(err != null
                ? err.optString("message", "no reply") : "no reply from model");
        }
        JSONObject msg = choices.optJSONObject(0).optJSONObject("message");
        String content = msg == null ? "" : msg.optString("content", "");
        if (content.trim().isEmpty()) throw new Exception("empty reply");
        return content.trim();
    }

    private String http(String method, String url, String key, String jsonBody)
            throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(30000);
        c.setReadTimeout(60000);
        c.setRequestMethod(method);
        c.setRequestProperty("User-Agent", "anme-plak-agent-computer");
        c.setRequestProperty("Accept", "application/json");
        if (key != null && !key.isEmpty())
            c.setRequestProperty("Authorization", "Bearer " + key);
        if (jsonBody != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream out = c.getOutputStream()) {
                out.write(jsonBody.getBytes(StandardCharsets.UTF_8));
            }
        }
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String text = "";
        if (in != null) {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            text = bos.toString("UTF-8");
        }
        if (code == 401) throw new Exception("HTTP 401: key rejected, check the saved key");
        if (code == 429) throw new Exception("HTTP 429: rate limit");
        if (code != 200) {
            String detail = "";
            try {
                JSONObject err = new JSONObject(text).optJSONObject("error");
                if (err != null) detail = err.optString("message", "");
            } catch (Exception ignored) { }
            throw new Exception("HTTP " + code + (detail.isEmpty() ? "" : ": " + detail));
        }
        return text;
    }
}
