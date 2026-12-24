// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.lockscreen;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

import dev.idroid.panel.R;

/**
 * Keeps the hybrid lock screen ready while iDroid runs. Android does not deliver
 * ACTION_SCREEN_OFF to manifest receivers, so this foreground service registers a dynamic
 * receiver and launches {@link AppleLockScreenActivity} whenever the display turns off (and
 * again on screen-on if the user has not unlocked yet). A full-screen-intent fallback is
 * posted when overlay permission is missing; with overlay access the activity starts
 * directly from the receiver.
 */
public final class HybridLockScreenService extends Service {
    private static final String TAG = "iDroidHybrid";
    private static final String CHANNEL_ONGOING = "hybrid_lock_ongoing";
    private static final String CHANNEL_FULLSCREEN = "hybrid_lock_fullscreen";
    private static final int NOTIFICATION_ONGOING = 4210;
    private static final int NOTIFICATION_FULLSCREEN = 4211;
    private static final long LOCK_DELAY_MS = 140L;

    private static volatile boolean requested;
    private static volatile boolean locked;
    private static volatile HybridLockScreenService running;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable showTask = this::showLockScreen;
    private boolean receiverRegistered;
    private boolean fallbackPosted;

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String action = intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                locked = true;
                main.removeCallbacks(showTask);
                main.postDelayed(showTask, LOCK_DELAY_MS);
            } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                if (locked) {
                    main.removeCallbacks(showTask);
                    main.post(showTask);
                }
            } else if (Intent.ACTION_USER_PRESENT.equals(action)) {
                onUnlocked();
            }
        }
    };

    /** Called from the app's lifecycle hooks; safe to call repeatedly and from background. */
    public static void start(Context context) {
        if (context == null) return;
        synchronized (HybridLockScreenService.class) {
            if (requested) return;
            try {
                Context app = context.getApplicationContext();
                app.startForegroundService(new Intent(app, HybridLockScreenService.class));
                requested = true;
            } catch (RuntimeException e) {
                requested = false;
                Log.w(TAG, "lock screen service not allowed to start yet", e);
            }
        }
    }

    /** The user unlocked the custom lock screen; a screen-off will lock it again. */
    public static void onUnlocked() {
        locked = false;
        HybridLockScreenService service = running;
        if (service != null) service.main.post(service::cancelFallback);
    }

    public static boolean isLocked() {
        return locked;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannels();
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(screenReceiver, filter);
        }
        receiverRegistered = true;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        running = this;
        requested = true;
        startInForeground();
        return START_STICKY;
    }

    private void startInForeground() {
        Notification notification = buildOngoingNotification();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ONGOING, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ONGOING, notification);
        }
    }

    private void createChannels() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;
        NotificationChannel ongoing = new NotificationChannel(CHANNEL_ONGOING,
                getString(R.string.hybrid_lock_service_channel), NotificationManager.IMPORTANCE_LOW);
        ongoing.setDescription(getString(R.string.hybrid_lock_service_text));
        ongoing.setShowBadge(false);
        ongoing.setSound(null, null);
        ongoing.enableVibration(false);
        ongoing.setLockscreenVisibility(Notification.VISIBILITY_SECRET);
        nm.createNotificationChannel(ongoing);

        NotificationChannel fullscreen = new NotificationChannel(CHANNEL_FULLSCREEN,
                getString(R.string.hybrid_lock_service_channel), NotificationManager.IMPORTANCE_HIGH);
        fullscreen.setDescription(getString(R.string.hybrid_lock_service_text));
        fullscreen.setShowBadge(false);
        fullscreen.setSound(null, null);
        fullscreen.enableVibration(false);
        fullscreen.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        nm.createNotificationChannel(fullscreen);
    }

    private Notification buildOngoingNotification() {
        Notification.Builder builder = new Notification.Builder(this, CHANNEL_ONGOING)
                .setSmallIcon(R.drawable.hybrid_ic_lock)
                .setContentTitle(getString(R.string.hybrid_lock_service_title))
                .setContentText(getString(R.string.hybrid_lock_service_text))
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE);
        Intent launch = getPackageManager().getLaunchIntentForPackage(getPackageName());
        if (launch != null) {
            PendingIntent pi = PendingIntent.getActivity(this, 0, launch,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            builder.setContentIntent(pi);
        }
        return builder.build();
    }

    private Intent lockScreenIntent() {
        return new Intent(this, AppleLockScreenActivity.class)
                .setAction(AppleLockScreenActivity.ACTION_SHOW)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP
                        | Intent.FLAG_ACTIVITY_NO_ANIMATION
                        | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
    }

    private void showLockScreen() {
        if (!locked) return;
        Intent intent = lockScreenIntent();
        try {
            startActivity(intent);
        } catch (RuntimeException e) {
            Log.w(TAG, "cannot start lock screen activity directly", e);
        }
        // Android 15 removes the SYSTEM_ALERT_WINDOW exemption for background activity starts,
        // so use the full-screen-intent fallback there as well as whenever overlay is missing.
        if (Build.VERSION.SDK_INT >= 35 || !Settings.canDrawOverlays(this)) {
            postFullscreenFallback(intent);
        }
    }

    private void postFullscreenFallback(Intent intent) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;
        PendingIntent pi = PendingIntent.getActivity(this, 2, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification notification = new Notification.Builder(this, CHANNEL_FULLSCREEN)
                .setSmallIcon(R.drawable.hybrid_ic_lock)
                .setContentTitle(getString(R.string.hybrid_lock_service_title))
                .setContentText(getString(R.string.hybrid_lock_service_text))
                .setContentIntent(pi)
                .setFullScreenIntent(pi, true)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .build();
        try {
            nm.notify(NOTIFICATION_FULLSCREEN, notification);
            fallbackPosted = true;
        } catch (RuntimeException e) {
            Log.w(TAG, "cannot post full-screen lock intent", e);
        }
    }

    private void cancelFallback() {
        if (!fallbackPosted) return;
        fallbackPosted = false;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(NOTIFICATION_FULLSCREEN);
    }

    @Override
    public void onDestroy() {
        main.removeCallbacks(showTask);
        if (receiverRegistered) {
            try {
                unregisterReceiver(screenReceiver);
            } catch (RuntimeException ignored) {
            }
            receiverRegistered = false;
        }
        cancelFallback();
        if (running == this) running = null;
        requested = false;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
