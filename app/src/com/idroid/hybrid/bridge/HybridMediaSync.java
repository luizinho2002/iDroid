// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.bridge;

import android.Manifest;
import android.content.ContentUris;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.MediaStore;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Android to iOS media sync. Watches Android's DCIM/Camera folder and WhatsApp's image and
 * video folders, waits until each new file has stopped changing, and copies it into iDroid's
 * iOS Camera Roll folder (Media/DCIM/100APPLE, also visible through iDroid's iOS Files
 * provider). Copies are written as temporary siblings and atomically renamed, so iOS never
 * sees a half-written photo or video.
 *
 * The scan is a small periodic poll rather than a persistent FileObserver so it survives
 * Android's scoped-storage/media-provider views and source folders that do not exist yet.
 */
public final class HybridMediaSync {
    private static final String TAG = "iDroidHybrid";
    private static final long LOOK_PERIOD_MS = 5_000L;
    private static final int MAX_COPIES_PER_LOOK = 25;
    private static final long MTIME_TOLERANCE_MS = 2_000L;
    private static final int MAX_DONE_ENTRIES = 4_000;
    private static final int KEEP_DONE_ENTRIES = 3_000;
    private static final int MAX_SCAN_DEPTH = 3;

    private static final String[] WHATSAPP_MEDIA_DIRS = {
            "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images",
            "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Video",
            "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Animated Gifs",
            "Android/media/com.whatsapp.w4b/WhatsApp/Media/WhatsApp Images",
            "Android/media/com.whatsapp.w4b/WhatsApp/Media/WhatsApp Video",
            "Android/media/com.whatsapp.w4b/WhatsApp Business/Media/WhatsApp Images",
            "Android/media/com.whatsapp.w4b/WhatsApp Business/Media/WhatsApp Video",
            "WhatsApp/Media/WhatsApp Images",
            "WhatsApp/Media/WhatsApp Video",
            "WhatsApp Business/Media/WhatsApp Images",
            "WhatsApp Business/Media/WhatsApp Video",
    };

    private static final Set<String> MEDIA_EXTENSIONS = new HashSet<>();
    static {
        String[] extensions = {
                "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif",
                "dng", "tif", "tiff", "mp4", "m4v", "mov", "3gp", "3g2", "mkv",
                "webm", "avi", "mpg", "mpeg", "mts", "m2ts", "ts",
        };
        for (String extension : extensions) MEDIA_EXTENSIONS.add(extension);
    }

    private final Context app;
    private HandlerThread thread;
    private Handler handler;
    private boolean started;
    private Map<String, String> seen = new HashMap<>();
    private JSONObject done = new JSONObject();
    private boolean dirty;
    private boolean stateLoaded;

    public HybridMediaSync(Context context) {
        this.app = context.getApplicationContext();
    }

    /** Starts the background media watcher. */
    public void start() {
        synchronized (this) {
            if (started) return;
            started = true;
            thread = new HandlerThread("hybrid-media-sync");
            thread.start();
            handler = new Handler(thread.getLooper());
        }
        // Delay the first batch sync after boot to keep A78 cores free for iOS boot.
        handler.postDelayed(this::firstLook, 60_000L);
    }

    /** Stops polling and saves any pending copy state. */
    public void stop() {
        HandlerThread oldThread;
        synchronized (this) {
            started = false;
            oldThread = thread;
            thread = null;
            handler = null;
        }
        if (oldThread != null) oldThread.quitSafely();
        if (dirty) {
            saveState();
            dirty = false;
        }
    }

    private void firstLook() {
        loadState();
        look();
    }

    private void loadState() {
        JSONObject root = HybridStorage.loadJson(HybridStorage.mediaSyncStateFile(app));
        JSONObject stored = root.optJSONObject("done");
        done = stored != null ? stored : new JSONObject();
        stateLoaded = true;
    }

    private void look() {
        Handler h;
        synchronized (this) {
            if (!started) return;
            h = handler;
        }
        if (h == null) return;
        try {
            lookOnce();
        } catch (RuntimeException e) {
            Log.w(TAG, "media sync look failed", e);
        }
        synchronized (this) {
            if (!started) return;
            h = handler;
        }
        if (h != null) h.postDelayed(this::look, LOOK_PERIOD_MS);
    }

    private void lookOnce() {
        if (!stateLoaded) loadState();
        File mobile = HybridStorage.iosMobile(app);
        File destDir = HybridStorage.iosMediaDir(app);
        if (mobile == null || destDir == null || !mobile.isDirectory()) return;
        if (!destDir.isDirectory() && !destDir.mkdirs() && !destDir.isDirectory()) {
            Log.w(TAG, "media sync: cannot create " + destDir);
            return;
        }

        Map<String, String> previous = seen;
        Map<String, String> current = new HashMap<>();
        int[] copied = {0};

        scanDirectories(previous, current, destDir, copied);
        scanMediaStore(previous, current, destDir, copied);

        seen = current;
        if (dirty) {
            saveState();
            dirty = false;
        }
    }

