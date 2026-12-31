package com.freedroid.vm;

import android.content.Context;
import android.os.Build;
import android.system.Os;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class VmManager {
    private final Context ctx;

    public interface LogCallback {
        void onLog(String line);
        void onProgress(int percent, String msg);
        void onDone(boolean ok, String msg);
    }

    public VmManager(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    public File filesDir() { return ctx.getFilesDir(); }
    public File distrosDir() { File f = new File(filesDir(), "distros"); f.mkdirs(); return f; }
    public File tmpDir() { File f = new File(filesDir(), "tmp"); f.mkdirs(); return f; }
    public File prootDir() {
        // codeCacheDir is app-writable and executable (unlike filesDir on Android 10+).
        File f = new File(ctx.getCodeCacheDir(), "proot");
        if (!f.exists()) f.mkdirs();
        return f;
    }

    public File nativeBinDir() {
        return new File(ctx.getApplicationInfo().nativeLibraryDir);
    }

    private File bin(String mappedName, String assetName) {
        // Prefer codeCacheDir copy (original names like "tar","zstd" so child processes can find them).
        // codeCacheDir is app-writable and executable on modern Android.
        File a = new File(prootDir(), assetName);
        if (a.exists()) return a;
        // Fallback: nativeLibraryDir extracted lib (executable, but renamed to libdd*.so).
        File n = new File(nativeBinDir(), mappedName);
        if (n.exists()) return n;
        return a;
    }

    public File prootBin() { return bin("libddproot.so", "proot"); }
    public File loaderBin() { return bin("libddloader.so", "loader"); }
    public File busyboxBin() { return bin("libddbusybox.so", "busybox"); }
    public File tarBin() { return bin("libddtar.so", "tar"); }
    public File zstdBin() { return bin("libddzstd.so", "zstd"); }
    public File unsquashfsBin() { return bin("libddunsquashfs.so", "unsquashfs"); }
    public File distroDir(String id) { return new File(distrosDir(), sanitize(id)); }
    public File rootfsDir(String id) { return new File(distroDir(id), "rootfs"); }
    public File metaFile(String id) { return new File(distroDir(id), "distro.json"); }

    public static String sanitize(String s) {
        return s.replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    public boolean isInstalled(String id) {
        File root = rootfsDir(id);
        File etc = new File(root, "etc");
        File bin = new File(root, "bin");
        File usrBin = new File(root, "usr/bin");
        return root.exists() && root.isDirectory() && (etc.exists() || bin.exists() || usrBin.exists());
    }

    public List<InstalledDistro> listInstalled() {
        List<InstalledDistro> out = new ArrayList<InstalledDistro>();
        File[] dirs = distrosDir().listFiles();
        if (dirs == null) return out;
        Arrays.sort(dirs, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        for (File d : dirs) {
            if (!d.isDirectory()) continue;
            String id = d.getName();
            if (!isInstalled(id)) continue;
            InstalledDistro info = readMeta(id);
            if (info == null) {
                info = new InstalledDistro();
                info.id = id;
                info.name = id;
                info.source = "unknown";
            }
            info.installed = true;
            info.sizeBytes = dirSize(rootfsDir(id));
            out.add(info);
        }
        return out;
    }

    public InstalledDistro readMeta(String id) {
        try {
            File f = metaFile(id);
            if (!f.exists()) return null;
            String s = readAll(f);
            JSONObject o = new JSONObject(s);
            InstalledDistro d = new InstalledDistro();
            d.id = o.optString("id", id);
            d.name = o.optString("name", id);
            d.source = o.optString("source", "");
            d.installDate = o.optLong("installDate", 0);
            d.installed = true;
            return d;
        } catch (Throwable t) {
            return null;
        }
    }

    public void writeMeta(String id, String name, String source) {
        try {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("name", name);
            o.put("source", source);
            o.put("installDate", System.currentTimeMillis());
            FileWriter fw = new FileWriter(metaFile(id));
            fw.write(o.toString(2));
            fw.close();
        } catch (Throwable ignored) {}
    }

    public static String readAll(File f) throws Exception {
        StringBuilder sb = new StringBuilder();
        BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
        char[] buf = new char[4096];
        int n;
        while ((n = br.read(buf)) >= 0) sb.append(buf, 0, n);
        br.close();
        return sb.toString();
    }

    public void ensureProotInstalled(LogCallback cb) throws Exception {
        File dir = prootDir();
        dir.mkdirs();

        // Also copy bundled assets to codeCacheDir as fallback.
        try {
            String[] assets = ctx.getAssets().list("proot");
            if (assets != null) {
                for (String name : assets) {
                    File out = new File(dir, name);
                    try { copyAssetIfNeeded("proot/" + name, out); chmod755(out); } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable t) {
            if (cb != null) cb.onLog("Asset copy warning: " + t.getMessage());
        }

        File proot = prootBin();
        File loader = loaderBin();
        if (!proot.exists() && cb != null) cb.onLog("WARNING: proot binary missing (shell/desktop may not work). nativeLibDir=" + nativeBinDir());
        if (!loader.exists() && cb != null) cb.onLog("WARNING: proot loader missing. nativeLibDir=" + nativeBinDir());
        try { chmod755(proot); } catch (Throwable ignored) {}
        try { chmod755(loader); } catch (Throwable ignored) {}

        // Self-test proot (warn only)
        try {
            String err = prootSelfTestError();
            if (cb != null) {
                if (err != null) {
                    cb.onLog("WARNING: proot self-test failed: " + err);
                    cb.onLog("Continuing (download/extract does not need proot)...");
                } else {
                    cb.onLog("proot OK: " + proot.getAbsolutePath());
                }
            }
        } catch (Throwable t) {
            if (cb != null) cb.onLog("WARNING: proot self-test error: " + t);
        }
    }

    private boolean prootSelfTestOk() {
        try {
            String err = prootSelfTestError();
            return err == null;
        } catch (Throwable t) {
            return false;
        }
    }

    private String prootSelfTestError() {
        try {
            File proot = prootBin();
            File loader = loaderBin();
            List<String> cmd = binCmd(proot);
            cmd.add("--version");
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            pb.environment().put("PROOT_LOADER", loader.getAbsolutePath());
            pb.environment().put("PROOT_NO_SECCOMP", "1");
            pb.environment().put("LD_LIBRARY_PATH", nativeBinDir().getAbsolutePath() + ":" + prootDir().getAbsolutePath());
            pb.environment().put("PATH", nativeBinDir().getAbsolutePath() + ":" + prootDir().getAbsolutePath() + ":/system/bin");
            pb.environment().put("PROOT_TMP_DIR", tmpDir().getAbsolutePath());
            pb.environment().put("TMPDIR", tmpDir().getAbsolutePath());
            Process p = pb.start();
            java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()));
            StringBuilder sb = new StringBuilder();
            String line; while ((line = br.readLine()) != null) { sb.append(line).append("\n"); }
            int rc = p.waitFor();
            String out = sb.toString();
            if (rc == 0 || out.toLowerCase().contains("proot")) return null;
            return "exit=" + rc + " out=" + out;
        } catch (Throwable t) {
            return t.toString();
        }
    }

    private void copyAssetIfNeeded(String assetName, File out) throws Exception {
        // Always overwrite to allow upgrades
        File parent = out.getParentFile();
        if (parent != null) parent.mkdirs();
        InputStream in = ctx.getAssets().open(assetName);
        OutputStream os = new FileOutputStream(out);
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) >= 0) os.write(buf, 0, n);
        os.close();
        in.close();
    }

    public static void chmod755(File f) {
        try {
            Os.chmod(f.getAbsolutePath(), 0755);
        } catch (Throwable t) {
            f.setExecutable(true, false);
            f.setReadable(true, false);
        }
    }

    public File downloadToFile(String urlStr, File out, LogCallback cb) throws Exception {
        cb.onLog("Downloading:\n" + urlStr);
        HttpURLConnection conn = null;
        int redirects = 0;
        String current = urlStr;
        while (true) {
            URL url = new URL(current);
            conn = (HttpURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(30000);
            conn.setReadTimeout(30000);
            conn.setRequestProperty("User-Agent", "FreeDroidVM/1.0");
            conn.connect();
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null) throw new RuntimeException("Redirect with no Location");
                if (loc.startsWith("/")) {
                    URL u = new URL(current);
                    loc = u.getProtocol() + "://" + u.getHost() + loc;
                } else if (!loc.startsWith("http")) {
                    URL u = new URL(current);
                    loc = new URL(u, loc).toString();
                }
                current = loc;
                redirects++;
                if (redirects > 20) throw new RuntimeException("Too many redirects");
                cb.onLog("Redirect -> " + current);
                continue;
            }
            if (code < 200 || code >= 300) {
                throw new RuntimeException("HTTP " + code + " for " + current);
            }
            break;
        }
        long total = conn.getContentLengthLong();
        InputStream in = new BufferedInputStream(conn.getInputStream());
        OutputStream os = new BufferedOutputStream(new FileOutputStream(out));
        byte[] buf = new byte[65536];
        long got = 0;
        int n;
        long lastTs = System.currentTimeMillis();
        while ((n = in.read(buf)) >= 0) {
            os.write(buf, 0, n);
            got += n;
            long now = System.currentTimeMillis();
            if (now - lastTs > 800) {
                lastTs = now;
                if (total > 0) {
                    int pct = (int) (got * 100 / total);
                    cb.onProgress(pct, "Downloading: " + humanSize(got) + " / " + humanSize(total) + " (" + pct + "%)");
                } else {
                    cb.onProgress(-1, "Downloading: " + humanSize(got));
                }
            }
        }
        os.close();
        in.close();
        conn.disconnect();
        cb.onProgress(100, "Download complete: " + humanSize(got));
        return out;
    }

    public static String humanSize(long b) {
        if (b < 1024) return b + " B";
        double kb = b / 1024.0;
        if (kb < 1024) return String.format("%.1f KB", kb);
        double mb = kb / 1024.0;
        if (mb < 1024) return String.format("%.1f MB", mb);
        double gb = mb / 1024.0;
        return String.format("%.2f GB", gb);
    }

    public int runCommand(List<String> cmd, File workDir, List<String> extraEnv, LogCallback cb) throws Exception {
        return runCommand(cmd, workDir, extraEnv, cb, true);
    }

    private int runCommand(List<String> cmd, File workDir, List<String> extraEnv, LogCallback cb, boolean allowLinkerRetry) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        if (workDir != null) pb.directory(workDir);
        pb.redirectErrorStream(true);
        java.util.Map<String, String> env = pb.environment();
        if (extraEnv != null) {
            for (String e : extraEnv) {
                int eq = e.indexOf('=');
                if (eq > 0) env.put(e.substring(0, eq), e.substring(eq + 1));
            }
        }
        try {
            StringBuilder sbCmd = new StringBuilder();
            for (int i=0;i<cmd.size();i++){ if(i>0) sbCmd.append(' '); sbCmd.append(cmd.get(i)); }
            cb.onLog("exec: " + sbCmd.toString());
            Process p = pb.start();
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"));
            String line;
            while ((line = br.readLine()) != null) {
                cb.onLog(line);
            }
            br.close();
            return p.waitFor();
        } catch (java.io.IOException ex) {
            String msg = ex.getMessage() != null ? ex.getMessage().toLowerCase() : "";
            if (allowLinkerRetry && (msg.contains("permission denied") || msg.contains("eacces"))) {
                // Retry via /system/bin/linker64 for ELF binaries blocked by noexec/W^X on app data dirs.
                File linker = new File("/system/bin/linker64");
                if (linker.exists() && cmd.size() > 0 && !cmd.get(0).equals(linker.getAbsolutePath())) {
                    cb.onLog("Exec permission denied, retrying via linker64...");
                    List<String> cmd2 = new ArrayList<String>();
                    cmd2.add(linker.getAbsolutePath());
                    cmd2.addAll(cmd);
                    return runCommand(cmd2, workDir, extraEnv, cb, false);
                }
            }
            throw ex;
        }
    }

    public void extractArchive(File archive, File destRoot, LogCallback cb) throws Exception {
        destRoot.mkdirs();
        String name = archive.getName().toLowerCase();
        File busybox = busyboxBin();
        File tarBinFile = tarBin();
        File zstdBinFile = zstdBin();
        ensureProotInstalled(cb);

        // For .iso, special handling
        if (name.endsWith(".iso")) {
            extractIso(archive, destRoot, cb);
            return;
        }

        boolean needsZstd = name.endsWith(".tar.zst") || name.endsWith(".tzst") || name.endsWith(".zst");
        boolean needsXz = name.endsWith(".tar.xz") || name.endsWith(".txz");
        List<String> cmd = new ArrayList<String>();
        if (needsZstd && tarBinFile.exists()) {
            // use bundled gnu tar + zstd
            cmd = binCmd(tarBinFile);
            cmd.add("-xf");
            cmd.add(archive.getAbsolutePath());
            cmd.add("-C");
            cmd.add(destRoot.getAbsolutePath());
        } else if (needsXz && busybox.exists()) {
            // busybox tar supports -J for xz
            cmd = binCmd(busybox);
            cmd.add("tar");
            cmd.add("-xf");
            cmd.add(archive.getAbsolutePath());
            cmd.add("-C");
            cmd.add(destRoot.getAbsolutePath());
        } else {
            // prefer system tar first (most reliable on Android)
            File sysTar = new File("/system/bin/tar");
            if (sysTar.exists()) {
                cmd.add(sysTar.getAbsolutePath());
            } else if (busybox.exists()) {
                cmd = binCmd(busybox);
                cmd.add("tar");
            } else {
                cmd.add("tar");
            }
            cmd.add("-xf");
            cmd.add(archive.getAbsolutePath());
            cmd.add("-C");
            cmd.add(destRoot.getAbsolutePath());
        }

        List<String> env = new ArrayList<String>();
        String path = prootDir().getAbsolutePath() + ":" + nativeBinDir().getAbsolutePath() + ":/system/bin:/system/xbin";
        env.add("PATH=" + path);
        env.add("LD_LIBRARY_PATH=" + prootDir().getAbsolutePath() + ":" + nativeBinDir().getAbsolutePath());
        env.add("TMPDIR=" + tmpDir().getAbsolutePath());
        env.add("PROOT_TMP_DIR=" + tmpDir().getAbsolutePath());

        cb.onLog("Extracting archive: " + archive.getName());
        cb.onProgress(-1, "Extracting... this can take a while");

        // On non-arm64 devices the bundled native tar/busybox cannot run, so use the
        // pure-Java extractor directly (works on every ABI).
        if (!isArm64()) {
            cb.onLog("Using pure-Java tar extractor (architecture independent)...");
            UniversalDecompress.extractTar(archive, destRoot,
                (pct, msg) -> cb.onProgress(pct, msg));
            flattenIfNeeded(destRoot, cb);
            return;
        }

        int rc = runCommand(cmd, null, env, cb);
        if (rc != 0) {
            // retry with system tar
            cb.onLog("Primary extractor failed (rc=" + rc + "), retrying with /system/bin/tar ...");
            List<String> cmd2 = new ArrayList<String>();
            cmd2.add("/system/bin/tar");
            cmd2.add("-xf");
            cmd2.add(archive.getAbsolutePath());
            cmd2.add("-C");
            cmd2.add(destRoot.getAbsolutePath());
            rc = runCommand(cmd2, null, env, cb);
        }
        if (rc != 0 && tarBinFile.exists()) {
            // retry with bundled tar via linker
            cb.onLog("Retrying with bundled tar...");
            List<String> cmd3 = binCmd(tarBinFile);
            cmd3.add("-xf");
            cmd3.add(archive.getAbsolutePath());
            cmd3.add("-C");
            cmd3.add(destRoot.getAbsolutePath());
            rc = runCommand(cmd3, null, env, cb);
        }
        if (rc != 0) {
            cb.onLog("Native tar failed, trying pure-Java extractor...");
            try {
                UniversalDecompress.extractTar(archive, destRoot,
                    (pct, msg) -> cb.onProgress(pct, msg));
                rc = 0;
            } catch (Throwable t) {
                cb.onLog("Pure-Java extraction failed: " + t.getMessage());
            }
        }
        if (rc != 0) {
            throw new RuntimeException("Extraction failed (exit code " + rc + "). The archive may be unsupported or corrupted.");
        }
        // Some rootfs tarballs extract into a subdir like "archlinux-aarch64/". Detect and flatten.
        flattenIfNeeded(destRoot, cb);
    }

    private void flattenIfNeeded(File destRoot, LogCallback cb) {
        File[] kids = destRoot.listFiles();
        if (kids == null) return;
        if (kids.length == 1 && kids[0].isDirectory()) {
            File inner = kids[0];
            // looks like a wrapped rootfs?
            File innerEtc = new File(inner, "etc");
            File innerBin = new File(inner, "bin");
            File innerUsr = new File(inner, "usr");
            if (innerEtc.exists() || innerBin.exists() || innerUsr.exists()) {
                cb.onLog("Flattening nested rootfs directory: " + inner.getName());
                File[] innerKids = inner.listFiles();
                if (innerKids != null) {
                    for (File k : innerKids) {
                        k.renameTo(new File(destRoot, k.getName()));
                    }
                }
                inner.delete();
            }
        }
    }

    public void extractIso(File iso, File destRoot, LogCallback cb) throws Exception {
        cb.onLog("ISO detected: " + iso.getName());
        cb.onLog("Trying to extract a Linux rootfs from the ISO...");
        ensureProotInstalled(cb);
        File tmp = new File(tmpDir(), "iso_extract");
        deleteRecursive(tmp);
        tmp.mkdirs();

        String[] candidates = new String[] {
            "live/filesystem.squashfs",
            "casper/filesystem.squashfs",
            "casper/filesystem.squashfs.gpg",
            "LiveOS/squashfs.img",
            "LiveOS/rootfs.img",
            "arch/aarch64/airootfs.sfs",
            "arch/x86_64/airootfs.sfs",
            "live/filesystem.sfs",
            "rootfs.squashfs",
            "filesystem.squashfs",
            "install/aarch64/rootfs.sfs"
        };

        boolean extractedSomething = false;
        for (String cand : candidates) {
            File out = new File(tmp, new File(cand).getName());
            cb.onLog("Looking for: " + cand);
            try {
                boolean ok = IsoUtils.extractFile(iso, cand, out);
                if (ok && out.exists() && out.length() > 1024) {
                    cb.onLog("Found and extracted: " + cand + " (" + humanSize(out.length()) + ")");
                    extractRootfsImage(out, destRoot, cb);
                    extractedSomething = true;
                    break;
                } else {
                    if (out.exists()) out.delete();
                }
            } catch (Throwable t) {
                cb.onLog("  not found / error: " + t.getMessage());
                if (out.exists()) out.delete();
            }
        }

        if (!extractedSomething) {
            cb.onLog("No known rootfs path found. Scanning ISO contents...");
            try {
                java.util.List<String> listing = IsoUtils.listTopPaths(iso, 200);
                String found = null;
                for (String entry : listing) {
                    String lower = entry.toLowerCase();
                    if (lower.contains("filesystem.squashfs") || lower.contains("rootfs.sfs") || lower.contains("airootfs.sfs") || lower.contains("rootfs.img") || lower.contains("squashfs.img")) {
                        // entry format: "[F] path (size)"
                        int s = entry.indexOf("] ");
                        int e = entry.lastIndexOf(" (");
                        if (s >= 0 && e > s) {
                            found = entry.substring(s + 2, e).trim();
                            cb.onLog("Candidate: " + found);
                            break;
                        }
                    }
                }
                if (found != null) {
                    File out = new File(tmp, new File(found).getName());
                    boolean ok = IsoUtils.extractFile(iso, found, out);
                    if (ok && out.exists() && out.length() > 1024) {
                        cb.onLog("Extracted: " + found);
                        extractRootfsImage(out, destRoot, cb);
                        extractedSomething = true;
                    }
                } else {
                    cb.onLog("ISO top entries (first 40):");
                    int n = 0;
                    for (String e : listing) { cb.onLog("  " + e); if (++n >= 40) break; }
                }
            } catch (Throwable t) {
                cb.onLog("ISO scan failed: " + t.getMessage());
            }
        }

        if (!extractedSomething) {
            throw new RuntimeException("Could not find a portable Linux rootfs inside this ISO.\n" +
                "This ISO may be a bootable installer that requires a VM/kernel to boot.\n" +
                "Tip: use a distro rootfs tarball (.tar.gz/.tar.xz/.tar.zst) for best results, or a live ISO that contains live/filesystem.squashfs.");
        }
        deleteRecursive(tmp);
    }

    private String scanIsoForSquashfs(File iso, LogCallback cb) {
        // Minimal ISO9660 scan for filenames ending with .squashfs or .sfs
        try {
            java.io.RandomAccessFile raf = new java.io.RandomAccessFile(iso, "r");
            byte[] sector = new byte[2048];
            long size = raf.length();
            // scan directory records naively for strings
            // read up to first 32MB to find path table / dir records
            long limit = Math.min(size, 32L * 1024 * 1024);
            byte[] buf = new byte[1024 * 1024];
            String best = null;
            for (long pos = 0; pos < limit; pos += buf.length) {
                raf.seek(pos);
                int n = raf.read(buf);
                if (n <= 0) break;
                String chunk = new String(buf, 0, n, "ISO-8859-1");
                best = findNameInChunk(chunk, ".squashfs", best);
                best = findNameInChunk(chunk, ".sfs", best);
                if (best != null && best.toLowerCase().contains("filesystem")) {
                    raf.close();
                    cb.onLog("Found candidate in ISO: " + best);
                    return best;
                }
            }
            raf.close();
            if (best != null) cb.onLog("Found candidate in ISO: " + best);
            return best;
        } catch (Throwable t) {
            cb.onLog("ISO scan error: " + t.getMessage());
            return null;
        }
    }

    private String findNameInChunk(String chunk, String ext, String currentBest) {
        int idx = 0;
        while ((idx = chunk.toLowerCase().indexOf(ext, idx)) >= 0) {
            // walk back to find start of name
            int start = idx;
            while (start > 0) {
                char c = chunk.charAt(start - 1);
                if (Character.isLetterOrDigit(c) || c == '_' || c == '-' || c == '.' || c == '/') start--;
                else break;
            }
            int end = idx + ext.length();
            String name = chunk.substring(start, end).trim();
            if (name.length() > ext.length() + 1 && name.length() < 200) {
                // prefer paths containing live/casper/arch/LiveOS
                if (currentBest == null) currentBest = name;
                else if (scoreName(name) > scoreName(currentBest)) currentBest = name;
            }
            idx = end;
        }
        return currentBest;
    }

    private int scoreName(String n) {
        String l = n.toLowerCase();
        int s = 0;
        if (l.contains("filesystem")) s += 10;
        if (l.contains("rootfs")) s += 8;
        if (l.contains("live")) s += 3;
        if (l.contains("casper")) s += 3;
        if (l.contains("arch")) s += 2;
        if (l.endsWith(".squashfs")) s += 2;
        if (l.endsWith(".sfs")) s += 1;
        return s;
    }

    private void extractRootfsImage(File image, File destRoot, LogCallback cb) throws Exception {
        String name = image.getName().toLowerCase();
        if (name.endsWith(".squashfs") || name.endsWith(".sfs") || name.endsWith(".img") || name.endsWith(".sqfs")) {
            // try unsquashfs
            File unsquash = unsquashfsBin();
            if (!unsquash.exists()) {
                throw new RuntimeException("Found " + name + " inside ISO but unsquashfs tool is missing.");
            }
            cb.onLog("Extracting squashfs: " + image.getName());
            cb.onProgress(-1, "Extracting squashfs (this can take a while)...");
            // unsquashfs -f -d destRoot image
            List<String> cmd = binCmd(unsquash);
            cmd.add("-f");
            cmd.add("-d");
            cmd.add(destRoot.getAbsolutePath());
            cmd.add(image.getAbsolutePath());
            List<String> uenv = new ArrayList<String>();
            uenv.add("LD_LIBRARY_PATH=" + nativeBinDir().getAbsolutePath() + ":" + prootDir().getAbsolutePath());
            uenv.add("TMPDIR=" + tmpDir().getAbsolutePath());
            int rc = runCommand(cmd, null, uenv, cb);
            if (rc != 0) {
                throw new RuntimeException("unsquashfs failed (exit " + rc + "). The image may use an unsupported compression (xz/zstd). Try a rootfs tarball instead.");
            }
            flattenIfNeeded(destRoot, cb);
        } else if (name.endsWith(".tar") || name.endsWith(".tar.gz") || name.endsWith(".tgz") || name.endsWith(".tar.xz") || name.endsWith(".tar.zst")) {
            extractArchive(image, destRoot, cb);
        } else {
            // try as tar anyway
            extractArchive(image, destRoot, cb);
        }
    }

    public void setupDistro(String id, String name, LogCallback cb) throws Exception {
        File root = rootfsDir(id);
        // basic setup: resolv.conf, hosts, tmp perms
        cb.onLog("Configuring distro...");
        File etc = new File(root, "etc");
        etc.mkdirs();

        // resolv.conf
        writeFile(new File(etc, "resolv.conf"), "nameserver 8.8.8.8\nnameserver 1.1.1.1\nnameserver 9.9.9.9\n");
        // hosts
        File hosts = new File(etc, "hosts");
        if (!hosts.exists()) {
            writeFile(hosts, "127.0.0.1 localhost\n::1 localhost\n");
        }
        // profile for FreeDroidVM
        File profile = new File(etc, "profile.d");
        profile.mkdirs();
        writeFile(new File(profile, "freedroidvm.sh"),
            "export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin\n" +
            "export LANG=C.UTF-8\n" +
            "export TERM=xterm-256color\n" +
            "export TMPDIR=/tmp\n" +
            "export ANDROID_ART_ROOT=/apex/com.android.art\n" +
            "export ANDROID_I18N_ROOT=/apex/com.android.i18n\n" +
            "export ANDROID_TZDATA_ROOT=/apex/com.android.tzdata\n" +
            "[ -d /usr/local/bin ] || mkdir -p /usr/local/bin 2>/dev/null\n" +
            "echo 'Welcome to " + name.replace("'", "") + " on FreeDroidVM (no root)'\n"
        );

        // tmp
        new File(root, "tmp").mkdirs();
        new File(root, "root").mkdirs();
        new File(root, "var/tmp").mkdirs();

        // distro-specific post setup
        if ("mint".equals(id)) {
            cb.onLog("Applying Linux Mint setup (Ubuntu base + Mint branding)...");
            setupMint(root, cb);
        }
        if ("kali".equals(id)) {
            cb.onLog("Kali rootfs ready. Full Kali tools are included in the nethunter rootfs.");
        }
        if ("gentoo".equals(id)) {
            cb.onLog("Gentoo stage3 ready. Run 'emerge --sync' after first boot to set up portage.");
            new File(root, "var/db/repos/gentoo").mkdirs();
        }
        if ("arch".equals(id)) {
            cb.onLog("Arch Linux ARM ready. Run 'pacman-key --init && pacman-key --populate archlinuxarm' on first boot if needed.");
        }

        // desktop helper (installs XFCE + TigerVNC on demand inside distro)
        File usrLocalBin = new File(root, "usr/local/bin");
        usrLocalBin.mkdirs();
        writeFile(new File(usrLocalBin, "freedroidvm-desktop"),
            "#!/bin/sh\n" +
            "set -e\n" +
            "export DISPLAY=:1\n" +
            "export HOME=/root\n" +
            "export USER=root\n" +
            "mkdir -p /root/.vnc /tmp /var/log\n" +
            "LOG=/var/log/freedroidvm-desktop.log\n" +
            "echo '=== freedroidvm-desktop start ===' | tee -a \"$LOG\"\n" +
            "if ! command -v vncserver >/dev/null 2>&1 && ! command -v Xtigervnc >/dev/null 2>&1; then\n" +
            "  echo 'Installing desktop packages (XFCE + VNC)...' | tee -a \"$LOG\"\n" +
            "  if command -v apt-get >/dev/null 2>&1; then\n" +
            "    apt-get update 2>&1 | tee -a \"$LOG\" || true\n" +
            "    DEBIAN_FRONTEND=noninteractive apt-get install -y tigervnc-standalone-server tigervnc-common dbus-x11 xfce4 xfce4-terminal xterm fonts-dejavu-core 2>&1 | tee -a \"$LOG\" || DEBIAN_FRONTEND=noninteractive apt-get install -y tightvncserver xfce4 xfce4-terminal xterm dbus-x11 2>&1 | tee -a \"$LOG\" || true\n" +
            "  elif command -v pacman >/dev/null 2>&1; then\n" +
            "    pacman -Sy --noconfirm tigervnc xfce4 xfce4-terminal xterm dbus 2>&1 | tee -a \"$LOG\" || true\n" +
            "  elif command -v apk >/dev/null 2>&1; then\n" +
            "    apk add --no-cache tigervnc xfce4 xfce4-terminal dbus-x11 xterm font-dejavu 2>&1 | tee -a \"$LOG\" || true\n" +
            "  elif command -v emerge >/dev/null 2>&1; then\n" +
            "    echo 'Gentoo detected: install manually: emerge --ask net-misc/tigervnc xfce-base/xfce4-meta' | tee -a \"$LOG\"\n" +
            "  fi\n" +
            "fi\n" +
            "mkdir -p /root/.vnc\n" +
            "cat > /root/.vnc/xstartup << 'XST'\n" +
            "#!/bin/sh\n" +
            "unset SESSION_MANAGER\n" +
            "unset DBUS_SESSION_BUS_ADDRESS\n" +
            "export XKL_XMODMAP_DISABLE=1\n" +
            "if command -v startxfce4 >/dev/null 2>&1; then exec dbus-launch --exit-with-session startxfce4; fi\n" +
            "if command -v startlxde >/dev/null 2>&1; then exec startlxde; fi\n" +
            "if command -v mate-session >/dev/null 2>&1; then exec mate-session; fi\n" +
            "exec xterm\n" +
            "XST\n" +
            "chmod +x /root/.vnc/xstartup\n" +
            "if command -v vncpasswd >/dev/null 2>&1; then printf 'freedroidvm\\nfreedroidvm\\n\\n' | vncpasswd /root/.vnc/passwd >/dev/null 2>&1 || true; fi\n" +
            "vncserver -kill :1 >/dev/null 2>&1 || true\n" +
            "rm -f /tmp/.X1-lock /tmp/.X11-unix/X1 2>/dev/null || true\n" +
            "echo 'Starting VNC desktop on 127.0.0.1:5901 (display :1)' | tee -a \"$LOG\"\n" +
            "if command -v vncserver >/dev/null 2>&1; then\n" +
            "  vncserver :1 -geometry 1280x720 -depth 24 -localhost yes -SecurityTypes None --I-KNOW-THIS-IS-INSECURE 2>&1 | tee -a \"$LOG\" || vncserver :1 -geometry 1280x720 -depth 24 -localhost yes 2>&1 | tee -a \"$LOG\" || vncserver :1 -geometry 1280x720 -depth 24 2>&1 | tee -a \"$LOG\" || true\n" +
            "elif command -v Xtigervnc >/dev/null 2>&1; then\n" +
            "  Xtigervnc :1 -geometry 1280x720 -depth 24 -localhost -SecurityTypes None -rfbport 5901 >> \"$LOG\" 2>&1 &\n" +
            "  sleep 2\n" +
            "  DISPLAY=:1 dbus-launch --exit-with-session startxfce4 >> \"$LOG\" 2>&1 &\n" +
            "else\n" +
            "  echo 'No VNC server found. Install tigervnc/tightvncserver.' | tee -a \"$LOG\"\n" +
            "  exit 1\n" +
            "fi\n" +
            "echo 'Desktop started. Password (if prompted): freedroidvm' | tee -a \"$LOG\"\n" +
            "tail -f /root/.vnc/*:1.log 2>/dev/null || tail -f /var/log/freedroidvm-desktop.log 2>/dev/null || tail -f /dev/null\n");
        new File(usrLocalBin, "freedroidvm-desktop").setExecutable(true, false);

        // Write a helper script inside the rootfs
        writeFile(new File(usrLocalBin, "freedroidvm-fixdns"),
            "#!/bin/sh\n" +
            "echo 'nameserver 8.8.8.8' > /etc/resolv.conf\n" +
            "echo 'nameserver 1.1.1.1' >> /etc/resolv.conf\n" +
            "echo 'DNS configured.'\n");
        new File(usrLocalBin, "freedroidvm-fixdns").setExecutable(true, false);

        writeMeta(id, name, "installed");
        cb.onLog("Setup complete.");
    }

    private void setupMint(File root, LogCallback cb) throws Exception {
        // Mint is Ubuntu-based. We configure Mint branding and add mint sources note.
        File etc = new File(root, "etc");
        writeFile(new File(etc, "os-release"),
            "NAME=\"Linux Mint (FreeDroidVM)\"\n" +
            "VERSION=\"FreeDroidVM Ubuntu base\"\n" +
            "ID=linuxmint\n" +
            "ID_LIKE=ubuntu\n" +
            "PRETTY_NAME=\"Linux Mint (Ubuntu ARM64 base - FreeDroidVM)\"\n" +
            "HOME_URL=\"https://linuxmint.com/\"\n");
        writeFile(new File(etc, "issue"), "Linux Mint (FreeDroidVM Ubuntu base) \\n \\l\n");
        // add a setup script the user can run to install mint packages on ARM64 where available
        File usrLocalBin = new File(root, "usr/local/bin");
        usrLocalBin.mkdirs();
        writeFile(new File(usrLocalBin, "mint-setup"),
            "#!/bin/sh\n" +
            "set -e\n" +
            "echo 'Configuring Linux Mint-style environment on Ubuntu base...'\n" +
            "apt-get update\n" +
            "apt-get install -y sudo curl wget nano ca-certificates gnupg lsb-release\n" +
            "echo 'Base packages installed.'\n" +
            "echo 'Note: Linux Mint does not publish official ARM64 rootfs images.'\n" +
            "echo 'This system uses an Ubuntu ARM64 base with Mint branding.'\n" +
            "echo 'You can install desktop/tools packages with apt as needed.'\n");
        new File(usrLocalBin, "mint-setup").setExecutable(true, false);
        cb.onLog("Mint branding applied. Run 'mint-setup' inside the distro for extra packages.");
    }

    public void writeFile(File f, String content) throws Exception {
        File p = f.getParentFile();
        if (p != null) p.mkdirs();
        FileWriter fw = new FileWriter(f);
        fw.write(content);
        fw.close();
    }

    public String resolveGentooUrl(LogCallback cb) throws Exception {
        String indexUrl = "https://distfiles.gentoo.org/releases/arm64/autobuilds/latest-stage3-arm64-openrc.txt";
        cb.onLog("Resolving latest Gentoo stage3 from: " + indexUrl);
        URL url = new URL(indexUrl);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setConnectTimeout(20000);
        conn.setReadTimeout(20000);
        conn.setRequestProperty("User-Agent", "FreeDroidVM/1.0");
        BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), "UTF-8"));
        String line;
        String path = null;
        while ((line = br.readLine()) != null) {
            line = line.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            // format: <path> <size> ...
            String[] parts = line.split("\\s+");
            if (parts.length >= 1 && parts[0].contains("stage3-arm64-openrc")) {
                path = parts[0];
                break;
            }
        }
        br.close();
        conn.disconnect();
        if (path == null) throw new RuntimeException("Could not resolve latest Gentoo stage3 URL");
        if (path.startsWith("http")) return path;
        return "https://distfiles.gentoo.org/releases/arm64/autobuilds/" + path;
    }

    private boolean isStaticOrNoInterp(File bin) {
        try {
            java.io.FileInputStream fis = new java.io.FileInputStream(bin);
            byte[] hdr = new byte[256];
            int n = fis.read(hdr);
            fis.close();
            if (n < 64) return false;
            // ELF magic
            if (hdr[0] != 0x7f || hdr[1] != 'E' || hdr[2] != 'L' || hdr[3] != 'F') return false;
            // scan for "PT_INTERP" absence is hard from raw header; but our busybox is static (no NEEDED).
            // Heuristic: check for string "/system/bin/linker" in file header area? no.
            // Instead: if filename contains busybox, treat as static executable.
            String name = bin.getName().toLowerCase();
            if (name.contains("busybox")) return true;
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    private List<String> binCmd(File bin) {
        List<String> cmd = new ArrayList<String>();
        // Static PIE binaries (busybox) should be executed directly; linker64 won't work for no-interp.
        if (isStaticOrNoInterp(bin)) {
            cmd.add(bin.getAbsolutePath());
            return cmd;
        }
        File linker = new File("/system/bin/linker64");
        if (linker.exists()) {
            cmd.add(linker.getAbsolutePath());
            cmd.add(bin.getAbsolutePath());
        } else {
            cmd.add(bin.getAbsolutePath());
        }
        return cmd;
    }

    public List<String> buildProotCommand(String distroId, String command) {
        File root = rootfsDir(distroId);
        File proot = prootBin();
        File loader = loaderBin();

        List<String> cmd = binCmd(proot);
        // -0 means fake root (uid 0) which is useful for package managers
        cmd.add("-0");
        cmd.add("--link2symlink");
        cmd.add("-r"); cmd.add(root.getAbsolutePath());
        cmd.add("-b"); cmd.add("/dev");
        cmd.add("-b"); cmd.add("/proc");
        cmd.add("-b"); cmd.add("/sys");
        // bind android storage/network related
        if (new File("/apex").exists()) { cmd.add("-b"); cmd.add("/apex"); }
        if (new File("/system").exists()) { cmd.add("-b"); cmd.add("/system"); }
        if (new File("/storage").exists()) { cmd.add("-b"); cmd.add("/storage"); }
        if (new File("/sdcard").exists()) { cmd.add("-b"); cmd.add("/sdcard"); }
        // bind app's tmp
        cmd.add("-b"); cmd.add(tmpDir().getAbsolutePath() + ":/tmp");
        cmd.add("-w"); cmd.add("/root");
        cmd.add("/usr/bin/env");
        cmd.add("-i");
        cmd.add("HOME=/root");
        cmd.add("USER=root");
        cmd.add("LOGNAME=root");
        cmd.add("TERM=xterm-256color");
        cmd.add("LANG=C.UTF-8");
        cmd.add("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/usr/games:/usr/local/games");
        cmd.add("TMPDIR=/tmp");
        cmd.add("COLORTERM=truecolor");
        cmd.add("PROOT_TMP_DIR=" + tmpDir().getAbsolutePath());

        // pick shell
        String shell = detectShell(root);
        cmd.add(shell);
        if (command != null && command.trim().length() > 0) {
            cmd.add("-lc");
            cmd.add(command);
        } else {
            cmd.add("-l");
        }
        return cmd;
    }

    public String detectShell(File root) {
        String[] candidates = new String[] {"/bin/bash", "/usr/bin/bash", "/bin/ash", "/bin/sh", "/usr/bin/sh"};
        for (String c : candidates) {
            File f = new File(root, c.substring(1));
            if (f.exists()) return c;
        }
        return "/bin/sh";
    }

    public String[] buildProotEnv() {
        File proot = prootBin();
        File loader = loaderBin();
        String nativeLibDir = ctx.getApplicationInfo().nativeLibraryDir;
        List<String> env = new ArrayList<String>();
        env.add("PROOT_LOADER=" + loader.getAbsolutePath());
        env.add("PROOT_NO_SECCOMP=1");
        env.add("PROOT_TMP_DIR=" + tmpDir().getAbsolutePath());
        env.add("PROOT_LOADER_32=" + loader.getAbsolutePath());
        env.add("HOME=/root");
        env.add("TERM=xterm-256color");
        env.add("LANG=C.UTF-8");
        env.add("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
        env.add("LD_LIBRARY_PATH=" + nativeLibDir + ":" + prootDir().getAbsolutePath());
        env.add("TMPDIR=" + tmpDir().getAbsolutePath());
        // Android DNS helper: some devices need this
        env.add("ANDROID_ROOT=/system");
        env.add("ANDROID_DATA=/data");
        return env.toArray(new String[0]);
    }

    public static long dirSize(File f) {
        if (f == null || !f.exists()) return 0;
        if (f.isFile()) return f.length();
        long s = 0;
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File k : kids) {
                if (k.isDirectory()) s += dirSize(k);
                else s += k.length();
            }
        }
        return s;
    }

    public void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRecursive(k);
        }
        f.delete();
    }

    // ==================== QEMU HARDWARE VM SUPPORT ====================

    public static final String QEMU_VERSION = "11.1.4-1";

    public File qemuDir() {
        File f = new File(ctx.getCodeCacheDir(), "qemu");
        f.mkdirs();
        return f;
    }

    public File qemuBin() { return new File(qemuDir(), "bin/qemu-system-aarch64"); }
    public File qemuBios() { return new File(qemuDir(), "share/qemu/edk2-aarch64-code.fd"); }
    public File qemuPrefix() { return qemuDir(); }
    public File qemuLibDir() { return new File(qemuDir(), "lib"); }
    public File qemuShareDir() { return new File(qemuDir(), "share/qemu"); }

    public File imagesDir() {
        File f = new File(filesDir(), "vmimages");
        f.mkdirs();
        return f;
    }

    public File vmDir(String id) {
        File f = new File(imagesDir(), sanitize(id));
        f.mkdirs();
        return f;
    }

    public File vmImageFile(String id, String format) {
        return new File(vmDir(id), "disk." + (format == null ? "qcow2" : format));
    }

    public File cidataDir(String id) {
        File f = new File(vmDir(id), "cidata");
        f.mkdirs();
        return f;
    }

    public boolean isVmInstalled(String id) {
        File d = vmDir(id);
        File[] kids = d.listFiles();
        if (kids == null) return false;
        for (File k : kids) {
            String n = k.getName().toLowerCase();
            if (k.isFile() && k.length() > 1024 * 1024 && (n.endsWith(".qcow2") || n.endsWith(".img") || n.endsWith(".raw") || n.endsWith(".iso"))) {
                return true;
            }
        }
        return false;
    }

    public File findVmImage(String id) {
        File d = vmDir(id);
        File[] kids = d.listFiles();
        if (kids == null) return null;
        for (File k : kids) {
            String n = k.getName().toLowerCase();
            if (k.isFile() && k.length() > 1024 * 1024 && (n.endsWith(".qcow2") || n.endsWith(".img") || n.endsWith(".raw") || n.endsWith(".iso"))) {
                return k;
            }
        }
        return null;
    }

    /** Extract bundled QEMU binary, libs, firmware and romfiles into codeCacheDir. */
    public void ensureQemuInstalled(LogCallback cb) throws Exception {
        File ver = new File(qemuDir(), ".version");
        if (qemuBin().exists() && qemuBios().exists() && ver.exists()) {
            String v = readAll(ver).trim();
            if (QEMU_VERSION.equals(v)) {
                chmod755(qemuBin());
                return;
            }
        }
        if (cb != null) cb.onLog("Extracting QEMU runtime (first run)...");
        copyAssetTree("qemu", qemuDir(), cb);
        chmod755(qemuBin());
        writeFile(ver, QEMU_VERSION);
        if (cb != null) cb.onLog("QEMU ready: " + qemuBin().getAbsolutePath());
    }

    private void copyAssetTree(String assetPath, File dest, LogCallback cb) throws Exception {
        String[] names = ctx.getAssets().list(assetPath);
        if (names == null || names.length == 0) {
            throw new RuntimeException("No bundled assets at " + assetPath);
        }
        dest.mkdirs();
        for (String n : names) {
            String rel = assetPath + "/" + n;
            File out = new File(dest, n);
            String[] sub = ctx.getAssets().list(rel);
            if (sub != null && sub.length > 0) {
                copyAssetTree(rel, out, cb);
            } else {
                if (out.exists() && out.length() > 0) continue;
                copyAssetIfNeeded(rel, out);
            }
        }
    }

    public String[] qemuEnv() {
        return new String[] {
            "LD_LIBRARY_PATH=" + qemuLibDir().getAbsolutePath(),
            "TMPDIR=" + tmpDir().getAbsolutePath(),
            "HOME=" + qemuDir().getAbsolutePath(),
            "QEMU_AUDIO_DRV=none"
        };
    }

    /** Write a NoCloud cloud-init seed directory for QEMU vvfat drive (label CIDATA). */
    public File writeCloudSeed(String id, String user, String password) throws Exception {
        File dir = cidataDir(id);
        String userData = "#cloud-config\n" +
            "hostname: " + sanitize(id) + "\n" +
            "chpasswd:\n" +
            "  expire: false\n" +
            "  list: |\n" +
            "    " + user + ":" + password + "\n" +
            "ssh_pwauth: true\n" +
            "disable_root: false\n" +
            "runcmd:\n" +
            "  - [ sh, -c, 'sed -i \"s/^#?PermitRootLogin.*/PermitRootLogin yes/\" /etc/ssh/sshd_config || true' ]\n" +
            "  - [ sh, -c, 'systemctl enable serial-getty@ttyS0.service || true' ]\n" +
            "  - [ sh, -c, 'systemctl restart ssh || systemctl restart sshd || true' ]\n";
        writeFile(new File(dir, "user-data"), userData);
        writeFile(new File(dir, "meta-data"), "instance-id: freedroid-" + sanitize(id) + "\nlocal-hostname: " + sanitize(id) + "\n");
        return dir;
    }

    /** Resolve the latest URLs for distros whose images are versioned. */
    public String resolveQemuUrl(String marker, LogCallback cb) throws Exception {
        if (DistroCatalog.QEMU_ARCH_LATEST.equals(marker)) {
            String json = fetchText("https://api.github.com/repos/SuperGregM/archlinux-arm-lima/releases/latest", cb);
            // find browser_download_url containing "latest.qcow2.xz"
            String url = findJsonValue(json, "browser_download_url", "latest.qcow2.xz");
            if (url == null) throw new RuntimeException("Could not resolve latest Arch ARM QEMU image URL");
            return url;
        }
        if (DistroCatalog.QEMU_GENTOO_LATEST.equals(marker)) {
            String index = fetchText("https://distfiles.gentoo.org/releases/arm64/autobuilds/current-di-arm64-console/", cb);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("di-arm64-console-[0-9TZ]+\\.qcow2").matcher(index);
            String best = null;
            while (m.find()) if (best == null || m.group().compareTo(best) > 0) best = m.group();
            if (best == null) throw new RuntimeException("Could not resolve latest Gentoo arm64 QEMU image");
            return "https://distfiles.gentoo.org/releases/arm64/autobuilds/current-di-arm64-console/" + best;
        }
        return marker;
    }

    private String fetchText(String urlStr, LogCallback cb) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setInstanceFollowRedirects(true);
        conn.setConnectTimeout(25000);
        conn.setReadTimeout(30000);
        conn.setRequestProperty("User-Agent", "FreeDroidVM/1.0");
        BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), "UTF-8"));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = br.readLine()) != null) sb.append(line).append('\n');
        br.close();
        conn.disconnect();
        return sb.toString();
    }

    private String findJsonValue(String json, String key, String mustContain) {
        int pos = 0;
        String needle = "\"" + key + "\":";
        while ((pos = json.indexOf(needle, pos)) >= 0) {
            int a = json.indexOf('"', pos + needle.length());
            int b = json.indexOf('"', a + 1);
            if (a > 0 && b > a) {
                String val = json.substring(a + 1, b);
                if (val.contains(mustContain)) return val;
            }
            pos += needle.length();
        }
        return null;
    }

    /** True when the device CPU is 64-bit ARM (required for the bundled QEMU / PRoot binaries). */
    public static boolean isArm64() {
        for (String abi : Build.SUPPORTED_ABIS) {
            if ("arm64-v8a".equals(abi)) return true;
        }
        return false;
    }

    /**
     * Pure-Java decompression of a downloaded/imported VM image into the VM's own directory.
     * Works on every CPU architecture and supports xz, gz, bz2, zst, zip, lzma, zlib, tar
     * and uncompressed qcow2/raw/iso images (format detected from magic bytes).
     */
    public File prepareVmImage(String id, File archive, LogCallback cb) throws Exception {
        File dir = vmDir(id);
        String detected = UniversalDecompress.detect(archive);
        if (cb != null) {
            cb.onLog("Detected image format: " + detected + " (pure Java, architecture independent)");
        }
        UniversalDecompress.Progress progress = new UniversalDecompress.Progress() {
            @Override public void onProgress(int pct, String msg) {
                if (cb != null) cb.onProgress(pct, msg);
            }
        };

        File staged = new File(tmpDir(), "vm_stage_" + System.currentTimeMillis() + ".img");
        if (staged.exists()) staged.delete();
        try {
            UniversalDecompress.decompress(archive, staged, detected, progress);
            if (UniversalDecompress.unpackTarIfNeeded(staged, progress) && cb != null) {
                cb.onLog("Extracted disk image from tar archive");
            }
            String ext = UniversalDecompress.guessDiskExtension(staged);
            File target = new File(dir, "disk." + ext);
            if (target.exists()) target.delete();
            if (!staged.renameTo(target)) {
                try (InputStream a = new FileInputStream(staged); OutputStream b = new FileOutputStream(target)) {
                    byte[] buf = new byte[131072];
                    int n;
                    while ((n = a.read(buf)) >= 0) b.write(buf, 0, n);
                }
                staged.delete();
            }
            if (target.length() < 64 * 1024) {
                target.delete();
                throw new RuntimeException("Decompressed image is too small (" + target.length() + " bytes)");
            }
            if (cb != null) {
                cb.onLog("Image ready: " + target.getName() + " (" + humanSize(target.length()) + ", " + ext + ")");
            }
            archive.delete();
            return target;
        } catch (Throwable t) {
            staged.delete();
            throw t;
        }
    }

    /** Backwards-compatible pure-Java replacement for the old busybox-based unxz helper. */
    public File decompressXz(File in, LogCallback cb) throws Exception {
        File out = new File(in.getParentFile(), in.getName().replaceAll("(?i)\\.xz$", ""));
        if (out.exists() && out.length() > 1024 * 1024) return out;
        if (cb != null) cb.onLog("Decompressing " + in.getName() + " (pure Java)...");
        UniversalDecompress.Progress progress = new UniversalDecompress.Progress() {
            @Override public void onProgress(int pct, String msg) {
                if (cb != null) cb.onProgress(pct, msg);
            }
        };
        try {
            String fmt = UniversalDecompress.decompress(in, out, progress);
            if (UniversalDecompress.unpackTarIfNeeded(out, progress)) {
                // tar container unpacked in place; finalize extension below
            }
            String ext = UniversalDecompress.guessDiskExtension(out);
            File renamed = new File(out.getParentFile(), out.getName().replaceAll("\\.(img|raw|qcow2|iso)$", "") + "." + ext);
            if (!renamed.equals(out)) {
                if (renamed.exists()) renamed.delete();
                out.renameTo(renamed);
                out = renamed;
            }
            if (out.length() < 64 * 1024) {
                out.delete();
                throw new RuntimeException("Decompressed image is too small (" + out.length() + " bytes)");
            }
            in.delete();
            if (cb != null) cb.onLog("Decompressed " + fmt + " -> " + out.getName() + " (" + humanSize(out.length()) + ")");
            return out;
        } catch (Throwable t) {
            out.delete();
            throw t;
        }
    }

    /** Build QEMU argv for booting a real ARM64 virtual machine with VNC display. */
    public List<String> buildQemuCommand(String id, Distro d, int ramMb, int cpus) throws Exception {
        ensureQemuInstalled(null);
        File image = findVmImage(id);
        if (image == null) throw new RuntimeException("VM image not found for " + id);
        String fmt = image.getName().toLowerCase().endsWith(".qcow2") ? "qcow2" : "raw";

        List<String> cmd = new ArrayList<String>();
        cmd.add(qemuBin().getAbsolutePath());
        cmd.add("-L"); cmd.add(qemuPrefix().getAbsolutePath());
        cmd.add("-M"); cmd.add("virt");
        cmd.add("-cpu"); cmd.add("max");
        cmd.add("-machine"); cmd.add("accel=tcg");
        cmd.add("-m"); cmd.add(String.valueOf(ramMb));
        cmd.add("-smp"); cmd.add(String.valueOf(cpus));
        cmd.add("-bios"); cmd.add(qemuBios().getAbsolutePath());
        cmd.add("-display"); cmd.add("none");
        cmd.add("-vnc"); cmd.add("127.0.0.1:0");
        cmd.add("-k"); cmd.add("en-us");
        cmd.add("-device"); cmd.add("virtio-gpu-pci");
        cmd.add("-device"); cmd.add("usb-ehci");
        cmd.add("-device"); cmd.add("usb-kbd");
        cmd.add("-device"); cmd.add("usb-tablet");
        cmd.add("-drive"); cmd.add("file=" + image.getAbsolutePath() + ",format=" + fmt + ",if=virtio");
        if (d != null && d.qemuNeedsSeed) {
            File seed = writeCloudSeed(id, d.qemuUser, d.qemuPassword != null ? d.qemuPassword : "freedroid");
            cmd.add("-drive"); cmd.add("file=fat:" + seed.getAbsolutePath() + ",format=vvfat,if=virtio,label=CIDATA");
        }
        cmd.add("-netdev"); cmd.add("user,id=net0");
        cmd.add("-device"); cmd.add("virtio-net-pci,netdev=net0");
        cmd.add("-serial"); cmd.add("file:" + new File(vmDir(id), "serial.log").getAbsolutePath());
        cmd.add("-monitor"); cmd.add("none");
        return cmd;
    }
}
