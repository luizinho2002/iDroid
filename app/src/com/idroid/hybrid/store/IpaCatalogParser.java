// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.store;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Parser for the hybrid store's DRM-free IPA catalog. The catalog is plain JSON so it can be
 * shipped inside the APK and replaced or extended from a remote URL without a rebuild.
 *
 * Entries either carry a direct {@code url} to an {@code .ipa}, or a GitHub repository
 * ({@code repo: "owner/name"}) together with an optional {@code asset} regular expression.
 * For GitHub entries {@link IpaDownloadManager} resolves the latest release's matching asset.
 */
public final class IpaCatalogParser {
    private static final String TAG = "iDroidStore";
    private static final int MAX_CATALOG_BYTES = 1 << 20;
    private static final int CONNECT_TIMEOUT_MS = 12_000;
    private static final int READ_TIMEOUT_MS = 20_000;

    private IpaCatalogParser() { }

    /** One DRM-free iOS application offered by the store. */
    public static final class IpaEntry {
        public final String id;
        public final String name;
        public final String bundleId;
        public final String version;
        public final String minIOS;
        public final String category;
        public final String description;
        public final String url;
        public final String repo;
        public final String assetPattern;
        public final String sha256;
        public final String iconUrl;
        public final String source;
        public final long size;

        IpaEntry(String id, String name, String bundleId, String version, String minIOS,
                 String category, String description, String url, String repo,
                 String assetPattern, String sha256, String iconUrl, String source, long size) {
            this.id = id;
            this.name = name;
            this.bundleId = bundleId;
            this.version = version;
            this.minIOS = minIOS;
            this.category = category;
            this.description = description;
            this.url = url;
            this.repo = repo;
            this.assetPattern = assetPattern;
            this.sha256 = sha256;
            this.iconUrl = iconUrl;
            this.source = source;
            this.size = size;
        }

        public boolean isGame() {
            String c = category == null ? "" : category.toLowerCase(Locale.ROOT);
            return c.contains("jogo") || c.contains("game") || c.contains("emulador")
                    || c.contains("emulator") || c.contains("arcade");
        }

        public boolean isDirectUrl() {
            if (url == null || url.isEmpty()) return false;
            String lower = url.toLowerCase(Locale.ROOT);
            return lower.endsWith(".ipa") || lower.contains(".ipa?") || lower.contains("download");
        }
    }

    /** Parsed catalog plus where it came from. */
    public static final class Catalog {
        public final List<IpaEntry> entries;
        public final String source;
        public final String updated;

        Catalog(List<IpaEntry> entries, String source, String updated) {
            this.entries = Collections.unmodifiableList(entries);
            this.source = source == null ? "" : source;
            this.updated = updated == null ? "" : updated;
        }

        public static Catalog empty() {
            return new Catalog(Collections.<IpaEntry>emptyList(), "", "");
        }

        public IpaEntry byId(String id) {
            for (IpaEntry entry : entries) if (entry.id.equals(id)) return entry;
            return null;
        }
    }

    /** Parses either a root array or an object with {@code ipas}/{@code apps}/{@code catalog}. */
    public static Catalog parse(String json) throws JSONException {
        if (json == null) throw new JSONException("empty catalog");
        String trimmed = json.trim();
        if (trimmed.isEmpty()) throw new JSONException("empty catalog");
        JSONObject root = null;
        JSONArray array;
        String source = "";
        String updated = "";
        if (trimmed.startsWith("[")) {
            array = new JSONArray(trimmed);
        } else {
            root = new JSONObject(trimmed);
            source = root.optString("source", "");
            updated = root.optString("updated", "");
            array = root.optJSONArray("ipas");
            if (array == null) array = root.optJSONArray("apps");
            if (array == null) array = root.optJSONArray("catalog");
            if (array == null) throw new JSONException("catalog has no ipas/apps array");
        }
        List<IpaEntry> entries = new ArrayList<>();
        java.util.HashSet<String> seen = new java.util.HashSet<>();
        for (int i = 0; i < array.length(); i++) {
            JSONObject o = array.optJSONObject(i);
            if (o == null) continue;
            String name = o.optString("name", "").trim();
            String url = o.optString("url", "").trim();
            String repo = o.optString("repo", "").trim();
            if (repo.isEmpty()) repo = o.optString("github", "").trim();
            if (name.isEmpty() || (url.isEmpty() && repo.isEmpty())) continue;
            String bundleId = o.optString("bundleId", o.optString("bundle", "")).trim();
            String id = o.optString("id", "").trim();
            if (id.isEmpty()) {
                String base = bundleId.isEmpty() ? name : bundleId;
                StringBuilder sb = new StringBuilder();
                for (int c = 0; c < base.length(); c++) {
                    char ch = Character.toLowerCase(base.charAt(c));
                    if ((ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9')) sb.append(ch);
                    else if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '-') sb.append('-');
                }
                id = sb.length() == 0 ? "ipa-" + i : sb.toString();
            }
            if (!seen.add(id)) continue;
            String category = o.optString("category", "Apps").trim();
            if (category.isEmpty()) category = "Apps";
            String asset = o.optString("asset", o.optString("assetPattern", "\\.ipa$"));
            String sourceLabel = o.optString("source", source);
            entries.add(new IpaEntry(id, name, bundleId, o.optString("version", "latest"),
                    o.optString("minIOS", o.optString("minIos", "14.0")), category,
                    o.optString("description", o.optString("summary", "")), url, repo, asset,
                    o.optString("sha256", ""), o.optString("iconUrl", o.optString("icon", "")),
                    sourceLabel, o.optLong("size", 0L)));
        }
        return new Catalog(entries, source, updated);
    }

    /** Embedded starter catalog of open-source, DRM-free iOS apps. */
    public static Catalog loadEmbedded() {
        try {
            return parse(EMBEDDED_JSON);
        } catch (JSONException e) {
            Log.e(TAG, "embedded IPA catalog is invalid", e);
            return Catalog.empty();
        }
    }

    /** Downloads and parses a remote catalog URL (up to 1 MiB). */
    public static Catalog loadRemote(String url) throws IOException, JSONException {
        if (url == null || url.trim().isEmpty()) throw new IOException("empty catalog URL");
        String current = url.trim();
        for (int redirects = 0; redirects < 5; redirects++) {
            HttpURLConnection c = (HttpURLConnection) new URL(current).openConnection();
            try {
                c.setConnectTimeout(CONNECT_TIMEOUT_MS);
                c.setReadTimeout(READ_TIMEOUT_MS);
                c.setInstanceFollowRedirects(false);
                c.setRequestProperty("User-Agent", "iDroid-HybridStore/1.0");
                c.setRequestProperty("Accept", "application/json");
                int code = c.getResponseCode();
                if (code >= 300 && code < 400) {
                    String location = c.getHeaderField("Location");
                    if (location == null || location.isEmpty())
                        throw new IOException("redirect without location");
                    current = new URL(new URL(current), location).toString();
                    continue;
                }
                if (code < 200 || code >= 300) throw new IOException("HTTP " + code);
                try (InputStream in = c.getInputStream()) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
                    byte[] buffer = new byte[8192];
                    int total = 0;
                    for (int n; (n = in.read(buffer)) >= 0; ) {
                        if (n == 0) continue;
                        total += n;
                        if (total > MAX_CATALOG_BYTES) throw new IOException("catalog too large");
                        out.write(buffer, 0, n);
                    }
                    return parse(new String(out.toByteArray(), StandardCharsets.UTF_8));
                }
            } finally {
                c.disconnect();
            }
        }
        throw new IOException("too many redirects");
    }

