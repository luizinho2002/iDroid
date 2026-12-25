// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.lockscreen;

import android.Manifest;
import android.app.Activity;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;

/**
 * Headless iOS Lock Screen activity. It carries no Canvas-drawn overlay or generic UI:
 * iOS itself shows its own Cover Sheet (clock, blur, real notifications) whenever the
 * screen turns off/on once the {@code lock_screen} preference is on. This activity only
 * keeps the window shown-when-locked so Android's keyguard does not hide iOS's Cover Sheet,
 * and runs {@link FaceUnlockEngine} (Camera2 + FaceDetector) silently in the background
 * once the screen lights up, to dismiss iOS's Cover Sheet when a face is recognised.
 */
public final class AppleLockScreenActivity extends Activity {
    public static final String ACTION_SHOW = "com.idroid.hybrid.lockscreen.action.SHOW";
    private static final String TAG = "iDroidHybrid";
    private static final int REQUEST_CAMERA = 4212;
    private static final long RESUME_FACE_DELAY_MS = 180L;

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
            } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                if (!unlocking) main.postDelayed(startFaceTask, RESUME_FACE_DELAY_MS);
            } else if (Intent.ACTION_USER_PRESENT.equals(action)) {
                if (!unlocking) {
                    HybridLockScreenService.onUnlocked();
                    finish();
                }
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
            finishToMain();
        }

        @Override
        public void onFaceLost() {
            // The engine keeps scanning; iOS's Cover Sheet simply stays locked.
        }

        @Override
        public void onError(String message) {
            Log.w(TAG, "face unlock unavailable: " + message);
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
        window.setStatusBarColor(0);
        window.setNavigationBarColor(0);
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false);
        }

        // No setContentView: no Canvas-drawn overlay. iOS's own Cover Sheet is shown
        // directly by the guest iOS once lock_screen is enabled.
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
        }
    }

    private void startFaceUnlock() {
        if (!resumed || unlocking) return;
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            if (!cameraPermissionRequested) {
                cameraPermissionRequested = true;
                requestPermissions(new String[]{Manifest.permission.CAMERA}, REQUEST_CAMERA);
            }
            return;
        }
        if (faceEngine == null) faceEngine = new Camera2FaceUnlockEngine(this, faceCallback);
        faceEngine.start();
    }

    private void stopFaceEngine() {
        if (faceEngine != null) faceEngine.stop();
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
