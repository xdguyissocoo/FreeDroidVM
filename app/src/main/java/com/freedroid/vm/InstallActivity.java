package com.freedroid.vm;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

public class InstallActivity extends Activity {
    private static final int REQ_PICK_FILE = 1001;
    private static final int REQ_NOTIF = 1002;

    private VmManager dm;
    private RadioGroup engineGroup;
    private RadioGroup group;
    private LinearLayout customBox;
    private TextView customPath;
    private TextView modeHint;
    private EditText customName;
    private Button btnInstall;
    private ProgressBar progress;
    private TextView progressText;
    private TextView logText;

    private Uri pickedUri = null;
    private String pickedDisplayName = null;
    private volatile boolean installing = false;

    private final BroadcastReceiver recv = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            if (!InstallService.BROADCAST_PROGRESS.equals(intent.getAction())) return;
            String msg = intent.getStringExtra(InstallService.EXTRA_MSG);
            int pct = intent.getIntExtra(InstallService.EXTRA_PERCENT, -1);
            String log = intent.getStringExtra(InstallService.EXTRA_LOG);
            boolean done = intent.getBooleanExtra(InstallService.EXTRA_DONE, false);
            if (log != null) appendLogLocal(log);
            if (msg != null) {
                if (pct >= 0) {
                    progress.setIndeterminate(false);
                    progress.setProgress(Math.max(0, Math.min(100, pct)));
                } else {
                    progress.setIndeterminate(true);
                }
                progressText.setText(msg);
            }
            if (done) {
                installing = false;
                btnInstall.setEnabled(true);
                progress.setIndeterminate(false);
                Toast.makeText(InstallActivity.this, msg, Toast.LENGTH_LONG).show();
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_install);
        dm = new VmManager(this);

        engineGroup = findViewById(R.id.engine_group);
        modeHint = findViewById(R.id.mode_hint);
        group = findViewById(R.id.distro_group);
        customBox = findViewById(R.id.custom_box);
        customPath = findViewById(R.id.custom_path);
        customName = findViewById(R.id.custom_name);
        btnInstall = findViewById(R.id.btn_start_install);
        progress = findViewById(R.id.progress);
        progressText = findViewById(R.id.progress_text);
        logText = findViewById(R.id.log_text);

        String initialEngine = getIntent().getStringExtra("engine");
        if ("vm".equals(initialEngine)) engineGroup.check(R.id.engine_vm);

        findViewById(R.id.btn_back).setOnClickListener(v -> finish());
        findViewById(R.id.btn_pick_file).setOnClickListener(v -> pickFile());

        engineGroup.setOnCheckedChangeListener((g, checkedId) -> buildOptions());
        buildOptions();

        btnInstall.setOnClickListener(v -> {
            if (installing || InstallService.isRunning) {
                Toast.makeText(this, "Installation already running in background", Toast.LENGTH_SHORT).show();
                return;
            }
            startInstall();
        });

