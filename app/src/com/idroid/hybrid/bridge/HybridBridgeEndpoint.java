// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.bridge;

import android.content.Context;
import android.net.Credentials;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Unix-domain JSON endpoint at {@code <filesDir>/hybrid-bridge.sock}.
 *
 * Every accepted peer is checked with {@code SO_PEERCRED}: only processes of this app's
 * Linux UID may talk to the bridge. Each request is a single big-endian 32-bit length
 * followed by that many UTF-8 JSON bytes; the reply uses the same bounded framing so a
 * malformed or hostile same-UID client cannot make the host allocate unbounded memory.
 */
public final class HybridBridgeEndpoint {
    private static final String TAG = "iDroidHybrid";
    public static final String SOCKET_FILE = "hybrid-bridge.sock";
    public static final int MAX_MESSAGE_BYTES = 256 * 1024;
    private static final int IO_TIMEOUT_MS = 10_000;

    private final Context app;
    private final HybridBridgeHandler handler;
    private final Object lock = new Object();
    private final Set<LocalSocket> active = ConcurrentHashMap.newKeySet();

    private volatile boolean running;
    private LocalSocket listener;
    private LocalServerSocket server;
    private ThreadPoolExecutor workers;

    public HybridBridgeEndpoint(Context context, HybridBridgeHandler handler) {
        this.app = context.getApplicationContext();
        this.handler = handler;
    }

    public File socketFile() {
        return new File(app.getFilesDir(), SOCKET_FILE);
    }

    /**
     * On iPad the guest root is files/pad/root, so the guest's bridge path is
     * files/pad/hybrid-bridge.sock. The listener still lives at the phone/tablet
     * filesDir path; a symlink gives the iPad guest the same name next to its root.
     */
    private File aliasSocketFile() {
        File home = HybridStorage.iosHome(app);
        if (home == null) return null;
        File alias = new File(home, SOCKET_FILE);
        File primary = socketFile();
        try {
            if (alias.getCanonicalFile().equals(primary.getCanonicalFile())) return null;
        } catch (IOException e) {
            if (alias.getAbsolutePath().equals(primary.getAbsolutePath())) return null;
        }
        return alias;
    }

    private void deleteSocketFiles() {
        try {
            Files.deleteIfExists(socketFile().toPath());
        } catch (IOException ignored) {
        }
        File alias = aliasSocketFile();
        if (alias != null) {
            try {
                Files.deleteIfExists(alias.toPath());
            } catch (IOException ignored) {
            }
        }
    }

    public boolean isRunning() {
        return running;
    }

    /** Binds the socket and starts accepting; safe to call once per process. */
    public void start() throws IOException {
        synchronized (lock) {
            if (running) return;
            File file = socketFile();
            File parent = file.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory())
                throw new IOException("cannot create " + parent);
            try {
                Files.deleteIfExists(file.toPath());
            } catch (IOException e) {
                throw new IOException("cannot remove stale socket " + file, e);
            }

            LocalSocket socket = new LocalSocket(LocalSocket.SOCKET_STREAM);
            LocalServerSocket serverSocket;
            try {
                socket.bind(new LocalSocketAddress(file.getPath(),
                        LocalSocketAddress.Namespace.FILESYSTEM));
                serverSocket = new LocalServerSocket(socket.getFileDescriptor());
            } catch (IOException | RuntimeException e) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
                if (e instanceof IOException) throw (IOException) e;
                throw new IOException("cannot bind " + file, e);
            }

            File alias = aliasSocketFile();
            if (alias != null) {
                try {
                    File aliasParent = alias.getParentFile();
                    if (aliasParent != null && !aliasParent.isDirectory()) aliasParent.mkdirs();
                    Files.deleteIfExists(alias.toPath());
                    Files.createSymbolicLink(alias.toPath(), file.getAbsoluteFile().toPath());
                } catch (IOException | RuntimeException e) {
                    Log.w(TAG, "cannot link iPad bridge socket " + alias, e);
                }
            }

