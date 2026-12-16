package dev.anmeplak.agent;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Bundle;
import android.system.Os;
import android.view.View;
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

/**
 * Stage 2: manage the embedded agent computer.
 * Stage 3: discovery search (GitHub + MCP registry, suitability ranking).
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
    private EditText searchInput;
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

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(32, 32, 32, 32);

        status = new TextView(this);
        root.addView(status);

        downloadBtn = new Button(this);
        downloadBtn.setText("Download Alpine (~4 MB)");
        downloadBtn.setOnClickListener(v -> startTask(this::setupEnv));
        root.addView(downloadBtn);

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
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        say("Agent Computer - Stage 3 (v6)");
        refreshStatus();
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
                + " | PRoot present: " + proot.exists();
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
            while ((line = r.readLine()) != null) say(line);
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
