package com.freedroid.vm;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.os.Handler;
import android.os.Looper;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.List;

public class DisplayActivity extends Activity {
    private WebView webView;
    private VmManager dm;
    private String mode;
    private String distroId;
    private String distroName;
    private String user;
    private String password;
    private int ramMb = 1024;
    private int cpus = 2;
    private boolean showKeyboard = true;
    private VirtualKeyboard keyboard;
    private TextView status;
    private Button btnMouse;
    private final Handler main = new Handler(Looper.getMainLooper());
    private LocalHttpWsServer server;
    private TerminalBridge bridge;
    private Process qemuProcess;
    private final int httpPort = 6081;
    private int vncPort = 5900;
    private int connectAttempts = 0;
    private boolean started = false;
    private int mouseMode = 0; // 0 = left click, 2 = right click, 1 = middle click
    private static final int[] MOUSE_BUTTONS = {0, 1, 2};

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_display);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        mode = getIntent().getStringExtra("mode");
        if (mode == null) mode = "proot";
        distroId = getIntent().getStringExtra("distro_id");
        distroName = getIntent().getStringExtra("distro_name");
        user = getIntent().getStringExtra("user");
        password = getIntent().getStringExtra("password");
        ramMb = getIntent().getIntExtra("ram_mb", 1024);
        cpus = getIntent().getIntExtra("cpus", 2);
        showKeyboard = getIntent().getBooleanExtra("keyboard", true);
        if (distroId == null) distroId = "debian";
        if (distroName == null) distroName = distroId;
        vncPort = "vm".equals(mode) ? 5900 : 5901;

        ((TextView) findViewById(R.id.display_title)).setText(distroName + ("vm".equals(mode) ? " — QEMU VM" : " — Desktop"));
        status = findViewById(R.id.display_status);
        btnMouse = findViewById(R.id.btn_mouse);
        webView = findViewById(R.id.web_display);
        dm = new VmManager(this);

        LinearLayout kbBox = findViewById(R.id.keyboard_box);
        keyboard = new VirtualKeyboard(this, kbBox, null, new VirtualKeyboard.VncSink() {
            @Override public void sendKey(final int keysym, final String code, final Boolean down) {
                js("window.FreeDroid && window.FreeDroid.sendKey(" + keysym + ",'" + code + "'" + (down == null ? "" : "," + down.booleanValue()) + ")");
            }
            @Override public void sendCtrlAltDel() {
                js("window.FreeDroid && window.FreeDroid.sendCtrlAltDel()");
            }
        });
        kbBox.setVisibility(showKeyboard ? View.VISIBLE : View.GONE);

        findViewById(R.id.btn_back).setOnClickListener(v -> finish());
        findViewById(R.id.btn_keyboard).setOnClickListener(v -> {
            showKeyboard = !showKeyboard;
            kbBox.setVisibility(showKeyboard ? View.VISIBLE : View.GONE);
        });
        btnMouse.setOnClickListener(v -> {
            mouseMode = (mouseMode + 1) % MOUSE_BUTTONS.length;
            int b = MOUSE_BUTTONS[mouseMode];
            btnMouse.setText(b == 0 ? "Tap: Left" : (b == 2 ? "Tap: Right" : "Tap: Middle"));
            js("window.FreeDroid && window.FreeDroid.setMouseButton(" + b + ")");
            Toast.makeText(this, b == 0 ? "Tap = left click" : (b == 2 ? "Tap = right click" : "Tap = middle click"), Toast.LENGTH_SHORT).show();
        });
        findViewById(R.id.btn_cad).setOnClickListener(v -> {
            js("window.FreeDroid && window.FreeDroid.sendCtrlAltDel()");
        });
        findViewById(R.id.btn_console).setOnClickListener(v -> {
            Intent i = new Intent(this, TerminalActivity.class);
            i.putExtra("mode", "vm".equals(mode) ? "serial" : "proot");
            i.putExtra("distro_id", distroId);
            i.putExtra("distro_name", distroName);
            i.putExtra("keyboard", showKeyboard);
            if ("proot".equals(mode)) {
                i.putExtra("command", "export HOME=/root; /usr/local/bin/freedroidvm-desktop");
                i.putExtra("desktop_mode", true);
            }
            startActivity(i);
        });
        findViewById(R.id.btn_stop).setOnClickListener(v -> {
            if ("vm".equals(mode) && qemuProcess != null) {
                qemuProcess.destroy();
                qemuProcess = null;
                status.setText("VM stopped. Tap Back to return.");
                Toast.makeText(this, "QEMU VM stopped", Toast.LENGTH_SHORT).show();
            } else {
                if (bridge != null) bridge.stop();
                if (qemuProcess != null) qemuProcess.destroy();
                status.setText("Desktop stopped.");
                Toast.makeText(this, "Desktop stopped", Toast.LENGTH_SHORT).show();
            }
        });

        setupWebView();
        startSession();
    }

    private void js(String code) {
        try { webView.evaluateJavascript(code, null); } catch (Throwable ignored) {}
    }

    private void setupWebView() {
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setAllowContentAccess(true);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new WebViewClient());
    }

    private void startSession() {
        if (started) return;
        started = true;
        try {
            if (server != null) server.stop();
            server = new LocalHttpWsServer(this, httpPort, "127.0.0.1", vncPort, "novnc");
            server.start();
        } catch (Exception e) {
            status.setText("Local VNC server error: " + e.getMessage());
            return;
        }

        if ("vm".equals(mode)) {
            startVm();
        } else {
            startProotDesktop();
        }
    }

    private void startVm() {
        if (!VmManager.isArm64()) {
            status.setText("This device is not arm64-v8a. Image decompression works on all CPUs, "
                    + "but the bundled QEMU ARM64 binary needs an arm64 Android device to boot a VM.");
            Toast.makeText(this, "QEMU VM requires arm64-v8a Android", Toast.LENGTH_LONG).show();
            return;
        }
        status.setText("Preparing QEMU runtime (first boot extracts ~130 MB)...");
        new Thread(() -> {
            try {
                dm.ensureQemuInstalled(new VmManager.LogCallback() {
                    public void onLog(String line) {}
                    public void onProgress(int pct, String msg) {}
                    public void onDone(boolean ok, String msg) {}
                });
                final List<String> cmd = dm.buildQemuCommand(distroId, DistroCatalog.byId(distroId), ramMb, cpus);
                main.post(() -> status.setText("Booting " + distroName + " QEMU VM (" + ramMb + " MB, " + cpus + " CPU)..."));
                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.redirectErrorStream(true);
                pb.redirectOutput(new File(dm.vmDir(distroId), "qemu.log"));
                for (String e : dm.qemuEnv()) {
                    int eq = e.indexOf('=');
                    if (eq > 0) pb.environment().put(e.substring(0, eq), e.substring(eq + 1));
                }
                pb.directory(dm.vmDir(distroId));
                qemuProcess = pb.start();
                main.post(this::tryConnectLoop);
            } catch (Throwable t) {
                final String msg = t.getMessage() != null ? t.getMessage() : t.toString();
                main.post(() -> status.setText("VM failed to start: " + msg));
            }
        }, "fdvm-qemu").start();
    }

    private void startProotDesktop() {
        status.setText("Preparing container desktop...");
        try {
            dm.ensureProotInstalled(new VmManager.LogCallback() {
                public void onLog(String line) {}
                public void onProgress(int pct, String msg) {}
                public void onDone(boolean ok, String msg) {}
            });
        } catch (Exception e) {
            status.setText("proot error: " + e.getMessage());
            return;
        }
        if (!dm.isInstalled(distroId)) {
            status.setText("Container not installed");
            return;
        }
        try { installDesktopHelper(); } catch (Throwable ignored) {}
        String cmd = "export HOME=/root; export USER=root; chmod +x /usr/local/bin/freedroidvm-desktop 2>/dev/null; /usr/local/bin/freedroidvm-desktop";
        List<String> cmdList = dm.buildProotCommand(distroId, cmd);
        WebView hidden = new WebView(this);
        hidden.getSettings().setJavaScriptEnabled(true);
        hidden.loadData("<html><body>log</body></html>", "text/html", "utf-8");
        bridge = new TerminalBridge(hidden, () -> main.post(() -> status.setText("Desktop session exited. Tap Console to see logs.")));
        bridge.start(cmdList.toArray(new String[0]), dm.buildProotEnv(), dm.rootfsDir(distroId).getAbsolutePath(), 100, 30);
        status.setText("Starting VNC desktop... First run installs XFCE + TigerVNC (several minutes).");
        main.postDelayed(this::tryConnectLoop, 5000);
    }

    private void tryConnectLoop() {
        connectAttempts++;
        if (isPortOpen("127.0.0.1", vncPort)) {
            status.setText("VNC ready. Connecting... " + (user != null ? ("Login: " + user) : ""));
            openNoVnc();
            return;
        }
        status.setText("Waiting for display (" + connectAttempts + ")..." +
            ("vm".equals(mode) ? " QEMU boots slowly under software emulation (1-3 minutes)." : " First run installs XFCE + TigerVNC."));
        if (connectAttempts < 360) {
            main.postDelayed(this::tryConnectLoop, 5000);
        } else {
            status.setText("Timed out waiting for VNC. Tap Console to inspect logs.");
        }
    }

    private boolean isPortOpen(String host, int port) {
        java.net.Socket s = null;
        try {
            s = new java.net.Socket();
            s.connect(new java.net.InetSocketAddress(host, port), 800);
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            try { if (s != null) s.close(); } catch (Throwable ignored) {}
        }
    }

    private void openNoVnc() {
        String url = "http://127.0.0.1:" + httpPort + "/vnc_lite.html?host=127.0.0.1&port=" + httpPort +
            "&path=websockify&encrypt=0&autoconnect=1&resize=scale";
        webView.loadUrl(url);
        js("window.FreeDroid && window.FreeDroid.setMouseButton(" + MOUSE_BUTTONS[mouseMode] + ")");
    }

    private void installDesktopHelper() throws Exception {
        File root = dm.rootfsDir(distroId);
        File bin = new File(root, "usr/local/bin/freedroidvm-desktop");
        File log = new File(root, "var/log");
        log.mkdirs();
        String script = "#!/bin/sh\n"
            + "set -e\n"
            + "export DISPLAY=:1\n"
            + "export HOME=/root\n"
            + "export USER=root\n"
            + "mkdir -p /root/.vnc /tmp /var/log\n"
            + "LOG=/var/log/freedroidvm-desktop.log\n"
            + "echo '=== freedroidvm-desktop start ===' | tee -a \"$LOG\"\n"
            + "if ! command -v vncserver >/dev/null 2>&1 && ! command -v Xtigervnc >/dev/null 2>&1; then\n"
            + "  echo 'Installing desktop packages (XFCE + VNC)...' | tee -a \"$LOG\"\n"
            + "  if command -v apt-get >/dev/null 2>&1; then\n"
            + "    apt-get update 2>&1 | tee -a \"$LOG\" || true\n"
            + "    DEBIAN_FRONTEND=noninteractive apt-get install -y tigervnc-standalone-server tigervnc-common dbus-x11 xfce4 xfce4-terminal xterm fonts-dejavu-core 2>&1 | tee -a \"$LOG\" || "
            + "    DEBIAN_FRONTEND=noninteractive apt-get install -y tightvncserver xfce4 xfce4-terminal xterm dbus-x11 2>&1 | tee -a \"$LOG\" || true\n"
            + "  elif command -v pacman >/dev/null 2>&1; then\n"
            + "    pacman -Sy --noconfirm tigervnc xfce4 xfce4-terminal xterm dbus 2>&1 | tee -a \"$LOG\" || true\n"
            + "  elif command -v emerge >/dev/null 2>&1; then\n"
            + "    echo 'Gentoo: install desktop manually: emerge --ask net-misc/tigervnc xfce-base/xfce4-meta' | tee -a \"$LOG\"\n"
            + "  fi\n"
            + "fi\n"
            + "mkdir -p /root/.vnc\n"
            + "cat > /root/.vnc/xstartup << 'XST'\n"
            + "#!/bin/sh\n"
            + "unset SESSION_MANAGER\n"
            + "unset DBUS_SESSION_BUS_ADDRESS\n"
            + "export XKL_XMODMAP_DISABLE=1\n"
            + "if command -v startxfce4 >/dev/null 2>&1; then exec dbus-launch --exit-with-session startxfce4; fi\n"
            + "if command -v startlxde >/dev/null 2>&1; then exec startlxde; fi\n"
            + "exec xterm\n"
            + "XST\n"
            + "chmod +x /root/.vnc/xstartup\n"
            + "if command -v vncpasswd >/dev/null 2>&1; then printf 'freedroid\\nfreedroid\\n\\n' | vncpasswd /root/.vnc/passwd >/dev/null 2>&1 || true; fi\n"
            + "vncserver -kill :1 >/dev/null 2>&1 || true\n"
            + "rm -f /tmp/.X1-lock /tmp/.X11-unix/X1 2>/dev/null || true\n"
            + "if command -v vncserver >/dev/null 2>&1; then\n"
            + "  vncserver :1 -geometry 1280x720 -depth 24 -localhost yes -SecurityTypes None --I-KNOW-THIS-IS-INSECURE 2>&1 | tee -a \"$LOG\" || "
            + "  vncserver :1 -geometry 1280x720 -depth 24 -localhost yes 2>&1 | tee -a \"$LOG\" || "
            + "  vncserver :1 -geometry 1280x720 -depth 24 2>&1 | tee -a \"$LOG\" || true\n"
            + "elif command -v Xtigervnc >/dev/null 2>&1; then\n"
            + "  Xtigervnc :1 -geometry 1280x720 -depth 24 -localhost -SecurityTypes None -rfbport 5901 >> \"$LOG\" 2>&1 &\n"
            + "  sleep 2\n"
            + "  DISPLAY=:1 dbus-launch --exit-with-session startxfce4 >> \"$LOG\" 2>&1 &\n"
            + "else\n"
            + "  echo 'No VNC server found (install tigervnc/tightvncserver).' | tee -a \"$LOG\"\n"
            + "  exit 1\n"
            + "fi\n"
            + "echo 'Desktop started. Password (if asked): freedroid' | tee -a \"$LOG\"\n"
            + "tail -f /root/.vnc/*:1.log 2>/dev/null || tail -f /var/log/freedroidvm-desktop.log 2>/dev/null || tail -f /dev/null\n";
        dm.writeFile(bin, script);
        bin.setExecutable(true, false);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        try { if (server != null) server.stop(); } catch (Throwable ignored) {}
        try { if (bridge != null) bridge.stop(); } catch (Throwable ignored) {}
        try { if (qemuProcess != null) qemuProcess.destroy(); } catch (Throwable ignored) {}
        try { if (webView != null) webView.destroy(); } catch (Throwable ignored) {}
    }
}