            final AtomicInteger threadNumber = new AtomicInteger();
            ThreadFactory factory = runnable -> {
                Thread thread = new Thread(() -> {
                    android.os.Process.setThreadPriority(
                            android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
                    runnable.run();
                }, "hybrid-bridge-" + threadNumber.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            };
            listener = socket;
            server = serverSocket;
            workers = new ThreadPoolExecutor(2, 2, 30L, TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(8), factory);
            running = true;
            Thread accept = new Thread(() -> {
                android.os.Process.setThreadPriority(
                        android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
                acceptLoop(socket, serverSocket);
            }, "hybrid-bridge");
            accept.setDaemon(true);
            accept.start();
        }
    }

    /** Stops accepting, closes active clients, and removes the socket file. */
    public void stop() {
        LocalSocket socket;
        ThreadPoolExecutor pool;
        synchronized (lock) {
            if (!running && listener == null) return;
            running = false;
            socket = listener;
            listener = null;
            server = null;
            pool = workers;
            workers = null;
            if (socket != null) {
                try {
                    // Wake accept on the listening descriptor; the accept thread owns close.
                    Os.shutdown(socket.getFileDescriptor(), OsConstants.SHUT_RDWR);
                } catch (ErrnoException | RuntimeException ignored) {
                }
            }
        }
        for (LocalSocket client : active) closeQuietly(client);
        active.clear();
        if (pool != null) pool.shutdownNow();
        deleteSocketFiles();
    }

    private void acceptLoop(LocalSocket socket, LocalServerSocket serverSocket) {
        try {
            while (running) {
                LocalSocket client;
                try {
                    client = serverSocket.accept();
                } catch (IOException e) {
                    if (running) Log.w(TAG, "bridge accept stopped", e);
                    break;
                }
                if (client == null) continue;
                if (!isSameUid(client)) {
                    closeQuietly(client);
                    continue;
                }
                ThreadPoolExecutor pool;
                synchronized (lock) {
                    pool = workers;
                }
                try {
                    if (pool == null) throw new RejectedExecutionException("stopped");
                    pool.execute(() -> serve(client));
                } catch (RejectedExecutionException e) {
                    closeQuietly(client);
                }
            }
        } finally {
            synchronized (lock) {
                if (listener == socket) {
                    running = false;
                    listener = null;
                    server = null;
                }
            }
            closeQuietly(socket);
            if (!running) deleteSocketFiles();
        }
    }

    private static boolean isSameUid(LocalSocket client) {
        try {
            Credentials credentials = client.getPeerCredentials();
            return credentials != null
                    && credentials.getUid() == android.os.Process.myUid();
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private void serve(LocalSocket client) {
        active.add(client);
        try {
            client.setSoTimeout(IO_TIMEOUT_MS);
            DataInputStream in = new DataInputStream(
                    new BufferedInputStream(client.getInputStream()));
            DataOutputStream out = new DataOutputStream(
                    new BufferedOutputStream(client.getOutputStream()));
            while (running) {
                int length;
                try {
                    length = in.readInt();
                } catch (EOFException eof) {
                    break;
                }
                if (length <= 0 || length > MAX_MESSAGE_BYTES) break;
                byte[] payload = new byte[length];
                in.readFully(payload);

                JSONObject response;
                try {
                    JSONObject request = new JSONObject(
                            new String(payload, StandardCharsets.UTF_8));
                    response = handler.handle(request);
                } catch (JSONException | RuntimeException e) {
                    response = jsonError("bad_request", "malformed JSON request");
                }
                byte[] reply = response.toString().getBytes(StandardCharsets.UTF_8);
                if (reply.length > MAX_MESSAGE_BYTES) {
                    reply = jsonError("response_too_large", "response exceeds bridge limit")
                            .toString().getBytes(StandardCharsets.UTF_8);
                }
                out.writeInt(reply.length);
                out.write(reply);
                out.flush();
            }
        } catch (IOException | RuntimeException e) {
            // Idle timeout, or the peer vanished; a single client never affects the listener.
            if (running) Log.w(TAG, "bridge client closed: " + e.getClass().getSimpleName());
        } finally {
            active.remove(client);
            closeQuietly(client);
        }
    }

    private static JSONObject jsonError(String code, String message) {
        try {
            return new JSONObject().put("ok", false).put("error", code).put("message", message);
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    private static void closeQuietly(LocalSocket socket) {
        if (socket == null) return;
        try {
            socket.close();
        } catch (IOException | RuntimeException ignored) {
        }
    }
}
