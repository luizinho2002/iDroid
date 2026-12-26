// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.bridge;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.AdaptiveIconDrawable;
import android.graphics.drawable.BitmapDrawable;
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
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Turns installed non-duplicate Android launcher apps into iOS-style .webclip bundles
 * using Apple's continuous-curvature squircle mask and stripping Samsung One UI icon frames.
 */
public final class HybridWebClipGenerator {
    private static final String TAG = "iDroidHybrid";
    private static final int ICON_SIZE = 192;
    private static final int STATE_VERSION = 3;
    private static final String WEB_CLIP_PREFIX = "com.apple.webclip.idroid.";
    private static final String WEB_CLIP_SUFFIX = ".webclip";
    private static final String ICON_FILE = "icon.png";
    private static final String INFO_FILE = "Info.plist";

    /**
     * System/stock Android, Samsung One UI, and Google packages that already have native
     * Apple equivalents inside iOS — excluded so the Home Screen has zero duplicate stock apps.
     */
    private static final Set<String> BLOCKED_PACKAGES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            // Settings
            "com.android.settings",
            "com.samsung.android.app.settings.bixby",
            // Phone / Dialer
            "com.samsung.android.dialer",
            "com.android.dialer",
            "com.google.android.dialer",
            "com.android.phone",
            // Contacts
            "com.samsung.android.app.contacts",
            "com.android.contacts",
            "com.google.android.contacts",
            // Messages / SMS
            "com.samsung.android.messaging",
            "com.android.mms",
            "com.google.android.apps.messaging",
            // Calculator
            "com.sec.android.app.popupcalculator",
            "com.android.calculator2",
            "com.google.android.calculator",
            // Clock
            "com.sec.android.app.clockpackage",
            "com.android.deskclock",
            "com.google.android.deskclock",
            // Calendar
            "com.samsung.android.calendar",
            "com.android.calendar",
            "com.google.android.calendar",
            // Camera
            "com.sec.android.app.camera",
            "com.android.camera",
            "com.android.camera2",
            "com.google.android.GoogleCamera",
            // Gallery / Photos
            "com.sec.android.gallery3d",
            "com.android.gallery3d",
            "com.google.android.apps.photos",
            // Files / My Files
            "com.sec.android.app.myfiles",
            "com.android.documentsui",
            "com.google.android.documentsui",
            "com.google.android.apps.nbu.files",
            // Stock Browsers (use Apple Safari)
            "com.sec.android.app.sbrowser",
            "com.android.browser",
            "com.android.chrome",
            // Notes / Reminders
            "com.samsung.android.app.notes",
            "com.samsung.android.app.reminder",
            "com.google.android.keep",
            // Maps / Weather / Voice Recorder / Compass / Health
            "com.google.android.apps.maps",
            "com.sec.android.daemonapp",
            "com.sec.android.app.voicenote",
            "com.android.soundrecorder",
            "com.sec.android.app.shealth",
            // App Stores (replaced by our native WebKit App Store)
            "com.android.vending",
            "com.sec.android.app.samsungapps",
            // Samsung / Google System Utilities
            "com.samsung.android.bixby.agent",
            "com.google.android.googlequicksearchbox",
            "com.samsung.android.app.tips",
            "com.samsung.android.game.gamehome",
            "com.samsung.android.arzone",
            "com.samsung.android.oneconnect",
            "com.samsung.android.spay",
            "com.google.android.apps.walletnfcrel",
            "com.sec.android.easyMover",
            "com.samsung.android.themestore",
            "com.samsung.android.app.watchmanager"
    )));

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

    public void start() {
        synchronized (this) {
            if (started) return;
            started = true;
            thread = new HandlerThread("hybrid-webclips");
            thread.start();
            handler = new Handler(thread.getLooper());
        }
        // Delay the first batch sync after boot to keep A78 cores free for iOS boot.
        scheduleSync(60_000L);
    }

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
        public final boolean fullScreen;

        AppEntry(String packageName, String label, String versionName, long versionCode,
                 long lastUpdateTime, String webClipId, ComponentName launcher,
                 String url, boolean builtIn, boolean fullScreen) {
            this.packageName = packageName;
            this.label = label;
            this.versionName = versionName;
            this.versionCode = versionCode;
            this.lastUpdateTime = lastUpdateTime;
            this.webClipId = webClipId;
            this.launcher = launcher;
            this.url = url;
            this.builtIn = builtIn;
            this.fullScreen = fullScreen;
        }
    }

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

    public static boolean isBlockedDuplicatePackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) return true;
        if (BLOCKED_PACKAGES.contains(pkg)) return true;
        return pkg.startsWith("com.samsung.android.app.spage")
