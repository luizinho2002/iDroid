// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.lockscreen;

/**
 * Native face recognition contract used by the hybrid lock screen. Implementations must not
 * require any third-party ML or camera library.
 */
public interface FaceUnlockEngine {
    interface Callback {
        /** A face was found in the camera frame; called on the main thread. */
        void onFaceDetected(float confidence);

        /** The previously visible face left the frame; called on the main thread. */
        void onFaceLost();

        /** Camera or detector failure; called on the main thread. */
        void onError(String message);
    }

    /** Starts looking for a face. Safe to call when already running. */
    void start();

    /** Stops and releases the camera. Safe to call repeatedly. */
    void stop();

    boolean isRunning();
}
