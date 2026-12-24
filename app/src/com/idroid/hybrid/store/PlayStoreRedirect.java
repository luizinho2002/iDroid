// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.store;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.util.Log;

/**
 * Sends the user to Google Play when an app is not part of the F-Droid/IPA catalogs, or
 * when they explicitly ask to browse the Play Store. The Play Store app is preferred and
 * the web store is the fallback when it is absent.
 */
public final class PlayStoreRedirect {
    private static final String TAG = "iDroidStore";
    public static final String PLAY_PACKAGE = "com.android.vending";

    private PlayStoreRedirect() { }

    public static boolean isInstalled(Context context) {
        if (context == null) return false;
        try {
            PackageManager pm = context.getPackageManager();
            return pm.getPackageInfo(PLAY_PACKAGE, 0) != null;
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            return false;
        }
    }

    /** Opens the Play Store details page for a package, or the web store if needed. */
    public static boolean open(Context context, String packageName) {
        if (context == null || packageName == null || packageName.trim().isEmpty()) return false;
        String pkg = packageName.trim();
        Uri market = Uri.parse("market://details?id=" + Uri.encode(pkg));
        if (isInstalled(context) && startMarket(context, market)) return true;
        Uri web = Uri.parse("https://play.google.com/store/apps/details?id=" + Uri.encode(pkg));
        return startBrowser(context, web);
    }

    /** Opens Play Store search with a free-text query. */
    public static boolean openSearch(Context context, String query) {
        if (context == null) return false;
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) {
            if (isInstalled(context)) {
                Intent launch = context.getPackageManager().getLaunchIntentForPackage(PLAY_PACKAGE);
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    try {
                        context.startActivity(launch);
                        return true;
                    } catch (RuntimeException e) {
                        Log.w(TAG, "cannot open Play Store", e);
                    }
                }
            }
            return startBrowser(context, Uri.parse("https://play.google.com/store"));
        }
        Uri market = Uri.parse("market://search?q=" + Uri.encode(q));
        if (isInstalled(context) && startMarket(context, market)) return true;
        Uri web = Uri.parse("https://play.google.com/store/search?q=" + Uri.encode(q));
        return startBrowser(context, web);
    }

    private static boolean startMarket(Context context, Uri uri) {
        Intent intent = new Intent(Intent.ACTION_VIEW, uri).setPackage(PLAY_PACKAGE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            context.startActivity(intent);
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "Play Store reject " + uri, e);
            return false;
        }
    }

    private static boolean startBrowser(Context context, Uri uri) {
        Intent intent = new Intent(Intent.ACTION_VIEW, uri)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            context.startActivity(intent);
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "no browser for " + uri, e);
            return false;
        }
    }
}
