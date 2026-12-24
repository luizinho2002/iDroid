// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.store;

import android.content.Context;
import android.util.Log;
import android.util.Xml;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Minimal F-Droid repository client for the hybrid App Store.
 *
 * It streams the repository's signed {@code index.jar} (about 5 MB compressed, containing
 * the ~20 MB {@code index.xml}) and parses the newest version of every application without
 * loading the whole XML document into memory. index-v2.json is close to 80 MB and would be
 * too large for a phone, so the legacy XML index is the better fit here.
 *
 * Parsed entries are cached as compact JSON for offline starts; a stale cache is used only
 * when fetching the live index fails. Only Android's built-in HTTP, XML and JSON APIs are
 * used, so the plain-Java app needs no external dependency.
 */
public final class FdroidClient {
    private static final String TAG = "iDroidStore";
    public static final String INDEX_URL = "https://f-droid.org/repo/index.jar";
    private static final String REPO_URL = "https://f-droid.org/repo/";
    private static final String CACHE_NAME = "fdroid-index-cache.json";
    private static final long CACHE_MAX_AGE_MS = 24L * 60L * 60L * 1000L;
    private static final int MAX_CACHE_BYTES = 64 << 20;
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 45_000;
    private static final int MAX_FIELD_CHARS = 4096;

    private final Context app;
    private final File cacheFile;

    public FdroidClient(Context context) {
        this.app = context.getApplicationContext();
        this.cacheFile = new File(app.getCacheDir(), CACHE_NAME);
    }

    /** One installable app from the F-Droid repository. */
    public static final class AppInfo {
        public final String packageName;
        public final String name;
        public final String summary;
        public final String versionName;
        public final String apkName;
        public final String category;
        public final String license;
        public final String downloadUrl;
        public final String sha256;
        public final long versionCode;
        public final long size;

        AppInfo(String packageName, String name, String summary, String versionName,
                String apkName, String category, String license, String downloadUrl,
                String sha256, long versionCode, long size) {
            this.packageName = packageName;
            this.name = name;
            this.summary = summary;
            this.versionName = versionName;
            this.apkName = apkName;
            this.category = category;
            this.license = license;
            this.downloadUrl = downloadUrl;
            this.sha256 = sha256;
            this.versionCode = versionCode;
            this.size = size;
        }

        /** True for games (F-Droid's Games category and common game sub-categories). */
        public boolean isGame() {
            String c = category == null ? "" : category.toLowerCase(Locale.ROOT);
            return c.contains("game") || c.contains("jogo") || c.contains("arcade")
                    || c.contains("action") || c.contains("puzzle") || c.contains("racing")
                    || c.contains("strategy") || c.contains("simulation") || c.contains("sports");
        }
    }

    /**
     * Returns the parsed repository. A fresh cache avoids the network; a stale cache is
     * used only if fetching the live index fails. Throws when no data is available.
     */
    public List<AppInfo> load(boolean forceRefresh) throws IOException {
        if (!forceRefresh && cacheFile.isFile()
                && System.currentTimeMillis() - cacheFile.lastModified() < CACHE_MAX_AGE_MS) {
            try {
                return parseCache(readFile(cacheFile));
            } catch (IOException | JSONException e) {
                Log.w(TAG, "ignoring unreadable F-Droid cache", e);
            }
        }
        try {
            List<AppInfo> apps = fetchIndex();
            try {
                writeCache(serializeApps(apps));
            } catch (IOException | JSONException e) {
                Log.w(TAG, "cannot write F-Droid cache", e);
            }
            return apps;
        } catch (IOException | XmlPullParserException e) {
            if (cacheFile.isFile()) {
                try {
                    List<AppInfo> stale = parseCache(readFile(cacheFile));
                    Log.w(TAG, "using stale F-Droid index: " + e.getMessage());
                    return stale;
                } catch (IOException | JSONException ignored) {
                }
            }
            if (e instanceof IOException) throw (IOException) e;
            throw new IOException("invalid F-Droid index", e);
        }
    }

