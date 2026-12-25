// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.navigation;

import android.app.Activity;
import android.graphics.Rect;
import android.os.Build;
import android.view.View;
import android.view.Window;
import android.view.WindowInsetsController;

import java.util.Collections;
import java.util.List;

/**
 * Keeps Samsung One UI's system gesture from stealing the iOS Control Center pull-down.
 * Excludes the top-right corner of the iOS host view and reinforces transient-bar swipe
 * behavior so the status bar does not follow the guest gesture.
 */
public final class GestureExclusionHelper {
    private static final float TOP_RIGHT_WIDTH_FRACTION = 0.35f;
    private static final int TOP_HEIGHT_DP = 48;

    private GestureExclusionHelper() {}

    /** Applies exclusion rects and reinforces transient system-bar behavior safely after attach. */
    public static void apply(Activity activity, View hostView) {
        if (hostView != null) {
            hostView.post(() -> {
                reinforceTransientBars(activity);
                if (Build.VERSION.SDK_INT >= 29) applyRects(hostView);
            });
            if (Build.VERSION.SDK_INT >= 29) {
                hostView.addOnLayoutChangeListener((v, left, top, right, bottom,
                                                    oldLeft, oldTop, oldRight, oldBottom) ->
                        applyRects(hostView));
            }
        } else {
            reinforceTransientBars(activity);
        }
    }

    /** Reinforces swipe-to-reveal transient bars so One UI does not pull its shade down. */
    public static void reinforceTransientBars(Activity activity) {
        if (activity == null || Build.VERSION.SDK_INT < 30) return;
        Window window = activity.getWindow();
        if (window == null || window.peekDecorView() == null) return;
        try {
            WindowInsetsController c = window.getInsetsController();
            if (c != null) {
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } catch (RuntimeException ignored) {
        }
    }

    private static void applyRects(View hostView) {
        if (Build.VERSION.SDK_INT < 29 || hostView == null) return;
        int width = hostView.getWidth();
        int height = hostView.getHeight();
        if (width <= 0 || height <= 0) return;
        int exclusionWidth = Math.max(1, Math.round(width * TOP_RIGHT_WIDTH_FRACTION));
        int exclusionHeight = Math.max(1, dpToPx(hostView, TOP_HEIGHT_DP));
        Rect topRight = new Rect(width - exclusionWidth, 0, width, Math.min(height, exclusionHeight));
        List<Rect> rects = Collections.singletonList(topRight);
        try {
            hostView.setSystemGestureExclusionRects(rects);
        } catch (RuntimeException ignored) {
        }
    }

    private static int dpToPx(View view, int dp) {
        float density = view.getResources().getDisplayMetrics().density;
        return Math.round(dp * density);
    }
}
