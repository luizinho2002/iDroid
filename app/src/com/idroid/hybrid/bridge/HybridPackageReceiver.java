// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.bridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Refreshes the generated WebClips when Android apps are installed, updated or removed. */
public final class HybridPackageReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_PACKAGE_ADDED.equals(action)
                && !Intent.ACTION_PACKAGE_REMOVED.equals(action)
                && !Intent.ACTION_PACKAGE_REPLACED.equals(action)) return;
        if (Intent.ACTION_PACKAGE_REMOVED.equals(action)
                && intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return;
        HybridBridgeRuntime.onPackagesChanged(context.getApplicationContext());
    }
}
