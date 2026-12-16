package dev.anmeplak.agent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Stage 3: discovery search. Finds candidate tools/skills/connectors on
 * GitHub (and the official MCP registry) and ranks by suitability for
 * this user/device -- relevance, recency, small size, license -- with
 * popularity (stars) only a minor factor, never the deciding one.
 */
public class Search {
    public interface Log { void say(String line); }

    private static class Candidate {
        String name, desc, lang, license, url, pushed, reason;
        long stars, sizeKb;
        double score;
    }

    public static void run(String query, Log log) {
        log.say("Searching GitHub + MCP registry for: " + query);
        try {
            List<Candidate> cands = github(query, log);
            if (cands.isEmpty()) {
                log.say("No GitHub results. Try other words (English works best).");
            } else {
                Collections.sort(cands, (a, b) -> Double.compare(b.score, a.score));
                log.say("=== Top candidates (ranked by suitability, not fame) ===");
                int n = Math.min(8, cands.size());
                for (int i = 0; i < n; i++) {
                    Candidate c = cands.get(i);
                    log.say((i + 1) + ". " + c.name + "  [score " + Math.round(c.score) + "]");
                    if (!c.desc.isEmpty()) log.say("   " + c.desc);
                    log.say("   " + c.lang + " | stars " + c.stars + " | size " + c.sizeKb
                        + " KB | updated " + c.pushed + " | license " + c.license);
                    log.say("   Why: " + c.reason);
                    log.say("   " + c.url);
                }
            }
        } catch (Exception e) {
            log.say("GitHub search failed: " + e.getMessage());
        }
        try {
            mcpRegistry(query, log);
        } catch (Exception e) {
            log.say("(MCP registry unavailable: " + e.getMessage() + ")");
        }
        log.say("--- search done ---");
    }

    private static List<Candidate> github(String query, Log log) throws Exception {
        String q = URLEncoder.encode(query + " in:name,description,readme", "UTF-8");
        String url = "https://api.github.com/search/repositories?q=" + q
            + "&sort=stars&order=desc&per_page=20";
        JSONObject root = new JSONObject(httpGet(url, "application/vnd.github+json"));
        JSONArray items = root.optJSONArray("items");
        List<Candidate> out = new ArrayList<>();
        if (items == null) return out;
        String[] tokens = query.toLowerCase(Locale.US).split("\\s+");
        for (int i = 0; i < items.length(); i++) {
            JSONObject it = items.getJSONObject(i);
            if (it.optBoolean("archived")) continue;
            Candidate c = new Candidate();
            c.name = it.optString("full_name");
            c.desc = it.optString("description", "");
            if (c.desc.equals("null")) c.desc = "";
            if (c.desc.length() > 140) c.desc = c.desc.substring(0, 140) + "...";
            c.lang = it.optString("language", "?");
            if (c.lang.equals("null")) c.lang = "?";
            c.stars = it.optLong("stargazers_count");
            c.sizeKb = it.optLong("size");
            c.url = it.optString("html_url");
            String pushedAt = it.optString("pushed_at", "");
            c.pushed = pushedAt.length() >= 10 ? pushedAt.substring(0, 10) : "?";
            JSONObject lic = it.optJSONObject("license");
            c.license = lic == null ? "none" : lic.optString("spdx_id", "none");
            score(c, tokens, pushedAt);
            out.add(c);
        }
        return out;
    }

    private static void score(Candidate c, String[] tokens, String pushedAt) {
        List<String> why = new ArrayList<>();
        double s = 0;
        String nameLc = c.name.toLowerCase(Locale.US);
        String descLc = c.desc.toLowerCase(Locale.US);
        double rel = 0;
        for (String t : tokens) {
            if (t.length() < 2) continue;
            if (nameLc.contains(t)) rel += 18;
            else if (descLc.contains(t)) rel += 9;
        }
        rel = Math.min(40, rel);
        s += rel;
        if (rel >= 27) why.add("matches your words well");
        else if (rel > 0) why.add("relevant");

        long ageDays = ageDays(pushedAt);
        if (ageDays <= 90) { s += 20; why.add("actively maintained"); }
        else if (ageDays <= 365) { s += 14; why.add("updated this year"); }
        else if (ageDays <= 730) { s += 8; }
        else { s += 3; why.add("old, check before use"); }

        if (c.sizeKb < 1024) { s += 15; why.add("very small, light on phone"); }
        else if (c.sizeKb < 10240) { s += 12; why.add("small"); }
        else if (c.sizeKb < 51200) { s += 8; }
        else if (c.sizeKb < 204800) { s += 4; why.add("large"); }
        else { s += 1; why.add("very large, heavy on phone"); }

        if (!c.license.equals("none") && !c.license.equals("NOASSERTION")) {
            s += 10; why.add("clear license");
        } else if (c.license.equals("NOASSERTION")) {
            s += 4;
        } else {
            why.add("no license, caution");
        }

        s += Math.min(15, Math.log10(c.stars + 1) * 4);
        if (c.stars >= 1000) why.add("widely used");
        c.score = s;
        c.reason = String.join(", ", why);
    }

    private static long ageDays(String iso) {
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
            f.setTimeZone(TimeZone.getTimeZone("UTC"));
            return (System.currentTimeMillis() - f.parse(iso).getTime()) / 86400000L;
        } catch (Exception e) {
            return 9999;
        }
    }

    private static void mcpRegistry(String query, Log log) throws Exception {
        String url = "https://registry.modelcontextprotocol.io/v0/servers?search="
            + URLEncoder.encode(query, "UTF-8") + "&limit=5";
        JSONObject root = new JSONObject(httpGet(url, "application/json"));
        JSONArray servers = root.optJSONArray("servers");
        if (servers == null || servers.length() == 0) {
            log.say("MCP registry: no matching servers.");
            return;
        }
        log.say("=== MCP registry servers ===");
        for (int i = 0; i < Math.min(5, servers.length()); i++) {
            JSONObject srv = servers.getJSONObject(i).optJSONObject("server");
            if (srv == null) continue;
            String desc = srv.optString("description", "");
            if (desc.length() > 120) desc = desc.substring(0, 120) + "...";
            log.say("- " + srv.optString("name") + " v" + srv.optString("version", "?"));
            if (!desc.isEmpty()) log.say("  " + desc);
            JSONObject repo = srv.optJSONObject("repository");
            if (repo != null) log.say("  " + repo.optString("url"));
        }
    }

    private static String httpGet(String url, String accept) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(20000);
        c.setReadTimeout(30000);
        c.setRequestProperty("Accept", accept);
        c.setRequestProperty("User-Agent", "anme-plak-agent-computer");
        int code = c.getResponseCode();
        if (code == 403 || code == 429) {
            throw new Exception("rate limit reached (GitHub allows ~10 searches/min "
                + "without login). Wait a minute and retry.");
        }
        if (code != 200) throw new Exception("HTTP " + code);
        StringBuilder sb = new StringBuilder();
        try (InputStream in = c.getInputStream();
             BufferedReader r = new BufferedReader(
                     new InputStreamReader(in, StandardCharsets.UTF_8))) {
            char[] buf = new char[8192];
            int n;
            while ((n = r.read(buf)) > 0) sb.append(buf, 0, n);
        }
        return sb.toString();
    }
}
