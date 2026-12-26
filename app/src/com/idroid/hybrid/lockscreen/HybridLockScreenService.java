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
import android.os.Process;
import android.util.Log;

import com.idroid.hybrid.lifecycle.HybridProcessSuspender;

import java.io.File;

import dev.idroid.panel.MainActivity;
import dev.idroid.panel.R;

/**
 * Keeps the hybrid lock ready while iDroid runs without showing the custom Android lock UI.
 * When the screen turns off it applies a smart guest pause (SIGSTOP); when the screen turns on
 * it resumes (SIGCONT) immediately and runs the silent {@link FaceUnlockEngine} for a short
 * window so the official iOS Cover Sheet can be unlocked by the host camera.
 */
public final class HybridLockScreenService extends Service {
    private static final String TAG = "iDroidHybrid";
    private static final String CHANNEL_ONGOING = "hybrid_lock_ongoing";
    private static final int NOTIFICATION_ONGOING = 4210;
    private static final long ACTION_DELAY_MS = 140L;
    private static final long FACE_UNLOCK_WINDOW_MS = 1_200L;

    private static volatile boolean requested;
    private static volatile boolean locked;
    private static volatile HybridLockScreenService running;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final HybridProcessSuspender suspender = new HybridProcessSuspender();
    private FaceUnlockEngine faceEngine;
    private boolean receiverRegistered;

    private final Runnable stopFaceTask = this::stopFaceUnlock;

    private final FaceUnlockEngine.Callback faceCallback = new FaceUnlockEngine.Callback() {
        @Override
        public void onFaceDetected(float confidence) {
            Log.i(TAG, "silent face unlock detected (confidence=" + confidence + ")");
            onUnlocked();
        }

        @Override
        public void onFaceLost() {
            // No-op: the official iOS Cover Sheet owns the visuals.
        }

        @Override
        public void onError(String message) {
            Log.w(TAG, "silent face unlock unavailable: " + message);
        }
    };

    private final Runnable pauseTask = this::pauseGuestSmart;

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String action = intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                locked = true;
                stopFaceUnlock();
                main.removeCallbacks(pauseTask);
                main.postDelayed(pauseTask, ACTION_DELAY_MS);
            } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                main.removeCallbacks(pauseTask);
                // SIGCONT immediately so ikernel is active before the user's first touch.
                resumeGuestNow();
                startFaceUnlockSilentlyForWindow();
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

    /** The user unlocked; stop face unlock and keep the guest running. */
    public static void onUnlocked() {
        locked = false;
        HybridLockScreenService service = running;
        if (service != null) service.main.post(service::stopFaceUnlock);
    }

    public static boolean isLocked() {
        return locked;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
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

    private void createChannel() {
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

    private void pauseGuestSmart() {
        if (!locked) return;
        MainActivity m = MainActivity.currentVisible();
        if (m == null) return;
        if (!m.hybridIsPhone() || !m.hybridSuspendReady()) return;
        if (m.hybridGuestBusy() || m.hybridPreserveAudio()) return;
        final File home = m.hybridHomeDir();
        if (home == null) return;
        new Thread(() -> {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
            try {
                suspender.suspendGuest(home);
            } catch (RuntimeException e) {
                Log.w(TAG, "smart pause failed", e);
            }
        }, "hybrid-lock-pause").start();
    }

    /** Resumes guest immediately on screen-on before any other work. */
    private void resumeGuestNow() {
        Thread t = new Thread(() -> {
            try {
                suspender.resumeAll("screen-on");
                // Also resume any stopped guest left by another suspender instance.
                suspender.resumeOrphanedStopped();
            } catch (RuntimeException e) {
                Log.w(TAG, "guest resume failed", e);
            }
        }, "hybrid-lock-resume");
        t.setPriority(Thread.NORM_PRIORITY + 1);
        t.start();
    }

    private void startFaceUnlockSilentlyForWindow() {
        stopFaceUnlock();
        if (!locked) return;
        Thread t = new Thread(() -> {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
            main.post(() -> {
                if (faceEngine == null) faceEngine = new Camera2FaceUnlockEngine(
                        HybridLockScreenService.this, faceCallback);
                try {
                    faceEngine.start();
                    // Limit camera to a short window to avoid CPU/GPU contention during unlock blur.
                    main.removeCallbacks(stopFaceTask);
                    main.postDelayed(stopFaceTask, FACE_UNLOCK_WINDOW_MS);
                } catch (RuntimeException e) {
                    Log.w(TAG, "cannot start silent face unlock", e);
                }
            });
        }, "hybrid-face-unlock");
        t.setDaemon(true);
        t.start();
    }

    private void stopFaceUnlock() {
        main.removeCallbacks(stopFaceTask);
        if (faceEngine != null) {
            try {
                faceEngine.stop();
            } catch (RuntimeException e) {
                Log.w(TAG, "cannot stop silent face unlock", e);
            }
        }
    }

    @Override
    public void onDestroy() {
        main.removeCallbacks(pauseTask);
        stopFaceUnlock();
        if (receiverRegistered) {
            try {
                unregisterReceiver(screenReceiver);
            } catch (RuntimeException ignored) {
            }
            receiverRegistered = false;
        }
        if (running == this) running = null;
        requested = false;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
