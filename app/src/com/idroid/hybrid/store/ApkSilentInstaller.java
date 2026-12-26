// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.store;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.IntentSender;
import android.content.pm.PackageInstaller;
import android.os.Build;
import android.util.Log;

import com.idroid.hybrid.bridge.HybridBridgeRuntime;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Background APK downloader/installer for the hybrid App Store web UI.
 * Reports real progress (0-100) and installs via PackageInstaller.Session, with a best-effort
 * silent Shizuku shell install before falling back to the standard Android confirmation.
 */
public final class ApkSilentInstaller {
    private static final String TAG = "iDroidStore";
    private static final String ACTION_COMMIT = "com.idroid.hybrid.store.APK_COMMIT";
    private static final String EXTRA_ID = "id";
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 45_000;

    public static final class Status {
        public volatile String id = "";
        public volatile String pkg = "";
        public volatile String name = "";
        public volatile String state = "idle"; // idle|downloading|installing|confirm|installed|error
        public volatile int percent = 0;
        public volatile String message = "";

        JSONObject toJson() {
            try {
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("id", id);
                o.put("pkg", pkg);
                o.put("name", name);
                o.put("state", state);
                o.put("percent", percent);
                o.put("message", message);
                return o;
            } catch (Throwable e) {
                return new JSONObject();
            }
        }
    }

    private static final Object LOCK = new Object();
    private static ApkSilentInstaller instance;

