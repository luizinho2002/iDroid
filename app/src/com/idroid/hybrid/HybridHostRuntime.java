// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.Intent;

import com.idroid.hybrid.lifecycle.HybridLifecycleObserver;
import com.idroid.hybrid.lockscreen.HybridLockScreenService;
import com.idroid.hybrid.navigation.HybridHomeRouter;

import dev.idroid.panel.MainActivity;
import dev.idroid.panel.WatchActivity;

/**
 * Entry point for iDroid's hybrid host layer. All of the new behaviour lives in this
 * package; the existing panel app only calls these small, stateless hooks.
 */
public final class HybridHostRuntime {
    private static volatile boolean initialized;
    private static HybridLifecycleObserver lifecycle;
    private static HybridHomeRouter homeRouter;

    private HybridHostRuntime() {
    }

    /** Registers the hybrid lifecycle observer for the lifetime of the application. */
    public static synchronized void init(Context context) {
        if (initialized) return;
        initialized = true;
        Context app = context.getApplicationContext();
        if (!(app instanceof Application)) return;
        homeRouter = new HybridHomeRouter();
        lifecycle = new HybridLifecycleObserver(app, homeRouter);
        ((Application) app).registerActivityLifecycleCallbacks(lifecycle);
        try {
            com.idroid.hybrid.store.HybridAppStoreServer.start(app);
        } catch (RuntimeException ignored) {
            // The web App Store is optional; the rest of the hybrid runtime stays up.
        }
    }

    /** Called before MainActivity's onStart so SIGCONT lands before the panel link reconnects. */
    public static void onHostStarted(Activity activity) {
        HybridLifecycleObserver observer = lifecycle;
        if (observer != null) observer.onHostStarted(activity);
        if (isPhoneHost(activity)) HybridLockScreenService.start(activity);
    }

    public static void onHostStopped(Activity activity) {
        HybridLifecycleObserver observer = lifecycle;
        if (observer != null) observer.onHostStopped(activity);
    }

    public static void onHostResumed(Activity activity) {
        if (!isPhoneHost(activity)) return;
        HybridHomeRouter router = homeRouter;
        if (router != null) router.onHostResumed((MainActivity) activity);
    }

    /**
     * A new intent reached MainActivity. A HOME intent that is not the cold boot asks the
     * running SpringBoard to go Home once the panel is connected again.
     */
    public static void onHostIntent(Activity activity, Intent intent, boolean initial) {
        if (!isPhoneHost(activity)) return;
        HybridHomeRouter router = homeRouter;
        if (router != null) router.onHostIntent((MainActivity) activity, intent, initial);
    }

    private static boolean isPhoneHost(Activity activity) {
        return activity instanceof MainActivity && !(activity instanceof WatchActivity);
    }
}
