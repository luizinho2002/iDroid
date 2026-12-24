// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.store;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import rikka.shizuku.Shizuku;

/**
 * Downloads APKs for the hybrid store and installs them. It prefers Shizuku's shell when the
 * user already granted Shizuku access (so F-Droid updates can be silent), and otherwise uses
 * Android's public PackageInstaller session, which shows the normal system confirmation.
 */
public final class ApkInstaller {
    private static final String TAG = "iDroidStore";
    private static final String STATUS_ACTION = "com.idroid.hybrid.store.INSTALL_STATUS";
    private static final String EXTRA_ID = "com.idroid.hybrid.store.CALLBACK_ID";
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 45_000;

    public interface Callback {
        /** percent is 0..100, or -1 when the total size is unknown. */
        void onProgress(int percent, String message);
        void onSuccess(String message);
        void onFailure(String message);
        /** Launch this intent so the user can confirm the PackageInstaller session. */
        void onConfirm(Intent confirmationIntent);
        /** Launch this settings intent so the user can allow unknown app installs. */
        void onPermissionRequired(Intent settingsIntent);
    }

    private static final class PendingSession {
        final int sessionId;
        final Callback callback;

        PendingSession(int sessionId, Callback callback) {
            this.sessionId = sessionId;
            this.callback = callback;
        }
    }

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "idroid-apk-installer");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final AtomicInteger callbackIds = new AtomicInteger(1);
    private final Map<Integer, PendingSession> pending = new ConcurrentHashMap<>();
    private volatile HttpURLConnection activeDownload;
    private volatile Process activeProcess;

    private final BroadcastReceiver statusReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            handleInstallStatus(intent);
        }
    };

    public ApkInstaller(Context context) {
        this.app = context.getApplicationContext();
        IntentFilter filter = new IntentFilter(STATUS_ACTION);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                app.registerReceiver(statusReceiver, filter);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "cannot register install status receiver", e);
        }
    }

    public void cancel() {
        cancelled.set(true);
        HttpURLConnection c = activeDownload;
        if (c != null) {
            try {
                c.disconnect();
            } catch (RuntimeException ignored) {
            }
        }
        Process p = activeProcess;
        if (p != null) {
            try {
                p.destroy();
            } catch (RuntimeException ignored) {
            }
        }
    }

    public void close() {
        closed.set(true);
        cancel();
        executor.shutdownNow();
        pending.clear();
        try {
            app.unregisterReceiver(statusReceiver);
        } catch (RuntimeException ignored) {
        }
        main.removeCallbacksAndMessages(null);
    }

    /** Downloads an APK and installs it. Callbacks arrive on the main thread. */
    public void installFromUrl(final String url, final String fileName,
                               final String expectedSha256, final Callback callback) {
        if (closed.get()) return;
        cancelled.set(false);
        executor.execute(() -> {
            File part = null;
            try {
                if (url == null || url.trim().isEmpty())
                    throw new IOException("URL do APK ausente");
                File dir = new File(app.getCacheDir(), "apk-downloads");
                if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory())
                    throw new IOException("não foi possível criar a pasta de APKs");
                String name = sanitizeFileName(fileName == null || fileName.isEmpty()
                        ? "download.apk" : fileName);
                if (!name.toLowerCase(Locale.ROOT).endsWith(".apk")) name += ".apk";
                File dest = new File(dir, name);
                part = new File(dir, "." + name + ".part-" + System.nanoTime());
                postProgress(callback, 0, "Baixando…");
                downloadToFile(url.trim(), part, expectedSha256, callback);
                if (cancelled.get() || closed.get()) throw new IOException("cancelado");
                if (dest.exists()) dest.delete();
                if (!part.renameTo(dest)) throw new IOException("não foi possível salvar o APK");
                File apk = dest;
                part = null;
                installFileInternal(apk, callback);
            } catch (IOException | RuntimeException e) {
                if (!cancelled.get() && !closed.get()) {
                    Log.w(TAG, "APK install failed", e);
                    postFailure(callback, e.getMessage() == null ? "Falha ao instalar o APK"
                            : e.getMessage());
                }
            } finally {
                if (part != null) part.delete();
            }
        });
    }

    /** Installs an existing APK file (for callers that already downloaded it). */
    public void installFile(final File apk, final Callback callback) {
        if (closed.get()) return;
        cancelled.set(false);
        executor.execute(() -> {
            try {
                if (apk == null || !apk.isFile()) throw new IOException("APK não encontrado");
                installFileInternal(apk, callback);
            } catch (IOException | RuntimeException e) {
                if (!cancelled.get() && !closed.get()) {
                    postFailure(callback, e.getMessage() == null ? "Falha ao instalar o APK"
                            : e.getMessage());
                }
            }
        });
    }

    private void downloadToFile(String rawUrl, File part, String expectedSha256,
                                Callback callback) throws IOException {
        String current = rawUrl;
        for (int redirects = 0; redirects < 6; redirects++) {
            if (cancelled.get() || closed.get()) throw new IOException("cancelado");
            HttpURLConnection c = (HttpURLConnection) new URL(current).openConnection();
            activeDownload = c;
            try {
                c.setConnectTimeout(CONNECT_TIMEOUT_MS);
                c.setReadTimeout(READ_TIMEOUT_MS);
                c.setInstanceFollowRedirects(false);
                c.setRequestProperty("User-Agent", "iDroid-HybridStore/1.0");
                c.setRequestProperty("Accept", "application/vnd.android.package-archive, */*");
                int code = c.getResponseCode();
                if (code >= 300 && code < 400) {
                    String location = c.getHeaderField("Location");
                    if (location == null || location.isEmpty())
                        throw new IOException("redirecionamento sem destino");
                    current = new URL(new URL(current), location).toString();
                    continue;
                }
                if (code < 200 || code >= 300) throw new IOException("HTTP " + code);
                long total = c.getContentLengthLong();
                long copied = 0;
                int lastPercent = -1;
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                try (InputStream in = c.getInputStream();
                     OutputStream out = new FileOutputStream(part)) {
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
                                postProgress(callback, percent, "Baixando… " + percent + "%");
                            }
                        } else {
                            long now = System.currentTimeMillis();
                            if (now - lastReport >= 250L) {
                                lastReport = now;
                                postProgress(callback, -1,
                                        "Baixando… " + formatBytes(copied));
                            }
                        }
                    }
                    out.flush();
                }
                if (expectedSha256 != null && !expectedSha256.isEmpty()) {
                    byte[] hash = digest.digest();
                    StringBuilder hex = new StringBuilder(hash.length * 2);
                    for (byte b : hash) {
                        hex.append(Character.forDigit((b >>> 4) & 0xf, 16));
                        hex.append(Character.forDigit(b & 0xf, 16));
                    }
                    if (!hex.toString().equalsIgnoreCase(expectedSha256))
                        throw new IOException("SHA-256 do APK não corresponde ao repositório");
                }
                activeDownload = null;
                return;
            } catch (java.security.NoSuchAlgorithmException e) {
                throw new IOException("SHA-256 indisponível", e);
            } finally {
                if (activeDownload == c) activeDownload = null;
                c.disconnect();
            }
        }
        throw new IOException("redirecionamentos demais");
    }

    private void installFileInternal(File apk, Callback callback) throws IOException {
        if (closed.get()) return;
        postProgress(callback, 100, "Instalando…");
        if (isShizukuReady()) {
            if (tryShizuku(apk, callback)) return;
        }
        installWithPackageInstaller(apk, callback);
    }

    private static boolean isShizukuReady() {
        try {
            return Shizuku.pingBinder()
                    && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Runs `pm install` through Shizuku's shell. The APK is streamed over stdin so the
     * shell never needs access to the app's private cache directory.
     */
    private boolean tryShizuku(File apk, Callback callback) {
        Process process = null;
        try {
            Method newProcess = Shizuku.class.getDeclaredMethod(
                    "newProcess", String[].class, String[].class, String.class);
            newProcess.setAccessible(true);
            String remote = "/data/local/tmp/idroid-store-" + System.nanoTime() + ".apk";
            String script = "dest='" + remote + "'; cat > \"$dest\" && "
                    + "pm install -r \"$dest\"; rc=$?; rm -f \"$dest\"; exit $rc";
            String[] command = {"/system/bin/sh", "-c", script};
            Object result = newProcess.invoke(null, new Object[] {command, null, null});
            if (!(result instanceof Process)) return false;
            final Process running = (Process) result;
            process = running;
            activeProcess = running;
            postProgress(callback, -1, "Instalando via Shizuku…");
            final ByteArrayOutputStream error = new ByteArrayOutputStream();
            Thread errReader = new Thread(() -> readLimited(running.getErrorStream(), error, 8192),
                    "idroid-pm-err");
            errReader.setDaemon(true);
            errReader.start();
            try (InputStream in = new FileInputStream(apk);
                 OutputStream out = running.getOutputStream()) {
                byte[] buffer = new byte[32 * 1024];
                for (int n; (n = in.read(buffer)) >= 0; ) {
                    if (cancelled.get() || closed.get()) throw new IOException("cancelado");
                    if (n > 0) out.write(buffer, 0, n);
                }
                out.flush();
            }
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            readLimited(running.getInputStream(), output, 8192);
            int exit = running.waitFor();
            try {
                errReader.join(2000L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            String outText = output.toString(StandardCharsets.UTF_8.name()).trim();
            String errText = error.toString(StandardCharsets.UTF_8.name()).trim();
            if (exit == 0 && (outText + errText).toLowerCase(Locale.ROOT).contains("success")
                    || exit == 0 && outText.isEmpty() && errText.isEmpty()) {
                postSuccess(callback, "Instalado");
                return true;
            }
            String message = "pm install falhou (código " + exit + ")";
            String detail = !errText.isEmpty() ? errText : outText;
            if (!detail.isEmpty()) message += ": " + lastLines(detail, 3);
            postFailure(callback, message);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Throwable t) {
            // Shizuku's binder may have died or the reflection contract changed; fall back to
            // the public PackageInstaller instead of leaving the user without an install.
            Log.w(TAG, "Shizuku install unavailable, using PackageInstaller", t);
            return false;
        } finally {
            if (activeProcess == process) activeProcess = null;
        }
    }

    private void installWithPackageInstaller(File apk, Callback callback) throws IOException {
        if (Build.VERSION.SDK_INT >= 26
                && !app.getPackageManager().canRequestPackageInstalls()) {
            Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + app.getPackageName()))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            postPermissionRequired(callback, settings);
            return;
        }
        PackageInstaller installer = app.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setSize(apk.length());
        try {
            params.setInstallReason(PackageManager.INSTALL_REASON_USER);
            // Added in Android 14 (API 34): older releases reject the method at runtime.
            if (Build.VERSION.SDK_INT >= 34)
                params.setInstallerPackageName(app.getPackageName());
        } catch (RuntimeException ignored) {
        }
        int sessionId = -1;
        PackageInstaller.Session session = null;
        int callbackId = callbackIds.getAndIncrement();
        try {
            sessionId = installer.createSession(params);
            session = installer.openSession(sessionId);
            try (InputStream in = new FileInputStream(apk);
                 OutputStream out = session.openWrite("base.apk", 0, apk.length())) {
                byte[] buffer = new byte[32 * 1024];
                for (int n; (n = in.read(buffer)) >= 0; ) {
                    if (n > 0) out.write(buffer, 0, n);
                }
                session.fsync(out);
            }
            pending.put(callbackId, new PendingSession(sessionId, callback));
            Intent status = new Intent(STATUS_ACTION).setPackage(app.getPackageName())
                    .putExtra(EXTRA_ID, callbackId);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
            PendingIntent pi = PendingIntent.getBroadcast(app, callbackId, status, flags);
            session.commit(pi.getIntentSender());
            session.close();
            session = null;
            postProgress(callback, 95, "Aguardando confirmação…");
        } catch (IOException | RuntimeException e) {
            pending.remove(callbackId);
            if (sessionId >= 0) {
                try {
                    installer.abandonSession(sessionId);
                } catch (RuntimeException ignored) {
                }
            }
            if (e instanceof IOException) throw (IOException) e;
            throw new IOException("não foi possível iniciar a instalação", e);
        } finally {
            if (session != null) {
                try {
                    session.close();
                } catch (RuntimeException ignored) {
                }
            }
        }
    }

    @SuppressWarnings("deprecation")
    private void handleInstallStatus(Intent intent) {
        if (intent == null) return;
        int callbackId = intent.getIntExtra(EXTRA_ID, -1);
        PendingSession session = pending.get(callbackId);
        if (session == null) return;
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS,
                PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirmation = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirmation != null) {
                confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                if (session.callback != null) {
                    try {
                        session.callback.onConfirm(confirmation);
                    } catch (RuntimeException e) {
                        Log.w(TAG, "install confirm callback failed", e);
                    }
                }
            }
            return;
        }
        pending.remove(callbackId);
        if (status == PackageInstaller.STATUS_SUCCESS) {
            if (session.callback != null) {
                try {
                    session.callback.onSuccess("Instalado");
                } catch (RuntimeException e) {
                    Log.w(TAG, "install success callback failed", e);
                }
            }
            return;
        }
        String detail = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        String message;
        switch (status) {
            case PackageInstaller.STATUS_FAILURE_BLOCKED:
                message = "Instalação bloqueada pelo sistema";
                break;
            case PackageInstaller.STATUS_FAILURE_ABORTED:
                message = "Instalação cancelada";
                break;
            case PackageInstaller.STATUS_FAILURE_CONFLICT:
                message = "Conflito com uma versão já instalada";
                break;
            case PackageInstaller.STATUS_FAILURE_INCOMPATIBLE:
                message = "APK incompatível com este Android";
                break;
            case PackageInstaller.STATUS_FAILURE_INVALID:
                message = "APK inválido";
                break;
            case PackageInstaller.STATUS_FAILURE_STORAGE:
                message = "Armazenamento insuficiente";
                break;
            default:
                message = "Falha ao instalar";
                break;
        }
        if (detail != null && !detail.trim().isEmpty()) message += ": " + detail.trim();
        if (session.callback != null) {
            try {
                session.callback.onFailure(message);
            } catch (RuntimeException e) {
                Log.w(TAG, "install failure callback failed", e);
            }
        }
    }

    private static void readLimited(InputStream in, ByteArrayOutputStream out, int limit) {
        try (InputStream stream = in) {
            byte[] buffer = new byte[4096];
            int total = 0;
            for (int n; (n = stream.read(buffer)) >= 0; ) {
                if (n == 0) continue;
                total += n;
                if (total > limit) {
                    int keep = Math.max(0, limit - (total - n));
                    if (keep > 0) out.write(buffer, 0, keep);
                    break;
                }
                out.write(buffer, 0, n);
            }
        } catch (IOException ignored) {
        }
    }

    private static String lastLines(String text, int count) {
        String[] lines = text.replace("\r", "").split("\n");
        StringBuilder out = new StringBuilder();
        for (int i = Math.max(0, lines.length - count); i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty()) continue;
            if (out.length() > 0) out.append(" / ");
            out.append(line);
        }
        return out.length() == 0 ? text : out.toString();
    }

    private static String sanitizeFileName(String name) {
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
        if (value.isEmpty() || ".".equals(value) || "..".equals(value)) return "download.apk";
        return value;
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    private void postProgress(Callback cb, int percent, String message) {
        if (cb == null || closed.get()) return;
        main.post(() -> {
            if (!closed.get()) cb.onProgress(percent, message);
        });
    }

    private void postSuccess(Callback cb, String message) {
        if (cb == null || closed.get()) return;
        main.post(() -> {
            if (!closed.get()) cb.onSuccess(message);
        });
    }

    private void postFailure(Callback cb, String message) {
        if (cb == null || closed.get()) return;
        main.post(() -> {
            if (!closed.get()) cb.onFailure(message);
        });
    }

    private void postConfirm(Callback cb, Intent intent) {
        if (cb == null || closed.get()) return;
        main.post(() -> {
            if (!closed.get()) cb.onConfirm(intent);
        });
    }

    private void postPermissionRequired(Callback cb, Intent intent) {
        if (cb == null || closed.get()) return;
        main.post(() -> {
            if (!closed.get()) cb.onPermissionRequired(intent);
        });
    }
}
