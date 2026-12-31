package com.freedroid.vm;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Minimal ISO9660 reader: enough to locate and extract a file by path.
 * Supports basic directory records and Rock Ridge is not required for our targets.
 */
public class IsoUtils {

    public static class Entry {
        public String name;
        public int extentLba;
        public int size;
        public boolean isDir;
    }

    public static boolean extractFile(File iso, String targetPath, File out) throws Exception {
        RandomAccessFile raf = new RandomAccessFile(iso, "r");
        try {
            // Primary Volume Descriptor at sector 16 (2048 bytes/sector)
            raf.seek(16L * 2048);
            byte[] pvd = new byte[2048];
            raf.readFully(pvd);
            if (pvd[0] != 1 || pvd[1] != 'C' || pvd[2] != 'D' || pvd[3] != '0' || pvd[4] != '0' || pvd[5] != '1') {
                throw new IOException("Not a valid ISO9660 (missing PVD)");
            }
            // Root directory record at offset 156 in PVD, length 34
            byte[] rr = Arrays.copyOfRange(pvd, 156, 156 + 34);
            int rootExtent = le32(rr, 2);
            int rootSize = le32(rr, 10);

            String[] parts = normalizePath(targetPath).split("/");
            int dirExtent = rootExtent;
            int dirSize = rootSize;

            for (int i = 0; i < parts.length; i++) {
                String part = parts[i];
                boolean last = (i == parts.length - 1);
                List<Entry> entries = readDir(raf, dirExtent, dirSize);
                Entry found = null;
                for (Entry e : entries) {
                    if (e.name.equalsIgnoreCase(part) || e.name.equalsIgnoreCase(part + ";1") || stripVer(e.name).equalsIgnoreCase(part)) {
                        found = e;
                        break;
                    }
                }
                if (found == null) return false;
                if (last) {
                    if (found.isDir) return false;
                    copyExtent(raf, found.extentLba, found.size, out);
                    return true;
                } else {
                    if (!found.isDir) return false;
                    dirExtent = found.extentLba;
                    dirSize = found.size;
                }
            }
            return false;
        } finally {
            raf.close();
        }
    }

    public static List<String> listTopPaths(File iso, int max) throws Exception {
        List<String> out = new ArrayList<String>();
        RandomAccessFile raf = new RandomAccessFile(iso, "r");
        try {
            raf.seek(16L * 2048);
            byte[] pvd = new byte[2048];
            raf.readFully(pvd);
            if (pvd[0] != 1) throw new IOException("Not ISO9660");
            byte[] rr = Arrays.copyOfRange(pvd, 156, 156 + 34);
            int rootExtent = le32(rr, 2);
            int rootSize = le32(rr, 10);
            walk(raf, rootExtent, rootSize, "", out, max, 0);
        } finally {
            raf.close();
        }
        return out;
    }

    private static void walk(RandomAccessFile raf, int extent, int size, String prefix, List<String> out, int max, int depth) throws Exception {
        if (out.size() >= max || depth > 4) return;
        List<Entry> entries = readDir(raf, extent, size);
        for (Entry e : entries) {
            if (out.size() >= max) return;
            String name = stripVer(e.name);
            if (name.isEmpty() || name.equals(".") || name.equals("..")) continue;
            String path = prefix.isEmpty() ? name : (prefix + "/" + name);
            out.add((e.isDir ? "[D] " : "[F] ") + path + (e.isDir ? "" : " (" + e.size + ")"));
            if (e.isDir && depth < 3) {
                // only descend into likely dirs
                String l = name.toLowerCase();
                if (l.equals("live") || l.equals("casper") || l.equals("arch") || l.equals("liveos") || l.equals("images") || l.equals("squashfs") || depth < 1) {
                    walk(raf, e.extentLba, e.size, path, out, max, depth + 1);
                }
            }
        }
    }

    private static List<Entry> readDir(RandomAccessFile raf, int extent, int size) throws Exception {
        List<Entry> out = new ArrayList<Entry>();
        byte[] data = new byte[size];
        raf.seek((long) extent * 2048L);
        raf.readFully(data);
        int pos = 0;
        while (pos < data.length) {
            int len = data[pos] & 0xFF;
            if (len <= 0) {
                // move to next sector boundary
                int next = ((pos / 2048) + 1) * 2048;
                if (next <= pos) break;
                pos = next;
                continue;
            }
            if (pos + len > data.length) break;
            byte[] rec = Arrays.copyOfRange(data, pos, pos + len);
            int nameLen = rec[32] & 0xFF;
            if (nameLen > 0 && 33 + nameLen <= rec.length) {
                String name = new String(rec, 33, nameLen, "ISO-8859-1");
                int flags = rec[25] & 0xFF;
                boolean isDir = (flags & 0x02) != 0;
                // skip . and ..
                if (!(nameLen == 1 && (rec[33] == 0 || rec[33] == 1))) {
                    Entry e = new Entry();
                    e.name = name;
                    e.extentLba = le32(rec, 2);
                    e.size = le32(rec, 10);
                    e.isDir = isDir;
                    out.add(e);
                }
            }
            pos += len;
        }
        return out;
    }

    private static void copyExtent(RandomAccessFile raf, int extent, int size, File out) throws Exception {
        File parent = out.getParentFile();
        if (parent != null) parent.mkdirs();
        raf.seek((long) extent * 2048L);
        FileOutputStream fos = new FileOutputStream(out);
        byte[] buf = new byte[65536];
        int remaining = size;
        while (remaining > 0) {
            int toRead = Math.min(buf.length, remaining);
            int n = raf.read(buf, 0, toRead);
            if (n < 0) break;
            fos.write(buf, 0, n);
            remaining -= n;
        }
        fos.close();
    }

    private static int le32(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8) | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }

    private static String normalizePath(String p) {
        String s = p.trim();
        while (s.startsWith("/")) s = s.substring(1);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    private static String stripVer(String name) {
        int i = name.indexOf(';');
        if (i >= 0) return name.substring(0, i);
        return name;
    }
}
