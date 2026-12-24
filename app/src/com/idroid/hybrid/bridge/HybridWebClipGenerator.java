// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.bridge;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.PackageInfo;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Turns installed Android launcher apps into iOS-style .webclip bundles.
 *
 * Each bundle lives in iOS's <code>Library/WebClips</code> directory as
 * <code>&lt;identifier&gt;.webclip/</code> with an <code>Info.plist</code> whose URL is
 * <code>android-app://&lt;package_name&gt;</code> and a high-resolution PNG icon. The guest
 * side (SpringBoard's hybrid WebClip bridge) reads these manifests and forwards clicks over
 * <code>hybrid-bridge.sock</code>. Re-running the sync is idempotent: unchanged apps are
 * skipped, updated/removed apps replace or remove their old bundles.
 */
public final class HybridWebClipGenerator {
    private static final String TAG = "iDroidHybrid";
    private static final int ICON_SIZE = 512;
    private static final String WEB_CLIP_PREFIX = "com.apple.webclip.idroid.";
    private static final String WEB_CLIP_SUFFIX = ".webclip";
    private static final String ICON_FILE = "icon.png";
    private static final String INFO_FILE = "Info.plist";

    private final Context app;
    private final PackageManager pm;
    private final Object syncLock = new Object();
    private final AtomicBoolean scheduled = new AtomicBoolean();
    private HandlerThread thread;
    private Handler handler;
    private boolean started;

    public HybridWebClipGenerator(Context context) {
        this.app = context.getApplicationContext();
        this.pm = app.getPackageManager();
    }

    /** Starts the background worker and schedules the initial sync. */
    public void start() {
        synchronized (this) {
            if (started) return;
            started = true;
            thread = new HandlerThread("hybrid-webclips");
            thread.start();
            handler = new Handler(thread.getLooper());
        }
        scheduleSync(1_000L);
    }

    /** Stops the background worker; a later {@link #start()} may start a fresh one. */
    public void stop() {
        HandlerThread oldThread;
        synchronized (this) {
            started = false;
            oldThread = thread;
            thread = null;
            handler = null;
        }
        scheduled.set(false);
        if (oldThread != null) oldThread.quitSafely();
    }

    /** Coalesces package-change bursts into one background synchronization. */
    public void scheduleSync(long delayMs) {
        final Handler h;
        synchronized (this) {
            h = handler;
        }
        if (h == null) return;
        if (!scheduled.compareAndSet(false, true)) return;
        h.postDelayed(() -> {
            scheduled.set(false);
            try {
                syncAll(false);
            } catch (RuntimeException e) {
                Log.w(TAG, "webclip background sync failed", e);
            }
        }, Math.max(0L, delayMs));
    }

    /** A launcher application and its stable WebClip identity. */
    public static final class AppEntry {
        public final String packageName;
        public final String label;
        public final String versionName;
        public final long versionCode;
        public final long lastUpdateTime;
        public final String webClipId;
        public final ComponentName launcher;
        public final String url;
        public final boolean builtIn;

        AppEntry(String packageName, String label, String versionName, long versionCode,
                 long lastUpdateTime, String webClipId, ComponentName launcher,
                 String url, boolean builtIn) {
            this.packageName = packageName;
            this.label = label;
            this.versionName = versionName;
            this.versionCode = versionCode;
            this.lastUpdateTime = lastUpdateTime;
            this.webClipId = webClipId;
            this.launcher = launcher;
            this.url = url;
            this.builtIn = builtIn;
        }
    }

    /** Result of one synchronization pass. */
    public static final class SyncResult {
        public final boolean supported;
        public final int apps;
        public final int created;
        public final int updated;
        public final int unchanged;
        public final int removed;
        public final int failed;
        public final long durationMs;

        SyncResult(boolean supported, int apps, int created, int updated, int unchanged,
                   int removed, int failed, long durationMs) {
            this.supported = supported;
            this.apps = apps;
            this.created = created;
            this.updated = updated;
            this.unchanged = unchanged;
            this.removed = removed;
            this.failed = failed;
            this.durationMs = durationMs;
        }
    }

    /** Stable bundle identifier (and directory prefix) for a package. */
    static String webClipId(String packageName) {
        return WEB_CLIP_PREFIX + sha1Hex(packageName).substring(0, 24);
    }

    private static String sha1Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                out.append(Character.forDigit((b >>> 4) & 0xf, 16));
                out.append(Character.forDigit(b & 0xf, 16));
            }
            return out.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** All installed launcher activities, one entry per package, sorted by label. */
    public List<AppEntry> listLauncherApps() {
        Intent intent = new Intent(Intent.ACTION_MAIN);
        intent.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> resolved;
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                resolved = pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0));
            } else {
                resolved = pm.queryIntentActivities(intent, 0);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "cannot query launcher apps", e);
            return Collections.emptyList();
        }
        if (resolved == null || resolved.isEmpty()) return Collections.emptyList();

        Map<String, AppEntry> byPackage = new HashMap<>();
        for (ResolveInfo info : resolved) {
            ActivityInfo activity = info.activityInfo;
            if (activity == null || activity.packageName == null || activity.name == null) continue;
            String pkg = activity.packageName;
            // The host app is the iOS/Android container itself, not an Android target app.
            if (pkg.equals(app.getPackageName())) continue;
            if (byPackage.containsKey(pkg)) continue;

            PackageInfo packageInfo;
            try {
                packageInfo = pm.getPackageInfo(pkg, 0);
            } catch (PackageManager.NameNotFoundException | RuntimeException e) {
                continue;
            }
            if (packageInfo == null) continue;
            ApplicationInfo application = packageInfo.applicationInfo != null
                    ? packageInfo.applicationInfo : activity.applicationInfo;

            CharSequence label = info.loadLabel(pm);
            if ((label == null || label.length() == 0) && application != null)
                label = application.loadLabel(pm);
            String displayName = label == null ? "" : label.toString().trim();
            if (displayName.isEmpty()) displayName = pkg;

            String versionName = packageInfo.versionName == null ? "" : packageInfo.versionName;
            long versionCode = versionCode(packageInfo);
            ComponentName launcher = new ComponentName(pkg, activity.name);
            String url = HybridUrlRouter.SCHEME + "://" + pkg;
            byPackage.put(pkg, new AppEntry(pkg, displayName, versionName, versionCode,
                    packageInfo.lastUpdateTime, webClipId(pkg), launcher, url, false));
        }

        List<AppEntry> apps = new ArrayList<>(byPackage.values());
        Collections.sort(apps, (a, b) -> {
            int byLabel = String.CASE_INSENSITIVE_ORDER.compare(a.label, b.label);
            return byLabel != 0 ? byLabel : a.packageName.compareTo(b.packageName);
        });
        return apps;
    }

    /**
     * Built-in WebClip that opens the hybrid App Store inside Android. It is added to every
     * generated WebClips pass beside the installed launcher apps.
     */
    private AppEntry storeEntry() {
        String pkg = app.getPackageName();
        String url = HybridUrlRouter.SCHEME + "://" + pkg + "/.store.HybridAppStoreActivity";
        ComponentName launcher = new ComponentName(
                pkg, "com.idroid.hybrid.store.HybridAppStoreActivity");
        return new AppEntry(pkg, "App Store", "", 1L, 0L,
                WEB_CLIP_PREFIX + "hybridstore", launcher, url, true);
    }

    @SuppressWarnings("deprecation")
    private static long versionCode(PackageInfo packageInfo) {
        return Build.VERSION.SDK_INT >= 28
                ? packageInfo.getLongVersionCode() : packageInfo.versionCode;
    }

    /**
     * Synchronizes all launcher apps into iOS's WebClips directory. Safe to call from any
     * thread; passes are serialized.
     */
    public SyncResult syncAll(boolean force) {
        synchronized (syncLock) {
            long startedAt = System.currentTimeMillis();
            File webClips = HybridStorage.webClipsDir(app);
            if (webClips == null || !HybridStorage.iosRootReady(app)) {
                return new SyncResult(false, 0, 0, 0, 0, 0, 0,
                        System.currentTimeMillis() - startedAt);
            }

            List<AppEntry> launcherApps = listLauncherApps();
            List<AppEntry> apps = new ArrayList<>(launcherApps.size() + 1);
            apps.add(storeEntry());
            apps.addAll(launcherApps);
            if (!webClips.isDirectory() && !webClips.mkdirs() && !webClips.isDirectory()) {
                Log.w(TAG, "cannot create WebClips directory " + webClips);
                return new SyncResult(true, apps.size(), 0, 0, 0, 0, apps.size(),
                        System.currentTimeMillis() - startedAt);
            }

            File stateFile = HybridStorage.webClipStateFile(app);
            JSONObject stateRoot = HybridStorage.loadJson(stateFile);
            JSONObject oldEntries = stateRoot.optJSONObject("entries");
            if (oldEntries == null) oldEntries = new JSONObject();
            JSONObject newEntries = new JSONObject();

            int created = 0, updated = 0, unchanged = 0, failed = 0, removed = 0;
            Set<String> desiredDirectories = new HashSet<>();

            for (AppEntry entry : apps) {
                String directoryName = entry.webClipId + WEB_CLIP_SUFFIX;
                desiredDirectories.add(directoryName);
                File bundle = new File(webClips, directoryName);
                JSONObject old = oldEntries.optJSONObject(entry.webClipId);
                boolean upToDate = !force && old != null && matches(old, entry)
                        && new File(bundle, INFO_FILE).isFile()
                        && new File(bundle, ICON_FILE).isFile();
                if (upToDate) {
                    unchanged++;
                    putState(newEntries, entry);
                    continue;
                }

                boolean existed = bundle.isDirectory();
                try {
                    byte[] plist = buildInfoPlist(entry).getBytes(StandardCharsets.UTF_8);
                    byte[] icon = renderIcon(entry);
                    if (!bundle.isDirectory() && !bundle.mkdirs() && !bundle.isDirectory())
                        throw new IOException("cannot create " + bundle);
                    // Icon first: a stale Info.plist never points at a missing icon.
                    HybridStorage.writeAtomic(new File(bundle, ICON_FILE), icon);
                    HybridStorage.writeAtomic(new File(bundle, INFO_FILE), plist);
                    if (!putState(newEntries, entry))
                        throw new IOException("cannot record webclip state");
                    if (existed) updated++;
                    else created++;
                } catch (IOException | RuntimeException e) {
                    failed++;
                    Log.w(TAG, "cannot generate webclip for " + entry.packageName, e);
                    if (!existed) HybridStorage.deleteTree(bundle);
                }
            }

            // Remove bundles this generator created for apps that are no longer present.
            File[] children = webClips.listFiles();
            if (children != null) {
                for (File child : children) {
                    String name = child.getName();
                    if (!name.startsWith(WEB_CLIP_PREFIX) || !name.endsWith(WEB_CLIP_SUFFIX)) continue;
                    if (desiredDirectories.contains(name)) continue;
                    if (HybridStorage.deleteTree(child)) removed++;
                    else Log.w(TAG, "cannot remove stale webclip " + child);
                }
            }

            try {
                JSONObject nextState = new JSONObject();
                nextState.put("version", 1);
                nextState.put("entries", newEntries);
                nextState.put("updatedAt", System.currentTimeMillis());
                if (!nextState.toString().equals(stateRoot.toString()))
                    HybridStorage.writeAtomic(stateFile,
                            nextState.toString().getBytes(StandardCharsets.UTF_8));
            } catch (IOException | JSONException e) {
                Log.w(TAG, "cannot save webclip state", e);
            }

            return new SyncResult(true, apps.size(), created, updated, unchanged, removed,
                    failed, System.currentTimeMillis() - startedAt);
        }
    }

    private static boolean matches(JSONObject old, AppEntry entry) {
        return entry.packageName.equals(old.optString("package", ""))
                && entry.label.equals(old.optString("label", ""))
                && entry.versionCode == old.optLong("versionCode", Long.MIN_VALUE)
                && entry.lastUpdateTime == old.optLong("lastUpdateTime", Long.MIN_VALUE)
                && entry.versionName.equals(old.optString("versionName", ""))
                && entry.url.equals(old.optString("url", ""));
    }

    private static boolean putState(JSONObject entries, AppEntry entry) {
        try {
            JSONObject state = new JSONObject();
            state.put("package", entry.packageName);
            state.put("label", entry.label);
            state.put("versionName", entry.versionName);
            state.put("versionCode", entry.versionCode);
            state.put("lastUpdateTime", entry.lastUpdateTime);
            state.put("webClipId", entry.webClipId);
            state.put("url", entry.url);
            entries.put(entry.webClipId, state);
            return true;
        } catch (JSONException e) {
            Log.w(TAG, "cannot record webclip state for " + entry.packageName, e);
            return false;
        }
    }

    private static String buildInfoPlist(AppEntry entry) {
        String url = entry.url != null && !entry.url.isEmpty()
                ? entry.url : HybridUrlRouter.SCHEME + "://" + entry.packageName;
        StringBuilder out = new StringBuilder(512);
        out.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        out.append("<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" "
                + "\"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n");
        out.append("<plist version=\"1.0\">\n<dict>\n");
        plistString(out, "CFBundleDisplayName", entry.label);
        plistString(out, "CFBundleIdentifier", entry.webClipId);
        plistString(out, "CFBundleName", entry.label);
        plistString(out, "CFBundlePackageType", "WBPL");
        plistString(out, "CFBundleShortVersionString", "1.0");
        plistString(out, "CFBundleVersion", "1");
        plistString(out, "FullURL", url);
        plistString(out, "URL", url);
        plistString(out, "Icon", ICON_FILE);
        plistString(out, "Title", entry.label);
        plistString(out, "iDroidPackage", entry.packageName);
        out.append("    <key>CFBundleIconFiles</key>\n    <array>\n");
        out.append("        <string>").append(ICON_FILE).append("</string>\n");
        out.append("    </array>\n");
        out.append("    <key>IsRemovable</key>\n    <true/>\n");
        out.append("</dict>\n</plist>\n");
        return out.toString();
    }

    private static void plistString(StringBuilder out, String key, String value) {
        out.append("    <key>").append(xmlEscape(key)).append("</key>\n");
        out.append("    <string>").append(xmlEscape(value)).append("</string>\n");
    }

    private static String xmlEscape(String value) {
        if (value == null) return "";
        StringBuilder out = new StringBuilder(value.length() + 16);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '&': out.append("&amp;"); break;
                case '<': out.append("&lt;"); break;
                case '>': out.append("&gt;"); break;
                case '"': out.append("&quot;"); break;
                case '\'': out.append("&apos;"); break;
                default:
                    if (c >= 0x20 || c == '\t' || c == '\n' || c == '\r') out.append(c);
                    break;
            }
        }
        return out.toString();
    }

    private Drawable loadIcon(AppEntry entry) {
        if (entry.builtIn) {
            try {
                return pm.getApplicationIcon(entry.packageName);
            } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
                return pm.getDefaultActivityIcon();
            }
        }
        Drawable drawable = null;
        try {
            drawable = pm.getActivityIcon(entry.launcher);
        } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
        }
        if (drawable == null) {
            try {
                drawable = pm.getApplicationIcon(entry.packageName);
            } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
            }
        }
        return drawable != null ? drawable : pm.getDefaultActivityIcon();
    }

    private byte[] renderIcon(AppEntry entry) throws IOException {
        Drawable drawable = loadIcon(entry);
        if (drawable == null) throw new IOException("no icon for " + entry.packageName);
        Bitmap bitmap = Bitmap.createBitmap(ICON_SIZE, ICON_SIZE, Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(bitmap);
            canvas.drawColor(Color.TRANSPARENT);
            Drawable mutable = drawable.mutate();
            mutable.setBounds(0, 0, ICON_SIZE, ICON_SIZE);
            mutable.draw(canvas);
            ByteArrayOutputStream png = new ByteArrayOutputStream(64 * 1024);
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, png))
                throw new IOException("PNG compression failed for " + entry.packageName);
            return png.toByteArray();
        } finally {
            bitmap.recycle();
        }
    }
}
