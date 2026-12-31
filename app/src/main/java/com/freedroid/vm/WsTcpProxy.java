package com.freedroid.vm;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Minimal local WebSocket (RFC6455, no extensions) to TCP proxy.
 * Used to bridge noVNC (WebSocket) to a VNC server (raw TCP) on localhost.
 */
public class WsTcpProxy {
    private final int wsPort;
    private final String tcpHost;
    private final int tcpPort;
    private volatile boolean running = false;
    private ServerSocket server;

    public WsTcpProxy(int wsPort, String tcpHost, int tcpPort) {
        this.wsPort = wsPort;
        this.tcpHost = tcpHost;
        this.tcpPort = tcpPort;
    }

    public void start() throws Exception {
        server = new ServerSocket(wsPort, 5, InetAddress.getByName("127.0.0.1"));
        running = true;
        Thread t = new Thread(() -> {
            while (running) {
                try {
                    Socket ws = server.accept();
                    handleClient(ws);
                } catch (Throwable t1) {
                    if (running) t1.printStackTrace();
                }
            }
        }, "ws-proxy-accept");
        t.setDaemon(true);
        t.start();
    }

    public void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (Throwable ignored) {}
    }

    public int getPort() { return wsPort; }

    private void handleClient(final Socket ws) {
        Thread t = new Thread(() -> {
            Socket tcp = null;
            try {
                ws.setTcpNoDelay(true);
                InputStream in = ws.getInputStream();
                OutputStream out = ws.getOutputStream();

                // Read HTTP headers
                String headers = readHttpHeaders(in);
                if (headers == null || headers.isEmpty()) { ws.close(); return; }
                Map<String, String> map = parseHeaders(headers);
                String key = map.get("sec-websocket-key");
                if (key == null) { ws.close(); return; }

                String accept = wsAccept(key);
                String resp = "HTTP/1.1 101 Switching Protocols\r\n" +
                        "Upgrade: websocket\r\n" +
                        "Connection: Upgrade\r\n" +
                        "Sec-WebSocket-Accept: " + accept + "\r\n" +
                        "Sec-WebSocket-Protocol: binary\r\n\r\n";
                out.write(resp.getBytes(StandardCharsets.ISO_8859_1));
                out.flush();

                tcp = new Socket(tcpHost, tcpPort);
                tcp.setTcpNoDelay(true);
                final Socket tcpFinal = tcp;
                final InputStream tcpIn = tcpFinal.getInputStream();
                final OutputStream tcpOut = tcpFinal.getOutputStream();

                // TCP -> WS (binary frames)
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
                    }
                }, "ws-proxy-up");
                up.setDaemon(true);
                up.start();

                // WS -> TCP
                readWsFrames(in, tcpOut);

            } catch (Throwable ignored) {
            } finally {
                try { ws.close(); } catch (Throwable ignored) {}
                try { if (tcp != null) tcp.close(); } catch (Throwable ignored) {}
            }
        }, "ws-proxy-client");
        t.setDaemon(true);
        t.start();
    }

    private static String readHttpHeaders(InputStream in) throws Exception {
        byte[] buf = new byte[8192];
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
            if (idx > 0) {
                map.put(line.substring(0, idx).trim().toLowerCase(), line.substring(idx + 1).trim());
            }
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
        // binary frame, FIN=1, opcode=2
        int headerLen = 2;
        if (len <= 125) headerLen = 2;
        else if (len <= 65535) headerLen = 4;
        else headerLen = 10;
        byte[] header = new byte[headerLen];
        header[0] = (byte) 0x82;
        if (len <= 125) {
            header[1] = (byte) len;
        } else if (len <= 65535) {
            header[1] = 126;
            header[2] = (byte) ((len >> 8) & 0xFF);
            header[3] = (byte) (len & 0xFF);
        } else {
            header[1] = 127;
            for (int i = 0; i < 8; i++) header[2 + i] = (byte) ((len >> (8 * (7 - i))) & 0xFF);
        }
        out.write(header);
        out.write(data, 0, len);
        out.flush();
    }

    private static void readWsFrames(InputStream in, OutputStream tcpOut) throws Exception {
        while (true) {
            int b0 = in.read();
            int b1 = in.read();
            if (b0 < 0 || b1 < 0) return;
            int opcode = b0 & 0x0F;
            boolean masked = (b1 & 0x80) != 0;
            long len = b1 & 0x7F;
            if (len == 126) {
                int hi = in.read(); int lo = in.read();
                if (hi < 0 || lo < 0) return;
                len = ((hi & 0xFF) << 8) | (lo & 0xFF);
            } else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) {
                    int v = in.read(); if (v < 0) return;
                    len = (len << 8) | (v & 0xFF);
                }
            }
            byte[] mask = new byte[4];
            if (masked) {
                readFully(in, mask, 0, 4);
            }
            if (len > 16 * 1024 * 1024) return; // sanity
            byte[] payload = new byte[(int) len];
            if (len > 0) readFully(in, payload, 0, (int) len);
            if (masked) {
                for (int i = 0; i < payload.length; i++) payload[i] = (byte) (payload[i] ^ mask[i % 4]);
            }
            if (opcode == 0x8) return; // close
            if (opcode == 0x9) {
                // ping -> pong
                // ignore for simplicity
                continue;
            }
            if (opcode == 0x2 || opcode == 0x1) {
                tcpOut.write(payload);
                tcpOut.flush();
            }
            // continuation/others ignored
        }
    }

    private static void readFully(InputStream in, byte[] buf, int off, int len) throws Exception {
        int got = 0;
        while (got < len) {
            int n = in.read(buf, off + got, len - got);
            if (n < 0) throw new java.io.EOFException();
            got += n;
        }
    }
}
