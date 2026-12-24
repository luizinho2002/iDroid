// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.lockscreen;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.FaceDetector;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Front-camera face unlock built only on Android's Camera2 API and
 * {@link android.media.FaceDetector}. A low-resolution YUV stream is converted to an upright
 * RGB_565 bitmap (the only configuration FaceDetector accepts) and sampled a few times per
 * second, so scanning stays cheap on the lock screen and the camera is released immediately
 * once a face is found.
 */
public final class Camera2FaceUnlockEngine implements FaceUnlockEngine {
    private static final String TAG = "iDroidHybrid";
    private static final long ANALYSIS_INTERVAL_MS = 320L;
    private static final int MAX_PREVIEW_WIDTH = 640;
    private static final int MAX_PREVIEW_HEIGHT = 480;

    private final Context app;
    private final Callback callback;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Object lock = new Object();

    private volatile boolean running;
    private volatile boolean detected;
    private boolean faceVisible;
    private long lastAnalysisAt;
    private HandlerThread thread;
    private Handler handler;
    private CameraManager manager;
    private String cameraId;
    private int sensorRotation = 270;
    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader reader;
    private boolean failed;

    public Camera2FaceUnlockEngine(Context context, Callback callback) {
        this.app = context.getApplicationContext();
        this.callback = callback;
    }

    @Override
    public void start() {
        synchronized (lock) {
            if (running) return;
            if (app.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                notifyError("camera permission not granted");
                return;
            }
            CameraManager cm = app.getSystemService(CameraManager.class);
            if (cm == null) {
                notifyError("camera service unavailable");
                return;
            }
            String id = findFrontCamera(cm);
            if (id == null) {
                notifyError("front camera unavailable");
                return;
            }
            running = true;
            detected = false;
            failed = false;
            faceVisible = false;
            lastAnalysisAt = 0;
            manager = cm;
            cameraId = id;
            HandlerThread t = new HandlerThread("hybrid-face-unlock");
            t.start();
            thread = t;
            handler = new Handler(t.getLooper());
            handler.post(this::openCamera);
        }
    }

