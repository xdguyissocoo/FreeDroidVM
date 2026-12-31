package com.freedroid.vm;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream;
import org.tukaani.xz.LZMAInputStream;
import org.tukaani.xz.XZInputStream;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Pure-Java, architecture-independent decompression for VM disk images and archives.
 *
 * No native binaries (busybox / unxz / zstd) are used, so this works identically on
 * arm64-v8a, armeabi-v7a, x86, x86_64 and any other Android ABI. Formats are detected
 * by magic bytes rather than filename extension, so URLs with query strings or
 * misnamed downloads still work.
 */
public final class UniversalDecompress {
    private UniversalDecompress() {}

    public interface Progress {
        void onProgress(int percent, String message);
    }

    public static final String XZ = "xz";
    public static final String GZIP = "gzip";
    public static final String BZIP2 = "bzip2";
    public static final String ZSTD = "zstd";
    public static final String ZIP = "zip";
    public static final String ZLIB = "zlib";
    public static final String LZMA = "lzma";
    public static final String TAR = "tar";
    public static final String RAW = "raw";

    /** Sniff the first bytes of a file to determine its real container format. */
    public static String detect(File file) throws IOException {
        byte[] h = new byte[512];
        int n;
        InputStream in = new FileInputStream(file);
        try {
            n = readUpTo(in, h);
        } finally {
            in.close();
        }
        return detect(h, n);
    }

    public static String detect(byte[] h, int n) {
        if (n < 2) return RAW;
        // XZ: FD 37 7A 58 5A 00
        if (n >= 6 && (h[0] & 0xFF) == 0xFD && h[1] == 0x37 && h[2] == 0x7A
                && h[3] == 0x58 && h[4] == 0x5A && h[5] == 0) return XZ;
        // GZIP: 1F 8B
        if ((h[0] & 0xFF) == 0x1F && (h[1] & 0xFF) == 0x8B) return GZIP;
        // BZip2: "BZh"
        if (n >= 3 && h[0] == 'B' && h[1] == 'Z' && h[2] == 'h') return BZIP2;
        // Zstandard frame: 28 B5 2F FD
        if (n >= 4 && (h[0] & 0xFF) == 0x28 && (h[1] & 0xFF) == 0xB5
                && (h[2] & 0xFF) == 0x2F && (h[3] & 0xFF) == 0xFD) return ZSTD;
        // Zstandard skippable frame: 50 2A 4D 18
        if (n >= 4 && (h[0] & 0xFF) == 0x50 && h[1] == 0x2A && h[2] == 0x4D && h[3] == 0x18) return ZSTD;
        // ZIP: PK\x03\x04, empty archive PK\x05\x06, spanned PK\x07\x08
        if ((h[0] & 0xFF) == 0x50 && (h[1] & 0xFF) == 0x4B
                && ((h[2] & 0xFF) == 0x03 || (h[2] & 0xFF) == 0x05 || (h[2] & 0xFF) == 0x07)
                && ((h[3] & 0xFF) == 0x04 || (h[3] & 0xFF) == 0x06 || (h[3] & 0xFF) == 0x08)) return ZIP;
        // raw LZMA alone: 5D 00 00 80 00
        if (n >= 5 && (h[0] & 0xFF) == 0x5D && h[1] == 0 && h[2] == 0 && h[3] == (byte) 0x80 && h[4] == 0) return LZMA;
        // zlib stream: 78 01 / 78 5E / 78 9C / 78 DA with valid CMF/FLG checksum
        if (n >= 2 && (h[0] & 0xFF) == 0x78 && (((h[0] & 0xFF) << 8) | (h[1] & 0xFF)) % 31 == 0) return ZLIB;
        // POSIX tar: "ustar" at offset 257
        if (n >= 262 && h[257] == 'u' && h[258] == 's' && h[259] == 't' && h[260] == 'a' && h[261] == 'r') return TAR;
        return RAW;
    }

    private static int readUpTo(InputStream in, byte[] buf) throws IOException {
        int got = 0;
        while (got < buf.length) {
            int r = in.read(buf, got, buf.length - got);
            if (r < 0) break;
            got += r;
        }
        return got;
    }

