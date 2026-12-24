// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.store;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Downloads a catalog IPA to the app's private store directory and returns a content URI
 * served by {@link HybridIpaFileProvider}. GitHub catalog entries are resolved through the
 * repository's latest release API so no release URL has to be hard-coded in the catalog.
 */
public final class IpaDownloadManager {
    private static final String TAG = "iDroidStore";
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 45_000;
    private static final int MAX_JSON_BYTES = 2 << 20;

    public interface Callback {
        void onStatus(String message, int percent);
        void onReady(Uri uri, File file);
        void onFailure(String message);
    }

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "idroid-ipa-download");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private volatile HttpURLConnection active;

    public IpaDownloadManager(Context context) {
        this.app = context.getApplicationContext();
    }

    public void cancel() {
        cancelled.set(true);
        HttpURLConnection c = active;
        if (c != null) {
            try {
                c.disconnect();
            } catch (RuntimeException ignored) {
            }
        }
    }

    public void close() {
        closed.set(true);
        cancel();
        executor.shutdownNow();
    }

    /** Downloads an entry; callbacks are delivered on the main thread. */
    public void download(final IpaCatalogParser.IpaEntry entry, final Callback callback) {
        if (entry == null) {
            if (callback != null) postFailure(callback, "Item inválido");
            return;
        }
        if (closed.get()) return;
        cancelled.set(false);
        executor.execute(() -> {
            File part = null;
            try {
                postStatus(callback, "Resolvendo download…", 0);
                Resolved resolved = resolve(entry);
                if (cancelled.get() || closed.get()) return;
                File dir = HybridIpaFileProvider.baseDir(app);
                if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory())
                    throw new IOException("não foi possível criar a pasta de downloads");
                String name = sanitizeFileName(resolved.fileName);
                if (!name.toLowerCase(Locale.ROOT).endsWith(".ipa")) name += ".ipa";
                File dest = new File(dir, name);
                part = new File(dir, "." + name + ".part-" + System.nanoTime());
                postStatus(callback, "Baixando " + entry.name + "…", 0);
                long total = resolved.size;
                long copied = 0;
                int lastPercent = -1;
                MessageDigest digest;
                try {
                    digest = MessageDigest.getInstance("SHA-256");
                } catch (NoSuchAlgorithmException e) {
                    throw new IOException("SHA-256 indisponível", e);
                }
                try (InputStream in = openStream(resolved.url);
                     FileOutputStream out = new FileOutputStream(part)) {
                    byte[] buffer = new byte[32 * 1024];
                    long lastReport = 0L;
                    for (int n; (n = in.read(buffer)) >= 0; ) {
                        if (cancelled.get() || closed.get()) throw new IOException("cancelado");
                        if (n == 0) continue;
                        out.write(buffer, 0, n);
                        digest.update(buffer, 0, n);
                        copied += n;
                        if (total > 0) {
                            int percent = (int) Math.min(100L, copied * 100L / total);
                            long now = System.currentTimeMillis();
                            if (percent != lastPercent && (percent == 0 || percent >= 100
                                    || now - lastReport >= 120L)) {
                                lastPercent = percent;
                                lastReport = now;
                                postStatus(callback, "Baixando… " + percent + "%", percent);
                            }
                        } else {
                            long now = System.currentTimeMillis();
                            if (now - lastReport >= 250L) {
                                lastReport = now;
                                postStatus(callback,
                                        "Baixando… " + formatBytes(copied), -1);
                            }
                        }
                    }
                    out.flush();
                }
                if (cancelled.get() || closed.get()) throw new IOException("cancelado");
                if (resolved.expectedSha256 != null && !resolved.expectedSha256.isEmpty()) {
                    String actual = hex(digest.digest());
                    if (!actual.equalsIgnoreCase(resolved.expectedSha256)) {
                        throw new IOException("SHA-256 do IPA não corresponde ao catálogo");
                    }
                }
                if (dest.exists() && !dest.delete()) {
                    // Try rename anyway; on failure report a clear error below.
                }
                if (!part.renameTo(dest)) {
                    throw new IOException("não foi possível publicar o IPA");
                }
                File ready = dest;
                part = null;
                Uri uri = HybridIpaFileProvider.uriFor(app, ready);
                postStatus(callback, "Pronto para instalar", 100);
                postReady(callback, uri, ready);
            } catch (IOException | JSONException | RuntimeException e) {
                if (!cancelled.get() && !closed.get()) {
                    Log.w(TAG, "IPA download failed: " + entry.id, e);
                    postFailure(callback, e.getMessage() == null ? "Falha no download do IPA"
                            : e.getMessage());
                }
            } finally {
                HttpURLConnection connection = active;
                active = null;
                if (connection != null) {
                    try {
                        connection.disconnect();
                    } catch (RuntimeException ignored) {
                    }
                }
                if (part != null) part.delete();
            }
        });
    }

    private static final class Resolved {
        final String url;
        final String fileName;
        final String expectedSha256;
        final long size;

        Resolved(String url, String fileName, String expectedSha256, long size) {
            this.url = url;
            this.fileName = fileName;
            this.expectedSha256 = expectedSha256;
            this.size = size;
        }
    }

    private Resolved resolve(IpaCatalogParser.IpaEntry entry) throws IOException, JSONException {
        String repo = entry.repo == null ? "" : entry.repo.trim();
        String direct = entry.url == null ? "" : entry.url.trim();
        if (!repo.isEmpty()) {
            return resolveGithub(repo, entry);
        }
        if (!direct.isEmpty()) {
            String lower = direct.toLowerCase(Locale.ROOT);
            if (lower.contains("api.github.com/repos/") && lower.contains("/releases")) {
                JSONObject release = new JSONObject(fetchText(direct));
                String repoName = "";
                if (lower.contains("/repos/")) {
                    int start = lower.indexOf("/repos/") + 7;
                    int end = lower.indexOf("/releases", start);
                    if (end > start) repoName = direct.substring(start, end);
                }
                return fromGithubRelease(release, entry, repoName);
            }
            if (lower.startsWith("https://github.com/") && !entry.isDirectUrl()) {
                String rest = direct.substring("https://github.com/".length());
                if (rest.endsWith("/")) rest = rest.substring(0, rest.length() - 1);
                int slash = rest.indexOf('/');
                if (slash > 0) {
                    String candidate = rest.substring(0, slash) + "/"
                            + rest.substring(slash + 1).split("/")[0];
                    return resolveGithub(candidate, entry);
                }
            }
            return new Resolved(direct, fileNameFor(entry, direct), entry.sha256, entry.size);
        }
        throw new IOException("Catálogo sem URL de download");
    }

    private Resolved resolveGithub(String repo, IpaCatalogParser.IpaEntry entry)
            throws IOException, JSONException {
        String clean = repo.trim();
        if (clean.startsWith("https://github.com/")) clean = clean.substring("https://github.com/".length());
        while (clean.startsWith("/")) clean = clean.substring(1);
        if (clean.endsWith("/")) clean = clean.substring(0, clean.length() - 1);
        String[] pieces = clean.split("/");
        if (pieces.length < 2 || pieces[0].isEmpty() || pieces[1].isEmpty())
            throw new IOException("Repositório GitHub inválido: " + repo);
        String api = "https://api.github.com/repos/" + pieces[0] + "/" + pieces[1]
                + "/releases/latest";
        JSONObject release = new JSONObject(fetchText(api));
        return fromGithubRelease(release, entry, pieces[0] + "/" + pieces[1]);
    }

    private Resolved fromGithubRelease(JSONObject release, IpaCatalogParser.IpaEntry entry,
                                       String repo) throws IOException {
        JSONArray assets = release.optJSONArray("assets");
        if (assets == null) throw new IOException("Release sem arquivos");
        Pattern pattern;
        try {
            pattern = Pattern.compile(entry.assetPattern == null || entry.assetPattern.isEmpty()
                    ? "(?i)\\.ipa$" : entry.assetPattern);
        } catch (PatternSyntaxException e) {
            pattern = Pattern.compile("(?i)\\.ipa$");
        }
        JSONObject chosen = null;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.optJSONObject(i);
            if (asset == null) continue;
            String name = asset.optString("name", "");
            if (name.isEmpty()) continue;
            if (pattern.matcher(name).find()) {
                chosen = asset;
                break;
            }
        }
        if (chosen == null) {
            String version = release.optString("tag_name", "");
            throw new IOException("Nenhum IPA no release " + (version.isEmpty() ? "" : version + " ")
                    + "de " + repo);
        }
        String url = chosen.optString("browser_download_url", "");
        if (url.isEmpty()) throw new IOException("Asset sem URL de download");
        String name = chosen.optString("name", entry.name + ".ipa");
        String digest = chosen.optString("digest", "");
        String sha = entry.sha256;
        if (digest.toLowerCase(Locale.ROOT).startsWith("sha256:"))
            sha = digest.substring("sha256:".length());
        long size = chosen.optLong("size", entry.size);
        return new Resolved(url, name, sha, size);
    }

    private static String fileNameFor(IpaCatalogParser.IpaEntry entry, String url) {
        String name = "";
        try {
            String path = new URL(url).getPath();
            int slash = path.lastIndexOf('/');
            name = slash >= 0 ? path.substring(slash + 1) : path;
        } catch (IOException ignored) {
        }
        if (name.isEmpty()) name = entry.name + ".ipa";
        if (!name.toLowerCase(Locale.ROOT).endsWith(".ipa")) name = name + ".ipa";
        return name;
    }

    private static String sanitizeFileName(String name) {
        if (name == null) return "app.ipa";
        String base = name;
        int slash = Math.max(base.lastIndexOf('/'), base.lastIndexOf('\\'));
        if (slash >= 0) base = base.substring(slash + 1);
        StringBuilder out = new StringBuilder(base.length());
        for (int i = 0; i < base.length(); i++) {
            char c = base.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '-' || c == '_') {
                out.append(c);
            } else {
                out.append('_');
            }
        }
        String value = out.toString();
        if (value.isEmpty() || ".".equals(value) || "..".equals(value)) return "app.ipa";
        return value;
    }

    private InputStream openStream(String rawUrl) throws IOException {
        String current = rawUrl;
        for (int redirects = 0; redirects < 6; redirects++) {
            if (cancelled.get() || closed.get()) throw new IOException("cancelado");
            HttpURLConnection c = (HttpURLConnection) new URL(current).openConnection();
            active = c;
            try {
                c.setConnectTimeout(CONNECT_TIMEOUT_MS);
                c.setReadTimeout(READ_TIMEOUT_MS);
                c.setInstanceFollowRedirects(false);
                c.setRequestProperty("User-Agent", "iDroid-HybridStore/1.0");
                c.setRequestProperty("Accept", "application/octet-stream, application/zip, */*");
                int code = c.getResponseCode();
                if (code >= 300 && code < 400) {
                    String location = c.getHeaderField("Location");
                    if (location == null || location.isEmpty())
                        throw new IOException("redirecionamento sem destino");
                    current = new URL(new URL(current), location).toString();
                    c.disconnect();
                    continue;
                }
                if (code < 200 || code >= 300) throw new IOException("HTTP " + code);
                return c.getInputStream();
            } catch (IOException e) {
                c.disconnect();
                throw e;
            }
        }
        throw new IOException("redirecionamentos demais");
    }

    private static String fetchText(String url) throws IOException {
        try (InputStream in = openTextStream(url)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int total = 0;
            for (int n; (n = in.read(buffer)) >= 0; ) {
                if (n == 0) continue;
                total += n;
                if (total > MAX_JSON_BYTES) throw new IOException("resposta grande demais");
                out.write(buffer, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static InputStream openTextStream(String rawUrl) throws IOException {
        String current = rawUrl;
        for (int redirects = 0; redirects < 6; redirects++) {
            HttpURLConnection c = (HttpURLConnection) new URL(current).openConnection();
            try {
                c.setConnectTimeout(CONNECT_TIMEOUT_MS);
                c.setReadTimeout(READ_TIMEOUT_MS);
                c.setInstanceFollowRedirects(false);
                c.setRequestProperty("User-Agent", "iDroid-HybridStore/1.0");
                c.setRequestProperty("Accept", "application/vnd.github+json, application/json");
                int code = c.getResponseCode();
                if (code >= 300 && code < 400) {
                    String location = c.getHeaderField("Location");
                    if (location == null || location.isEmpty())
                        throw new IOException("redirecionamento sem destino");
                    current = new URL(new URL(current), location).toString();
                    c.disconnect();
                    continue;
                }
                if (code < 200 || code >= 300) throw new IOException("HTTP " + code);
                return c.getInputStream();
            } catch (IOException e) {
                c.disconnect();
                throw e;
            }
        }
        throw new IOException("redirecionamentos demais");
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            out.append(Character.forDigit((b >>> 4) & 0xf, 16));
            out.append(Character.forDigit(b & 0xf, 16));
        }
        return out.toString();
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    private void postStatus(Callback cb, String message, int percent) {
        if (cb == null || closed.get()) return;
        main.post(() -> {
            if (!closed.get()) cb.onStatus(message, percent);
        });
    }

    private void postReady(Callback cb, Uri uri, File file) {
        if (cb == null || closed.get()) return;
        main.post(() -> {
            if (!closed.get()) cb.onReady(uri, file);
        });
    }

    private void postFailure(Callback cb, String message) {
        if (cb == null || closed.get()) return;
        main.post(() -> {
            if (!closed.get()) cb.onFailure(message);
        });
    }
}
