// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.store;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Local loopback HTTP server that serves the Apple-style WebKit App Store UI from assets and
 * exposes a small JSON API for the catalog. Bound to 127.0.0.1:48921 as required by the hybrid
 * store WebClip.
 */
public final class HybridAppStoreServer implements Closeable {
    private static final String TAG = "iDroidStore";
    public static final String HOST = "127.0.0.1";
    public static final int PORT = 48921;
    public static final String BASE_URL = "http://" + HOST + ":" + PORT + "/";

    private static final Object LOCK = new Object();
    private static HybridAppStoreServer instance;

    private final Context app;
    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "hybrid-store-http");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean running;
    private ServerSocket socket;
    private Thread acceptThread;

    private HybridAppStoreServer(Context context) {
        this.app = context.getApplicationContext();
    }

    public static HybridAppStoreServer start(Context context) {
        synchronized (LOCK) {
            if (instance != null && instance.running) return instance;
            if (instance != null) instance.close();
            HybridAppStoreServer server = new HybridAppStoreServer(context);
            server.startInternal();
            instance = server;
            return server;
        }
    }

    public static boolean isRunning() {
        synchronized (LOCK) {
            return instance != null && instance.running;
        }
    }

    private void startInternal() {
        try {
            socket = new ServerSocket(PORT, 16, InetAddress.getByName(HOST));
            running = true;
            acceptThread = new Thread(this::acceptLoop, "hybrid-store-accept");
            acceptThread.setDaemon(true);
            acceptThread.start();
            Log.i(TAG, "hybrid store server listening on " + BASE_URL);
        } catch (IOException e) {
            running = false;
            closeQuietly(socket);
            socket = null;
            Log.w(TAG, "cannot start hybrid store server", e);
        }
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket client = socket.accept();
                pool.execute(() -> handle(client));
            } catch (IOException e) {
                if (running) Log.w(TAG, "store server accept failed", e);
            }
        }
    }

    private void handle(Socket client) {
        try (Socket c = client) {
            c.setSoTimeout(10000);
            BufferedInputStream in = new BufferedInputStream(c.getInputStream());
            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) return;
            String[] parts = requestLine.split(" ");
            String method = parts.length > 0 ? parts[0] : "GET";
            String target = parts.length > 1 ? parts[1] : "/";
            // Drain headers.
            String line;
            int contentLength = 0;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                String lower = line.toLowerCase(Locale.US);
                if (lower.startsWith("content-length:")) {
                    try { contentLength = Integer.parseInt(line.substring(15).trim()); } catch (NumberFormatException ignored) {}
                }
            }
            if (contentLength > 0) {
                skipFully(in, contentLength);
            }

            String path = target;
            String query = "";
            int q = target.indexOf('?');
            if (q >= 0) { path = target.substring(0, q); query = target.substring(q + 1); }

            if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
                send(c.getOutputStream(), 405, "text/plain; charset=utf-8", "Method Not Allowed".getBytes(StandardCharsets.UTF_8), "GET".equalsIgnoreCase(method));
                return;
            }
            boolean head = "HEAD".equalsIgnoreCase(method);
            if ("/api/catalog".equals(path)) {
                byte[] body = buildCatalogJson(query).getBytes(StandardCharsets.UTF_8);
                send(c.getOutputStream(), 200, "application/json; charset=utf-8", body, head);
                return;
            }
            if ("/api/health".equals(path)) {
                byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
                send(c.getOutputStream(), 200, "application/json; charset=utf-8", body, head);
                return;
            }

            serveAsset(c.getOutputStream(), path, head);
        } catch (Throwable e) {
            Log.w(TAG, "store server request failed", e);
        }
    }

    private void serveAsset(OutputStream rawOut, String path, boolean head) throws IOException {
        String clean = path;
        if (clean == null || clean.isEmpty() || "/".equals(clean)) clean = "/index.html";
        clean = clean.replace('\\', '/');
        if (clean.contains("..")) {
            send(rawOut, 400, "text/plain; charset=utf-8", "Bad Request".getBytes(StandardCharsets.UTF_8), head);
            return;
        }
        if (clean.startsWith("/")) clean = clean.substring(1);
        String assetPath = "hybrid-store/" + clean;
        byte[] body = readAsset(assetPath);
        if (body == null && !clean.contains(".")) {
            body = readAsset(assetPath + "/index.html");
            if (body != null) clean = clean + "/index.html";
        }
        if (body == null) {
            send(rawOut, 404, "text/plain; charset=utf-8", "Not Found".getBytes(StandardCharsets.UTF_8), head);
            return;
        }
        send(rawOut, 200, mimeType(clean), body, head);
    }

    private byte[] readAsset(String assetPath) {
        InputStream in = null;
        try {
            in = app.getAssets().open(assetPath);
            return readAll(in);
        } catch (IOException e) {
            return null;
        } finally {
            closeQuietly(in);
        }
    }

    private String buildCatalogJson(String query) {
        try {
            JSONObject root = new JSONObject();
            JSONArray ipa = new JSONArray();
            IpaCatalogParser.Catalog catalog = IpaCatalogParser.loadEmbedded();
            if (catalog != null && catalog.entries != null) {
                for (IpaCatalogParser.IpaEntry e : catalog.entries) {
                    JSONObject o = new JSONObject();
                    o.put("id", e.id);
                    o.put("name", e.name);
                    o.put("subtitle", e.description != null ? e.description : e.category);
                    o.put("url", e.url);
                    o.put("bundleId", e.bundleId);
                    ipa.put(o);
                }
            }
            root.put("ipa", ipa);
            root.put("fdroid", new JSONArray());
            root.put("ok", true);
            return root.toString();
        } catch (Throwable e) {
            return "{\"ok\":false,\"ipa\":[],\"fdroid\":[]}";
        }
    }

    private static void send(OutputStream rawOut, int status, String contentType, byte[] body, boolean head) throws IOException {
        BufferedOutputStream out = new BufferedOutputStream(rawOut);
        String reason = reason(status);
        byte[] safeBody = body != null ? body : new byte[0];
        String headers = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + safeBody.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "\r\n";
        out.write(headers.getBytes(StandardCharsets.US_ASCII));
        if (!head) out.write(safeBody);
        out.flush();
    }

    private static String reason(int status) {
        switch (status) {
            case 200: return "OK";
            case 400: return "Bad Request";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            default: return "OK";
        }
    }

    private static String mimeType(String path) {
        String p = path.toLowerCase(Locale.US);
        if (p.endsWith(".html") || p.endsWith(".htm")) return "text/html; charset=utf-8";
        if (p.endsWith(".css")) return "text/css; charset=utf-8";
        if (p.endsWith(".js")) return "application/javascript; charset=utf-8";
        if (p.endsWith(".json")) return "application/json; charset=utf-8";
        if (p.endsWith(".svg")) return "image/svg+xml";
        if (p.endsWith(".png")) return "image/png";
        if (p.endsWith(".jpg") || p.endsWith(".jpeg")) return "image/jpeg";
        if (p.endsWith(".webp")) return "image/webp";
        if (p.endsWith(".ico")) return "image/x-icon";
        return "application/octet-stream";
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
        int b;
        boolean sawCr = false;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (sawCr) { buf.write('\r'); sawCr = false; }
            if (b == '\r') { sawCr = true; continue; }
            buf.write(b);
            if (buf.size() > 8192) break;
        }
        if (b == -1 && buf.size() == 0) return null;
        return buf.toString("UTF-8");
    }

    private static void skipFully(InputStream in, int n) throws IOException {
        long remaining = n;
        while (remaining > 0) {
            long skipped = in.skip(remaining);
            if (skipped > 0) { remaining -= skipped; continue; }
            if (in.read() == -1) break;
            remaining--;
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
        return out.toByteArray();
    }

    private static void closeQuietly(Closeable c) {
        if (c == null) return;
        try { c.close(); } catch (Throwable ignored) {}
    }

    @Override
    public void close() {
        running = false;
        closeQuietly(socket);
        socket = null;
        pool.shutdownNow();
    }
}
