// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.bridge;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.List;

/**
 * JSON command dispatcher for the hybrid bridge Unix socket.
 *
 * Commands:
 * <ul>
 *   <li>{@code ping}: liveness check.</li>
 *   <li>{@code open}: launch an {@code android-app://<package>} URL on Android (falling back
 *       to the Play Store when the package is not installed).</li>
 *   <li>{@code list-apps}: installed launcher apps with their stable WebClip identifiers.</li>
 *   <li>{@code sync-webclips}: regenerate the iOS WebClips folder from Android's launcher
 *       apps. An optional {@code "force": true} regenerates unchanged bundles too.</li>
 * </ul>
 * Every response is a JSON object with {@code "ok"} true or false plus command-specific
 * fields (or {@code "error"} and {@code "message"}).
 */
public final class HybridBridgeHandler {
    private static final String TAG = "iDroidHybrid";
    public static final int PROTOCOL_VERSION = 1;
    private static final String SERVICE = "idroid-hybrid-bridge";

    private final Context app;
    private final HybridUrlRouter urlRouter = new HybridUrlRouter();
    private final HybridWebClipGenerator webClips;

    public HybridBridgeHandler(Context context, HybridWebClipGenerator webClips) {
        this.app = context.getApplicationContext();
        this.webClips = webClips;
    }

    public JSONObject handle(JSONObject request) {
        if (request == null) return error("bad_request", "missing request");
        try {
            return dispatch(request);
        } catch (IllegalArgumentException e) {
            return error("invalid_request", e.getMessage() == null ? "invalid request" : e.getMessage());
        } catch (IllegalStateException e) {
            return error("launch_failed", e.getMessage() == null ? "launch failed" : e.getMessage());
        } catch (JSONException e) {
            Log.w(TAG, "bridge response JSON failure", e);
            return error("internal_error", "JSON failure");
        } catch (RuntimeException e) {
            Log.w(TAG, "bridge command failed", e);
            return error("internal_error", e.getClass().getSimpleName());
        }
    }

    private JSONObject dispatch(JSONObject request) throws JSONException {
        String command = request.optString("command", "").trim();
        if (command.isEmpty()) command = request.optString("cmd", "").trim();
        if (command.isEmpty()) command = request.optString("op", "").trim();
        if (command.isEmpty()) return error("invalid_request", "command is required");

        switch (command) {
            case "ping":
                return ok("ping")
                        .put("service", SERVICE)
                        .put("version", PROTOCOL_VERSION)
                        .put("time", System.currentTimeMillis());
            case "open":
                return open(request);
            case "list-apps":
                return listApps();
            case "sync-webclips":
                return syncWebClips(request.optBoolean("force", false));
            default:
                return error("unknown_command", "unknown command: " + command);
        }
    }

    private JSONObject open(JSONObject request) throws JSONException {
        String url = request.optString("url", "").trim();
        if (url.isEmpty()) {
            String pkg = request.optString("package", "").trim();
            if (!pkg.isEmpty()) url = HybridUrlRouter.SCHEME + "://" + pkg;
        }
        if (url.isEmpty()) return error("invalid_request", "url is required");
        HybridUrlRouter.RouteResult result = urlRouter.open(app, url);
        return ok("open")
                .put("url", url)
                .put("package", result.packageName)
                .put("target", result.target)
                .put("method", result.method)
                .put("storeFallback", result.storeFallback);
    }

    private JSONObject listApps() throws JSONException {
        List<HybridWebClipGenerator.AppEntry> apps = webClips.listLauncherApps();
        JSONArray array = new JSONArray();
        for (HybridWebClipGenerator.AppEntry entry : apps) {
            JSONObject item = new JSONObject();
            item.put("package", entry.packageName);
            item.put("label", entry.label);
            item.put("versionName", entry.versionName);
            item.put("versionCode", entry.versionCode);
            item.put("lastUpdateTime", entry.lastUpdateTime);
            item.put("webclip", entry.webClipId);
            array.put(item);
        }
        return ok("list-apps")
                .put("count", array.length())
                .put("apps", array);
    }

    private JSONObject syncWebClips(boolean force) throws JSONException {
        HybridWebClipGenerator.SyncResult result = webClips.syncAll(force);
        return ok("sync-webclips")
                .put("supported", result.supported)
                .put("apps", result.apps)
                .put("created", result.created)
                .put("updated", result.updated)
                .put("unchanged", result.unchanged)
                .put("removed", result.removed)
                .put("failed", result.failed)
                .put("durationMs", result.durationMs);
    }

    private static JSONObject ok(String command) throws JSONException {
        return new JSONObject().put("ok", true).put("command", command);
    }

    private static JSONObject error(String code, String message) {
        try {
            return new JSONObject()
                    .put("ok", false)
                    .put("error", code)
                    .put("message", message == null ? "" : message);
        } catch (JSONException e) {
            return new JSONObject();
        }
    }
}
