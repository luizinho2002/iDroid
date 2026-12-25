// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.store;

import android.app.Activity;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.widget.Toast;

import com.idroid.hybrid.bridge.HybridUrlRouter;

import org.json.JSONException;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Android-side entry point for the hybrid App Store. The real UI is the WebKit WebClip served
 * by {@link HybridAppStoreServer} at http://127.0.0.1:48921/ (standalone/fullscreen in iOS).
 * This activity starts the local server and handles android-app:// install/open actions
 * triggered from the web UI.
 */
public final class HybridAppStoreActivity extends Activity {
    private static final String TAG = "iDroidStore";
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "hybrid-store-action");
        t.setDaemon(true);
        return t;
    });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        HybridAppStoreServer.start(getApplicationContext());
        handleIntent(getIntent());
        finish();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        HybridAppStoreServer.start(getApplicationContext());
        handleIntent(intent);
        finish();
    }

    private void handleIntent(Intent intent) {
        Uri data = intent != null ? intent.getData() : null;
        if (data == null) return;
        String action = data.getQueryParameter("action");
        if (action == null || action.isEmpty()) return;
        switch (action) {
            case "ipa":
                handleIpa(data);
                break;
            case "apk":
                handleApk(data);
                break;
            case "play":
                handlePlay(data);
                break;
            default:
                Log.w(TAG, "unknown store action: " + action);
                break;
        }
    }

    private void handlePlay(Uri data) {
        String pkg = data.getQueryParameter("pkg");
        if (pkg == null || pkg.isEmpty()) pkg = data.getQueryParameter("package");
        if (pkg == null || pkg.isEmpty()) return;
        try {
            Intent market = new Intent(Intent.ACTION_VIEW,
                    Uri.parse("market://details?id=" + Uri.encode(pkg)));
            market.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(market);
        } catch (RuntimeException e) {
            try {
                Intent web = new Intent(Intent.ACTION_VIEW,
                        Uri.parse("https://play.google.com/store/apps/details?id=" + Uri.encode(pkg)));
                web.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(web);
            } catch (RuntimeException ignored) {
                Log.w(TAG, "cannot open Play Store for " + pkg, e);
            }
        }
    }

    private void handleApk(Uri data) {
        final String pkg = value(data, "pkg", "package");
        final String name = value(data, "name", pkg);
        final String url = data.getQueryParameter("url");
        if (url != null && !url.isEmpty()) {
            // Direct APK URL: hand off to browser/downloader for install.
            try {
                Intent view = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(view);
                toast("Baixando " + name);
                return;
            } catch (RuntimeException e) {
                Log.w(TAG, "cannot open APK url " + url, e);
            }
        }
        if (pkg != null && !pkg.isEmpty()) {
            try {
                new HybridUrlRouter().open(this, "android-app://" + pkg);
            } catch (RuntimeException e) {
                Log.w(TAG, "cannot route APK package " + pkg, e);
                toast("Não foi possível abrir " + name);
            }
        }
    }

    private void handleIpa(Uri data) {
        final String id = value(data, "id", "");
        final String name = value(data, "name", id);
        final String url = data.getQueryParameter("url");
        final String bundleId = data.getQueryParameter("bundleId");
        toast("Baixando " + name + "…");
        WORKER.execute(() -> {
            IpaDownloadManager mgr = null;
            try {
                IpaCatalogParser.IpaEntry entry = null;
                if (url != null && !url.isEmpty()) {
                    entry = new IpaCatalogParser.IpaEntry(
                            id, name, bundleId, "", "", "App", data.getQueryParameter("subtitle"),
                            url, null, null, null, null, "hybrid", 0L);
                } else {
                    IpaCatalogParser.Catalog catalog = IpaCatalogParser.loadEmbedded();
                    if (catalog != null) entry = catalog.byId(id);
                }
                if (entry == null) {
                    postToast("IPA não encontrado: " + name);
                    return;
                }
                mgr = new IpaDownloadManager(getApplicationContext());
                final IpaDownloadManager usedMgr = mgr;
                mgr.download(entry, new IpaDownloadManager.Callback() {
                    @Override
                    public void onStatus(String message, int percent) {
                        // Progress is surfaced by system install/logs.
                    }

                    @Override
                    public void onReady(Uri uri, java.io.File file) {
                        try {
                            Intent send = new Intent(Intent.ACTION_SEND);
                            send.setComponent(new ComponentName(getPackageName(),
                                    "dev.idroid.panel.InstallActivity"));
                            send.setType("application/x-ios-app");
                            send.putExtra(Intent.EXTRA_STREAM, uri);
                            send.setClipData(ClipData.newUri(getContentResolver(),
                                    file != null ? file.getName() : name, uri));
                            send.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                                    | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            startActivity(send);
                            postToast("Enviado ao instalador: " + name);
                        } catch (RuntimeException e) {
                            Log.w(TAG, "IPA install handoff failed", e);
                            postToast("Falha ao instalar " + name);
                        } finally {
                            usedMgr.close();
                        }
                    }

                    @Override
                    public void onFailure(String message) {
                        Log.w(TAG, "IPA download failed: " + message);
                        postToast("Falha no download: " + name);
                        usedMgr.close();
                    }
                });
            } catch (RuntimeException e) {
                Log.w(TAG, "IPA action failed", e);
                postToast("Falha ao instalar " + name);
                if (mgr != null) mgr.close();
            }
        });
    }

    private static String value(Uri data, String key, String fallback) {
        String v = data.getQueryParameter(key);
        return (v == null || v.isEmpty()) ? fallback : v;
    }

    private void toast(String msg) {
        Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_SHORT).show();
    }

    private void postToast(final String msg) {
        getMainExecutor().execute(() -> Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_SHORT).show());
    }
}
