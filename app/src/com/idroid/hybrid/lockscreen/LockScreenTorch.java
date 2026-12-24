// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.lockscreen;

import android.content.Context;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

/**
 * Small CameraManager wrapper for the lock screen's flashlight button. It locates a flash
 * unit itself (preferring the rear camera) and tracks Android's torch state through a
 * TorchCallback; no CAMERA runtime permission is required to toggle the torch.
 */
final class LockScreenTorch implements AutoCloseable {
    interface Listener {
        void onTorchState(boolean available, boolean on);
    }

    private static final String TAG = "iDroidHybrid";

    private final Context app;
    private final CameraManager manager;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private String cameraId;
    private boolean available;
    private boolean on;
    private boolean registered;

    private final CameraManager.TorchCallback callback = new CameraManager.TorchCallback() {
        @Override
        public void onTorchModeUnavailable(String id) {
            if (id == null || !id.equals(cameraId)) return;
            available = false;
            on = false;
            dispatch();
        }

        @Override
        public void onTorchModeChanged(String id, boolean enabled) {
            if (id == null || !id.equals(cameraId)) return;
            available = true;
            on = enabled;
            dispatch();
        }
    };

    LockScreenTorch(Context context, Listener listener) {
        this.app = context.getApplicationContext();
        this.listener = listener;
        this.manager = app.getSystemService(CameraManager.class);
        findCamera();
        if (manager != null && cameraId != null) {
            try {
                manager.registerTorchCallback(callback, main);
                registered = true;
            } catch (RuntimeException e) {
                Log.w(TAG, "cannot observe torch state", e);
            }
        }
    }

    private void findCamera() {
        if (manager == null) return;
        try {
            String[] ids = manager.getCameraIdList();
            String fallback = null;
            for (String id : ids) {
                CameraCharacteristics cc = manager.getCameraCharacteristics(id);
                Boolean flash = cc.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                if (!Boolean.TRUE.equals(flash)) continue;
                Integer facing = cc.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    cameraId = id;
                    return;
                }
                if (fallback == null) fallback = id;
            }
            cameraId = fallback;
            available = cameraId != null;
        } catch (CameraAccessException | RuntimeException e) {
            Log.w(TAG, "cannot find torch camera", e);
        }
    }

    boolean isAvailable() {
        return available || cameraId != null;
    }

    boolean isOn() {
        return on;
    }

    boolean toggle() {
        return setOn(!on);
    }

    boolean setOn(boolean wanted) {
        if (manager == null || cameraId == null) {
            dispatch();
            return false;
        }
        try {
            manager.setTorchMode(cameraId, wanted);
            on = wanted;
            available = true;
            dispatch();
            return true;
        } catch (CameraAccessException | SecurityException | IllegalArgumentException e) {
            Log.w(TAG, "cannot toggle torch", e);
            available = false;
            on = false;
            dispatch();
            return false;
        }
    }

    private void dispatch() {
        if (listener == null) return;
        final boolean avail = available || cameraId != null;
        final boolean lit = on;
        main.post(() -> listener.onTorchState(avail, lit));
    }

    @Override
    public void close() {
        if (manager != null && registered) {
            try {
                manager.unregisterTorchCallback(callback);
            } catch (RuntimeException ignored) {
            }
        }
        registered = false;
    }
}