    private final Context app;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "hybrid-apk-silent");
        t.setDaemon(true);
        return t;
    });
    private final ConcurrentHashMap<String, Status> statuses = new ConcurrentHashMap<String, Status>();
    private volatile boolean receiverRegistered;

    private static final Map<String, String> KNOWN_APKS;
    static {
        Map<String, String> m = new LinkedHashMap<String, String>();
        m.put("org.fdroid.fdroid", "https://f-droid.org/F-Droid.apk");
        m.put("com.aurora.store", "https://f-droid.org/repo/com.aurora.store_65.apk");
        m.put("com.termux", "https://f-droid.org/repo/com.termux_1022.apk");
        m.put("org.videolan.vlc", "https://get.videolan.org/vlc-android/last/");
        m.put("org.mozilla.firefox", "https://download.mozilla.org/?product=fenix-latest&os=android&lang=multi");
        m.put("com.github.libretube", "https://f-droid.org/repo/com.github.libretube_64.apk");
        m.put("org.schabi.newpipe", "https://f-droid.org/repo/org.schabi.newpipe_1005.apk");
        m.put("moe.shizuku.privileged.api", "https://github.com/RikkaApps/Shizuku/releases/download/v13.6.0.r1086.2650830c-release/shizuku-v13.6.0.r1086.2650830c-release.apk");
        KNOWN_APKS = Collections.unmodifiableMap(m);
    }

    private final BroadcastReceiver commitReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !ACTION_COMMIT.equals(intent.getAction())) return;
            String id = intent.getStringExtra(EXTRA_ID);
            Status st = id != null ? statuses.get(id) : null;
            int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    try {
                        context.startActivity(confirm);
                        update(st, "confirm", st != null ? st.percent : 100, "Confirme a instalação no Android");
                        return;
                    } catch (RuntimeException e) {
                        Log.w(TAG, "cannot launch installer confirmation", e);
                    }
                }
            }
            if (status == PackageInstaller.STATUS_SUCCESS) {
                update(st, "installed", 100, "Instalado");
                HybridBridgeRuntime.scheduleWebClipSync(500L);
                return;
            }
            if (st != null && "confirm".equals(st.state)) {
                // User may have confirmed in system UI; package-added receiver/installed poll will flip UI.
                update(st, "installing", 100, "Finalizando instalação…");
                return;
            }
            update(st, "error", st != null ? st.percent : 0, msg != null ? msg : "Falha na instalação");
        }
    };

    private ApkSilentInstaller(Context context) {
        this.app = context.getApplicationContext();
    }

    public static ApkSilentInstaller get(Context context) {
        synchronized (LOCK) {
            if (instance == null) instance = new ApkSilentInstaller(context);
            instance.ensureReceiver();
            return instance;
        }
    }

    public static String knownUrlFor(String pkg) {
        if (pkg == null) return null;
        return KNOWN_APKS.get(pkg.trim());
    }

    private void ensureReceiver() {
        if (receiverRegistered) return;
        try {
            IntentFilter f = new IntentFilter(ACTION_COMMIT);
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(commitReceiver, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                app.registerReceiver(commitReceiver, f);
            }
            receiverRegistered = true;
        } catch (RuntimeException e) {
            Log.w(TAG, "cannot register apk commit receiver", e);
        }
    }

    public Status getStatus(String id) {
        if (id == null) return null;
        return statuses.get(id);
    }

    public Status start(String pkg, String name, String url) {
        final String id = (pkg != null && !pkg.isEmpty()) ? pkg : String.valueOf(System.currentTimeMillis());
        final String safeName = (name == null || name.isEmpty()) ? id : name;
        final String resolvedUrl = (url != null && !url.isEmpty()) ? url : knownUrlFor(pkg);
        final Status st = new Status();
        st.id = id; st.pkg = pkg != null ? pkg : ""; st.name = safeName;
        statuses.put(id, st);
        if (resolvedUrl == null || resolvedUrl.isEmpty()) {
            update(st, "error", 0, "Sem APK direto para este app");
            return st;
        }
        update(st, "downloading", 0, "Baixando…");
        executor.execute(() -> downloadAndInstall(st, resolvedUrl));
        return st;
    }

    private void downloadAndInstall(Status st, String url) {
        File part = null;
        File apk = null;
        try {
            File dir = new File(app.getCacheDir(), "hybrid-store-apk");
            if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory())
                throw new IOException("não foi possível criar pasta de download");
            String fileName = sanitize(st.pkg.isEmpty() ? st.name : st.pkg) + ".apk";
            apk = new File(dir, fileName);
            part = new File(dir, "." + fileName + ".part");
            download(url, part, st);
            if (apk.exists()) apk.delete();
            if (!part.renameTo(apk)) throw new IOException("não foi possível salvar o APK");
            part = null;
            update(st, "installing", 100, "Instalando…");
            if (tryShizukuInstall(apk, st)) {
                update(st, "installed", 100, "Instalado");
                HybridBridgeRuntime.scheduleWebClipSync(500L);
                return;
            }
            installViaSession(apk, st);
        } catch (Throwable e) {
            Log.w(TAG, "apk install failed for " + st.pkg, e);
            update(st, "error", st.percent, e.getMessage() != null ? e.getMessage() : "Falha ao instalar");
        } finally {
            if (part != null) part.delete();
        }
    }

    private void download(String rawUrl, File out, Status st) throws IOException {
        String current = rawUrl;
        for (int redirects = 0; redirects < 6; redirects++) {
            HttpURLConnection c = (HttpURLConnection) new URL(current).openConnection();
            try {
                c.setConnectTimeout(CONNECT_TIMEOUT_MS);
                c.setReadTimeout(READ_TIMEOUT_MS);
                c.setInstanceFollowRedirects(false);
                c.setRequestProperty("User-Agent", "iDroid-HybridStore/1.0");
                int code = c.getResponseCode();
                if (code >= 300 && code < 400) {
                    String loc = c.getHeaderField("Location");
                    if (loc == null || loc.isEmpty()) throw new IOException("redirecionamento sem destino");
                    current = new URL(new URL(current), loc).toString();
                    continue;
                }
                if (code < 200 || code >= 300) throw new IOException("HTTP " + code);
                long total = c.getContentLengthLong();
                long copied = 0;
                int last = -1;
                try (InputStream in = c.getInputStream(); OutputStream os = new FileOutputStream(out)) {
                    byte[] buf = new byte[32 * 1024];
                    int n;
                    long lastReport = 0L;
                    while ((n = in.read(buf)) >= 0) {
                        if (n == 0) continue;
                        os.write(buf, 0, n);
                        copied += n;
                        int pct = total > 0 ? (int) Math.min(100L, copied * 100L / total) : -1;
                        long now = System.currentTimeMillis();
                        if (pct != last && (pct >= 100 || pct == 0 || now - lastReport >= 120L)) {
                            last = pct;
                            lastReport = now;
                            update(st, "downloading", Math.max(0, pct), pct >= 0 ? ("Baixando… " + pct + "%") : "Baixando…");
                        }
                    }
                    os.flush();
                }
                update(st, "downloading", 100, "Download concluído");
                return;
            } finally {
                c.disconnect();
            }
        }
        throw new IOException("muitos redirecionamentos");
    }

    private boolean tryShizukuInstall(File apk, Status st) {
        try {
            // Shizuku may not be present/granted; use reflection to avoid hard dependency failures.
            Class<?> shizuku = Class.forName("rikka.shizuku.Shizuku");
            java.lang.reflect.Method ping = shizuku.getMethod("pingBinder");
            Object alive = ping.invoke(null);
            if (!(alive instanceof Boolean) || !((Boolean) alive)) return false;
            java.lang.reflect.Method perm = shizuku.getMethod("checkSelfPermission");
            Object granted = perm.invoke(null);
            if (!(granted instanceof Integer) || ((Integer) granted) != android.content.pm.PackageManager.PERMISSION_GRANTED) return false;
            java.lang.reflect.Method newProcess = shizuku.getMethod("newProcess", String[].class, String[].class, String.class);
            Process p = (Process) newProcess.invoke(null,
                    new String[]{"sh", "-c", "pm install -r -g " + shellQuote(apk.getAbsolutePath()) + " 2>&1 || pm install -r " + shellQuote(apk.getAbsolutePath()) + " 2>&1"},
                    null, null);
            if (p == null) return false;
            int code = p.waitFor();
            return code == 0;
        } catch (Throwable e) {
            Log.i(TAG, "Shizuku silent install unavailable, using PackageInstaller", e);
            return false;
        }
    }

    private void installViaSession(File apk, Status st) throws IOException {
        PackageInstaller installer = app.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
            } catch (Throwable ignored) {
            }
        }
        int sessionId = installer.createSession(params);
        PackageInstaller.Session session = null;
        try {
            session = installer.openSession(sessionId);
            try (InputStream in = new FileInputStream(apk);
                 OutputStream out = session.openWrite(st.pkg + ".apk", 0, apk.length())) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (n > 0) out.write(buf, 0, n);
                }
                session.fsync(out);
            }
            Intent intent = new Intent(ACTION_COMMIT).setPackage(app.getPackageName());
            intent.putExtra(EXTRA_ID, st.id);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
            PendingIntent pi = PendingIntent.getBroadcast(app, st.id.hashCode(), intent, flags);
            update(st, "installing", 100, "Aguardando instalação…");
            session.commit(pi.getIntentSender());
            session = null;
        } finally {
            if (session != null) {
                try { session.abandon(); } catch (Throwable ignored) {}
            }
        }
    }

    private static void update(Status st, String state, int percent, String message) {
        if (st == null) return;
        st.state = state;
        if (percent >= 0) st.percent = Math.max(0, Math.min(100, percent));
        st.message = message != null ? message : "";
    }

    private static String sanitize(String s) {
        String v = s == null ? "app" : s.replaceAll("[^A-Za-z0-9._-]", "_");
        return v.isEmpty() ? "app" : v;
    }

    private static String shellQuote(String s) {
        return "'" + String.valueOf(s).replace("'", "'\\''") + "'";
    }
}
