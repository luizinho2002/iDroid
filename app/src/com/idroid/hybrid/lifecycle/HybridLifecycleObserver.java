// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.lifecycle;

import android.app.Activity;
import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;

import com.idroid.hybrid.navigation.HybridHomeRouter;

import java.io.File;
import java.lang.ref.WeakReference;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

import dev.idroid.panel.MainActivity;
import dev.idroid.panel.WatchActivity;

/**
 * Watches when the phone's iDroid surface leaves the foreground (another Android app opens,
 * the screen turns off, or the activity is destroyed) and pauses the guest's heavy processes
 * with SIGSTOP; returning to iDroid sends SIGCONT before the panel link starts again.
 *
 * This is a framework-only observer (ActivityLifecycleCallbacks + dynamic screen receiver)
 * because the plain-Java app build has no AndroidX Lifecycle dependency.
 */
public final class HybridLifecycleObserver implements Application.ActivityLifecycleCallbacks {
    private static final long SUSPEND_DELAY_MS = 600;
    private static final long GUARD_POLL_MS = 3000;

    private final Context app;
    private final HybridHomeRouter homeRouter;
    private final HybridProcessSuspender suspender = new HybridProcessSuspender();
    private final PowerManager powerManager;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "hybrid-lifecycle");
            t.setDaemon(true);
            return t;
        }
    });
    private final Object stateLock = new Object();
    private long generation;
    private volatile boolean hostForeground;
    private WeakReference<MainActivity> host = new WeakReference<>(null);

    private final Runnable evaluateTask = this::evaluateOnMain;

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String action = intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                scheduleEvaluate(SUSPEND_DELAY_MS);
            } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                scheduleEvaluate(0);
            }
        }
    };

    public HybridLifecycleObserver(Context app, HybridHomeRouter homeRouter) {
        this.app = app;
        this.homeRouter = homeRouter;
        this.powerManager = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
        IntentFilter screen = new IntentFilter();
        screen.addAction(Intent.ACTION_SCREEN_OFF);
        screen.addAction(Intent.ACTION_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 33) {
            app.registerReceiver(screenReceiver, screen, Context.RECEIVER_NOT_EXPORTED);
        } else {
            app.registerReceiver(screenReceiver, screen);
        }
        // Recover anything a previous app process left stopped, before any new suspension.
        worker.execute(suspender::resumeOrphanedStopped);
    }

    private static boolean isHost(Activity activity) {
        return activity instanceof MainActivity && !(activity instanceof WatchActivity);
    }

    /** Called from MainActivity before onStart (and again from ActivityLifecycleCallbacks). */
    public void onHostStarted(Activity activity) {
        if (!isHost(activity)) return;
        MainActivity m = (MainActivity) activity;
        host = new WeakReference<>(m);
        hostForeground = true;
        main.removeCallbacks(evaluateTask);
        synchronized (stateLock) {
            ++generation;
            // Resume synchronously so SIGCONT precedes the panel link reconnecting.
            suspender.resumeAll("foreground");
        }
    }

    /** Called when MainActivity stops (user went to an Android app or screen turned off). */
    public void onHostStopped(Activity activity) {
        if (!isHost(activity)) return;
        MainActivity m = (MainActivity) activity;
        host = new WeakReference<>(m);
        hostForeground = false;
        scheduleEvaluate(SUSPEND_DELAY_MS);
    }

    private void scheduleEvaluate(long delayMs) {
        main.removeCallbacks(evaluateTask);
        synchronized (stateLock) {
            ++generation;
        }
        main.postDelayed(evaluateTask, Math.max(0, delayMs));
    }

    /** Reads MainActivity state on the UI thread, then acts on the worker thread. */
    private void evaluateOnMain() {
        MainActivity m = host == null ? null : host.get();
        if (m == null) return;
        boolean interactive = powerManager == null || powerManager.isInteractive();
        boolean active = hostForeground && interactive;
        boolean phone = m.hybridIsPhone();
        boolean ready = phone && m.hybridSuspendReady();
        boolean busy = ready && m.hybridGuestBusy();
        boolean audio = ready && m.hybridPreserveAudio();
        File home = ready ? m.hybridHomeDir() : null;
        boolean suspend = !active && phone && ready && !busy && !audio && home != null;
        String reason;
        if (active) reason = "foreground";
        else if (!phone) reason = "not-phone";
        else if (!ready) reason = "not-ready";
        else if (busy) reason = "busy";
        else if (audio) reason = "audio";
        else reason = "background";
        long gen;
        synchronized (stateLock) {
            gen = generation;
        }
        final Decision decision = new Decision(gen, suspend, home, reason);
        worker.execute(() -> apply(decision));
        // While backgrounded for a guarded reason (audio playing or an install/download
        // running), look again until the guest can be suspended; once suspended stop polling.
        if (!active && phone && ready && (busy || audio)) {
            main.removeCallbacks(evaluateTask);
            main.postDelayed(evaluateTask, GUARD_POLL_MS);
        }
    }

    private void apply(Decision decision) {
        synchronized (stateLock) {
            if (decision.generation != generation) return;
            if (decision.suspend) {
                suspender.suspendGuest(decision.home);
            } else {
                suspender.resumeAll(decision.reason);
            }
        }
    }

    @Override
    public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
    }

    @Override
    public void onActivityStarted(Activity activity) {
        onHostStarted(activity);
    }

    @Override
    public void onActivityResumed(Activity activity) {
        if (!isHost(activity)) return;
        MainActivity m = (MainActivity) activity;
        host = new WeakReference<>(m);
        if (homeRouter != null) homeRouter.onHostResumed(m);
    }

    @Override
    public void onActivityPaused(Activity activity) {
    }

    @Override
    public void onActivityStopped(Activity activity) {
        onHostStopped(activity);
    }

    @Override
    public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
    }

    @Override
    public void onActivityDestroyed(Activity activity) {
        if (!isHost(activity)) return;
        MainActivity current = host == null ? null : host.get();
        if (current != activity) return;
        host = new WeakReference<>(null);
        hostForeground = false;
        main.removeCallbacks(evaluateTask);
        synchronized (stateLock) {
            ++generation;
            suspender.resumeAll("host-destroyed");
        }
    }

    private static final class Decision {
        final long generation;
        final boolean suspend;
        final File home;
        final String reason;

        Decision(long generation, boolean suspend, File home, String reason) {
            this.generation = generation;
            this.suspend = suspend;
            this.home = home;
            this.reason = reason;
        }
    }
}
