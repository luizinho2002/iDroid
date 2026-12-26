// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.bridge;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.util.Log;

import java.io.IOException;

/**
 * Process-wide lifetime for the hybrid bridge. A non-exported ContentProvider calls
 * {@link #start(Context)} when the app process starts, without touching the panel app's
 * existing lifecycle hooks. The socket endpoint, WebClip generator/package listener and
 * media watcher all run on their own daemon threads.
 */
public final class HybridBridgeRuntime {
    private static final String TAG = "iDroidHybrid";
    private static final long PACKAGE_REFRESH_DELAY_MS = 1_500L;
    private static final String PERMISSION_PREFS = "hybrid-bridge";
    private static final String PREF_MEDIA_PERMISSION_ASKED = "media-permission-asked";
    private static final int REQUEST_MEDIA_PERMISSIONS = 0x4859;

    private static boolean started;
    private static HybridBridgeEndpoint endpoint;
    private static HybridWebClipGenerator webClips;
    private static HybridMediaSync mediaSync;

    private HybridBridgeRuntime() { }

    /** Initializes the bridge once per process; safe to call repeatedly. */
    public static synchronized void start(Context context) {
        if (started || context == null) return;
        Context app = context.getApplicationContext();
        if (app == null) app = context;
        started = true;

        webClips = new HybridWebClipGenerator(app);
        mediaSync = new HybridMediaSync(app);
        HybridBridgeHandler handler = new HybridBridgeHandler(app, webClips);
        endpoint = new HybridBridgeEndpoint(app, handler);
        try {
            endpoint.start();
            Log.i(TAG, "hybrid bridge listening at " + endpoint.socketFile());
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "cannot start hybrid bridge socket", e);
        }
        webClips.start();
        mediaSync.start();
        if (app instanceof Application) askForMediaPermissionOnce((Application) app);
    }

    /**
     * Android 13+ needs READ_MEDIA_IMAGES/READ_MEDIA_VIDEO before MediaStore can be read.
     * Ask once, from the panel's first resumed main activity, rather than from a background
     * broadcast where a permission dialog cannot be shown.
     */
    private static void askForMediaPermissionOnce(Application application) {
        if (HybridMediaSync.missingPermissions(application).length == 0) return;
        SharedPreferences prefs = application.getSharedPreferences(PERMISSION_PREFS,
                Context.MODE_PRIVATE);
        if (prefs.getBoolean(PREF_MEDIA_PERMISSION_ASKED, false)) return;

        application.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            private boolean done;

            @Override
            public void onActivityResumed(Activity activity) {
                if (done || activity == null) return;
                if (!"dev.idroid.panel.MainActivity".equals(activity.getClass().getName())) return;
                done = true;
                Application owner = activity.getApplication();
                try {
                    owner.unregisterActivityLifecycleCallbacks(this);
                } catch (RuntimeException ignored) {
                }
                String[] missing = HybridMediaSync.missingPermissions(owner);
                if (missing.length == 0) return;
                if (prefs.getBoolean(PREF_MEDIA_PERMISSION_ASKED, false)) return;
                prefs.edit().putBoolean(PREF_MEDIA_PERMISSION_ASKED, true).apply();
                try {
                    activity.requestPermissions(missing, REQUEST_MEDIA_PERMISSIONS);
                } catch (RuntimeException e) {
                    Log.w(TAG, "cannot request media permissions", e);
                }
            }

            @Override public void onActivityCreated(Activity a, Bundle b) { }
            @Override public void onActivityStarted(Activity a) { }
            @Override public void onActivityPaused(Activity a) { }
            @Override public void onActivityStopped(Activity a) { }
            @Override public void onActivitySaveInstanceState(Activity a, Bundle b) { }
            @Override public void onActivityDestroyed(Activity a) { }
        });
    }

    /** Called by the package broadcast receiver to coalesce WebClip refreshes. */
    public static void onPackagesChanged(Context context) {
        HybridWebClipGenerator generator;
        synchronized (HybridBridgeRuntime.class) {
            if (!started && context != null) start(context);
            generator = webClips;
        }
        if (generator != null) generator.scheduleSync(PACKAGE_REFRESH_DELAY_MS);
    }

    /** Schedules a WebClip refresh (used after direct APK installs). */
    public static void scheduleWebClipSync(long delayMs) {
        HybridWebClipGenerator generator;
        synchronized (HybridBridgeRuntime.class) {
            generator = webClips;
        }
        if (generator != null) generator.scheduleSync(delayMs);
    }

    /** Stops background pieces; intended for tests and orderly reinitialization. */
    public static synchronized void stop() {
        if (endpoint != null) {
            endpoint.stop();
            endpoint = null;
        }
        if (webClips != null) {
            webClips.stop();
            webClips = null;
        }
        if (mediaSync != null) {
            mediaSync.stop();
            mediaSync = null;
        }
        started = false;
    }
}
