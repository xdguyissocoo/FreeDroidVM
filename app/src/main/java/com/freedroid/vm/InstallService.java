package com.freedroid.vm;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

public class InstallService extends Service {
    public static final String ACTION_START_DISTRO = "com.freedroid.vm.action.INSTALL_DISTRO";
    public static final String ACTION_START_VM = "com.freedroid.vm.action.INSTALL_VM";
    public static final String ACTION_START_IMPORT = "com.freedroid.vm.action.IMPORT";
    public static final String ACTION_IMPORT_VM = "com.freedroid.vm.action.IMPORT_VM";
    public static final String ACTION_CANCEL = "com.freedroid.vm.action.CANCEL";
    public static final String EXTRA_DISTRO_ID = "distro_id";
    public static final String EXTRA_NAME = "name";
    public static final String EXTRA_URI = "uri";
    public static final String EXTRA_DISPLAY = "display";

    public static final String BROADCAST_PROGRESS = "com.freedroid.vm.INSTALL_PROGRESS";
    public static final String EXTRA_MSG = "msg";
    public static final String EXTRA_PERCENT = "percent";
    public static final String EXTRA_LOG = "log";
    public static final String EXTRA_DONE = "done";
    public static final String EXTRA_OK = "ok";

    private static final String CHANNEL_ID = "freedroidvm_install";
    private static final int NOTIF_ID = 1001;

    private volatile boolean running = false;
    private volatile boolean cancelRequested = false;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    public static volatile String lastLog = "";
    public static volatile String lastMsg = "";
    public static volatile int lastPercent = -1;
    public static volatile boolean lastDone = false;
    public static volatile boolean lastOk = false;
    public static volatile boolean isRunning = false;

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_NOT_STICKY;
        String action = intent.getAction();
        if (ACTION_CANCEL.equals(action)) {
            cancelRequested = true;
            appendLog("Cancel requested...");
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (running) {
            appendLog("Install already running.");
            return START_NOT_STICKY;
        }
        if (ACTION_START_DISTRO.equals(action)) {
            final String distroId = intent.getStringExtra(EXTRA_DISTRO_ID);
            startForegroundWithNotif("Preparing install...");
            running = true; isRunning = true; cancelRequested = false; lastDone = false;
            new Thread(() -> runDistroInstall(distroId), "fdvm-install").start();
        } else if (ACTION_START_VM.equals(action)) {
            final String distroId = intent.getStringExtra(EXTRA_DISTRO_ID);
            startForegroundWithNotif("Preparing QEMU VM image...");
            running = true; isRunning = true; cancelRequested = false; lastDone = false;
            new Thread(() -> runVmInstall(distroId), "fdvm-vm").start();
        } else if (ACTION_IMPORT_VM.equals(action)) {
            final String id = intent.getStringExtra(EXTRA_DISTRO_ID);
            final String name = intent.getStringExtra(EXTRA_NAME);
            final String uriStr = intent.getStringExtra(EXTRA_URI);
            final String display = intent.getStringExtra(EXTRA_DISPLAY);
            startForegroundWithNotif("Importing VM disk image...");
            running = true; isRunning = true; cancelRequested = false; lastDone = false;
            new Thread(() -> runVmImport(id, name, uriStr, display), "fdvm-vm-import").start();
        } else if (ACTION_START_IMPORT.equals(action)) {
            final String id = intent.getStringExtra(EXTRA_DISTRO_ID);
            final String name = intent.getStringExtra(EXTRA_NAME);
            final String uriStr = intent.getStringExtra(EXTRA_URI);
            final String display = intent.getStringExtra(EXTRA_DISPLAY);
            startForegroundWithNotif("Preparing import...");
            running = true; isRunning = true; cancelRequested = false; lastDone = false;
            new Thread(() -> runImport(id, name, uriStr, display), "fdvm-import").start();
        }
        return START_STICKY;
    }

    private void startForegroundWithNotif(String text) {
        Notification n = buildNotif(text, -1, true);
        startForeground(NOTIF_ID, n);
        acquireLocks();
    }

