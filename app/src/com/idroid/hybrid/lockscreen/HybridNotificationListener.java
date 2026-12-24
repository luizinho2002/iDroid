// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.lockscreen;

import android.app.Notification;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Real Android notification listener for the hybrid lock screen. Active user notifications
 * are grouped by their source application, filtered of summaries/ongoing foreground-service
 * noise, and exposed as immutable snapshots to {@link HybridLockScreenView}.
 */
public final class HybridNotificationListener extends NotificationListenerService {
    private static final String TAG = "iDroidHybrid";

    public interface Listener {
        void onNotificationsChanged();
    }

    public static final class Item {
        public final String key;
        public final CharSequence title;
        public final CharSequence text;
        public final long postTime;
        public final PendingIntent contentIntent;
        public final Drawable smallIcon;

        Item(String key, CharSequence title, CharSequence text, long postTime,
             PendingIntent contentIntent, Drawable smallIcon) {
            this.key = key;
            this.title = title;
            this.text = text;
            this.postTime = postTime;
            this.contentIntent = contentIntent;
            this.smallIcon = smallIcon;
        }
    }

    public static final class Group {
        public final String packageName;
        public final CharSequence appLabel;
        public final Drawable appIcon;
        public final List<Item> items;
        public final long timestamp;

        Group(String packageName, CharSequence appLabel, Drawable appIcon, List<Item> items,
              long timestamp) {
            this.packageName = packageName;
            this.appLabel = appLabel;
            this.appIcon = appIcon;
            this.items = Collections.unmodifiableList(items);
            this.timestamp = timestamp;
        }
    }

    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile HybridNotificationListener instance;
    private static volatile List<Group> cache = Collections.emptyList();

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
    }

    @Override
    public void onListenerConnected() {
        instance = this;
        rebuild();
    }

    @Override
    public void onListenerDisconnected() {
        if (instance == this) instance = null;
        cache = Collections.emptyList();
        dispatchChanged();
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null || getPackageName().equals(sbn.getPackageName())) return;
        rebuild();
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        if (sbn == null) return;
        rebuild();
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }

    private void rebuild() {
        List<Group> groups;
        try {
            StatusBarNotification[] active = getActiveNotifications();
            groups = groupActive(active == null ? new StatusBarNotification[0] : active);
        } catch (RuntimeException e) {
            Log.w(TAG, "cannot read active notifications", e);
            return;
        }
        cache = groups;
        dispatchChanged();
    }

    private static void dispatchChanged() {
        MAIN.post(() -> {
            for (Listener listener : LISTENERS) {
                try {
                    listener.onNotificationsChanged();
                } catch (RuntimeException ignored) {
                }
            }
        });
    }

    private List<Group> groupActive(StatusBarNotification[] active) {
        String self = getPackageName();
        PackageManager pm = getPackageManager();
        Map<String, List<Item>> byPackage = new LinkedHashMap<>();
        for (StatusBarNotification sbn : active) {
            if (sbn == null) continue;
            Notification n = sbn.getNotification();
            if (n == null) continue;
            String pkg = sbn.getPackageName();
            if (pkg == null || self.equals(pkg)) continue;
            int flags = n.flags;
            if ((flags & Notification.FLAG_GROUP_SUMMARY) != 0) continue;
            if ((flags & Notification.FLAG_FOREGROUND_SERVICE) != 0) continue;
            if ((flags & Notification.FLAG_ONGOING_EVENT) != 0) continue;

            Bundle extras = n.extras;
            CharSequence title = extras != null ? extras.getCharSequence(Notification.EXTRA_TITLE) : null;
            CharSequence text = null;
            if (extras != null) {
                text = extras.getCharSequence(Notification.EXTRA_BIG_TEXT);
                if (isEmpty(text)) text = extras.getCharSequence(Notification.EXTRA_TEXT);
                if (isEmpty(text)) text = extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT);
                if (isEmpty(text)) text = extras.getCharSequence(Notification.EXTRA_SUB_TEXT);
            }
            if (isEmpty(title)) title = pkg;
            if (text == null) text = "";

            Drawable small = null;
            try {
                if (n.getSmallIcon() != null) small = n.getSmallIcon().loadDrawable(this);
            } catch (RuntimeException ignored) {
            }
            Item item = new Item(sbn.getKey(), title, text, sbn.getPostTime(),
                    n.contentIntent, small);
            List<Item> bucket = byPackage.get(pkg);
            if (bucket == null) {
                bucket = new ArrayList<>();
                byPackage.put(pkg, bucket);
            }
            bucket.add(item);
        }

        List<Group> groups = new ArrayList<>();
        for (Map.Entry<String, List<Item>> entry : byPackage.entrySet()) {
            String pkg = entry.getKey();
            List<Item> items = entry.getValue();
            items.sort((a, b) -> Long.compare(b.postTime, a.postTime));
            CharSequence label = pkg;
            Drawable icon = null;
            try {
                ApplicationInfo info = pm.getApplicationInfo(pkg, 0);
                label = pm.getApplicationLabel(info);
                icon = pm.getApplicationIcon(info);
            } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
            }
            if (items.isEmpty()) continue;
            groups.add(new Group(pkg, label, icon, items, items.get(0).postTime));
        }
        groups.sort((a, b) -> Long.compare(b.timestamp, a.timestamp));
        return Collections.unmodifiableList(groups);
    }

    private static boolean isEmpty(CharSequence value) {
        return value == null || value.length() == 0;
    }

    /** Main thread: latest grouped snapshot; empty until the listener is connected. */
    public static List<Group> snapshot() {
        return cache;
    }

    public static boolean isConnected() {
        return instance != null;
    }

    public static void addListener(Listener listener) {
        if (listener == null) return;
        if (!LISTENERS.contains(listener)) LISTENERS.add(listener);
        MAIN.post(() -> {
            if (LISTENERS.contains(listener)) listener.onNotificationsChanged();
        });
        final HybridNotificationListener inst = instance;
        if (inst != null) MAIN.post(() -> {
            if (instance != null) instance.rebuild();
        });
    }

    public static void removeListener(Listener listener) {
        if (listener != null) LISTENERS.remove(listener);
    }

    /** Whether the user has granted notification-listener access to this app. */
    public static boolean isEnabled(Context context) {
        if (context == null) return false;
        ComponentName component = new ComponentName(context, HybridNotificationListener.class);
        String enabled;
        try {
            enabled = Settings.Secure.getString(context.getContentResolver(),
                    "enabled_notification_listeners");
        } catch (RuntimeException e) {
            return isConnected();
        }
        if (enabled == null || enabled.isEmpty()) return isConnected();
        List<String> expected = new ArrayList<>();
        expected.add(component.flattenToString());
        expected.add(component.flattenToShortString());
        for (String part : enabled.split(":")) {
            if (expected.contains(part)) return true;
            ComponentName parsed = ComponentName.unflattenFromString(part);
            if (parsed != null && parsed.equals(component)) return true;
        }
        return isConnected();
    }
}