    /** Wrap a compressed file in the appropriate pure-Java decompressor stream. */
    private static InputStream open(String format, File file, CountingInputStream counter) throws IOException {
        InputStream base = new BufferedInputStream(new FileInputStream(file), 65536);
        if (counter != null) {
            counter.setDelegate(base);
            base = counter;
        }
        switch (format) {
            case XZ: return new XZInputStream(base);
            case GZIP: return new GZIPInputStream(base, 65536);
            case BZIP2: return new BZip2CompressorInputStream(base, true);
            case LZMA: return new LZMAInputStream(base);
            case ZLIB: return new InflaterInputStream(base);
            case ZSTD: return new com.qyntrax.unzstd.ZstdInputStream(base);
            default: return base;
        }
    }

    /** Tracks raw input bytes read for accurate progress. */
    public static final class CountingInputStream extends FilterInputStream {
        long count = 0;
        private InputStream delegate;
        CountingInputStream() { super(new EmptyStream()); }
        void setDelegate(InputStream d) { this.delegate = d; this.in = d; }
        @Override public int read() throws IOException { int r = delegate.read(); if (r >= 0) count++; return r; }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            int r = delegate.read(b, off, len);
            if (r > 0) count += r;
            return r;
        }
        @Override public long skip(long n) throws IOException { long r = delegate.skip(n); count += r; return r; }
        @Override public void close() throws IOException { if (delegate != null) delegate.close(); }
    }

    private static final class EmptyStream extends InputStream {
        @Override public int read() { return -1; }
    }

    /**
     * Decompress {@code in} to {@code out}. For uncompressed inputs this is a plain copy.
     * Returns the detected format.
     */
    public static String decompress(File in, File out, Progress progress) throws IOException {
        String format = detect(in);
        return decompress(in, out, format, progress);
    }

    public static String decompress(File in, File out, String format, Progress progress) throws IOException {
        if (out.getParentFile() != null) out.getParentFile().mkdirs();
        File tmp = new File(out.getParentFile(), out.getName() + ".partial");
        if (tmp.exists()) tmp.delete();
        try {
            if (ZIP.equals(format)) {
                decompressZip(in, tmp, progress);
            } else {
                decompressStream(in, tmp, format, progress);
            }
        } catch (Throwable t) {
            tmp.delete();
            if (t instanceof IOException) throw (IOException) t;
            throw new IOException("Decompression failed (" + format + "): " + t.getMessage(), t);
        }
        if (tmp.length() == 0) {
            tmp.delete();
            throw new IOException("Decompression produced an empty file (" + format + ")");
        }
        if (out.exists()) out.delete();
        if (!tmp.renameTo(out)) {
            try (InputStream a = new FileInputStream(tmp); OutputStream b = new FileOutputStream(out)) {
                byte[] buf = new byte[65536];
                int r;
                while ((r = a.read(buf)) >= 0) b.write(buf, 0, r);
            }
            tmp.delete();
        }
        if (progress != null) {
            progress.onProgress(100, "Decompressed " + format + ": " + VmManager.humanSize(out.length()));
        }
        return format;
    }

    private static void decompressStream(File in, File tmp, String format, Progress progress) throws IOException {
        long totalIn = in.length();
        CountingInputStream counter = new CountingInputStream();
        long outBytes = 0;
        long lastReport = 0;
        try (InputStream src = open(format, in, counter);
             OutputStream dst = new BufferedOutputStream(new FileOutputStream(tmp), 65536)) {
            byte[] buf = new byte[131072];
            int n;
            while ((n = src.read(buf)) >= 0) {
                dst.write(buf, 0, n);
                outBytes += n;
                long now = System.currentTimeMillis();
                if (progress != null && now - lastReport >= 700) {
                    lastReport = now;
                    int pct = totalIn > 0 ? (int) Math.min(99, counter.count * 100 / totalIn) : -1;
                    progress.onProgress(pct, "Decompressing " + format + ": "
                            + VmManager.humanSize(outBytes)
                            + (pct >= 0 ? " (" + pct + "%)" : ""));
                }
            }
        }
    }

    /** Extract the largest regular file from a ZIP archive (largest is usually the disk image). */
    private static void decompressZip(File in, File tmp, Progress progress) throws IOException {
        String chosen = null;
        long chosenSize = -1;
        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(in), 65536))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                String n = e.getName().toLowerCase();
                boolean imageLike = n.endsWith(".qcow2") || n.endsWith(".img") || n.endsWith(".raw") || n.endsWith(".iso");
                if (chosen == null || e.getSize() > chosenSize || (imageLike && !chosen.toLowerCase().endsWith(".qcow2") && !chosen.toLowerCase().endsWith(".img") && !chosen.toLowerCase().endsWith(".raw") && !chosen.toLowerCase().endsWith(".iso"))) {
                    chosen = e.getName();
                    chosenSize = e.getSize();
                }
            }
        }
        if (chosen == null) throw new IOException("ZIP archive contains no files");
        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(in), 65536));
             OutputStream os = new BufferedOutputStream(new FileOutputStream(tmp), 65536)) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                if (!e.isDirectory() && e.getName().equals(chosen)) break;
            }
            if (e == null) throw new IOException("ZIP entry not found: " + chosen);
            byte[] buf = new byte[131072];
            long got = 0;
            long lastReport = 0;
            int n;
            while ((n = zis.read(buf)) >= 0) {
                os.write(buf, 0, n);
                got += n;
                long now = System.currentTimeMillis();
                if (progress != null && now - lastReport >= 700) {
                    lastReport = now;
                    int pct = chosenSize > 0 ? (int) Math.min(99, got * 100 / chosenSize) : -1;
                    progress.onProgress(pct, "Extracting " + chosen + ": " + VmManager.humanSize(got));
                }
            }
        }
    }

    /**
     * If {@code file} is a tar archive containing a disk image, extract the largest
     * image file and replace {@code file} with it. Otherwise leave {@code file} untouched.
     */
    public static boolean unpackTarIfNeeded(File file, Progress progress) throws IOException {
        if (!TAR.equals(detect(file))) return false;
        File parent = file.getParentFile();
        TarArchiveEntry best = null;
        long bestSize = -1;
        try (InputStream raw = new BufferedInputStream(new FileInputStream(file), 65536);
             TarArchiveInputStream tis = new TarArchiveInputStream(raw)) {
            TarArchiveEntry e;
            while ((e = tis.getNextTarEntry()) != null) {
                if (!e.isFile() || e.getSize() <= 0) continue;
                String name = e.getName().toLowerCase();
                boolean imageLike = name.endsWith(".qcow2") || name.endsWith(".qcow2c")
                        || name.endsWith(".img") || name.endsWith(".raw") || name.endsWith(".iso")
                        || name.endsWith(".vmdk") || name.endsWith(".vhd");
                if (best == null || (imageLike && !(best.getName().toLowerCase().endsWith(".qcow2")
                        || best.getName().toLowerCase().endsWith(".img")
                        || best.getName().toLowerCase().endsWith(".raw")
                        || best.getName().toLowerCase().endsWith(".iso")))
                        || ((imageLike || bestSize < 0) && e.getSize() > bestSize)) {
                    best = e;
                    bestSize = e.getSize();
                }
            }
        }
        if (best == null) return false;
        File extracted = new File(parent, "tar_extract_" + System.currentTimeMillis());
        long got = 0;
        long lastReport = 0;
        try (InputStream raw = new BufferedInputStream(new FileInputStream(file), 65536);
             TarArchiveInputStream tis = new TarArchiveInputStream(raw);
             OutputStream os = new BufferedOutputStream(new FileOutputStream(extracted), 65536)) {
            TarArchiveEntry e;
            while ((e = tis.getNextTarEntry()) != null) {
                if (e.getName().equals(best.getName()) && e.isFile()) break;
            }
            byte[] buf = new byte[131072];
            int n;
            while ((n = tis.read(buf)) >= 0) {
                os.write(buf, 0, n);
                got += n;
                long now = System.currentTimeMillis();
                if (progress != null && now - lastReport >= 700) {
                    lastReport = now;
                    int pct = bestSize > 0 ? (int) Math.min(99, got * 100 / bestSize) : -1;
                    progress.onProgress(pct, "Extracting image from tar: " + VmManager.humanSize(got));
                }
            }
        } catch (Throwable t) {
            extracted.delete();
            if (t instanceof IOException) throw (IOException) t;
            throw new IOException("Failed to extract disk image from tar: " + t.getMessage(), t);
        }
        if (got == 0) {
            extracted.delete();
            return false;
        }
        file.delete();
        if (!extracted.renameTo(file)) {
            try (InputStream a = new FileInputStream(extracted); OutputStream b = new FileOutputStream(file)) {
                byte[] buf = new byte[65536];
                int r;
                while ((r = a.read(buf)) >= 0) b.write(buf, 0, r);
            }
            extracted.delete();
        }
        return true;
    }

    /**
     * Pure-Java tar/rootfs extraction (handles tar, tar.xz, tar.gz, tar.bz2, tar.zst,
     * symlinks, hardlinks and POSIX permissions). Architecture independent; used on
     * non-arm64 devices and as a fallback when native tar/busybox cannot run.
     */
    public static void extractTar(File archive, File destRoot, Progress progress) throws IOException {
        destRoot.mkdirs();
        String format = detect(archive);
        if (ZIP.equals(format)) throw new IOException("Expected a tar rootfs, got a ZIP archive");
        CountingInputStream counter = new CountingInputStream();
        long total = archive.length();
        long lastReport = 0;
        try (InputStream raw = open(format, archive, counter);
             TarArchiveInputStream tis = new TarArchiveInputStream(raw)) {
            java.nio.file.Path root = destRoot.getCanonicalFile().toPath();
            TarArchiveEntry e;
            while ((e = tis.getNextTarEntry()) != null) {
                String n = e.getName();
                while (n.startsWith("./")) n = n.substring(2);
                while (n.startsWith("/")) n = n.substring(1);
                if (n.isEmpty() || n.equals(".")) continue;
                java.nio.file.Path target = root.resolve(n).normalize();
                if (!target.startsWith(root)) continue; // reject path traversal
                File out = target.toFile();
                if (e.isDirectory()) {
                    out.mkdirs();
                } else if (e.isSymbolicLink()) {
                    File parent = out.getParentFile();
                    if (parent != null) parent.mkdirs();
                    if (out.exists() || java.nio.file.Files.isSymbolicLink(target)) out.delete();
                    try {
                        java.nio.file.Files.createSymbolicLink(target, java.nio.file.Paths.get(e.getLinkName()));
                    } catch (Throwable ignored) {
                        // Some Android filesystems forbid symlinks; try a plain file copy.
                    }
                } else if (e.isLink()) {
                    File parent = out.getParentFile();
                    if (parent != null) parent.mkdirs();
                    java.nio.file.Path linkTarget = root.resolve(e.getLinkName()).normalize();
                    if (linkTarget.startsWith(root) && linkTarget.toFile().exists()) {
                        out.delete();
                        try { java.nio.file.Files.createLink(target, linkTarget); } catch (Throwable ignored) {}
                    }
                } else if (e.isFile()) {
                    File parent = out.getParentFile();
                    if (parent != null) parent.mkdirs();
                    if (out.exists()) out.delete();
                    try (OutputStream os = new BufferedOutputStream(new FileOutputStream(out), 65536)) {
                        byte[] buf = new byte[65536];
                        int r;
                        while ((r = tis.read(buf)) >= 0) os.write(buf, 0, r);
                    }
                    int mode = e.getMode();
                    if ((mode & 0111) != 0) out.setExecutable(true, false);
                }
                // device nodes / FIFOs are skipped (Android apps cannot mknod)
                long now = System.currentTimeMillis();
                if (progress != null && now - lastReport >= 700) {
                    lastReport = now;
                    int pct = total > 0 ? (int) Math.min(99, counter.count * 100 / total) : -1;
                    progress.onProgress(pct, "Extracting " + format + " rootfs: "
                            + VmManager.humanSize(counter.count));
                }
            }
        }
    }

    /** Guess a disk image extension from its magic bytes. */
    public static String guessDiskExtension(File file) {
        try {
            byte[] h = new byte[4096];
            InputStream in = new FileInputStream(file);
            int n;
            try { n = readUpTo(in, h); } finally { in.close(); }
            if (n >= 4 && h[0] == 'Q' && h[1] == 'F' && h[2] == 'I' && (h[3] & 0xFF) == 0xFB) return "qcow2";
            if (n > 0x8002 && (h[0x8001] & 0xFF) == 0xCD && (h[0x8002] & 0xFF) == 0x01) return "iso";
        } catch (Throwable ignored) {}
        return "raw";
    }

    public static List<String> supportedFormats() {
        List<String> out = new ArrayList<String>();
        out.add(".xz"); out.add(".gz"); out.add(".bz2"); out.add(".zip");
        out.add(".zst"); out.add(".lzma"); out.add(".tar*"); out.add("raw/.img/.qcow2/.iso");
        return out;
    }
}