    private void acquireLocks() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FreeDroidVM:Install");
            wakeLock.acquire(3 * 60 * 60 * 1000L); // 3h safety cap
        } catch (Throwable ignored) {}
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "FreeDroidVM:Install");
            wifiLock.acquire();
        } catch (Throwable ignored) {}
    }

    private void releaseLocks() {
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Throwable ignored) {}
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Throwable ignored) {}
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Distro installs", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Shows progress while installing a Linux distro");
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotif(String text, int percent, boolean ongoing) {
        Intent open = new Intent(this, InstallActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) b = new Notification.Builder(this, CHANNEL_ID);
        else b = new Notification.Builder(this);
        b.setContentTitle("FreeDroidVM")
         .setContentText(text)
         .setSmallIcon(android.R.drawable.stat_sys_download)
         .setContentIntent(pi)
         .setOngoing(ongoing)
         .setOnlyAlertOnce(true);
        if (percent >= 0) b.setProgress(100, percent, false);
        else if (ongoing) b.setProgress(0, 0, true);
        return b.build();
    }

    private void updateNotif(String text, int percent, boolean ongoing) {
        lastMsg = text; lastPercent = percent;
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        nm.notify(NOTIF_ID, buildNotif(text, percent, ongoing));
        broadcast(text, percent, null, false, false);
    }

    private void appendLog(String line) {
        String s = lastLog;
        if (s == null) s = "";
        if (s.length() > 12000) s = s.substring(s.length() - 8000);
        lastLog = s + line + "\n";
        broadcast(lastMsg, lastPercent, line, false, false);
    }

    private void broadcast(String msg, int percent, String logLine, boolean done, boolean ok) {
        Intent i = new Intent(BROADCAST_PROGRESS);
        i.setPackage(getPackageName());
        i.putExtra(EXTRA_MSG, msg);
        i.putExtra(EXTRA_PERCENT, percent);
        if (logLine != null) i.putExtra(EXTRA_LOG, logLine);
        i.putExtra(EXTRA_DONE, done);
        i.putExtra(EXTRA_OK, ok);
        sendBroadcast(i);
    }

    private VmManager.LogCallback cb() {
        return new VmManager.LogCallback() {
            @Override public void onLog(String line) { appendLog(line); }
            @Override public void onProgress(int percent, String msg) { updateNotif(msg, percent, true); }
            @Override public void onDone(boolean ok, String msg) { appendLog(msg); }
        };
    }

    private void finishRun(boolean ok, String msg) {
        lastDone = true; lastOk = ok; lastMsg = msg; isRunning = false; running = false;
        releaseLocks();
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) b = new Notification.Builder(this, CHANNEL_ID);
        else b = new Notification.Builder(this);
        Intent open = new Intent(this, ok ? MainActivity.class : InstallActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 1, open, PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
        b.setContentTitle("FreeDroidVM")
         .setContentText(msg)
         .setSmallIcon(ok ? android.R.drawable.stat_sys_download_done : android.R.drawable.stat_notify_error)
         .setContentIntent(pi)
         .setAutoCancel(true)
         .setOngoing(false);
        nm.notify(NOTIF_ID + 1, b.build());
        broadcast(msg, 100, null, true, ok);
        stopForeground(true);
        stopSelf();
    }

    private void runDistroInstall(String distroId) {
        VmManager dm = new VmManager(this);
        Distro d = DistroCatalog.byId(distroId);
        if (d == null) { finishRun(false, "Unknown distro: " + distroId); return; }
        lastLog = "";
        appendLog("==> Installing " + d.name);
        appendLog("Target: " + dm.rootfsDir(d.id).getAbsolutePath());
        File archive = null;
        try {
            dm.ensureProotInstalled(cb());
            File root = dm.rootfsDir(d.id);
            if (root.exists()) dm.deleteRecursive(root);
            root.mkdirs();

            String url = d.prootUrl;
            if ("GENTOO_LATEST".equals(url)) {
                updateNotif("Resolving latest Gentoo stage3...", -1, true);
                url = dm.resolveGentooUrl(cb());
            }
            appendLog("Source: " + url);

            String fileName = url.substring(url.lastIndexOf('/') + 1);
            if (fileName.isEmpty() || !fileName.contains(".")) fileName = d.id + ".tar.gz";
            archive = new File(dm.tmpDir(), fileName);
            if (archive.exists()) archive.delete();

            dm.downloadToFile(url, archive, cb());
            if (cancelRequested) throw new RuntimeException("Cancelled");

            updateNotif("Extracting rootfs...", -1, true);
            dm.extractArchive(archive, root, cb());

            updateNotif("Configuring...", -1, true);
            dm.setupDistro(d.id, d.name, cb());

            try { if (archive.exists()) archive.delete(); } catch (Throwable ignored) {}
            appendLog("==> DONE. " + d.name + " is ready.");
            finishRun(true, d.name + " installed");
        } catch (Throwable t) {
            final String msg = (t.getMessage() != null && !t.getMessage().isEmpty()) ? t.getMessage() : t.toString();
            appendLog("ERROR: " + msg);
            try { if (archive != null && archive.exists()) archive.delete(); } catch (Throwable ignored) {}
            try { dm.deleteRecursive(dm.distroDir(d.id)); } catch (Throwable ignored) {}
            finishRun(false, "Install failed: " + msg);
        }
    }

    private void runImport(String id, String name, String uriStr, String displayName) {
        VmManager dm = new VmManager(this);
        lastLog = "";
        appendLog("==> Importing custom image: " + name);
        File archive = null;
        try {
            dm.ensureProotInstalled(cb());
            File root = dm.rootfsDir(id);
            if (root.exists()) dm.deleteRecursive(root);
            root.mkdirs();

            Uri uri = Uri.parse(uriStr);
            String fname = displayName != null ? displayName : ("import-" + System.currentTimeMillis());
            archive = new File(dm.tmpDir(), fname);
            if (archive.exists()) archive.delete();

            appendLog("Copying file into app storage...");
            updateNotif("Copying selected file...", -1, true);
            InputStream in = getContentResolver().openInputStream(uri);
            if (in == null) throw new RuntimeException("Could not open selected file");
            FileOutputStream os = new FileOutputStream(archive);
            byte[] buf = new byte[65536];
            long got = 0; int n; long last = System.currentTimeMillis();
            while ((n = in.read(buf)) >= 0) {
                os.write(buf, 0, n);
                got += n;
                long now = System.currentTimeMillis();
                if (now - last > 800) { last = now; updateNotif("Copying: " + VmManager.humanSize(got), -1, true); }
            }
            os.close(); in.close();
            appendLog("Copied: " + VmManager.humanSize(got));

            updateNotif("Extracting...", -1, true);
            dm.extractArchive(archive, root, cb());

            updateNotif("Configuring...", -1, true);
            dm.setupDistro(id, name, cb());

            try { if (archive.exists()) archive.delete(); } catch (Throwable ignored) {}
            appendLog("==> DONE. " + name + " is ready.");
            finishRun(true, name + " imported");
        } catch (Throwable t) {
            final String msg = (t.getMessage() != null && !t.getMessage().isEmpty()) ? t.getMessage() : t.toString();
            appendLog("ERROR: " + msg);
            try { if (archive != null && archive.exists()) archive.delete(); } catch (Throwable ignored) {}
            try { dm.deleteRecursive(dm.distroDir(id)); } catch (Throwable ignored) {}
            finishRun(false, "Import failed: " + msg);
        }
    }

    private void runVmInstall(String distroId) {
        VmManager dm = new VmManager(this);
        Distro d = DistroCatalog.byId(distroId);
        if (d == null) { finishRun(false, "Unknown distro: " + distroId); return; }
        lastLog = "";
        appendLog("==> Downloading QEMU VM image for " + d.name);
        File archive = null;
        try {
            dm.ensureQemuInstalled(cb());
            File dir = dm.vmDir(d.id);
            File existing = dm.findVmImage(d.id);
            if (existing != null) {
                appendLog("VM image already present: " + existing.getName());
                finishRun(true, d.name + " VM ready");
                return;
            }
            String url = dm.resolveQemuUrl(d.qemuUrl, cb());
            appendLog("Source: " + url);
            String fname = url.substring(url.lastIndexOf('/') + 1);
            if (fname.isEmpty() || !fname.contains(".")) fname = d.id + ".qcow2";
            archive = new File(dm.tmpDir(), fname);
            if (archive.exists()) archive.delete();
            dm.downloadToFile(url, archive, cb());
            if (cancelRequested) throw new RuntimeException("Cancelled");

            File target;
            if (fname.toLowerCase().endsWith(".xz")) {
                target = dm.decompressXz(archive, cb());
            } else {
                target = new File(dir, "disk." + d.qemuFormat);
                if (target.exists()) target.delete();
                if (!archive.renameTo(target)) {
                    java.io.FileInputStream in = new java.io.FileInputStream(archive);
                    java.io.FileOutputStream out = new java.io.FileOutputStream(target);
                    byte[] buf = new byte[65536]; int n;
                    while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
                    out.close(); in.close(); archive.delete();
                }
            }
            if (d.qemuNeedsSeed) {
                dm.writeCloudSeed(d.id, d.qemuUser, d.qemuPassword != null ? d.qemuPassword : "freedroid");
                appendLog("Cloud-init seed written. Login: " + d.qemuUser + " / " + d.qemuPassword);
            } else {
                appendLog("Login: root (no password)");
            }
            appendLog("==> DONE. " + d.name + " QEMU VM image ready (" + VmManager.humanSize(target.length()) + ").");
            finishRun(true, d.name + " VM ready");
        } catch (Throwable t) {
            final String msg = (t.getMessage() != null && !t.getMessage().isEmpty()) ? t.getMessage() : t.toString();
            appendLog("ERROR: " + msg);
            try { if (archive != null && archive.exists()) archive.delete(); } catch (Throwable ignored) {}
            finishRun(false, "VM download failed: " + msg);
        }
    }

    private void runVmImport(String id, String name, String uriStr, String displayName) {
        VmManager dm = new VmManager(this);
        lastLog = "";
        appendLog("==> Importing VM disk image: " + name);
        File archive = null;
        try {
            dm.ensureQemuInstalled(null);
            String fname = displayName != null ? displayName : ("vm-" + System.currentTimeMillis() + ".qcow2");
            String lower = fname.toLowerCase();
            String ext = "qcow2";
            if (lower.endsWith(".img") || lower.endsWith(".raw")) ext = "raw";
            else if (lower.endsWith(".iso")) ext = "iso";
            else if (lower.endsWith(".qcow2.xz") || lower.endsWith(".img.xz")) {
                ext = lower.endsWith(".qcow2.xz") ? "qcow2" : "raw";
            }
            archive = new File(dm.tmpDir(), VmManager.sanitize(fname));
            if (archive.exists()) archive.delete();
            appendLog("Copying selected file into app storage...");
            InputStream in = getContentResolver().openInputStream(Uri.parse(uriStr));
            if (in == null) throw new RuntimeException("Could not open selected file");
            java.io.FileOutputStream os = new java.io.FileOutputStream(archive);
            byte[] buf = new byte[65536]; long got = 0; int n; long last = System.currentTimeMillis();
            while ((n = in.read(buf)) >= 0) {
                os.write(buf, 0, n); got += n;
                long now = System.currentTimeMillis();
                if (now - last > 800) { last = now; updateNotif("Copying: " + VmManager.humanSize(got), -1, true); }
            }
            os.close(); in.close();
            File target;
            if (lower.endsWith(".xz")) {
                target = dm.decompressXz(archive, cb());
            } else {
                target = new File(dm.vmDir(id), "disk." + ext);
                if (target.exists()) target.delete();
                if (!archive.renameTo(target)) {
                    java.io.FileInputStream fi = new java.io.FileInputStream(archive);
                    java.io.FileOutputStream fo = new java.io.FileOutputStream(target);
                    while ((n = fi.read(buf)) >= 0) fo.write(buf, 0, n);
                    fo.close(); fi.close(); archive.delete();
                }
            }
            appendLog("==> DONE. Imported " + VmManager.humanSize(target.length()) + " as " + name + ".");
            finishRun(true, name + " imported");
        } catch (Throwable t) {
            final String msg = (t.getMessage() != null && !t.getMessage().isEmpty()) ? t.getMessage() : t.toString();
            appendLog("ERROR: " + msg);
            try { if (archive != null && archive.exists()) archive.delete(); } catch (Throwable ignored) {}
            finishRun(false, "Import failed: " + msg);
        }
    }
}
