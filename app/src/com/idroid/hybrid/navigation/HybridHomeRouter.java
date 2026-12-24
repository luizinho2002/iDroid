// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.navigation;

import android.content.Intent;
import android.os.Handler;
import android.os.Looper;

import dev.idroid.panel.MainActivity;

/**
 * Brings the iOS SpringBoard to its Home Screen when Android's Home button/gesture selects
 * iDroid while the iOS environment is already running. The guest is never restarted: the
 * existing MAIN/HOME intent is translated into the panel's HID Home key.
 *
 * A cold start (initial launch as the default HOME app, or after the app process was gone)
 * already boots iOS to SpringBoard and is ignored here. When returning from an Android app
 * the panel link reconnects asynchronously, so the request waits a bounded time for the
 * panel to show iOS before pressing Home.
 */
public final class HybridHomeRouter {
    private static final long RETRY_MS = 120;
    private static final int MAX_ATTEMPTS = 42;  // about 5 seconds

    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean pending;
    private int generation;

    /** Main thread: a HOME intent delivered to an existing MainActivity. */
    public void onHostIntent(MainActivity activity, Intent intent, boolean initial) {
        if (initial || activity == null || !isHomeIntent(intent)) return;
        pending = true;
        int gen = ++generation;
        main.removeCallbacksAndMessages(null);
        main.post(() -> deliver(activity, gen, 0));
    }

    /** Main thread: MainActivity resumed; retry immediately instead of waiting for the timer. */
    public void onHostResumed(MainActivity activity) {
        if (!pending || activity == null) return;
        main.removeCallbacksAndMessages(null);
        int gen = generation;
        main.post(() -> deliver(activity, gen, 0));
    }

    private void deliver(MainActivity activity, int gen, int attempt) {
        if (!pending || gen != generation) return;
        if (activity.isFinishing() || activity.isDestroyed()) {
            pending = false;
            return;
        }
        if (activity.hybridGuestReady()) {
            pending = false;
            activity.hybridPressHome();
            return;
        }
        if (attempt >= MAX_ATTEMPTS) {
            pending = false;
            return;
        }
        main.postDelayed(() -> deliver(activity, gen, attempt + 1), RETRY_MS);
    }

    private static boolean isHomeIntent(Intent intent) {
        return intent != null
                && Intent.ACTION_MAIN.equals(intent.getAction())
                && intent.hasCategory(Intent.CATEGORY_HOME);
    }
}
