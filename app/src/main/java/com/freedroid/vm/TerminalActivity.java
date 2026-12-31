package com.freedroid.vm;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.WindowManager;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

public class TerminalActivity extends Activity {
    private WebView webView;
    private TerminalBridge bridge;
    private VmManager dm;
    private String mode;
    private String distroId;
    private String distroName;
    private String autoCommand = null;
    private boolean desktopMode = false;
    private boolean showKeyboard = true;
    private VirtualKeyboard keyboard;
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_terminal);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        mode = getIntent().getStringExtra("mode");
        if (mode == null) mode = "proot";
        distroId = getIntent().getStringExtra("distro_id");
        distroName = getIntent().getStringExtra("distro_name");
        autoCommand = getIntent().getStringExtra("command");
        desktopMode = getIntent().getBooleanExtra("desktop_mode", false);
        showKeyboard = getIntent().getBooleanExtra("keyboard", true);
        if (distroId == null) distroId = "debian";
        if (distroName == null) distroName = distroId;

        TextView title = findViewById(R.id.term_title);
        title.setText("serial".equals(mode)
            ? (distroName + " VM — serial log")
            : (desktopMode ? (distroName + " (Desktop setup)") : distroName));

        findViewById(R.id.btn_back).setOnClickListener(v -> finish());
        findViewById(R.id.btn_ctrlc).setOnClickListener(v -> sendCtrlC());

        LinearLayout kbBox = findViewById(R.id.keyboard_box);
        keyboard = new VirtualKeyboard(this, kbBox, bytes -> {
            if (bridge != null) bridge.writeBytes(bytes);
        }, null);
        kbBox.setVisibility(showKeyboard ? View.VISIBLE : View.GONE);
        findViewById(R.id.btn_keyboard).setOnClickListener(v -> {
            showKeyboard = !showKeyboard;
            kbBox.setVisibility(showKeyboard ? View.VISIBLE : View.GONE);
        });

        webView = findViewById(R.id.web_terminal);
        dm = new VmManager(this);
        bridge = new TerminalBridge(webView, () -> main.post(() -> {
            Toast.makeText(TerminalActivity.this, "Session ended", Toast.LENGTH_SHORT).show();
        }));

        setupWebView();
    }

    private void setupWebView() {
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setAllowContentAccess(true);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                main.postDelayed(() -> startShell(80, 24), 300);
            }
        });
        webView.addJavascriptInterface(bridge, "Android");
        webView.loadUrl("file:///android_asset/terminal.html");
    }

    private void startShell(int cols, int rows) {
        try {
            List<String> cmd;
            String[] env;
            String cwd;
            if ("serial".equals(mode)) {
                File log = new File(dm.vmDir(distroId), "serial.log");
                if (!log.exists()) {
                    bridge.writeBytes("Serial log not available yet. Boot the VM first.\r\n".getBytes());
                    return;
                }
                cmd = new ArrayList<String>();
                cmd.add("/system/bin/tail");
                cmd.add("-n"); cmd.add("200");
                cmd.add("-f");
                cmd.add(log.getAbsolutePath());
                env = new String[0];
                cwd = dm.filesDir().getAbsolutePath();
            } else {
                try {
                    dm.ensureProotInstalled(new VmManager.LogCallback() {
                        public void onLog(String line) {}
                        public void onProgress(int percent, String msg) {}
                        public void onDone(boolean ok, String msg) {}
                    });
                } catch (Exception e) {
                    Toast.makeText(this, "Failed to prepare proot: " + e.getMessage(), Toast.LENGTH_LONG).show();
                    return;
                }
                if (!dm.isInstalled(distroId)) {
                    Toast.makeText(this, "Container not installed: " + distroId, Toast.LENGTH_LONG).show();
                    finish();
                    return;
                }
                try {
                    File resolv = new File(dm.rootfsDir(distroId), "etc/resolv.conf");
                    if (!resolv.exists() || resolv.length() == 0) {
                        dm.writeFile(resolv, "nameserver 8.8.8.8\nnameserver 1.1.1.1\n");
                    }
                } catch (Exception ignored) {}
                cmd = dm.buildProotCommand(distroId, autoCommand);
                env = dm.buildProotEnv();
                cwd = dm.rootfsDir(distroId).getAbsolutePath();
            }
            bridge.start(cmd.toArray(new String[0]), env, cwd, cols, rows);
        } catch (Throwable t) {
            Toast.makeText(this, "Start failed: " + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void sendCtrlC() {
        if (bridge != null) bridge.writeBytes(new byte[]{3});
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        try { if (bridge != null) bridge.stop(); } catch (Throwable ignored) {}
        try { if (webView != null) webView.destroy(); } catch (Throwable ignored) {}
    }
}