    private static List<AppInfo> fetchIndex() throws IOException, XmlPullParserException {
        String current = INDEX_URL;
        HttpURLConnection connection = null;
        try {
            for (int redirects = 0; redirects < 5; redirects++) {
                HttpURLConnection c = (HttpURLConnection) new URL(current).openConnection();
                c.setConnectTimeout(CONNECT_TIMEOUT_MS);
                c.setReadTimeout(READ_TIMEOUT_MS);
                c.setInstanceFollowRedirects(false);
                c.setRequestProperty("User-Agent", "iDroid-HybridStore/1.0");
                c.setRequestProperty("Accept", "application/java-archive, application/zip, */*");
                int code = c.getResponseCode();
                if (code >= 300 && code < 400) {
                    String location = c.getHeaderField("Location");
                    c.disconnect();
                    if (location == null || location.isEmpty())
                        throw new IOException("HTTP redirect without location");
                    current = new URL(new URL(current), location).toString();
                    continue;
                }
                if (code < 200 || code >= 300) {
                    c.disconnect();
                    throw new IOException("HTTP " + code);
                }
                connection = c;
                try (InputStream raw = c.getInputStream();
                     ZipInputStream zip = new ZipInputStream(new BufferedInputStream(raw))) {
                    ZipEntry entry;
                    while ((entry = zip.getNextEntry()) != null) {
                        String name = entry.getName();
                        if (name != null && ("index.xml".equals(name) || name.endsWith("/index.xml")))
                            return parseIndexXml(zip);
                    }
                }
                throw new IOException("index.xml missing from F-Droid index");
            }
            throw new IOException("too many redirects");
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    /**
     * Streaming parser for F-Droid's XML index. Each application carries its newest package
     * (version code, APK name, SHA-256 and size) under nested {@code package} elements.
     */
    private static List<AppInfo> parseIndexXml(InputStream xml)
            throws IOException, XmlPullParserException {
        XmlPullParser parser = Xml.newPullParser();
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false);
        parser.setInput(xml, "UTF-8");

        List<AppInfo> apps = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        String currentTag = null;

        String appPackage = null;
        String appName = "";
        String appSummary = "";
        String appLicense = "";
        String appCategory = "";
        String appMarketVersion = "";
        long bestVersionCode = Long.MIN_VALUE;
        String bestVersionName = "";
        String bestApkName = "";
        String bestSha256 = "";
        long bestSize = 0L;

        String pkgVersionName = "";
        String pkgApkName = "";
        String pkgSha256 = "";
        long pkgVersionCode = Long.MIN_VALUE;
        long pkgSize = 0L;
        String hashType = "";

        int event = parser.getEventType();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                currentTag = parser.getName();
                text.setLength(0);
                if ("application".equals(currentTag)) {
                    appPackage = parser.getAttributeValue(null, "id");
                    appName = "";
                    appSummary = "";
                    appLicense = "";
                    appCategory = "";
                    appMarketVersion = "";
                    bestVersionCode = Long.MIN_VALUE;
                    bestVersionName = "";
                    bestApkName = "";
                    bestSha256 = "";
                    bestSize = 0L;
                } else if ("package".equals(currentTag)) {
                    pkgVersionName = "";
                    pkgApkName = "";
                    pkgSha256 = "";
                    pkgVersionCode = Long.MIN_VALUE;
                    pkgSize = 0L;
                } else if ("hash".equals(currentTag)) {
                    hashType = parser.getAttributeValue(null, "type");
                }
            } else if (event == XmlPullParser.TEXT || event == XmlPullParser.CDSECT) {
                if (currentTag != null && isIndexedTag(currentTag)
                        && text.length() < MAX_FIELD_CHARS) {
                    text.append(parser.getText());
                }
            } else if (event == XmlPullParser.END_TAG) {
                String name = parser.getName();
                String value = text.length() == 0 ? "" : text.toString().trim();
                if ("application".equals(name)) {
                    if (appPackage != null && !appPackage.isEmpty()
                            && !bestApkName.isEmpty()) {
                        String displayName = appName.isEmpty() ? appPackage : appName;
                        String version = bestVersionName.isEmpty() ? appMarketVersion : bestVersionName;
                        apps.add(new AppInfo(appPackage, displayName, appSummary, version,
                                bestApkName, appCategory, appLicense,
                                REPO_URL + bestApkName, bestSha256, bestVersionCode, bestSize));
                    }
                    appPackage = null;
                } else if ("package".equals(name)) {
                    if (!pkgApkName.isEmpty()
                            && (bestApkName.isEmpty() || pkgVersionCode > bestVersionCode)) {
                        bestVersionCode = pkgVersionCode;
                        bestVersionName = pkgVersionName;
                        bestApkName = pkgApkName;
                        bestSha256 = pkgSha256;
                        bestSize = pkgSize;
                    }
                } else if ("id".equals(name)) {
                    if ((appPackage == null || appPackage.isEmpty()) && !value.isEmpty())
                        appPackage = value;
                } else if ("name".equals(name)) {
                    appName = value;
                } else if ("summary".equals(name)) {
                    appSummary = value;
                } else if ("license".equals(name)) {
                    appLicense = value;
                } else if ("categories".equals(name)) {
                    if (!value.isEmpty()) {
                        int comma = value.indexOf(',');
                        appCategory = (comma >= 0 ? value.substring(0, comma) : value).trim();
                    }
                } else if ("category".equals(name)) {
                    if (!value.isEmpty()) appCategory = value;
                } else if ("marketversion".equals(name)) {
                    appMarketVersion = value;
                } else if ("version".equals(name)) {
                    pkgVersionName = value;
                } else if ("versioncode".equals(name)) {
                    try {
                        pkgVersionCode = Long.parseLong(value);
                    } catch (NumberFormatException ignored) {
                    }
                } else if ("apkname".equals(name)) {
                    pkgApkName = value;
                } else if ("hash".equals(name)) {
                    if ("sha256".equalsIgnoreCase(hashType)) pkgSha256 = value;
                } else if ("size".equals(name)) {
                    try {
                        pkgSize = Long.parseLong(value);
                    } catch (NumberFormatException ignored) {
                    }
                }
                currentTag = null;
                text.setLength(0);
            }
            event = parser.next();
        }