|| pkg.startsWith("com.sec.android.widgetapp");
}
/** All installed non-duplicate launcher activities, one entry per package, sorted by label. */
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
if (pkg.equals(app.getPackageName())) continue;
if (isBlockedDuplicatePackage(pkg)) continue;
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
packageInfo.lastUpdateTime, webClipId(pkg), launcher, url, false, false));
}
List<AppEntry> apps = new ArrayList<>(byPackage.values());
Collections.sort(apps, (a, b) -> {
int byLabel = String.CASE_INSENSITIVE_ORDER.compare(a.label, b.label);
return byLabel != 0 ? byLabel : a.packageName.compareTo(b.packageName);
});
return apps;
}
/**
* Built-in WebClip that opens the Apple-authentic WebKit App Store in standalone full-screen mode.
*/
private AppEntry storeEntry() {
String pkg = app.getPackageName();
String url = "http://127.0.0.1:48921/";
ComponentName launcher = new ComponentName(
pkg, "com.idroid.hybrid.store.HybridAppStoreActivity");
return new AppEntry(pkg, "App Store", "2.0", 2L, 0L,
WEB_CLIP_PREFIX + "hybridstore", launcher, url, true, true);
}
@SuppressWarnings("deprecation")
private static long versionCode(PackageInfo packageInfo) {
return Build.VERSION.SDK_INT >= 28
? packageInfo.getLongVersionCode() : packageInfo.versionCode;
}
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
makeReadable(webClips, true);
File stateFile = HybridStorage.webClipStateFile(app);
JSONObject stateRoot = HybridStorage.loadJson(stateFile);
boolean schemaChanged = stateRoot.optInt("version", 1) != STATE_VERSION;
JSONObject oldEntries = schemaChanged ? new JSONObject() : stateRoot.optJSONObject("entries");
if (oldEntries == null) oldEntries = new JSONObject();
JSONObject newEntries = new JSONObject();
int created = 0, updated = 0, unchanged = 0, failed = 0, removed = 0;
Set<String> desiredDirectories = new HashSet<>();
for (AppEntry entry : apps) {
String directoryName = entry.webClipId + WEB_CLIP_SUFFIX;
desiredDirectories.add(directoryName);
File bundle = new File(webClips, directoryName);
JSONObject old = oldEntries.optJSONObject(entry.webClipId);
boolean upToDate = !force && !schemaChanged && old != null && matches(old, entry)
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
makeReadable(bundle, true);
HybridStorage.writeAtomic(new File(bundle, ICON_FILE), icon);
HybridStorage.writeAtomic(new File(bundle, INFO_FILE), plist);
makeReadable(new File(bundle, ICON_FILE), false);
makeReadable(new File(bundle, INFO_FILE), false);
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
nextState.put("version", STATE_VERSION);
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
    private static void makeReadable(File file, boolean directory) {
        if (file == null) return;
        try {
            android.system.Os.chmod(file.getPath(), directory ? 0755 : 0644);
        } catch (Throwable ignored) {
            // Best effort: guest reads host-owned files through the idroid mount.
        }
    }

private static String buildInfoPlist(AppEntry entry) {
        String url = entry.url != null && !entry.url.isEmpty()
                ? entry.url : HybridUrlRouter.SCHEME + "://" + entry.packageName;
        StringBuilder out = new StringBuilder(768);
        out.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        out.append("<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n");
        out.append("<plist version=\"1.0\">\n");
        out.append("<dict>\n");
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
        out.append("    <key>CFBundleIconFiles</key>\n");
        out.append("    <array>\n");
        out.append("        <string>").append(xmlEscape(ICON_FILE)).append("</string>\n");
        out.append("    </array>\n");
        out.append("    <key>FullScreen</key>\n");
        out.append(entry.fullScreen ? "    <true/>\n" : "    <false/>\n");
        out.append("    <key>IconIsPrecomposed</key>\n");
        out.append("    <true/>\n");
        out.append("    <key>IsRemovable</key>\n");
        out.append("    <true/>\n");
        out.append("</dict>\n");
        out.append("</plist>\n");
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
/**
* Renders an authentic Apple iOS icon:
* 1) For App Store built-in, draws Apple's iconic blue gradient + crisp 'A' glyph.
* 2) For Android AdaptiveIconDrawable, strips Samsung One UI squircle frames by drawing
*    only the raw background + foreground layers scaled cleanly.
* 3) Masks the final result into Apple's continuous-curvature superellipse (n=5).
*/
private byte[] renderIcon(AppEntry entry) throws IOException {
Bitmap raw = Bitmap.createBitmap(ICON_SIZE, ICON_SIZE, Bitmap.Config.ARGB_8888);
Bitmap masked = Bitmap.createBitmap(ICON_SIZE, ICON_SIZE, Bitmap.Config.ARGB_8888);
try {
Canvas rawCanvas = new Canvas(raw);
if (entry.builtIn) {
drawAppleAppStoreIcon(rawCanvas);
} else {
Drawable drawable = loadIcon(entry);
if (drawable == null) throw new IOException("no icon for " + entry.packageName);
drawCleanIosLayer(rawCanvas, drawable);
}
Canvas outCanvas = new Canvas(masked);
outCanvas.drawColor(Color.TRANSPARENT);
Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
paint.setShader(new BitmapShader(raw, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP));
outCanvas.drawPath(buildAppleSquirclePath(ICON_SIZE), paint);
ByteArrayOutputStream png = new ByteArrayOutputStream(64 * 1024);
if (!masked.compress(Bitmap.CompressFormat.PNG, 100, png))
throw new IOException("PNG compression failed for " + entry.packageName);
return png.toByteArray();
} finally {
raw.recycle();
masked.recycle();
}
}
private static void drawCleanIosLayer(Canvas canvas, Drawable drawable) {
if (Build.VERSION.SDK_INT >= 26 && drawable instanceof AdaptiveIconDrawable) {
AdaptiveIconDrawable adaptive = (AdaptiveIconDrawable) drawable.mutate();
// AdaptiveIconDrawable adds 18% safe-zone inset on all sides; zoom 1.38x to fill iOS canvas cleanly
int bleed = (int) (ICON_SIZE * 0.19f);
Drawable bg = adaptive.getBackground();
if (bg != null) {
bg.setBounds(-bleed, -bleed, ICON_SIZE + bleed, ICON_SIZE + bleed);
bg.draw(canvas);
} else {
canvas.drawColor(Color.WHITE);
}
Drawable fg = adaptive.getForeground();
if (fg != null) {
fg.setBounds(-bleed, -bleed, ICON_SIZE + bleed, ICON_SIZE + bleed);
fg.draw(canvas);
}
return;
}
// Legacy non-adaptive icons: draw over clean white canvas and slightly zoom to crop outer OEM padding
canvas.drawColor(Color.WHITE);
int pad = (int) (ICON_SIZE * 0.06f);
Drawable mutable = drawable.mutate();
mutable.setBounds(-pad, -pad, ICON_SIZE + pad, ICON_SIZE + pad);
mutable.draw(canvas);
}
private static void drawAppleAppStoreIcon(Canvas canvas) {
Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
bgPaint.setShader(new LinearGradient(
0, 0, 0, ICON_SIZE,
Color.parseColor("#1DA1F2"),
Color.parseColor("#0066CC"),
Shader.TileMode.CLAMP));
canvas.drawRect(0, 0, ICON_SIZE, ICON_SIZE, bgPaint);
Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
stroke.setColor(Color.WHITE);
stroke.setStyle(Paint.Style.STROKE);
stroke.setStrokeWidth(38f);
stroke.setStrokeCap(Paint.Cap.ROUND);
float cx = ICON_SIZE * 0.5f;
// Left stroke of Apple 'A'
canvas.drawLine(cx - 10f, 128f, 144f, 384f, stroke);
// Right stroke of Apple 'A'
canvas.drawLine(cx + 10f, 128f, 368f, 384f, stroke);
// Horizontal bar of Apple 'A'
canvas.drawLine(132f, 314f, 380f, 314f, stroke);
}
/** Generates Apple's signature superellipse (Lamé curve n = 5) icon silhouette. */
private static Path buildAppleSquirclePath(int size) {
Path path = new Path();
double half = size / 2.0;
double n = 5.0;
int steps = 180;
for (int i = 0; i <= steps; i++) {
double theta = (2.0 * Math.PI * i) / steps;
double cos = Math.cos(theta);
double sin = Math.sin(theta);
double x = half + half * Math.signum(cos) * Math.pow(Math.abs(cos), 2.0 / n);
double y = half + half * Math.signum(sin) * Math.pow(Math.abs(sin), 2.0 / n);
if (i == 0) path.moveTo((float) x, (float) y);
else path.lineTo((float) x, (float) y);
}
path.close();
return path;
}
}