    /** Adds entries from an override catalog whose ids are not already present. */
    public static Catalog merge(Catalog base, Catalog extra) {
        if (base == null) base = Catalog.empty();
        if (extra == null || extra.entries.isEmpty()) return base;
        List<IpaEntry> merged = new ArrayList<>(base.entries);
        java.util.HashSet<String> ids = new java.util.HashSet<>();
        for (IpaEntry e : merged) ids.add(e.id);
        for (IpaEntry e : extra.entries) if (ids.add(e.id)) merged.add(e);
        return new Catalog(merged, extra.source.isEmpty() ? base.source : extra.source,
                extra.updated.isEmpty() ? base.updated : extra.updated);
    }

    private static final String EMBEDDED_JSON =
            "{\n"
            + "  \"version\": 1,\n"
            + "  \"updated\": \"2026-12-24\",\n"
            + "  \"source\": \"iDroid embedded DRM-free catalog\",\n"
            + "  \"ipas\": [\n"
            + "    {\n"
            + "      \"id\": \"utm\",\n"
            + "      \"name\": \"UTM\",\n"
            + "      \"bundleId\": \"com.utmapp.UTM\",\n"
            + "      \"version\": \"latest\",\n"
            + "      \"minIOS\": \"14.0\",\n"
            + "      \"category\": \"Utilidades\",\n"
            + "      \"description\": \"Máquinas virtuais para iOS. Código aberto, sem DRM.\",\n"
            + "      \"repo\": \"utmapp/UTM\",\n"
            + "      \"asset\": \"(?i)^UTM\\\\.ipa$\",\n"
            + "      \"source\": \"github.com/utmapp/UTM\"\n"
            + "    },\n"
            + "    {\n"
            + "      \"id\": \"ish\",\n"
            + "      \"name\": \"iSH\",\n"
            + "      \"bundleId\": \"app.ish.iSH\",\n"
            + "      \"version\": \"latest\",\n"
            + "      \"minIOS\": \"14.0\",\n"
            + "      \"category\": \"Utilidades\",\n"
            + "      \"description\": \"Shell Linux x86 dentro do iOS. Código aberto, sem DRM.\",\n"
            + "      \"repo\": \"ish-app/ish\",\n"
            + "      \"asset\": \"(?i)^iSH\\\\.ipa$\",\n"
            + "      \"source\": \"github.com/ish-app/ish\"\n"
            + "    },\n"
            + "    {\n"
            + "      \"id\": \"provenance\",\n"
            + "      \"name\": \"Provenance\",\n"
            + "      \"bundleId\": \"com.provenance-emu.Provenance\",\n"
            + "      \"version\": \"latest\",\n"
            + "      \"minIOS\": \"15.0\",\n"
            + "      \"category\": \"Jogos\",\n"
            + "      \"description\": \"Emulador de consoles retrô. Código aberto, sem DRM.\",\n"
            + "      \"repo\": \"Provenance-Emu/Provenance\",\n"
            + "      \"asset\": \"(?i)-iOS\\\\.ipa$\",\n"
            + "      \"source\": \"github.com/Provenance-Emu/Provenance\"\n"
            + "    }\n"
            + "  ]\n"
            + "}\n";
}
