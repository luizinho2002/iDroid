// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.bridge;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.util.Log;

import java.util.regex.Pattern;

/**
 * Translates iOS WebClip clicks into Android app launches.
 *
 * A generated WebClip points at {@code android-app://<package_name>}. The host resolves the
 * package's launcher activity, which works for modified APKs (YouTube, WhatsApp, banking apps)
 * as well as stock ones. If no launcher is installed, it opens the Play Store details page.
 */
public final class HybridUrlRouter {
    private static final String TAG = "iDroidHybrid";
    public static final String SCHEME = "android-app";
    private static final Pattern PACKAGE = Pattern.compile("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)*");

    /** What happened to one URL. */
    public static final class RouteResult {
        public final String packageName;
        public final String target;
        public final String method; // "activity", "market" or "web"
        public final boolean storeFallback;

        RouteResult(String packageName, String target, String method, boolean storeFallback) {
            this.packageName = packageName;
            this.target = target;
            this.method = method;
            this.storeFallback = storeFallback;
        }
    }

    /** Extracts the package name from an android-app:// URL. */
    public static String packageName(String url) {
        if (url == null) throw new IllegalArgumentException("url is required");
        String value = url.trim();
        Uri uri;
        try {
            uri = Uri.parse(value);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("invalid url");
        }
        if (uri.getScheme() == null || !SCHEME.equalsIgnoreCase(uri.getScheme()))
            throw new IllegalArgumentException("unsupported scheme: " + uri.getScheme());
        String pkg = uri.getAuthority();
        if (pkg == null || pkg.isEmpty()) pkg = uri.getHost();
        if (pkg == null || pkg.isEmpty()) throw new IllegalArgumentException("missing package name");
        int at = pkg.indexOf('@');
        if (at >= 0) pkg = pkg.substring(at + 1);
        int port = pkg.indexOf(':');
        if (port >= 0) pkg = pkg.substring(0, port);
        try {
            pkg = Uri.decode(pkg);
        } catch (RuntimeException ignored) {
        }
        pkg = pkg.trim();
        if (!PACKAGE.matcher(pkg).matches()) throw new IllegalArgumentException("invalid package name");
        return pkg;
    }

    /** Launches the package's launcher activity, or its Play Store page when unavailable. */
    public RouteResult open(Context context, String url) {
        String pkg = packageName(url);
        PackageManager pm = context.getPackageManager();
        Intent launch = pm.getLaunchIntentForPackage(pkg);
        if (launch == null) {
            try {
                launch = pm.getLeanbackLaunchIntentForPackage(pkg);
            } catch (RuntimeException ignored) {
            }
        }
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            try {
                context.startActivity(launch);
            } catch (RuntimeException e) {
                Log.w(TAG, "cannot launch " + pkg, e);
                throw new IllegalStateException("cannot launch " + pkg + ": " + e.getMessage(), e);
            }
            ComponentName component = launch.getComponent();
            String target = component != null ? component.flattenToShortString() : pkg;
            return new RouteResult(pkg, target, "activity", false);
        }

        Uri market = Uri.parse("market://details?id=" + Uri.encode(pkg));
        Intent store = new Intent(Intent.ACTION_VIEW, market)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            context.startActivity(store);
            return new RouteResult(pkg, market.toString(), "market", true);
        } catch (RuntimeException e) {
            Log.w(TAG, "no Play Store for " + pkg, e);
        }

        Uri web = Uri.parse("https://play.google.com/store/apps/details?id=" + Uri.encode(pkg));
        Intent browser = new Intent(Intent.ACTION_VIEW, web)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            context.startActivity(browser);
            return new RouteResult(pkg, web.toString(), "web", true);
        } catch (RuntimeException e) {
            throw new IllegalStateException("no launcher or store for " + pkg, e);
        }
    }
}
