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
            if ("/api/installed".equals(path)) {
                byte[] body = buildInstalledJson().getBytes(StandardCharsets.UTF_8);
                send(c.getOutputStream(), 200, "application/json; charset=utf-8", body, head);
                return;
            }
            if ("/api/install".equals(path)) {
                byte[] body = handleInstallApi(query).getBytes(StandardCharsets.UTF_8);
                send(c.getOutputStream(), 200, "application/json; charset=utf-8", body, head);
                return;
            }
            if ("/api/install-status".equals(path)) {
                byte[] body = buildInstallStatusJson(query).getBytes(StandardCharsets.UTF_8);
                send(c.getOutputStream(), 200, "application/json; charset=utf-8", body, head);
                return;
            }
            if ("/api/health".equals(path)) {
                byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
                send(c.getOutputStream(), 200, "application/json; charset=utf-8", body, head);
                return;
            }
            if ("/api/apple/top".equals(path)) {
                byte[] body = buildAppleTopJson(query).getBytes(StandardCharsets.UTF_8);
                send(c.getOutputStream(), 200, "application/json; charset=utf-8", body, head);
                return;
            }
            if ("/api/apple/search".equals(path)) {
                byte[] body = buildAppleSearchJson(query).getBytes(StandardCharsets.UTF_8);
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



    private String buildInstalledJson() {
        try {
            JSONArray arr = new JSONArray();
            java.util.List<android.content.pm.PackageInfo> pkgs = app.getPackageManager().getInstalledPackages(0);
            if (pkgs != null) {
                for (android.content.pm.PackageInfo p : pkgs) {
                    if (p != null && p.packageName != null && !p.packageName.isEmpty()) {
                        arr.put(p.packageName);
                    }
                }
            }
            JSONObject root = new JSONObject();
            root.put("ok", true);
            root.put("packages", arr);
            return root.toString();
        } catch (Throwable e) {
            Log.w(TAG, "cannot list installed packages", e);
            return "{\"ok\":false,\"packages\":[]}";
        }
    }

    private String handleInstallApi(String query) {
        try {
            Map<String, String> q = parseQuery(query);
            String pkg = q.containsKey("pkg") ? q.get("pkg") : q.get("package");
            String name = q.containsKey("name") ? q.get("name") : pkg;
            String url = q.containsKey("url") ? q.get("url") : null;
            if (pkg == null || pkg.trim().isEmpty()) {
                return "{\"ok\":false,\"error\":\"missing_pkg\"}";
            }
            pkg = pkg.trim();
            if (isPackageInstalled(pkg)) {
                JSONObject root = new JSONObject();
                root.put("ok", true);
                root.put("id", pkg);
                root.put("pkg", pkg);
                root.put("state", "installed");
                root.put("percent", 100);
                root.put("message", "Já instalado");
                return root.toString();
            }
            String direct = (url != null && !url.isEmpty()) ? url : ApkSilentInstaller.knownUrlFor(pkg);
            if (direct == null || direct.isEmpty()) {
                JSONObject root = new JSONObject();
                root.put("ok", false);
                root.put("id", pkg);
                root.put("pkg", pkg);
                root.put("state", "fallback");
                root.put("percent", 0);
                root.put("message", "Sem APK direto; usar Google Play");
                root.put("market", "market://details?id=" + pkg);
                return root.toString();
            }
            ApkSilentInstaller.Status st = ApkSilentInstaller.get(app).start(pkg, name, direct);
            return st.toJson().toString();
        } catch (Throwable e) {
            Log.w(TAG, "install api failed", e);
            return "{\"ok\":false,\"error\":\"install_failed\"}";
        }
    }

    private String buildInstallStatusJson(String query) {
        try {
            Map<String, String> q = parseQuery(query);
            String id = q.containsKey("id") ? q.get("id") : q.get("pkg");
            if (id == null || id.trim().isEmpty()) return "{\"ok\":false,\"error\":\"missing_id\"}";
            id = id.trim();
            if (isPackageInstalled(id)) {
                JSONObject root = new JSONObject();
                root.put("ok", true);
                root.put("id", id);
                root.put("pkg", id);
                root.put("state", "installed");
                root.put("percent", 100);
                root.put("message", "Instalado");
                return root.toString();
            }
            ApkSilentInstaller.Status st = ApkSilentInstaller.get(app).getStatus(id);
            if (st == null) {
                JSONObject root = new JSONObject();
                root.put("ok", true);
                root.put("id", id);
                root.put("pkg", id);
                root.put("state", "idle");
                root.put("percent", 0);
                root.put("message", "");
                return root.toString();
            }
            return st.toJson().toString();
        } catch (Throwable e) {
            return "{\"ok\":false,\"error\":\"status_failed\"}";
        }
    }

    private boolean isPackageInstalled(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        try {
            android.content.pm.PackageManager pm = app.getPackageManager();
            pm.getPackageInfo(pkg, 0);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }
    private static Map<String, String> parseQuery(String query) {
        Map<String, String> out = new HashMap<String, String>();
        if (query == null || query.isEmpty()) return out;
        String[] parts = query.split("&");
        for (String part : parts) {
            int eq = part.indexOf('=');
            String k = eq >= 0 ? part.substring(0, eq) : part;
            String v = eq >= 0 ? part.substring(eq + 1) : "";
            try {
                k = URLDecoder.decode(k, "UTF-8");
                v = URLDecoder.decode(v, "UTF-8");
            } catch (Exception ignored) {
            }
            out.put(k, v);
        }
        return out;
    }

    private static String fetchUrl(String urlStr) throws IOException {
        java.net.HttpURLConnection conn = null;
        InputStream in = null;
        try {
            java.net.URL url = new java.net.URL(urlStr);
            conn = (java.net.HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(7000);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", "iDroidHybridStore/1.0");
            conn.setRequestProperty("Accept", "application/json");
            int code = conn.getResponseCode();
            in = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
            if (in == null) return "";
            byte[] bytes = readAll(in);
            return new String(bytes, StandardCharsets.UTF_8);
        } finally {
            closeQuietly(in);
            if (conn != null) {
                try { conn.disconnect(); } catch (Throwable ignored) {}
            }
        }
    }

    private static JSONArray extractAppleResults(String json) {
        JSONArray out = new JSONArray();
        try {
            JSONObject root = new JSONObject(json);
            // Apple RSS feed shape: {feed:{results:[...]}}
            JSONObject feed = root.optJSONObject("feed");
            if (feed != null) {
                JSONArray results = feed.optJSONArray("results");
                if (results != null) return results;
            }
            // iTunes search shape: {results:[...]}
            JSONArray results = root.optJSONArray("results");
            if (results != null) return results;
        } catch (Throwable ignored) {
        }
        return out;
    }

    private String buildAppleTopJson(String query) {
        try {
            Map<String, String> q = parseQuery(query);
            String country = q.containsKey("country") ? q.get("country") : "br";
            if (!country.matches("[a-zA-Z]{2}")) country = "br";
            String limit = q.containsKey("limit") ? q.get("limit") : "25";
            if (!limit.matches("\\d{1,2}")) limit = "25";
            String appsUrl = "https://rss.applemarketingtools.com/api/v2/" + country.toLowerCase(Locale.US) + "/apps/top-free/" + limit + "/apps.json";
            String gamesUrl = "https://rss.applemarketingtools.com/api/v2/" + country.toLowerCase(Locale.US) + "/games/top-free/" + limit + "/games.json";
            JSONArray apps = new JSONArray();
            JSONArray games = new JSONArray();
            try { apps = extractAppleResults(fetchUrl(appsUrl)); } catch (Throwable e) { Log.w(TAG, "apple top apps fetch failed", e); }
            try { games = extractAppleResults(fetchUrl(gamesUrl)); } catch (Throwable e) { Log.w(TAG, "apple top games fetch failed", e); }
            JSONObject root = new JSONObject();
            root.put("ok", true);
            root.put("apps", apps);
            root.put("games", games);
            return root.toString();
        } catch (Throwable e) {
            return "{\"ok\":false,\"apps\":[],\"games\":[]}";
        }
    }

    private String buildAppleSearchJson(String query) {
        try {
            Map<String, String> q = parseQuery(query);
            String term = q.containsKey("q") ? q.get("q") : "";
            String country = q.containsKey("country") ? q.get("country") : "br";
            if (!country.matches("[a-zA-Z]{2}")) country = "br";
            String limit = q.containsKey("limit") ? q.get("limit") : "20";
            if (!limit.matches("\\d{1,2}")) limit = "20";
            if (term.trim().isEmpty()) return "{\"ok\":true,\"results\":[]}";
            String url = "https://itunes.apple.com/search?media=software&entity=software&country=" + country.toLowerCase(Locale.US)
                    + "&limit=" + limit + "&term=" + java.net.URLEncoder.encode(term, "UTF-8");
            JSONArray results = new JSONArray();
            try { results = extractAppleResults(fetchUrl(url)); } catch (Throwable e) { Log.w(TAG, "apple search fetch failed", e); }
            JSONObject root = new JSONObject();
            root.put("ok", true);
            root.put("results", results);
            return root.toString();
        } catch (Throwable e) {
            return "{\"ok\":false,\"results\":[]}";
        }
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