    @Override
    public void stop() {
        Handler h;
        HandlerThread t;
        synchronized (lock) {
            if (!running && thread == null) return;
            running = false;
            detected = false;
            h = handler;
            t = thread;
        }
        if (t != null) {
            if (Looper.myLooper() == t.getLooper()) {
                closeCameraResources();
                t.quitSafely();
            } else if (h != null) {
                final CountDownLatch done = new CountDownLatch(1);
                boolean posted = h.post(() -> {
                    try {
                        closeCameraResources();
                    } finally {
                        done.countDown();
                    }
                });
                if (posted) {
                    try {
                        done.await(600L, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                t.quitSafely();
            } else {
                t.quitSafely();
            }
            synchronized (lock) {
                if (thread == t) {
                    thread = null;
                    handler = null;
                }
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private static String findFrontCamera(CameraManager cm) {
        try {
            List<String> ids = java.util.Arrays.asList(cm.getCameraIdList());
            for (String id : ids) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                Integer facing = cc.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT) {
                    return id;
                }
            }
        } catch (CameraAccessException | RuntimeException e) {
            Log.w(TAG, "cannot enumerate cameras", e);
        }
        return null;
    }

    private void openCamera() {
        if (!running) return;
        try {
            manager.openCamera(cameraId, stateCallback, handler);
        } catch (CameraAccessException | SecurityException | IllegalArgumentException e) {
            fail("cannot open front camera: " + e.getMessage());
        }
    }

    private final CameraDevice.StateCallback stateCallback = new CameraDevice.StateCallback() {
        @Override
        public void onOpened(CameraDevice camera) {
            synchronized (lock) {
                if (!running) {
                    camera.close();
                    return;
                }
                device = camera;
            }
            createReader(camera);
        }

        @Override
        public void onDisconnected(CameraDevice camera) {
            camera.close();
            synchronized (lock) {
                if (device == camera) device = null;
            }
            fail("camera disconnected");
        }

        @Override
        public void onError(CameraDevice camera, int error) {
            camera.close();
            synchronized (lock) {
                if (device == camera) device = null;
            }
            fail("camera error " + error);
        }
    };

    private void createReader(CameraDevice camera) {
        try {
            CameraCharacteristics cc = manager.getCameraCharacteristics(cameraId);
            Integer rotation = cc.get(CameraCharacteristics.SENSOR_ORIENTATION);
            if (rotation != null) sensorRotation = rotation;
            StreamConfigurationMap map = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size chosen = null;
            if (map != null) {
                Size[] sizes = map.getOutputSizes(ImageFormat.YUV_420_888);
                if (sizes != null) {
                    long bestArea = -1;
                    for (Size s : sizes) {
                        int w = s.getWidth();
                        int h = s.getHeight();
                        if ((w & 1) != 0 || (h & 1) != 0) continue;
                        if (w > MAX_PREVIEW_WIDTH || h > MAX_PREVIEW_HEIGHT) continue;
                        long area = (long) w * h;
                        if (area > bestArea) {
                            bestArea = area;
                            chosen = s;
                        }
                    }
                    if (chosen == null && sizes.length > 0) {
                        for (Size s : sizes) {
                            if ((s.getWidth() & 1) == 0 && (s.getHeight() & 1) == 0) {
                                chosen = s;
                                break;
                            }
                        }
                    }
                }
            }
            if (chosen == null) chosen = new Size(320, 240);
            ImageReader r = ImageReader.newInstance(chosen.getWidth(), chosen.getHeight(),
                    ImageFormat.YUV_420_888, 2);
            r.setOnImageAvailableListener(this::onImageAvailable, handler);
            synchronized (lock) {
                if (!running) {
                    r.close();
                    return;
                }
                reader = r;
            }
            Surface surface = r.getSurface();
            camera.createCaptureSession(Collections.singletonList(surface), sessionCallback, handler);
        } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            fail("cannot configure camera: " + e.getMessage());
        }
    }

    private final CameraCaptureSession.StateCallback sessionCallback = new CameraCaptureSession.StateCallback() {
        @Override
        public void onConfigured(CameraCaptureSession configured) {
            synchronized (lock) {
                if (!running || device == null || reader == null) {
                    configured.close();
                    return;
                }
                session = configured;
            }
            try {
                CaptureRequest.Builder builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                builder.addTarget(reader.getSurface());
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
                configured.setRepeatingRequest(builder.build(), null, handler);
            } catch (CameraAccessException | IllegalStateException e) {
                fail("cannot start camera preview: " + e.getMessage());
            }
        }

        @Override
        public void onConfigureFailed(CameraCaptureSession failedSession) {
            fail("camera session configuration failed");
        }
    };

    private void onImageAvailable(ImageReader source) {
        Image image = null;
        try {
            image = source.acquireLatestImage();
        } catch (RuntimeException ignored) {
            return;
        }
        if (image == null) return;
        try {
            if (!running || detected) return;
            long now = SystemClock.elapsedRealtime();
            if (now - lastAnalysisAt < ANALYSIS_INTERVAL_MS) return;
            lastAnalysisAt = now;
            Bitmap bitmap = uprightBitmap(image, sensorRotation);
            if (bitmap == null) return;
            FaceDetector detector = new FaceDetector(bitmap.getWidth(), bitmap.getHeight(), 1);
            FaceDetector.Face[] faces = new FaceDetector.Face[1];
            int count;
            try {
                count = detector.findFaces(bitmap, faces);
            } catch (RuntimeException e) {
                count = 0;
            } finally {
                bitmap.recycle();
            }
            if (count > 0) {
                detected = true;
                float confidence = faces[0] != null ? faces[0].confidence() : 0f;
                faceVisible = true;
                main.post(() -> {
                    if (running) callback.onFaceDetected(confidence);
                });
            } else if (faceVisible) {
                faceVisible = false;
                main.post(() -> {
                    if (running) callback.onFaceLost();
                });
            }
        } finally {
            try {
                image.close();
            } catch (RuntimeException ignored) {
            }
        }
    }

    /**
     * Converts the Y (luminance) plane into an RGB_565 bitmap rotated upright. FaceDetector
     * requires RGB_565, and camera sensor buffers arrive in sensor orientation on phones.
     */
    private static Bitmap uprightBitmap(Image image, int rotation) {
        int w = image.getWidth();
        int h = image.getHeight();
        if (w <= 0 || h <= 0) return null;
        Image.Plane plane = image.getPlanes()[0];
        ByteBuffer buffer = plane.getBuffer();
        int rowStride = plane.getRowStride();
        int pixelStride = plane.getPixelStride();
        if (rowStride <= 0 || pixelStride <= 0) return null;
        int base = buffer.position();
        int limit = buffer.limit();
        int rot = ((rotation % 360) + 360) % 360;
        int outW = (rot == 90 || rot == 270) ? h : w;
        int outH = (rot == 90 || rot == 270) ? w : h;
        if ((outW & 1) != 0 || (outH & 1) != 0) return null;
        int[] pixels = new int[outW * outH];
        for (int dy = 0; dy < outH; dy++) {
            for (int dx = 0; dx < outW; dx++) {
                int sx;
                int sy;
                switch (rot) {
                    case 90:
                        sx = dy;
                        sy = h - 1 - dx;
                        break;
                    case 180:
                        sx = w - 1 - dx;
                        sy = h - 1 - dy;
                        break;
                    case 270:
                        sx = w - 1 - dy;
                        sy = dx;
                        break;
                    default:
                        sx = dx;
                        sy = dy;
                        break;
                }
                int index = base + sy * rowStride + sx * pixelStride;
                int y = (index >= 0 && index < limit) ? (buffer.get(index) & 0xFF) : 0;
                pixels[dy * outW + dx] = 0xFF000000 | (y << 16) | (y << 8) | y;
            }
        }
        try {
            return Bitmap.createBitmap(pixels, outW, outH, Bitmap.Config.RGB_565);
        } catch (IllegalArgumentException | OutOfMemoryError e) {
            return null;
        }
    }

    private void fail(String message) {
        synchronized (lock) {
            if (!running || failed) return;
            failed = true;
        }
        Log.w(TAG, "face unlock: " + message);
        notifyError(message);
        stop();
    }

    private void notifyError(String message) {
        if (callback == null) return;
        main.post(() -> {
            if (callback != null) callback.onError(message);
        });
    }

    /** Runs on the camera handler thread (or directly when called from it). */
    private void closeCameraResources() {
        CameraCaptureSession s = session;
        session = null;
        if (s != null) {
            try {
                s.close();
            } catch (RuntimeException ignored) {
            }
        }
        CameraDevice d = device;
        device = null;
        if (d != null) {
            try {
                d.close();
            } catch (RuntimeException ignored) {
            }
        }
        ImageReader r = reader;
        reader = null;
        if (r != null) {
            try {
                r.close();
            } catch (RuntimeException ignored) {
            }
        }
    }
}