        restoreState();
        ensureNotifPermission();
    }

    @Override
    protected void onResume() {
        super.onResume();
        IntentFilter f = new IntentFilter(InstallService.BROADCAST_PROGRESS);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(recv, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(recv, f);
        }
        restoreState();
    }

    @Override
    protected void onPause() {
        super.onPause();
        try { unregisterReceiver(recv); } catch (Throwable ignored) {}
    }

    private boolean isVmMode() {
        return engineGroup.getCheckedRadioButtonId() == R.id.engine_vm;
    }

    private void restoreState() {
        if (InstallService.isRunning) {
            installing = true;
            btnInstall.setEnabled(false);
            progressText.setText(InstallService.lastMsg != null ? InstallService.lastMsg : "Installing in background...");
            if (InstallService.lastPercent >= 0) {
                progress.setIndeterminate(false);
                progress.setProgress(InstallService.lastPercent);
            } else {
                progress.setIndeterminate(true);
            }
        } else {
            installing = false;
            btnInstall.setEnabled(true);
        }
        if (InstallService.lastLog != null && !InstallService.lastLog.isEmpty()) {
            logText.setText(InstallService.lastLog);
        }
    }

    private void ensureNotifPermission() {
        if (Build.VERSION.SDK_INT < 23) return;
        List<String> needed = new java.util.ArrayList<String>();
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) needed.add(Manifest.permission.POST_NOTIFICATIONS);
        } else {
            if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) needed.add(Manifest.permission.READ_EXTERNAL_STORAGE);
        }
        if (!needed.isEmpty()) requestPermissions(needed.toArray(new String[0]), REQ_NOTIF);
    }

    private void buildOptions() {
        group.removeAllViews();
        boolean vm = isVmMode();
        modeHint.setText(vm
            ? "QEMU hardware VM: boots a real ARM64 kernel + bootable disk image with UEFI, VNC display, virtual keyboard and touch. Software emulation (TCG) is slow but it is a genuine VM; no root required."
            : "Fast PRoot container: real Arch / Debian / Ubuntu / Gentoo userlands with terminal + XFCE VNC desktop. No root required, runs at native speed.");
        btnInstall.setText(vm ? "Download VM image" : "Install container");

        List<Distro> distros = DistroCatalog.all();
        int idBase = 1000;
        for (int i = 0; i < distros.size(); i++) {
            Distro d = distros.get(i);
            RadioButton rb = new RadioButton(this);
            rb.setId(idBase + i);
            long mb = vm ? d.qemuSizeMb : d.prootSizeMb;
            rb.setText(d.emoji + "  " + d.name + "\n" + d.description + "  (~" + mb + " MB)");
            rb.setTextColor(0xFFE6EDF3);
            rb.setPadding(8, 18, 8, 18);
            rb.setTag(d.id);
            group.addView(rb);
        }
        RadioButton custom = new RadioButton(this);
        custom.setId(idBase + distros.size());
        custom.setText("Import custom image\n" + (vm
            ? "Pick .qcow2/.img/.raw/.iso, or .xz/.gz/.bz2/.zst/.zip/.tar compressed images (auto-detected, any CPU)"
            : "Pick a rootfs .tar, .tar.gz, .tar.xz, .tar.zst or live .iso"));
        custom.setTextColor(0xFFE6EDF3);
        custom.setPadding(8, 18, 8, 18);
        custom.setTag("custom");
        group.addView(custom);
        group.check(idBase);

        group.setOnCheckedChangeListener((g, checkedId) -> {
            RadioButton rb = findViewById(checkedId);
            boolean isCustom = rb != null && "custom".equals(rb.getTag());
            customBox.setVisibility(isCustom ? View.VISIBLE : View.GONE);
        });
    }

    private void pickFile() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[] {
            "application/x-tar", "application/gzip", "application/x-gzip", "application/x-xz",
            "application/x-compressed-tar", "application/zstd", "application/octet-stream",
            "application/x-iso9660-image", "application/x-qemu-disk"
        });
        startActivityForResult(intent, REQ_PICK_FILE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_FILE && resultCode == RESULT_OK && data != null) {
            pickedUri = data.getData();
            try {
                final int takeFlags = data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION);
                if (pickedUri != null) getContentResolver().takePersistableUriPermission(pickedUri, takeFlags);
            } catch (Throwable ignored) {}
            pickedDisplayName = queryName(pickedUri);
            customPath.setText(pickedDisplayName != null ? pickedDisplayName : String.valueOf(pickedUri));
            if (customName.getText().toString().trim().isEmpty() && pickedDisplayName != null) {
                String n = pickedDisplayName.replaceAll("\\.(tar\\.gz|tar\\.xz|tar\\.zst|qcow2\\.xz|img\\.xz|tgz|tar|iso|qcow2|img|raw|xz)$", "");
                customName.setText(n.replaceAll("[^a-zA-Z0-9._-]", "-"));
            }
        }
    }

    private String queryName(Uri uri) {
        Cursor cursor = null;
        try {
            cursor = getContentResolver().query(uri, null, null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) return cursor.getString(idx);
            }
        } catch (Throwable ignored) {
        } finally {
            try { if (cursor != null) cursor.close(); } catch (Throwable ignored) {}
        }
        return null;
    }

    private void startInstall() {
        int checked = group.getCheckedRadioButtonId();
        RadioButton rb = findViewById(checked);
        if (rb == null) { Toast.makeText(this, "Pick a distro", Toast.LENGTH_SHORT).show(); return; }
        String tag = String.valueOf(rb.getTag());
        boolean vm = isVmMode();
        Intent si = new Intent(this, InstallService.class);

        if ("custom".equals(tag)) {
            if (pickedUri == null) {
                Toast.makeText(this, vm ? "Pick a disk image first" : "Pick an ISO or rootfs file first", Toast.LENGTH_SHORT).show();
                return;
            }
            String name = customName.getText().toString().trim();
            if (name.isEmpty()) name = (pickedDisplayName != null ? pickedDisplayName : "custom");
            final String id = VmManager.sanitize(name.toLowerCase().replace(" ", "-"));
            if ((vm && dm.isVmInstalled(id)) || (!vm && dm.isInstalled(id))) {
                Toast.makeText(this, "'" + id + "' is already installed. Choose another name or remove it first.", Toast.LENGTH_LONG).show();
                return;
            }
            si.setAction(vm ? InstallService.ACTION_IMPORT_VM : InstallService.ACTION_START_IMPORT);
            si.putExtra(InstallService.EXTRA_DISTRO_ID, id);
            si.putExtra(InstallService.EXTRA_NAME, name);
            si.putExtra(InstallService.EXTRA_URI, pickedUri.toString());
            si.putExtra(InstallService.EXTRA_DISPLAY, pickedDisplayName);
        } else {
            Distro d = DistroCatalog.byId(tag);
            if (d == null) { Toast.makeText(this, "Unknown distro", Toast.LENGTH_SHORT).show(); return; }
            if ((vm && dm.isVmInstalled(d.id)) || (!vm && dm.isInstalled(d.id))) {
                Toast.makeText(this, d.name + (vm ? " VM" : "") + " is already installed.", Toast.LENGTH_LONG).show();
                return;
            }
            si.setAction(vm ? InstallService.ACTION_START_VM : InstallService.ACTION_START_DISTRO);
            si.putExtra(InstallService.EXTRA_DISTRO_ID, d.id);
        }
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(si);
        else startService(si);

        installing = true;
        btnInstall.setEnabled(false);
        progress.setIndeterminate(true);
        progressText.setText("Starting download in background...");
        logText.setText("");
        InstallService.lastLog = "";
        InstallService.lastDone = false;
        Toast.makeText(this, "Started in background. You can leave the app.", Toast.LENGTH_LONG).show();
    }

    private void appendLogLocal(String line) {
        CharSequence old = logText.getText();
        String s = (old == null ? "" : old.toString());
        if (s.length() > 12000) s = s.substring(s.length() - 8000);
        logText.setText(s + line + "\n");
    }
}
