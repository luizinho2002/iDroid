// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.lifecycle;

import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pauses and resumes the guest processes of one iDroid system with SIGSTOP/SIGCONT.
 *
 * Only processes owned by this app's UID whose executable is ikernel's libikernel.so and
 * whose working directory is the active device's home are touched, so a companion watch or
 * another device's guest is never suspended. Audio daemons are excluded even if a caller
 * reaches suspend while sound is playing.
 */
public final class HybridProcessSuspender {
    private static final String TAG = "iDroidHybrid";
    private static final String IKERNEL_EXE = "/libikernel.so";
    /** Audio daemons never freeze; the caller also skips suspension while audio is active. */
    private static final Set<String> AUDIO_PROCESSES = new HashSet<>(Arrays.asList(
            "audiomxd", "mediaserverd", "coreaudiod"));

    private final Object lock = new Object();
    /** PIDs currently stopped by this process, mapped to their comm for diagnostics. */
    private final Map<Integer, String> stopped = new LinkedHashMap<>();

    /**
     * Suspends all guest processes of the system living under {@code home}. Returns how many
     * processes were newly stopped; an empty result with a non-empty set means it was already
     * suspended.
     */
    public int suspendGuest(File home) {
        if (home == null) return 0;
        String homePath;
        try {
            homePath = home.getCanonicalPath();
        } catch (IOException e) {
            homePath = home.getAbsolutePath();
        }
        synchronized (lock) {
            if (!stopped.isEmpty()) return 0;
            int count = 0;
            for (Target target : scanTargets(homePath)) {
                try {
                    Os.kill(target.pid, OsConstants.SIGSTOP);
                    stopped.put(target.pid, target.name);
                    ++count;
                } catch (ErrnoException e) {
                    // The process ended between the scan and the signal, or is not ours.
                }
            }
            if (count > 0) {
                Log.i(TAG, "suspended " + count + " guest process(es)");
            }
            return count;
        }
    }

    /** Sends SIGCONT to every process previously stopped by this instance. */
    public void resumeAll(String reason) {
        List<Integer> pids;
        synchronized (lock) {
            if (stopped.isEmpty()) return;
            pids = new ArrayList<>(stopped.keySet());
        }
        int resumed = 0;
        for (int pid : pids) {
            boolean remove;
            try {
                Os.kill(pid, OsConstants.SIGCONT);
                ++resumed;
                remove = true;
            } catch (ErrnoException e) {
                // ESRCH: already gone. Any other failure is also retired so a dead PID is not
                // signalled forever; the process is gone from our bookkeeping either way.
                remove = true;
            }
            if (remove) {
                synchronized (lock) {
                    stopped.remove(pid);
                }
            }
        }
        if (resumed > 0) {
            Log.i(TAG, "resumed " + resumed + " guest process(es) (" + reason + ")");
        }
    }

    public boolean isSuspended() {
        synchronized (lock) {
            return !stopped.isEmpty();
        }
    }

    public int suspendedCount() {
        synchronized (lock) {
            return stopped.size();
        }
    }

    /**
     * A new app process can find guest children left stopped by a previous process that
     * died while they were backgrounded. Resume them once at startup so they are never
     * stranded asleep.
     */
    public void resumeOrphanedStopped() {
        int self = Process.myPid();
        int uid = Process.myUid();
        File[] entries = new File("/proc").listFiles();
        if (entries == null) return;
        int rescued = 0;
        for (File entry : entries) {
            int pid;
            try {
                pid = Integer.parseInt(entry.getName());
            } catch (NumberFormatException ignored) {
                continue;
            }
            if (pid == self) continue;
            try {
                if (Os.stat(entry.getPath()).st_uid != uid) continue;
                String exe = Os.readlink("/proc/" + pid + "/exe");
                if (exe == null || !exe.endsWith(IKERNEL_EXE)) continue;
                if (!isStopped(pid)) continue;
                Os.kill(pid, OsConstants.SIGCONT);
                ++rescued;
            } catch (ErrnoException | RuntimeException ignored) {
                // Gone, permission denied, or another process's child.
            }
        }
        if (rescued > 0) {
            Log.i(TAG, "resumed " + rescued + " leftover stopped guest process(es)");
        }
    }

    private List<Target> scanTargets(String homePath) {
        List<Target> result = new ArrayList<>();
        File[] entries = new File("/proc").listFiles();
        if (entries == null) return result;
        int self = Process.myPid();
        int uid = Process.myUid();
        for (File entry : entries) {
            int pid;
            try {
                pid = Integer.parseInt(entry.getName());
            } catch (NumberFormatException ignored) {
                continue;
            }
            if (pid == self) continue;
            try {
                // The /proc directory's owner is the process UID: filter before touching exe,
                // which fails with EACCES for the many other apps on the phone.
                if (Os.stat(entry.getPath()).st_uid != uid) continue;
                String exe = Os.readlink("/proc/" + pid + "/exe");
                if (exe == null || !exe.endsWith(IKERNEL_EXE)) continue;
                String cwd = Os.readlink("/proc/" + pid + "/cwd");
                if (cwd == null || !samePath(cwd, homePath)) continue;
                String comm = readComm(pid);
                if (AUDIO_PROCESSES.contains(comm)) continue;
                result.add(new Target(pid, comm));
            } catch (ErrnoException | RuntimeException ignored) {
                // The process disappeared or belongs to another UID after all.
            }
        }
        return result;
    }

    private static boolean samePath(String a, String b) {
        if (a.equals(b)) return true;
        try {
            return new File(a).getCanonicalPath().equals(b);
        } catch (IOException e) {
            return false;
        }
    }

    private static String readComm(int pid) {
        try {
            byte[] bytes = Files.readAllBytes(new File("/proc/" + pid + "/comm").toPath());
            int end = 0;
            while (end < bytes.length && bytes[end] != 0 && bytes[end] != '\n') ++end;
            return new String(bytes, 0, end, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            return "";
        }
    }

    private static boolean isStopped(int pid) {
        try {
            String stat = new String(Files.readAllBytes(new File("/proc/" + pid + "/stat").toPath()),
                    StandardCharsets.UTF_8);
            int close = stat.lastIndexOf(')');
            if (close < 0 || close + 2 >= stat.length()) return false;
            char state = stat.charAt(close + 2);
            return state == 'T' || state == 't';
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private static final class Target {
        final int pid;
        final String name;

        Target(int pid, String name) {
            this.pid = pid;
            this.name = name;
        }
    }
}
