package dev.anmeplak.agent;

import android.app.Activity;
import android.os.Bundle;
import android.system.Os;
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
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;

/**
 * Stage 1 proof: embedded agent computer.
 * PRoot + loader ship in the APK jniLibs (downloaded at build time, pinned
 * commit + SHA-256, from oonid/pr; GPL, run as separate programs).
 * Alpine minirootfs is downloaded on first run (pinned URL + SHA-256),
 * extracted into app-private storage, and a real shell runs inside it.
 */
public class MainActivity extends Activity {
    private static final String ALPINE_URL =
        "https://dl-cdn.alpinelinux.org/alpine/v3.22/releases/aarch64/alpine-minirootfs-3.22.2-aarch64.tar.gz";
    private static final String ALPINE_SHA256 =
        "6bf491907b705caa5fc65773fbbc1d0954530b6c455d4446f670a4c1fdcea489";

    private TextView tv;
    private final StringBuilder log = new StringBuilder();

    @Override protected void onCreate(Bundle s) {
        super.onCreate(s);
        tv = new TextView(this);
        tv.setPadding(48, 48, 48, 48);
        tv.setTextIsSelectable(true);
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        setContentView(sv);
        new Thread(this::runProof).start();
    }

    private void say(String line) {
        runOnUiThread(() -> {
            log.append(line).append("\n");
            tv.setText(log.toString());
        });
    }

    private void runProof() {
        try {
            File base = new File(getFilesDir(), "agent-computer");
            File rootfs = new File(base, "rootfs");
            File workspace = new File(base, "workspace");
            for (String d : new String[]{"rootfs", "home", "workspace", "shared", "snapshots"}) {
                File f = new File(base, d);
                if (!f.mkdirs() && !f.isDirectory()) throw new Exception("cannot create " + d);
            }
            String nativeDir = getApplicationInfo().nativeLibraryDir;
            File proot = new File(nativeDir, "libproot.so");
            File loader = new File(nativeDir, "libproot-loader.so");
            say("Agent Computer - Stage 1");
            say("PRoot present: " + proot.exists() + ", loader present: " + loader.exists());
            if (!proot.exists() || !loader.exists()) {
                say("ERROR: PRoot binaries missing from APK");
                return;
            }

            File osRelease = new File(rootfs, "etc/os-release");
            if (!osRelease.exists()) {
                say("Downloading Alpine minirootfs (first run, ~4 MB)...");
                File tarball = new File(getCacheDir(), "alpine-minirootfs.tar.gz");
                download(ALPINE_URL, tarball);
                String sha = sha256(tarball);
                say("SHA-256 ok: " + sha.equals(ALPINE_SHA256));
                if (!sha.equals(ALPINE_SHA256)) throw new Exception("Alpine checksum mismatch");
                say("Extracting rootfs...");
                extractTarGz(tarball, rootfs);
                tarball.delete();
            } else {
                say("Rootfs already present (persistence)");
            }
            File prevProof = new File(workspace, "proof.txt");
            if (prevProof.exists()) {
                String prev = new String(java.nio.file.Files.readAllBytes(prevProof.toPath()),
                        StandardCharsets.UTF_8).trim();
                say("Previous proof.txt from earlier run: " + prev);
            } else {
                say("No previous proof.txt (first run)");
            }
            File resolv = new File(rootfs, "etc/resolv.conf");
            try (FileOutputStream out = new FileOutputStream(resolv)) {
                out.write("nameserver 1.1.1.1\nnameserver 8.8.8.8\n".getBytes(StandardCharsets.UTF_8));
            }

            String cmd = "cat /etc/os-release; echo ---; uname -a; id; "
                + "echo hello-from-agent-computer > /root/workspace/proof.txt; "
                + "cat /root/workspace/proof.txt; ls -la /root/workspace; "
                + "echo --- installing curl package ---; "
                + "apk add --no-cache curl && curl --version | head -1 "
                + "|| echo 'ERROR: apk add curl failed (see output above)'";
            say("Running shell inside agent computer:");
            say("$ " + cmd);
            say("--- output ---");
            int exit = runProot(proot, loader, rootfs, workspace, cmd);
            say("--- exit code: " + exit + " ---");
            File proof = new File(workspace, "proof.txt");
            say("proof.txt persisted in workspace: " + proof.exists());
        } catch (Exception e) {
            say("ERROR: " + e);
        }
    }

    private int runProot(File proot, File loader, File rootfs, File workspace, String cmd)
            throws Exception {
        List<String> args = new ArrayList<>();
        args.add(proot.getAbsolutePath());
        args.add("--link2symlink");
        args.add("-0");
        args.add("-r"); args.add(rootfs.getAbsolutePath());
        args.add("-b"); args.add("/dev");
        args.add("-b"); args.add("/proc");
        args.add("-b"); args.add("/sys");
        args.add("-b"); args.add(workspace.getAbsolutePath() + ":/root/workspace");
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