        Collections.sort(apps, (a, b) -> {
            int byName = String.CASE_INSENSITIVE_ORDER.compare(a.name, b.name);
            return byName != 0 ? byName : a.packageName.compareTo(b.packageName);
        });
        return apps;
    }

    private static boolean isIndexedTag(String tag) {
        switch (tag) {
            case "id":
            case "name":
            case "summary":
            case "license":
            case "categories":
            case "category":
            case "marketversion":
            case "version":
            case "versioncode":
            case "apkname":
            case "hash":
            case "size":
                return true;
            default:
                return false;
        }
    }

    private static byte[] serializeApps(List<AppInfo> apps) throws JSONException {
        JSONArray array = new JSONArray();
        for (AppInfo app : apps) {
            JSONObject item = new JSONObject();
            item.put("package", app.packageName);
            item.put("name", app.name);
            item.put("summary", app.summary);
            item.put("versionName", app.versionName);
            item.put("apkName", app.apkName);
            item.put("category", app.category);
            item.put("license", app.license);
            item.put("downloadUrl", app.downloadUrl);
            item.put("sha256", app.sha256);
            item.put("versionCode", app.versionCode);
            item.put("size", app.size);
            array.put(item);
        }
        return array.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static List<AppInfo> parseCache(byte[] bytes) throws JSONException {
        JSONArray array = new JSONArray(new String(bytes, StandardCharsets.UTF_8));
        List<AppInfo> apps = new ArrayList<>(array.length());
        for (int i = 0; i < array.length(); i++) {
            JSONObject item = array.optJSONObject(i);
            if (item == null) continue;
            String pkg = item.optString("package", "");
            String apk = item.optString("apkName", "");
            if (pkg.isEmpty() || apk.isEmpty()) continue;
            String name = item.optString("name", pkg);
            String url = item.optString("downloadUrl", "");
            if (url.isEmpty()) url = REPO_URL + apk;
            apps.add(new AppInfo(pkg, name.isEmpty() ? pkg : name,
                    item.optString("summary", ""), item.optString("versionName", ""), apk,
                    item.optString("category", ""), item.optString("license", ""), url,
                    item.optString("sha256", ""), item.optLong("versionCode", 0L),
                    item.optLong("size", 0L)));
        }
        return apps;
    }

    /** Case-insensitive search over name, package and summary. */
    public static List<AppInfo> search(List<AppInfo> apps, String query) {
        List<AppInfo> out = new ArrayList<>();
        if (apps == null) return out;
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        for (AppInfo app : apps) {
            if (q.isEmpty()
                    || app.name.toLowerCase(Locale.ROOT).contains(q)
                    || app.packageName.toLowerCase(Locale.ROOT).contains(q)
                    || app.summary.toLowerCase(Locale.ROOT).contains(q)) {
                out.add(app);
            }
        }
        return out;
    }

    private static byte[] readFile(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
            byte[] buffer = new byte[16 * 1024];
            int total = 0;
            for (int n; (n = in.read(buffer)) >= 0; ) {
                if (n == 0) continue;
                total += n;
                if (total > MAX_CACHE_BYTES) throw new IOException("cache too large");
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        }
    }

    private void writeCache(byte[] bytes) throws IOException {
        if (bytes.length > MAX_CACHE_BYTES) throw new IOException("cache too large");
        File tmp = new File(cacheFile.getParentFile(), CACHE_NAME + ".part");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(bytes);
            out.flush();
        } catch (IOException e) {
            tmp.delete();
            throw e;
        }
        if (!tmp.renameTo(cacheFile)) {
            cacheFile.delete();
            if (!tmp.renameTo(cacheFile)) {
                tmp.delete();
                throw new IOException("cannot replace F-Droid cache");
            }
        }
    }
}
