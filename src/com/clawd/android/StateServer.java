package com.clawd.android;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * 本地状态服务器：监听 127.0.0.1:23333，接收 OpenClaw clawd-on-desk 插件推送的事件
 * 原版插件 POST /state { action, state, event, ... }
 * 零依赖实现（Android 无 com.sun.net.httpserver）
 */
public class StateServer {

    private static final String TAG = "ClawdStateServer";
    private static final int PORT = 23333;

    public interface Listener {
        void onState(String state);
    }

    private ServerSocket serverSocket;
    private Thread acceptThread;
    private volatile boolean running = false;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());

    public StateServer(Listener listener) {
        this.listener = listener;
    }

    public boolean start() {
        try {
            serverSocket = new ServerSocket(PORT, 16,
                    java.net.InetAddress.getByName("127.0.0.1"));
            running = true;
            acceptThread = new Thread(this::acceptLoop, "clawd-state-server");
            acceptThread.setDaemon(true);
            acceptThread.start();
            Log.i(TAG, "状态服务器已启动 127.0.0.1:" + PORT);
            return true;
        } catch (IOException e) {
            Log.e(TAG, "启动失败（端口可能被占用）", e);
            return false;
        }
    }

    public void stop() {
        running = false;
        try { if (serverSocket != null) serverSocket.close(); } catch (IOException ignored) {}
        serverSocket = null;
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket s = serverSocket.accept();
                handle(s);
            } catch (IOException e) {
                if (running) Log.e(TAG, "accept 失败", e);
            }
        }
    }

    private void handle(Socket s) {
        try (Socket sock = s) {
            sock.setSoTimeout(3000);
            InputStream in = sock.getInputStream();
            // 读请求行 + 头 + 体
            String requestLine = readLine(in);
            if (requestLine == null) return;
            // 解析头，找 Content-Length
            int contentLength = 0;
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                String lower = line.toLowerCase();
                if (lower.startsWith("content-length:")) {
                    try { contentLength = Integer.parseInt(line.substring(15).trim()); }
                    catch (NumberFormatException ignored) {}
                }
            }
            byte[] body = new byte[0];
            if (contentLength > 0 && contentLength < 65536) {
                body = new byte[contentLength];
                int off = 0;
                while (off < contentLength) {
                    int n = in.read(body, off, contentLength - off);
                    if (n < 0) break;
                    off += n;
                }
            }

            String method = requestLine.split(" ")[0];
            String path = requestLine.split(" ").length > 1
                    ? requestLine.split(" ")[1] : "/";

            String response;
            int code;
            if ("POST".equalsIgnoreCase(method)) {
                final String bodyStr = new String(body, StandardCharsets.UTF_8);
                Log.d(TAG, "POST " + path + " " + bodyStr);
                final String state = parseState(bodyStr);
                if (state != null && listener != null) {
                    main.post(() -> listener.onState(state));
                }
                response = "{\"ok\":true}";
                code = 200;
            } else if ("GET".equalsIgnoreCase(method) && "/health".equals(path)) {
                response = "{\"ok\":true,\"app\":\"clawd-on-desk-android\"}";
                code = 200;
            } else {
                response = "{\"error\":\"not found\"}";
                code = 404;
            }

            byte[] resp = response.getBytes(StandardCharsets.UTF_8);
            String head = "HTTP/1.1 " + code + " OK\r\n"
                    + "Content-Type: application/json; charset=utf-8\r\n"
                    + "x-clawd-server: clawd-on-desk\r\n"  // 原版 OpenClaw 插件靠此头识别 Clawd
                    + "Content-Length: " + resp.length + "\r\n"
                    + "Connection: close\r\n\r\n";
            OutputStream os = sock.getOutputStream();
            os.write(head.getBytes(StandardCharsets.UTF_8));
            os.write(resp);
            os.flush();
        } catch (Exception e) {
            Log.e(TAG, "处理请求失败", e);
        }
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') sb.append((char) c);
            if (sb.length() > 8192) break;
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /** 从插件 JSON 里提取 state 字段 */
    static String parseState(String json) {
        if (json == null) return null;
        int i = json.indexOf("\"state\"");
        if (i < 0) return null;
        int j = json.indexOf(':', i);
        if (j < 0) return null;
        int start = json.indexOf('"', j);
        if (start < 0) return null;
        int end = json.indexOf('"', start + 1);
        if (end < 0) return null;
        String state = json.substring(start + 1, end);
        return state.isEmpty() ? null : state;
    }
}