    private void scanDirectories(Map<String, String> previous, Map<String, String> current,
                                 File destDir, int[] copied) {
        File external;
        try {
            external = Environment.getExternalStorageDirectory();
        } catch (RuntimeException e) {
            external = null;
        }
        if (external == null) return;

        List<File> roots = new ArrayList<>();
        roots.add(new File(external, "DCIM/Camera"));
        for (String relative : WHATSAPP_MEDIA_DIRS) roots.add(new File(external, relative));

        Set<String> visited = new HashSet<>();
        for (File root : roots) {
            if (!root.isDirectory()) continue;
            String path;
            try {
                path = root.getCanonicalPath();
            } catch (IOException e) {
                path = root.getAbsolutePath();
            }
            if (!visited.add(path)) continue;
            scanTree(root, 0, previous, current, destDir, copied);
        }
    }

    private void scanTree(File directory, int depth, Map<String, String> previous,
                          Map<String, String> current, File destDir, int[] copied) {
        if (depth > MAX_SCAN_DEPTH) return;
        File[] files = directory.listFiles();
        if (files == null) return;
        for (File file : files) {
            String name = file.getName();
            if (name.isEmpty() || name.startsWith(".")) continue;
            if (file.isDirectory()) {
                if (!name.equalsIgnoreCase(".thumbnails"))
                    scanTree(file, depth + 1, previous, current, destDir, copied);
                continue;
            }
            if (!file.isFile() || !isMediaName(name)) continue;
            long length = file.length();
            if (length <= 0) continue;
            long modified = file.lastModified();
            String path = file.getAbsolutePath();
            String version = length + ":" + modified;
            current.put(path, version);
            // Wait one look so a file still being written is not copied half-way.
            if (!version.equals(previous.get(path))) continue;
            String key = "file:" + path + "|" + version;
            if (done.has(key)) continue;
            if (copied[0] >= MAX_COPIES_PER_LOOK) continue;
            if (copyFile(file, key, length, modified, destDir)) copied[0]++;
        }
    }

