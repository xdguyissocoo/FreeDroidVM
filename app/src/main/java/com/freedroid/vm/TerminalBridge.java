package com.freedroid.vm;

import android.os.Handler;
import android.os.Looper;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import java.nio.charset.StandardCharsets;

public class TerminalBridge {
    private final WebView webView;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile int fd = -1;
    private volatile int pid = -1;
    private Thread readThread;
    private Thread waitThread;
    private volatile boolean running = false;
    private final Runnable onExit;

    public TerminalBridge(WebView webView, Runnable onExit) {
        this.webView = webView;
        this.onExit = onExit;
    }

    public synchronized void start(String[] cmd, String[] envp, String cwd, int cols, int rows) {
        stop();
        int[] res = Pty.create(cmd, envp, cwd, rows, cols);
        if (res == null || res.length < 2) {
            postToJs("FreeDroidVM: failed to start process\\r\\n");
            if (onExit != null) onExit.run();
            return;
        }
        fd = res[0];
        pid = res[1];
        running = true;

        readThread = new Thread(() -> {
            try {
                while (running && fd >= 0) {
                    byte[] data = Pty.read(fd, 8192);
                    if (data == null) break;
                    String s = new String(data, StandardCharsets.UTF_8);
                    postToJs(s);
                }
            } catch (Throwable ignored) {
            } finally {
                running = false;
            }
        }, "pty-read");
        readThread.setDaemon(true);
        readThread.start();

        waitThread = new Thread(() -> {
            try {
                if (pid > 0) Pty.waitpid(pid);
            } catch (Throwable ignored) {}
            running = false;
            if (onExit != null) main.post(onExit);
        }, "pty-wait");
        waitThread.setDaemon(true);
        waitThread.start();
    }

    private void postToJs(String text) {
        // base64 encode to avoid escaping hell
        String b64 = android.util.Base64.encodeToString(text.getBytes(StandardCharsets.UTF_8), android.util.Base64.NO_WRAP);
        main.post(() -> {
            try {
                webView.evaluateJavascript("window._droidWriteB64('" + b64 + "')", null);
            } catch (Throwable ignored) {}
        });
    }

    @JavascriptInterface
    public void write(String b64) {
        try {
            byte[] data = android.util.Base64.decode(b64, android.util.Base64.DEFAULT);
            writeBytes(data);
        } catch (Throwable ignored) {}
    }

    /** Send raw bytes from the built-in virtual keyboard. */
    public void writeBytes(byte[] data) {
        try {
            int f = fd;
            if (f >= 0 && data != null && data.length > 0) {
                Pty.write(f, data, 0, data.length);
            }
        } catch (Throwable ignored) {}
    }

    @JavascriptInterface
    public void resize(int cols, int rows) {
        int f = fd;
        if (f >= 0) {
            try { Pty.resize(f, rows, cols); } catch (Throwable ignored) {}
        }
    }

    public synchronized void stop() {
        running = false;
        int f = fd;
        int p = pid;
        fd = -1;
        pid = -1;
        try { if (f >= 0) Pty.close(f); } catch (Throwable ignored) {}
        try { if (p > 0) Pty.kill(p, 9); } catch (Throwable ignored) {}
    }

    public boolean isRunning() { return running; }
}
