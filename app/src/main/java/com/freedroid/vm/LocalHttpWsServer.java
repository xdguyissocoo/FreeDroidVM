package com.freedroid.vm;

import android.content.Context;
import android.content.res.AssetManager;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;

public class LocalHttpWsServer {
    private final Context ctx;
    private final int port;
    private final String tcpHost;
    private final int tcpPort;
    private final String assetRoot; // e.g. "novnc"
    private volatile boolean running = false;
    private ServerSocket server;

    public LocalHttpWsServer(Context ctx, int port, String tcpHost, int tcpPort, String assetRoot) {
        this.ctx = ctx.getApplicationContext();
        this.port = port;
        this.tcpHost = tcpHost;
        this.tcpPort = tcpPort;
        this.assetRoot = assetRoot;
    }

    public void start() throws Exception {
        server = new ServerSocket(port, 10, InetAddress.getByName("127.0.0.1"));
        running = true;
        Thread t = new Thread(() -> {
            while (running) {
                try {
                    Socket s = server.accept();
                    handle(s);
                } catch (Throwable ignored) {}
            }
        }, "local-http-ws");
        t.setDaemon(true);
        t.start();
    }

    public void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (Throwable ignored) {}
    }

    private void handle(final Socket s) {
        Thread t = new Thread(() -> {
            try {
                s.setTcpNoDelay(true);
                InputStream in = s.getInputStream();
                OutputStream out = s.getOutputStream();
                String req = readHttpHeaders(in);
                if (req == null) { s.close(); return; }
                Map<String, String> headers = parseHeaders(req);
                String first = req.split("\r\n")[0];
                String path = "/";
                try { path = first.split(" ")[1]; } catch (Throwable ignored) {}
                String lower = req.toLowerCase();
                if (lower.contains("upgrade: websocket") && path.startsWith("/websockify")) {
                    handleWebSocket(s, in, out, headers);
                    return; // socket owned by ws handler
                }
                serveStatic(path, out);
                s.close();
            } catch (Throwable ignored) {
                try { s.close(); } catch (Throwable ignored2) {}
            }
        }, "http-client");
        t.setDaemon(true);
        t.start();
    }

    private void serveStatic(String path, OutputStream out) throws Exception {
        String clean = path;
        int q = clean.indexOf('?');
        if (q >= 0) clean = clean.substring(0, q);
        if (clean.equals("/")) clean = "/vnc_lite.html";
        clean = clean.replace("..", "");
        if (clean.startsWith("/")) clean = clean.substring(1);
        String assetPath = assetRoot + "/" + clean;

        byte[] data = readAsset(assetPath);
        if (data == null) {
            String msg = "Not found: " + assetPath;
            writeHttp(out, 404, "text/plain; charset=utf-8", msg.getBytes(StandardCharsets.UTF_8));
            return;
        }
        writeHttp(out, 200, mimeFor(clean), data);
    }

    private byte[] readAsset(String assetPath) {
        try {
            InputStream in = ctx.getAssets().open(assetPath);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0) bos.write(buf, 0, n);
            in.close();
            return bos.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    private void writeHttp(OutputStream out, int code, String contentType, byte[] body) throws Exception {
        String status = (code == 200) ? "OK" : (code == 404 ? "Not Found" : "Error");
        String hdr = "HTTP/1.1 " + code + " " + status + "\r\n" +
                "Content-Type: " + contentType + "\r\n" +
                "Content-Length: " + body.length + "\r\n" +
                "Cache-Control: no-store\r\n" +
                "Connection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }

    private String mimeFor(String name) {
        String n = name.toLowerCase();
        if (n.endsWith(".html")) return "text/html; charset=utf-8";
        if (n.endsWith(".js")) return "application/javascript; charset=utf-8";
        if (n.endsWith(".css")) return "text/css; charset=utf-8";
        if (n.endsWith(".svg")) return "image/svg+xml";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".ico")) return "image/x-icon";
        if (n.endsWith(".woff")) return "font/woff";
        if (n.endsWith(".woff2")) return "font/woff2";
        if (n.endsWith(".json")) return "application/json; charset=utf-8";
        if (n.endsWith(".map")) return "application/json; charset=utf-8";
        return "application/octet-stream";
    }

    private void handleWebSocket(Socket ws, InputStream in, OutputStream out, Map<String, String> headers) throws Exception {
        String key = headers.get("sec-websocket-key");
        if (key == null) { ws.close(); return; }
        String accept = wsAccept(key);
        String resp = "HTTP/1.1 101 Switching Protocols\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: " + accept + "\r\n" +
                "Sec-WebSocket-Protocol: binary\r\n\r\n";
        out.write(resp.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();

        Socket tcp = new Socket(tcpHost, tcpPort);
        tcp.setTcpNoDelay(true);
        final InputStream tcpIn = tcp.getInputStream();
        final OutputStream tcpOut = tcp.getOutputStream();

        Thread up = new Thread(() -> {
            try {
                byte[] buf = new byte[65536];
                int n;
                while ((n = tcpIn.read(buf)) >= 0) {
                    if (n == 0) continue;
                    writeWsFrame(out, buf, n);
                }
            } catch (Throwable ignored) {
            } finally {
                try { ws.close(); } catch (Throwable ignored) {}
                try { tcp.close(); } catch (Throwable ignored) {}
            }
        }, "ws-up");
        up.setDaemon(true);
        up.start();

        try {
            readWsFrames(in, tcpOut);
        } finally {
            try { ws.close(); } catch (Throwable ignored) {}
            try { tcp.close(); } catch (Throwable ignored) {}
        }
    }

    private static String readHttpHeaders(InputStream in) throws Exception {
        byte[] buf = new byte[16384];
        int pos = 0;
        while (pos < buf.length) {
            int b = in.read();
            if (b < 0) break;
            buf[pos++] = (byte) b;
            if (pos >= 4 && buf[pos - 4] == '\r' && buf[pos - 3] == '\n' && buf[pos - 2] == '\r' && buf[pos - 1] == '\n') {
                return new String(buf, 0, pos, StandardCharsets.ISO_8859_1);
            }
        }
        return null;
    }

    private static Map<String, String> parseHeaders(String raw) {
        Map<String, String> map = new HashMap<String, String>();
        String[] lines = raw.split("\r\n");
        for (String line : lines) {
            int idx = line.indexOf(':');
            if (idx > 0) map.put(line.substring(0, idx).trim().toLowerCase(), line.substring(idx + 1).trim());
        }
        return map;
    }

    private static String wsAccept(String key) throws Exception {
        String magic = key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        byte[] sha = md.digest(magic.getBytes(StandardCharsets.ISO_8859_1));
        return android.util.Base64.encodeToString(sha, android.util.Base64.NO_WRAP);
    }

    private static synchronized void writeWsFrame(OutputStream out, byte[] data, int len) throws Exception {
        int headerLen = (len <= 125) ? 2 : (len <= 65535 ? 4 : 10);
        byte[] header = new byte[headerLen];
        header[0] = (byte) 0x82;
        if (len <= 125) header[1] = (byte) len;
        else if (len <= 65535) { header[1] = 126; header[2] = (byte) ((len >> 8) & 0xFF); header[3] = (byte) (len & 0xFF); }
        else { header[1] = 127; for (int i = 0; i < 8; i++) header[2 + i] = (byte) ((len >> (8 * (7 - i))) & 0xFF); }
        out.write(header); out.write(data, 0, len); out.flush();
    }

    private static void readWsFrames(InputStream in, OutputStream tcpOut) throws Exception {
        while (true) {
            int b0 = in.read(); int b1 = in.read();
            if (b0 < 0 || b1 < 0) return;
            int opcode = b0 & 0x0F;
            boolean masked = (b1 & 0x80) != 0;
            long len = b1 & 0x7F;
            if (len == 126) { int hi = in.read(), lo = in.read(); if (hi<0||lo<0) return; len = ((hi & 0xFF) << 8) | (lo & 0xFF); }
            else if (len == 127) { len = 0; for (int i=0;i<8;i++){ int v=in.read(); if(v<0) return; len=(len<<8)|(v&0xFF);} }
            byte[] mask = new byte[4];
            if (masked) readFully(in, mask, 0, 4);
            if (len > 16 * 1024 * 1024) return;
            byte[] payload = new byte[(int) len];
            if (len > 0) readFully(in, payload, 0, (int) len);
            if (masked) for (int i=0;i<payload.length;i++) payload[i] = (byte)(payload[i] ^ mask[i%4]);
            if (opcode == 0x8) return;
            if (opcode == 0x9) continue; // ping
            if (opcode == 0x2 || opcode == 0x1) { tcpOut.write(payload); tcpOut.flush(); }
        }
    }

    private static void readFully(InputStream in, byte[] buf, int off, int len) throws Exception {
        int got = 0; while (got < len) { int n = in.read(buf, off+got, len-got); if (n<0) throw new java.io.EOFException(); got += n; }
    }
}