    private boolean copyFile(File source, String key, long length, long modified, File destDir) {
        DestChoice choice = chooseDestination(destDir, source.getName(), length, modified);
        if (choice == null) return false;
        if (choice.existing) {
            markDone(key, choice.file.getName());
            return true;
        }
        if (source.length() != length || source.lastModified() != modified) return false;
        try {
            HybridStorage.copyAtomic(source, choice.file);
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "media sync: cannot copy " + source, e);
            choice.file.delete();
            return false;
        }
        if (source.length() != length || source.lastModified() != modified) {
            // The writer changed the file while it was copied: discard this attempt.
            choice.file.delete();
            return false;
        }
        HybridStorage.share(choice.file);
        markDone(key, choice.file.getName());
        Log.i(TAG, "media sync copied " + source.getName());
        return true;
    }

    private void scanMediaStore(Map<String, String> previous, Map<String, String> current,
                                File destDir, int[] copied) {
        if (Build.VERSION.SDK_INT < 29) return;
        if (canReadImages()) scanCollection(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                previous, current, destDir, copied);
        if (canReadVideos()) scanCollection(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                previous, current, destDir, copied);
    }

    private void scanCollection(Uri collection, Map<String, String> previous,
                                Map<String, String> current, File destDir, int[] copied) {
        String[] projection = {
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED,
                MediaStore.MediaColumns.RELATIVE_PATH,
        };
        String selection = MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?"
                + " OR " + MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?"
                + " OR " + MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?"
                + " OR " + MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?"
                + " OR " + MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?";
        String[] selectionArgs = {
                "DCIM/Camera/%",
                "Android/media/com.whatsapp/%",
                "Android/media/com.whatsapp.w4b/%",
                "WhatsApp/%",
                "WhatsApp Business/%",
        };
        try (Cursor cursor = app.getContentResolver().query(
                collection, projection, selection, selectionArgs, null)) {
            if (cursor == null) return;
            while (cursor.moveToNext()) {
                long id = cursor.getLong(0);
                String name = cursor.getString(1);
                long length = cursor.getLong(2);
                long modifiedSeconds = cursor.getLong(3);
                String relativePath = cursor.getString(4);
                if (name == null || name.isEmpty() || name.startsWith(".")) continue;
                if (length <= 0) continue;
                if (!isWatchedRelativePath(relativePath)) continue;

                long modified = modifiedSeconds > 0 ? modifiedSeconds * 1000L : 0L;
                String sourceKey = "store:" + collection + ":" + id;
                String version = length + ":" + modified;
                current.put(sourceKey, version);
                if (!version.equals(previous.get(sourceKey))) continue;
                String key = sourceKey + "|" + version;
                if (done.has(key)) continue;
                if (copied[0] >= MAX_COPIES_PER_LOOK) continue;
                if (copyContent(collection, id, name, length, modified, key, destDir)) copied[0]++;
            }
        } catch (RuntimeException e) {
            // No media permission yet, or a provider row vanished mid-query.
            if (!permissionWarned) {
                permissionWarned = true;
                Log.w(TAG, "media sync: MediaStore unavailable", e);
            }
        }
    }

    private boolean permissionWarned;

    private boolean copyContent(Uri collection, long id, String name, long length, long modified,
                                String key, File destDir) {
        DestChoice choice = chooseDestination(destDir, name, length, modified);
        if (choice == null) return false;
        if (choice.existing) {
            markDone(key, choice.file.getName());
            return true;
        }
        Uri uri = ContentUris.withAppendedId(collection, id);
        try {
            InputStream in = app.getContentResolver().openInputStream(uri);
            if (in == null) throw new IOException("no stream for " + uri);
            HybridStorage.copyAtomic(in, choice.file, modified);
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "media sync: cannot copy " + name, e);
            choice.file.delete();
            return false;
        }
        HybridStorage.share(choice.file);
        markDone(key, choice.file.getName());
        Log.i(TAG, "media sync copied " + name);
        return true;
    }

    private boolean canReadImages() {
        if (Build.VERSION.SDK_INT >= 33) {
            return granted(Manifest.permission.READ_MEDIA_IMAGES)
                    || granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED);
        }
        return granted(Manifest.permission.READ_EXTERNAL_STORAGE);
    }

    private boolean canReadVideos() {
        if (Build.VERSION.SDK_INT >= 33) {
            return granted(Manifest.permission.READ_MEDIA_VIDEO)
                    || granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED);
        }
        return granted(Manifest.permission.READ_EXTERNAL_STORAGE);
    }

    private boolean granted(String permission) {
        return app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    /** Android storage/media permissions still needed to read the photo and video sources. */
    static String[] missingPermissions(Context app) {
        if (Build.VERSION.SDK_INT >= 33) {
            if (app.checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
                    == PackageManager.PERMISSION_GRANTED) return new String[0];
            List<String> missing = new ArrayList<>(2);
            if (app.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES)
                    != PackageManager.PERMISSION_GRANTED)
                missing.add(Manifest.permission.READ_MEDIA_IMAGES);
            if (app.checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO)
                    != PackageManager.PERMISSION_GRANTED)
                missing.add(Manifest.permission.READ_MEDIA_VIDEO);
            return missing.toArray(new String[0]);
        }
        if (app.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED)
            return new String[] { Manifest.permission.READ_EXTERNAL_STORAGE };
        return new String[0];
    }

    private static boolean isWatchedRelativePath(String relativePath) {
        if (relativePath == null || relativePath.isEmpty()) return false;
        return relativePath.startsWith("DCIM/Camera/")
                || relativePath.startsWith("Android/media/com.whatsapp/")
                || relativePath.startsWith("Android/media/com.whatsapp.w4b/")
                || relativePath.startsWith("WhatsApp/")
                || relativePath.startsWith("WhatsApp Business/");
    }

    private static boolean isMediaName(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) return false;
        return MEDIA_EXTENSIONS.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    private static final class DestChoice {
        final File file;
        final boolean existing;

        DestChoice(File file, boolean existing) {
            this.file = file;
            this.existing = existing;
        }
    }

    private DestChoice chooseDestination(File directory, String displayName, long size, long modified) {
        String name = safeName(displayName);
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String extension = dot > 0 ? name.substring(dot) : "";
        File candidate = new File(directory, name);
        int counter = 1;
        while (candidate.exists()) {
            if (candidate.isFile() && candidate.length() == size
                    && (modified <= 0 || Math.abs(candidate.lastModified() - modified) <= MTIME_TOLERANCE_MS))
                return new DestChoice(candidate, true);
            // Keep the destination directory readable and never overwrite an earlier sync.
            candidate = new File(directory, stem + " (" + counter++ + ")" + extension);
            if (counter > 10_000) return null;
        }
        return new DestChoice(candidate, false);
    }

    private static String safeName(String raw) {
        String name = raw == null ? "" : raw.replace('/', '_').replace('\0', '_').trim();
        if (name.isEmpty() || name.equals(".") || name.equals("..")) name = "media";
        if (name.startsWith(".")) name = "_" + name;
        if (name.length() > 180) {
            int dot = name.lastIndexOf('.');
            String extension = dot > 120 && name.length() - dot <= 16 ? name.substring(dot) : "";
            name = name.substring(0, 180 - extension.length()) + extension;
        }
        return name;
    }

    private void markDone(String key, String destinationName) {
        try {
            if (done.length() >= MAX_DONE_ENTRIES) {
                List<String> keys = new ArrayList<>();
                Iterator<String> iterator = done.keys();
                int remove = done.length() - KEEP_DONE_ENTRIES;
                while (iterator.hasNext() && keys.size() < remove) keys.add(iterator.next());
                for (String old : keys) done.remove(old);
            }
            done.put(key, destinationName);
            dirty = true;
        } catch (JSONException e) {
            Log.w(TAG, "media sync: cannot record state", e);
        }
    }

    private void saveState() {
        try {
            JSONObject root = new JSONObject();
            root.put("version", 1);
            root.put("done", done);
            HybridStorage.writeAtomic(HybridStorage.mediaSyncStateFile(app),
                    root.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException | JSONException e) {
            Log.w(TAG, "media sync: cannot save state", e);
        }
    }
}
