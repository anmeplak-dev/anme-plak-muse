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
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

/**
 * Stage 3: discovery search. Finds candidate tools/skills/connectors on
 * GitHub (and the official MCP registry) and ranks by suitability for
 * this user/device. Relevance dominates (55/100): a candidate must match
 * a query word in name/description/topics or it is dropped, list/awesome
 * collections are excluded unless asked for, and stars count for at
 * most 5 points so fame can never outrank a real match.
 */
public class Search {
    public interface Log { void say(String line); }

    private static final Set<String> GENERIC = new HashSet<>(Arrays.asList(
        "tool", "tools", "app", "apps", "library", "lib", "framework",
        "software", "program", "utility", "utilities", "open", "source",
        "free", "best", "simple", "easy", "the", "for", "and", "with"));

    private static class Candidate {
        String name, desc, lang, license, url, pushed, reason, topics;
        long stars, sizeKb;
        double score;
    }

    public static void run(String query, Log log) {
        log.say("Searching GitHub + MCP registry for: " + query);
        try {
            List<Candidate> cands = github(query, log);
            if (cands.isEmpty()) {
                log.say("No relevant GitHub results. Try other words (English works best).");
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
        String[] tokens = tokens(query);
        boolean wantsList = false;
        for (String t : tokens) if (t.equals("list") || t.equals("awesome")) wantsList = true;

        // Two calls max (unauthenticated rate limit ~10/min):
        // 1) words in name/description/topics, best-match order (NOT stars,
        //    so the candidate pool itself is not fame-biased);
        // 2) exact phrase in name/description for multiword queries.
        Map<String, JSONObject> byName = new LinkedHashMap<>();
        fetchInto(byName, query + " in:name,description,topics", 30);
        if (tokens.length > 1) {
            try {
                fetchInto(byName, "\"" + query.trim() + "\" in:name,description", 20);
            } catch (Exception e) {
                log.say("(phrase search skipped: " + e.getMessage() + ")");
            }
        }

        List<Candidate> out = new ArrayList<>();
        for (JSONObject it : byName.values()) {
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
            JSONArray topics = it.optJSONArray("topics");
            StringBuilder tb = new StringBuilder();
            if (topics != null) {
                for (int i = 0; i < topics.length(); i++) tb.append(topics.optString(i)).append(' ');
            }
            c.topics = tb.toString();
            if (!wantsList && isListRepo(c)) continue;
            if (!score(c, tokens, pushedAt)) continue; // hard relevance gate
            out.add(c);
        }
        return out;
    }

    private static void fetchInto(Map<String, JSONObject> byName, String q, int perPage)
            throws Exception {
        String url = "https://api.github.com/search/repositories?q="
            + URLEncoder.encode(q, "UTF-8") + "&per_page=" + perPage;
        JSONObject root = new JSONObject(httpGet(url, "application/vnd.github+json"));
        JSONArray items = root.optJSONArray("items");
        if (items == null) return;
        for (int i = 0; i < items.length(); i++) {
            JSONObject it = items.getJSONObject(i);
            byName.putIfAbsent(it.optString("full_name"), it);
        }
    }

    private static boolean isListRepo(Candidate c) {
        String repo = c.name.contains("/")
            ? c.name.substring(c.name.indexOf('/') + 1).toLowerCase(Locale.US) : "";
        String descLc = c.desc.toLowerCase(Locale.US);
        return repo.startsWith("awesome")
            || repo.contains("awesome-")
            || descLc.contains("curated list")
            || descLc.contains("collective list")
            || descLc.contains("a list of")
            || descLc.contains("list of free")
            || descLc.contains("collection of");
    }

    private static String[] tokens(String query) {
        List<String> out = new ArrayList<>();
        for (String t : query.toLowerCase(Locale.US).split("[^a-z0-9]+")) {
            if (t.length() >= 2) out.add(t);
        }
        return out.toArray(new String[0]);
    }

    /** Stem-ish variants: the token and its singular form. */
    private static boolean containsToken(String haystack, String token) {
        if (haystack.contains(token)) return true;
        if (token.endsWith("s") && token.length() > 3) {
            return haystack.contains(token.substring(0, token.length() - 1));
        }
        return false;
    }

    /** Returns false when the relevance gate drops the candidate. */
    private static boolean score(Candidate c, String[] tokens, String pushedAt) {
        List<String> why = new ArrayList<>();
        List<String> matched = new ArrayList<>();
        String nameLc = c.name.toLowerCase(Locale.US);
        String descLc = c.desc.toLowerCase(Locale.US);
        String topicsLc = c.topics.toLowerCase(Locale.US);

        double rel = 0;
        int matchedCount = 0;
        for (String t : tokens) {
            double w = GENERIC.contains(t) ? 0.35 : 1.0;
            double pts;
            String where;
            if (containsToken(nameLc, t)) { pts = 26; where = "name"; }
            else if (containsToken(topicsLc, t)) { pts = 18; where = "topic"; }
            else if (containsToken(descLc, t)) { pts = 14; where = "desc"; }
            else continue;
            rel += pts * w;
            matchedCount++;
            matched.add(t + "(" + where + ")");
        }
        if (matchedCount == 0) return false; // hard gate: no word matched
        if (tokens.length > 1 && matchedCount == tokens.length) rel += 10; // all words
        rel = Math.min(55, rel);

        double s = rel;
        why.add("matched " + String.join(" ", matched));

        long ageDays = ageDays(pushedAt);
        if (ageDays <= 90) { s += 15; why.add("actively maintained"); }
        else if (ageDays <= 365) { s += 11; why.add("updated this year"); }
        else if (ageDays <= 730) { s += 6; }
        else { s += 2; why.add("old, check before use"); }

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

        s += Math.min(5, Math.log10(c.stars + 1)); // fame: minor factor only
        c.score = s;
        c.reason = String.join(", ", why);
        return true;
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
