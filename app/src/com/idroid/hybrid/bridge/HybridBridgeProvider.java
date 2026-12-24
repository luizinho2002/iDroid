// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.bridge;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;

/**
 * Non-exported manifest component whose only purpose is to start {@link HybridBridgeRuntime}
 * automatically when the app process is created. It stores and serves no data.
 */
public final class HybridBridgeProvider extends ContentProvider {
    @Override
    public boolean onCreate() {
        if (getContext() != null) HybridBridgeRuntime.start(getContext());
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
