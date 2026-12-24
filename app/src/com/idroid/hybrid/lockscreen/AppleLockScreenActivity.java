// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.lockscreen;

import android.Manifest;
import android.app.Activity;
import android.app.KeyguardManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Toast;

import dev.idroid.panel.R;

/**
 * iOS 27-style lock screen activity. It is shown over Android's keyguard, turns the display
 * on, hides the native bars through WindowInsetsController and lets the native FaceUnlockEngine
 * open the padlock when a face is detected. Swiping up also unlocks. Keeping this activity in
 * the com.idroid.hybrid.lockscreen package isolates the whole feature from the panel code.
 */
public final class AppleLockScreenActivity extends Activity {
    public static final String ACTION_SHOW = "com.idroid.hybrid.lockscreen.action.SHOW";
    private static final String TAG = "iDroidHybrid";
    private static final int REQUEST_CAMERA = 4212;
    private static final long RESUME_FACE_DELAY_MS = 180L;

    private HybridLockScreenView view;
    private FaceUnlockEngine faceEngine;
    private boolean resumed;
    private boolean unlocking;
    private boolean cameraPermissionRequested;
    private boolean screenReceiverRegistered;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable startFaceTask = this::startFaceUnlock;

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String action = intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                stopFaceEngine();
                if (!unlocking && view != null) view.resetLocked();
            } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                if (!unlocking && view != null) view.resetLocked();
            } else if (Intent.ACTION_USER_PRESENT.equals(action)) {
                if (!unlocking) {
                    HybridLockScreenService.onUnlocked();
                    finish();
                }
            }
        }
    };

    private final HybridLockScreenView.Host host = new HybridLockScreenView.Host() {
        @Override
        public void onUnlockRequested() {
            unlockToMain();
        }

        @Override
        public void onCameraRequested() {
            openCameraShortcut();
        }

        @Override
        public void onNotificationSettingsRequested() {
            openNotificationSettings();
        }

        @Override
        public void onNotificationIntent(PendingIntent intent) {
            if (intent == null) {
                unlockToMain();
                return;
            }
            if (unlocking) return;
            unlocking = true;
            main.removeCallbacks(startFaceTask);
            stopFaceEngine();
            if (view != null) {
                view.setFaceScanning(false);
                view.animateUnlocked(() -> {
                    HybridLockScreenService.onUnlocked();
                    dismissKeyguardIfNeeded();
                    try {
                        intent.send();
                    } catch (PendingIntent.CanceledException | RuntimeException e) {
                        Log.w(TAG, "notification intent could not be opened", e);
                    }
                    finish();
                });
            } else {
                finish();
            }
        }
    };

    private final FaceUnlockEngine.Callback faceCallback = new FaceUnlockEngine.Callback() {
        @Override
        public void onFaceDetected(float confidence) {
            if (!resumed || unlocking) return;
            Log.i(TAG, "face detected (" + confidence + ")");
            unlocking = true;
            main.removeCallbacks(startFaceTask);
            stopFaceEngine();
            if (view != null) {
                view.setFaceScanning(false);
                view.animateUnlocked(AppleLockScreenActivity.this::finishToMain);
            } else {
                finishToMain();
            }
        }

        @Override
        public void onFaceLost() {
            // The engine keeps scanning; the padlock simply stays closed.
        }

        @Override
        public void onError(String message) {
            Log.w(TAG, "face unlock unavailable: " + message);
            if (view != null) view.setFaceScanning(false);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Window window = getWindow();
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS);
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false);
        }

        view = new HybridLockScreenView(this, host);
        setContentView(view);
        hideSystemBars();

        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, () -> { });
        }

        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(screenReceiver, filter);
        }
        screenReceiverRegistered = true;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        unlocking = false;
        main.removeCallbacks(startFaceTask);
        stopFaceEngine();
        if (view != null) {
            view.resetLocked();
            view.setFaceScanning(false);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        hideSystemBars();
        main.removeCallbacks(startFaceTask);
        if (!unlocking) main.postDelayed(startFaceTask, RESUME_FACE_DELAY_MS);
    }

    @Override
    protected void onPause() {
        resumed = false;
        main.removeCallbacks(startFaceTask);
        stopFaceEngine();
        if (view != null) view.setFaceScanning(false);
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    @Override
    protected void onDestroy() {
        resumed = false;
        main.removeCallbacks(startFaceTask);
        stopFaceEngine();
        if (screenReceiverRegistered) {
            try {
                unregisterReceiver(screenReceiver);
            } catch (RuntimeException ignored) {
            }
            screenReceiverRegistered = false;
        }
        if (view != null) view.release();
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_CAMERA) return;
        boolean granted = grantResults != null && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (granted && resumed && !unlocking) {
            startFaceUnlock();
        } else if (view != null) {
            view.setFaceScanning(false);
        }
    }

    @Override
    public void onBackPressed() {
        // The lock screen is only dismissed by unlocking; back must not bypass it.
    }

    private void hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
            }
        } else {
            View decor = getWindow().getDecorView();
            decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
    }

    private void startFaceUnlock() {
        if (!resumed || unlocking) return;
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            if (!cameraPermissionRequested) {
                cameraPermissionRequested = true;
                requestPermissions(new String[]{Manifest.permission.CAMERA}, REQUEST_CAMERA);
            }
            if (view != null) view.setFaceScanning(false);
            return;
        }
        if (faceEngine == null) faceEngine = new Camera2FaceUnlockEngine(this, faceCallback);
        if (view != null) view.setFaceScanning(true);
        faceEngine.start();
    }

    private void stopFaceEngine() {
        if (faceEngine != null) faceEngine.stop();
        if (view != null) view.setFaceScanning(false);
    }

    private void unlockToMain() {
        if (unlocking) return;
        unlocking = true;
        main.removeCallbacks(startFaceTask);
        stopFaceEngine();
        if (view != null) {
            view.animateUnlocked(this::finishToMain);
        } else {
            finishToMain();
        }
    }

    private void finishToMain() {
        HybridLockScreenService.onUnlocked();
        dismissKeyguardIfNeeded();
        Intent launch = getPackageManager().getLaunchIntentForPackage(getPackageName());
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            try {
                startActivity(launch);
            } catch (RuntimeException e) {
                Log.w(TAG, "cannot open iDroid after unlock", e);
            }
        }
        finish();
    }

    private void openCameraShortcut() {
        if (unlocking) return;
        Intent camera = new Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA);
        camera.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        unlocking = true;
        main.removeCallbacks(startFaceTask);
        stopFaceEngine();
        HybridLockScreenService.onUnlocked();
        dismissKeyguardIfNeeded();
        try {
            startActivity(camera);
            finish();
            return;
        } catch (RuntimeException ignored) {
            // Fall back to the simpler capture intent below.
        }
        Intent capture = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
        capture.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(capture);
            finish();
        } catch (RuntimeException e) {
            unlocking = false;
            Toast.makeText(this, R.string.hybrid_camera_unavailable, Toast.LENGTH_SHORT).show();
            if (resumed) main.postDelayed(startFaceTask, RESUME_FACE_DELAY_MS);
        }
    }

    private void openNotificationSettings() {
        if (unlocking) return;
        unlocking = true;
        main.removeCallbacks(startFaceTask);
        stopFaceEngine();
        HybridLockScreenService.onUnlocked();
        dismissKeyguardIfNeeded();
        Intent settings = new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(settings);
        } catch (RuntimeException e) {
            try {
                startActivity(new Intent(Settings.ACTION_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (RuntimeException ignored) {
            }
        }
        finish();
    }

    private void dismissKeyguardIfNeeded() {
        try {
            KeyguardManager km = getSystemService(KeyguardManager.class);
            if (km != null && km.isKeyguardLocked()) {
                km.requestDismissKeyguard(this, null);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "cannot dismiss Android keyguard", e);
        }
    }
}
