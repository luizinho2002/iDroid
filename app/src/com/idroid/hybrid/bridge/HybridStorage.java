// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.bridge;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/**
 * Paths and small file helpers for the hybrid bridge. The panel package's Device and IosFiles
 * helpers are package-private, so this mirrors their on-disk layout: the phone's iOS root is
 * files/root and the iPad's is files/pad/root.
 */
final class HybridStorage {
    private static final String TAG = "iDroidHybrid";

    private HybridStorage() { }

    /** The active iOS device's home, or null for a non-iOS device (watchOS, macOS, tvOS). */
    static File iosHome(Context c) {
        String model = deviceModel(c);
        if (model == null || model.isEmpty() || model.startsWith("iPhone")) return c.getFilesDir();
        if (model.startsWith("iPad")) return new File(c.getFilesDir(), "pad");
        return null;
    }

    static File iosMobile(Context c) {
        File home = iosHome(c);
        return home == null ? null : new File(home, "root/private/var/mobile");
    }

    /** Where SpringBoard looks for installed web clips. */
    static File webClipsDir(Context c) {
        File mobile = iosMobile(c);
        return mobile == null ? null : new File(mobile, "Library/WebClips");
    }

    /** iOS's Camera Roll folder, also visible through iDroid's iOS Files provider. */
    static File iosMediaDir(Context c) {
        File mobile = iosMobile(c);
        return mobile == null ? null : new File(mobile, "Media/DCIM/100APPLE");
    }

    static File mediaSyncStateFile(Context c) {
        return new File(c.getFilesDir(), "hybrid-media-sync.json");
    }

    static File webClipStateFile(Context c) {
        return new File(c.getFilesDir(), "hybrid-webclips.json");
    }

    /** True once an iOS firmware root has been unpacked for the active device. */
    static boolean iosRootReady(Context c) {
        File home = iosHome(c);
        return home != null && new File(home, "root").isDirectory();
    }

    private static String deviceModel(Context c) {
        File f = new File(c.getFilesDir(), "device");
        if (!f.isFile()) return null;
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[128];
            int n;
            while (out.size() < 128 && (n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            return null;
        }
    }

    static void writeAtomic(File dest, byte[] bytes) throws IOException {
        File parent = dest.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory())
            throw new IOException("cannot create " + parent);
        File tmp = new File(parent, "." + dest.getName() + ".tmp-" + System.nanoTime());
        try {
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(bytes);
            }
            moveAtomic(tmp, dest);
        } catch (IOException e) {
            tmp.delete();
            throw e;
        } finally {
            if (tmp.exists()) tmp.delete();
        }
    }

    /** Streams a file into a temporary sibling, then publishes it atomically. */
    static void copyAtomic(File source, File dest) throws IOException {
        File parent = dest.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory())
            throw new IOException("cannot create " + parent);
        File tmp = new File(parent, "." + dest.getName() + ".tmp-" + System.nanoTime());
        long mtime = source.lastModified();
        try {
            try (InputStream in = new FileInputStream(source);
                 OutputStream out = new FileOutputStream(tmp)) {
                copyStream(in, out);
            }
            if (mtime > 0) tmp.setLastModified(mtime);
            moveAtomic(tmp, dest);
        } catch (IOException e) {
            tmp.delete();
            throw e;
        } finally {
            if (tmp.exists()) tmp.delete();
        }
    }

    /** Streams an open content provider source into a temporary sibling and publishes it. */
    static void copyAtomic(InputStream in, File dest, long mtime) throws IOException {
        File parent = dest.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory())
            throw new IOException("cannot create " + parent);
        File tmp = new File(parent, "." + dest.getName() + ".tmp-" + System.nanoTime());
        try {
            try (InputStream source = in; OutputStream out = new FileOutputStream(tmp)) {
                copyStream(source, out);
            }
            if (mtime > 0) tmp.setLastModified(mtime);
            moveAtomic(tmp, dest);
        } catch (IOException e) {
            tmp.delete();
            throw e;
        } finally {
            if (tmp.exists()) tmp.delete();
        }
    }

    private static void copyStream(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[1 << 16];
        for (int n; (n = in.read(buffer)) != -1; ) {
            if (n > 0) out.write(buffer, 0, n);
        }
    }

    private static void moveAtomic(File from, File to) throws IOException {
        try {
            Files.move(from.toPath(), to.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static String readText(File f) {
        if (!f.isFile()) return "";
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    static JSONObject loadJson(File f) {
        String text = readText(f);
        if (text.isEmpty()) return new JSONObject();
        try {
            return new JSONObject(text);
        } catch (Exception e) {
            Log.w(TAG, "ignoring unreadable state " + f, e);
            return new JSONObject();
        }
    }

    static boolean deleteTree(File f) {
        if (f == null) return true;
        try {
            if (Files.isSymbolicLink(f.toPath())) return Files.deleteIfExists(f.toPath());
        } catch (IOException | RuntimeException ignored) {
        }
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File child : children) deleteTree(child);
            }
        }
        return !f.exists() || f.delete();
    }

    static void share(File f) {
        if (f == null) return;
        // The guest runs as this app's uid, but keep the same shared mode as IosFiles.
        if (!f.setReadable(true, false)) Log.w(TAG, "cannot share " + f);
        if (!f.setWritable(true, false)) Log.w(TAG, "cannot share " + f);
        if (f.isDirectory()) f.setExecutable(true, false);
    }
}
