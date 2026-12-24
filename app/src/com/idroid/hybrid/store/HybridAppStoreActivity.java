// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.store;

import android.app.Activity;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Apple App Store-style storefront for the hybrid phone: bottom tabs Hoje/Jogos/Apps/Buscar,
 * rounded cards, clean typography and a blue OBTER button with a circular progress spinner.
 *
 * It fronts three sources: F-Droid's open catalog (downloaded APKs installed through Shizuku
 * or Android's PackageInstaller), the embedded/remote DRM-free IPA catalog (downloaded by
 * {@link IpaDownloadManager} and handed to the iOS installer via {@link HybridIpaFileProvider}),
 * and Play Store redirects for everything else.
 */
public final class HybridAppStoreActivity extends Activity {
    private static final String TAG = "iDroidStore";
    private static final String PREFS = "hybrid_store";
    private static final String PREF_REMOTE_CATALOG = "ipa_catalog_url";
    public static final String EXTRA_CATALOG_URL = "catalog_url";

    private static final int BG = 0xFFF2F2F7;
    private static final int CARD = 0xFFFFFFFF;
    private static final int TEXT = 0xFF1C1C1E;
    private static final int SECONDARY = 0xFF8E8E93;
    private static final int BLUE = 0xFF007AFF;
    private static final int SEPARATOR = 0xFFE5E5EA;
    private static final int TAB_BAR = 0xFFFFFFFF;

    private static final int[] ICON_COLORS = {
            0xFF007AFF, 0xFF34C759, 0xFFFF9500, 0xFFFF3B30, 0xFFAF52DE,
            0xFFFF2D55, 0xFF5AC8FA, 0xFF5856D6, 0xFF30B0C7, 0xFFA2845E
    };
    private static final String[] TAB_NAMES = {"Hoje", "Jogos", "Apps", "Buscar"};

    private FdroidClient fdroidClient;
    private ApkInstaller apkInstaller;
    private IpaDownloadManager ipaDownloadManager;
    private ExecutorService dataExecutor;

    private IpaCatalogParser.Catalog ipaCatalog = IpaCatalogParser.Catalog.empty();
    private List<FdroidClient.AppInfo> fdroidApps = new ArrayList<>();
    private boolean fdroidLoading;
    private boolean fdroidLoaded;
    private boolean fdroidFailed;
    private String fdroidError = "";

    private int currentTab;
    private FrameLayout content;
    private LinearLayout tabBar;
    private final TabIconView[] tabIcons = new TabIconView[4];
    private final TextView[] tabLabels = new TextView[4];

    private final Map<String, InstallState> installStates = new HashMap<>();
    private final Map<String, List<GetButton>> buttonRefs = new HashMap<>();

    private LinearLayout searchResults;
    private String searchQuery = "";

    private static final class InstallState {
        GetButton.State state = GetButton.State.IDLE;
        String doneLabel = "ABRIR";
    }

    private static final class StoreItem {
        final String key;
        final String name;
        final String subtitle;
        final String description;
        final String iconLetter;
        final int iconColor;
        final boolean ipa;
        final boolean game;
        final FdroidClient.AppInfo app;
        final IpaCatalogParser.IpaEntry ipaEntry;

        StoreItem(String key, String name, String subtitle, String description,
                  String iconLetter, int iconColor, boolean ipa, boolean game,
                  FdroidClient.AppInfo app, IpaCatalogParser.IpaEntry ipaEntry) {
            this.key = key;
            this.name = name;
            this.subtitle = subtitle;
            this.description = description;
            this.iconLetter = iconLetter;
            this.iconColor = iconColor;
            this.ipa = ipa;
            this.game = game;
            this.app = app;
            this.ipaEntry = ipaEntry;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        configureWindow();

        fdroidClient = new FdroidClient(this);
        apkInstaller = new ApkInstaller(this);
        ipaDownloadManager = new IpaDownloadManager(this);
        dataExecutor = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "idroid-store-data");
            t.setDaemon(true);
            return t;
        });
        ipaCatalog = IpaCatalogParser.loadEmbedded();

        buildShell();
        selectTab(0);
        loadFdroid(false);
        loadRemoteCatalogIfConfigured();
    }

    @Override
    protected void onDestroy() {
        if (apkInstaller != null) apkInstaller.close();
        if (ipaDownloadManager != null) ipaDownloadManager.close();
        if (dataExecutor != null) dataExecutor.shutdownNow();
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    private void configureWindow() {
        Window window = getWindow();
        window.setStatusBarColor(BG);
        window.setNavigationBarColor(TAB_BAR);
        View decor = window.getDecorView();
        int flags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        if (Build.VERSION.SDK_INT >= 26) flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        decor.setSystemUiVisibility(flags);
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false);
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                controller.setSystemBarsAppearance(mask, mask);
            }
        }
    }

    private void buildShell() {
        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);

        content = new FrameLayout(this);
        root.addView(content, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        View divider = new View(this);
        divider.setBackgroundColor(SEPARATOR);
        root.addView(divider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.5f))));

        tabBar = new LinearLayout(this);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setBackgroundColor(TAB_BAR);
        tabBar.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(tabBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));

        for (int i = 0; i < 4; i++) {
            final int index = i;
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setGravity(Gravity.CENTER);
            item.setClickable(true);
            item.setFocusable(true);
            item.setContentDescription(TAB_NAMES[i]);
            TabIconView icon = new TabIconView(this, i);
            LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(25), dp(25));
            item.addView(icon, iconLp);
            TextView label = new TextView(this);
            label.setText(TAB_NAMES[i]);
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
            label.setGravity(Gravity.CENTER);
            label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            labelLp.topMargin = dp(2);
            item.addView(label, labelLp);
            item.setOnClickListener(v -> selectTab(index));
            tabBar.addView(item, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.MATCH_PARENT, 1f));
            tabIcons[i] = icon;
            tabLabels[i] = label;
        }

        setContentView(root);
        if (Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                android.graphics.Insets bars =
                        insets.getInsets(WindowInsets.Type.systemBars());
                content.setPadding(0, bars.top, 0, 0);
                LinearLayout.LayoutParams lp =
                        (LinearLayout.LayoutParams) tabBar.getLayoutParams();
                int wanted = dp(56) + bars.bottom;
                if (lp.height != wanted) {
                    lp.height = wanted;
                    tabBar.setLayoutParams(lp);
                }
                tabBar.setPadding(0, 0, 0, bars.bottom);
                return insets;
            });
            root.requestApplyInsets();
        }
    }

    private void selectTab(int tab) {
        if (tab < 0 || tab >= 4) tab = 0;
        currentTab = tab;
        for (int i = 0; i < 4; i++) {
            boolean selected = i == tab;
            tabIcons[i].setSelectedState(selected);
            tabLabels[i].setTextColor(selected ? BLUE : SECONDARY);
        }
        rebuildContent();
    }

    private void rebuildContent() {
        if (content == null) return;
        content.removeAllViews();
        buttonRefs.clear();
        searchResults = null;
        View view;
        switch (currentTab) {
            case 1: view = buildGamesTab(); break;
            case 2: view = buildAppsTab(); break;
            case 3: view = buildSearchTab(); break;
            case 0:
            default: view = buildTodayTab(); break;
        }
        content.addView(view, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    // ------------------------------------------------------------------------------------
    // Data loading
    // ------------------------------------------------------------------------------------

    private void loadFdroid(boolean force) {
        if (fdroidLoading) return;
        fdroidLoading = true;
        fdroidFailed = false;
        if (currentTab == 0 || currentTab == 1 || currentTab == 2 || currentTab == 3) {
            rebuildContent();
        }
        dataExecutor.execute(() -> {
            try {
                List<FdroidClient.AppInfo> loaded = fdroidClient.load(force);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    fdroidApps = new ArrayList<>(loaded);
                    fdroidLoaded = true;
                    fdroidLoading = false;
                    fdroidFailed = false;
                    fdroidError = "";
                    rebuildContent();
                });
            } catch (Exception e) {
                Log.w(TAG, "F-Droid index load failed", e);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    fdroidLoading = false;
                    fdroidFailed = true;
                    fdroidError = e.getMessage() == null ? "Falha ao carregar o catálogo"
                            : e.getMessage();
                    rebuildContent();
                });
            }
        });
    }

    private void loadRemoteCatalogIfConfigured() {
        String url = getIntent() != null ? getIntent().getStringExtra(EXTRA_CATALOG_URL) : null;
        if (url == null || url.trim().isEmpty()) {
            url = getSharedPreferences(PREFS, MODE_PRIVATE).getString(PREF_REMOTE_CATALOG, "");
        }
        if (url == null || url.trim().isEmpty()) return;
        final String remote = url.trim();
        dataExecutor.execute(() -> {
            try {
                IpaCatalogParser.Catalog extra = IpaCatalogParser.loadRemote(remote);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    ipaCatalog = IpaCatalogParser.merge(ipaCatalog, extra);
                    rebuildContent();
                });
            } catch (Exception e) {
                Log.w(TAG, "remote IPA catalog failed: " + remote, e);
            }
        });
    }

    // ------------------------------------------------------------------------------------
    // Tabs
    // ------------------------------------------------------------------------------------

    private View buildTodayTab() {
        LinearLayout col = contentColumn();
        col.addView(largeTitle("Hoje"));
        String dateText;
        try {
            dateText = new SimpleDateFormat("EEEE, d 'de' MMMM", new Locale("pt", "BR"))
                    .format(new Date());
            if (!dateText.isEmpty()) dateText = Character.toUpperCase(dateText.charAt(0))
                    + dateText.substring(1);
        } catch (RuntimeException e) {
            dateText = "";
        }
        if (!dateText.isEmpty()) {
            TextView date = textView(dateText, 15, SECONDARY, Typeface.NORMAL);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            dlp.bottomMargin = dp(18);
            col.addView(date, dlp);
        }

        StoreItem featured = pickFeaturedItem();
        if (featured != null) {
            LinearLayout card = card();
            TextView kicker = textView("DESTAQUE DE HOJE", 11, BLUE, Typeface.BOLD);
            kicker.setLetterSpacing(0.06f);
            card.addView(kicker);
            LinearLayout.LayoutParams klp = (LinearLayout.LayoutParams) kicker.getLayoutParams();
            klp.bottomMargin = dp(10);
            addFeaturedCard(card, featured);
            col.addView(card);
        }

        if (fdroidLoading) {
            LinearLayout card = card();
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            ProgressBar spinner = new ProgressBar(this, null,
                    android.R.attr.progressBarStyleSmall);
            spinner.setIndeterminateTintList(ColorStateList.valueOf(BLUE));
            row.addView(spinner, new LinearLayout.LayoutParams(dp(22), dp(22)));
            TextView loading = textView("Carregando catálogo F-Droid…", 15, SECONDARY,
                    Typeface.NORMAL);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tlp.leftMargin = dp(10);
            row.addView(loading, tlp);
            card.addView(row);
            col.addView(card);
        } else if (fdroidFailed) {
            col.addView(errorCard(fdroidError));
        }

        if (fdroidLoaded) {
            List<StoreItem> highlights = new ArrayList<>();
            for (FdroidClient.AppInfo app : fdroidApps) {
                if (highlights.size() >= 4) break;
                if (!app.isGame()) highlights.add(appItem(app));
            }
            if (highlights.isEmpty()) {
                for (FdroidClient.AppInfo app : fdroidApps) {
                    if (highlights.size() >= 4) break;
                    highlights.add(appItem(app));
                }
            }
            if (!highlights.isEmpty()) {
                col.addView(sectionTitle("Apps em destaque"));
                col.addView(itemListCard(highlights));
            }
        }

        List<StoreItem> ipaItems = ipaItems(false);
        if (!ipaItems.isEmpty()) {
            col.addView(sectionTitle("IPAs compatíveis"));
            TextView sub = textView(
                    "Apps iOS sem DRM, baixados aqui e entregues ao instalador do iOS.",
                    14, SECONDARY, Typeface.NORMAL);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            slp.bottomMargin = dp(10);
            col.addView(sub, slp);
            col.addView(itemListCard(ipaItems));
        }

        if (fdroidLoaded && fdroidApps.isEmpty() && ipaItems.isEmpty()) {
            col.addView(infoCard("Catálogo vazio",
                    "Nenhum app foi encontrado no F-Droid ou no catálogo de IPAs."));
        }
        return wrapScroll(col);
    }

    private View buildGamesTab() {
        LinearLayout col = contentColumn();
        col.addView(largeTitle("Jogos"));
        col.addView(tabSubtitle("Jogos gratuitos e de código aberto para o Android e IPAs sem DRM para o iOS."));

        if (fdroidLoading) col.addView(loadingCard("Carregando jogos do F-Droid…"));
        if (fdroidFailed) col.addView(errorCard(fdroidError));

        List<StoreItem> items = new ArrayList<>();
        if (fdroidLoaded) {
            for (FdroidClient.AppInfo app : fdroidApps) {
                if (items.size() >= 60) break;
                if (app.isGame()) items.add(appItem(app));
            }
        }
        for (IpaCatalogParser.IpaEntry entry : ipaCatalog.entries) {
            if (entry.isGame() && items.size() < 80) items.add(ipaItem(entry));
        }
        if (!items.isEmpty()) {
            col.addView(sectionTitle("Jogos em destaque"));
            col.addView(itemListCard(items));
        } else if (!fdroidLoading && !fdroidFailed) {
            col.addView(infoCard("Sem jogos no catálogo",
                    "O catálogo F-Droid não trouxe jogos agora. Tente novamente mais tarde."));
        }

        LinearLayout play = card();
        play.addView(mediumText("Mais jogos no Google Play", 17, TEXT));
        TextView desc = textView("Abra a Play Store para buscar jogos fora dos catálogos abertos.",
                13, SECONDARY, Typeface.NORMAL);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = dp(4);
        dlp.bottomMargin = dp(12);
        play.addView(desc, dlp);
        play.addView(pillButton("ABRIR PLAY STORE",
                v -> PlayStoreRedirect.openSearch(this, "jogos")));
        col.addView(play);
        return wrapScroll(col);
    }

    private View buildAppsTab() {
        LinearLayout col = contentColumn();
        col.addView(largeTitle("Apps"));
        col.addView(tabSubtitle("Catálogo F-Droid de código aberto e IPAs compatíveis sem DRM."));

        if (fdroidLoading) col.addView(loadingCard("Carregando catálogo F-Droid…"));
        if (fdroidFailed) col.addView(errorCard(fdroidError));

        if (fdroidLoaded) {
            List<StoreItem> androidApps = new ArrayList<>();
            for (FdroidClient.AppInfo app : fdroidApps) {
                if (androidApps.size() >= 60) break;
                if (!app.isGame()) androidApps.add(appItem(app));
            }
            if (androidApps.isEmpty()) {
                for (FdroidClient.AppInfo app : fdroidApps) {
                    if (androidApps.size() >= 60) break;
                    androidApps.add(appItem(app));
                }
            }
            if (!androidApps.isEmpty()) {
                col.addView(sectionTitle("F-Droid"));
                col.addView(itemListCard(androidApps));
            }
        }

        List<StoreItem> ipaItems = ipaItems(false);
        if (!ipaItems.isEmpty()) {
            col.addView(sectionTitle("IPAs compatíveis"));
            col.addView(itemListCard(ipaItems));
        }

        LinearLayout play = card();
        play.addView(mediumText("Google Play", 17, TEXT));
        TextView desc = textView(
                "Abra a Play Store para os apps que não estão nos catálogos abertos.",
                13, SECONDARY, Typeface.NORMAL);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = dp(4);
        dlp.bottomMargin = dp(12);
        play.addView(desc, dlp);
        play.addView(pillButton("ABRIR PLAY STORE", v -> PlayStoreRedirect.openSearch(this, "")));
        col.addView(play);
        return wrapScroll(col);
    }

    private View buildSearchTab() {
        LinearLayout col = contentColumn();
        col.addView(largeTitle("Buscar"));
        EditText input = new EditText(this);
        input.setHint("Apps, jogos e IPAs");
        input.setSingleLine(true);
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        input.setTextColor(TEXT);
        input.setHintTextColor(SECONDARY);
        input.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        input.setPadding(dp(14), 0, dp(14), 0);
        input.setBackground(rounded(CARD, dp(12)));
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        ilp.bottomMargin = dp(14);
        col.addView(input, ilp);
        input.setText(searchQuery);
        input.setSelection(input.getText().length());
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(Editable s) {
                searchQuery = s == null ? "" : s.toString();
                renderSearchResults();
            }
        });

        searchResults = new LinearLayout(this);
        searchResults.setOrientation(LinearLayout.VERTICAL);
        col.addView(searchResults, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        renderSearchResults();
        return wrapScroll(col);
    }

    private void renderSearchResults() {
        if (searchResults == null) return;
        searchResults.removeAllViews();
        buttonRefs.clear();
        String query = searchQuery == null ? "" : searchQuery.trim();
        if (query.isEmpty()) {
            TextView hint = tabSubtitle(
                    "Busque apps do F-Droid, IPAs compatíveis ou abra o Play Store.");
            LinearLayout.LayoutParams hlp = (LinearLayout.LayoutParams) hint.getLayoutParams();
            if (hlp != null) hlp.bottomMargin = dp(14);
            searchResults.addView(hint);

            LinearLayout play = card();
            play.addView(mediumText("Google Play", 17, TEXT));
            TextView desc = textView(
                    "Encontre qualquer app do Android na Play Store.", 13, SECONDARY,
                    Typeface.NORMAL);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            dlp.topMargin = dp(4);
            dlp.bottomMargin = dp(12);
            play.addView(desc, dlp);
            play.addView(pillButton("ABRIR PLAY STORE",
                    v -> PlayStoreRedirect.openSearch(this, "")));
            searchResults.addView(play);
            return;
        }

        List<StoreItem> results = new ArrayList<>();
        if (fdroidLoaded) {
            for (FdroidClient.AppInfo app : FdroidClient.search(fdroidApps, query)) {
                if (results.size() >= 30) break;
                results.add(appItem(app));
            }
        }
        String lower = query.toLowerCase(Locale.ROOT);
        for (IpaCatalogParser.IpaEntry entry : ipaCatalog.entries) {
            if (results.size() >= 40) break;
            if (entry.name.toLowerCase(Locale.ROOT).contains(lower)
                    || entry.description.toLowerCase(Locale.ROOT).contains(lower)
                    || entry.category.toLowerCase(Locale.ROOT).contains(lower)
                    || entry.bundleId.toLowerCase(Locale.ROOT).contains(lower)) {
                results.add(ipaItem(entry));
            }
        }
        if (!results.isEmpty()) {
            searchResults.addView(itemListCard(results));
        } else {
            searchResults.addView(infoCard("Nenhum resultado",
                    "Não há apps com \"" + query + "\" no F-Droid nem nos IPAs compatíveis."));
        }

        LinearLayout play = card();
        play.addView(mediumText("Buscar no Google Play", 17, TEXT));
        TextView desc = textView("Resultados para \"" + query + "\" na Play Store.",
                13, SECONDARY, Typeface.NORMAL);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = dp(4);
        dlp.bottomMargin = dp(12);
        play.addView(desc, dlp);
        play.addView(pillButton("BUSCAR NO PLAY STORE",
                v -> PlayStoreRedirect.openSearch(this, query)));
        searchResults.addView(play);
    }

    // ------------------------------------------------------------------------------------
    // Store item helpers and installation
    // ------------------------------------------------------------------------------------

    private StoreItem pickFeaturedItem() {
        if (fdroidLoaded) {
            for (FdroidClient.AppInfo app : fdroidApps) {
                if (!app.isGame()) return appItem(app);
            }
            if (!fdroidApps.isEmpty()) return appItem(fdroidApps.get(0));
        }
        if (!ipaCatalog.entries.isEmpty()) return ipaItem(ipaCatalog.entries.get(0));
        return null;
    }

    private List<StoreItem> ipaItems(boolean gamesOnly) {
        List<StoreItem> out = new ArrayList<>();
        for (IpaCatalogParser.IpaEntry entry : ipaCatalog.entries) {
            if (gamesOnly && !entry.isGame()) continue;
            out.add(ipaItem(entry));
        }
        return out;
    }

    private StoreItem appItem(FdroidClient.AppInfo app) {
        StringBuilder sub = new StringBuilder();
        if (app.versionName != null && !app.versionName.isEmpty())
            sub.append('v').append(app.versionName);
        if (app.size > 0) appendPart(sub, formatBytes(app.size));
        if (app.category != null && !app.category.isEmpty()) appendPart(sub, app.category);
        if (app.license != null && !app.license.isEmpty()) appendPart(sub, app.license);
        String description = app.summary == null || app.summary.isEmpty()
                ? "Aplicativo de código aberto do F-Droid." : app.summary;
        return new StoreItem("fdroid:" + app.packageName, app.name, sub.toString(),
                description, firstLetter(app.name), colorFor(app.packageName), false,
                app.isGame(), app, null);
    }

    private StoreItem ipaItem(IpaCatalogParser.IpaEntry entry) {
        StringBuilder sub = new StringBuilder();
        if (entry.category != null && !entry.category.isEmpty()) appendPart(sub, entry.category);
        if (entry.minIOS != null && !entry.minIOS.isEmpty())
            appendPart(sub, "iOS " + entry.minIOS);
        if (entry.version != null && !entry.version.isEmpty() && !"latest".equals(entry.version))
            appendPart(sub, "v" + entry.version);
        if (entry.size > 0) appendPart(sub, formatBytes(entry.size));
        String description = entry.description == null || entry.description.isEmpty()
                ? "IPA sem DRM do catálogo iDroid." : entry.description;
        return new StoreItem("ipa:" + entry.id, entry.name, sub.toString(), description,
                firstLetter(entry.name), colorFor(entry.id), true, entry.isGame(), null, entry);
    }

    private InstallState stateFor(StoreItem item) {
        InstallState state = installStates.get(item.key);
        if (state == null) {
            state = new InstallState();
            state.doneLabel = item.ipa ? "ENVIADO" : "ABRIR";
            if (!item.ipa && item.app != null && isPackageInstalled(item.app.packageName)) {
                state.state = GetButton.State.DONE;
            }
            installStates.put(item.key, state);
        }
        return state;
    }

    private void updateState(String key, GetButton.State state, String doneLabel) {
        InstallState stored = installStates.get(key);
        if (stored == null) {
            stored = new InstallState();
            installStates.put(key, stored);
        }
        stored.state = state;
        if (doneLabel != null && !doneLabel.isEmpty()) stored.doneLabel = doneLabel;
        List<GetButton> buttons = buttonRefs.get(key);
        if (buttons == null) return;
        for (GetButton button : buttons) button.apply(stored.state, stored.doneLabel);
    }

    private void onItemClicked(StoreItem item) {
        InstallState state = stateFor(item);
        if (state.state == GetButton.State.BUSY) return;
        if (state.state == GetButton.State.DONE) {
            if (item.ipa) {
                Toast.makeText(this, item.name + " foi enviado ao instalador do iOS",
                        Toast.LENGTH_SHORT).show();
            } else if (item.app != null) {
                openInstalledApp(item.app.packageName);
            }
            return;
        }
        if (item.ipa && item.ipaEntry != null) startIpaInstall(item);
        else if (item.app != null) startFdroidInstall(item);
    }

    private void startFdroidInstall(final StoreItem item) {
        if (apkInstaller == null || item.app == null) return;
        final String key = item.key;
        updateState(key, GetButton.State.BUSY, null);
        apkInstaller.installFromUrl(item.app.downloadUrl, item.app.apkName, item.app.sha256,
                new ApkInstaller.Callback() {
                    @Override
                    public void onProgress(int percent, String message) {
                        if (isFinishing() || isDestroyed()) return;
                        // The circular spinner is the progress indicator; keep the BUSY state.
                    }

                    @Override
                    public void onSuccess(String message) {
                        if (isFinishing() || isDestroyed()) return;
                        updateState(key, GetButton.State.DONE, "ABRIR");
                        Toast.makeText(HybridAppStoreActivity.this,
                                item.name + " instalado", Toast.LENGTH_SHORT).show();
                    }

                    @Override
                    public void onFailure(String message) {
                        if (isFinishing() || isDestroyed()) return;
                        updateState(key, GetButton.State.ERROR, null);
                        Toast.makeText(HybridAppStoreActivity.this,
                                message == null ? "Falha ao instalar" : message,
                                Toast.LENGTH_LONG).show();
                    }

                    @Override
                    public void onConfirm(Intent confirmationIntent) {
                        if (isFinishing() || isDestroyed()) return;
                        try {
                            startActivity(confirmationIntent);
                        } catch (RuntimeException e) {
                            updateState(key, GetButton.State.ERROR, null);
                            Toast.makeText(HybridAppStoreActivity.this,
                                    "Não foi possível abrir a confirmação de instalação",
                                    Toast.LENGTH_LONG).show();
                        }
                    }

                    @Override
                    public void onPermissionRequired(Intent settingsIntent) {
                        if (isFinishing() || isDestroyed()) return;
                        // Make the button usable again so OBTER retries after the permission is granted.
                        updateState(key, GetButton.State.IDLE, null);
                        try {
                            startActivity(settingsIntent);
                            Toast.makeText(HybridAppStoreActivity.this,
                                    "Permita instalar apps desconhecidos e toque em OBTER novamente",
                                    Toast.LENGTH_LONG).show();
                        } catch (RuntimeException e) {
                            Toast.makeText(HybridAppStoreActivity.this,
                                    "Ative a permissão para instalar apps desconhecidos nas configurações",
                                    Toast.LENGTH_LONG).show();
                        }
                    }
                });
    }

    private void startIpaInstall(final StoreItem item) {
        if (ipaDownloadManager == null || item.ipaEntry == null) return;
        final String key = item.key;
        updateState(key, GetButton.State.BUSY, null);
        ipaDownloadManager.download(item.ipaEntry, new IpaDownloadManager.Callback() {
            @Override
            public void onStatus(String message, int percent) {
                if (isFinishing() || isDestroyed()) return;
            }

            @Override
            public void onReady(Uri uri, File file) {
                if (isFinishing() || isDestroyed()) return;
                updateState(key, GetButton.State.DONE, "ENVIADO");
                launchIpaInstaller(uri, file.getName(), key);
            }

            @Override
            public void onFailure(String message) {
                if (isFinishing() || isDestroyed()) return;
                updateState(key, GetButton.State.ERROR, null);
                Toast.makeText(HybridAppStoreActivity.this,
                        message == null ? "Falha no download do IPA" : message,
                        Toast.LENGTH_LONG).show();
            }
        });
    }

    private void launchIpaInstaller(Uri uri, String name, String key) {
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setComponent(new ComponentName(getPackageName(), "dev.idroid.panel.InstallActivity"));
        send.setType("application/x-ios-app");
        send.putExtra(Intent.EXTRA_STREAM, uri);
        send.setClipData(ClipData.newUri(getContentResolver(), name, uri));
        send.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(send);
        } catch (RuntimeException e) {
            Log.w(TAG, "cannot open InstallActivity", e);
            updateState(key, GetButton.State.ERROR, null);
            Toast.makeText(this, "Não foi possível entregar o IPA ao instalador",
                    Toast.LENGTH_LONG).show();
        }
    }

    private boolean isPackageInstalled(String packageName) {
        try {
            return getPackageManager().getPackageInfo(packageName, 0) != null;
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            return false;
        }
    }

    private void openInstalledApp(String packageName) {
        try {
            PackageManager pm = getPackageManager();
            Intent launch = pm.getLaunchIntentForPackage(packageName);
            if (launch == null) {
                try {
                    launch = pm.getLeanbackLaunchIntentForPackage(packageName);
                } catch (RuntimeException ignored) {
                }
            }
            if (launch == null) {
                Toast.makeText(this, "App não encontrado", Toast.LENGTH_SHORT).show();
                return;
            }
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(launch);
        } catch (RuntimeException e) {
            Toast.makeText(this, "Não foi possível abrir o app", Toast.LENGTH_LONG).show();
        }
    }

    // ------------------------------------------------------------------------------------
    // Views
    // ------------------------------------------------------------------------------------

    private View wrapScroll(LinearLayout col) {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(BG);
        scroll.setClipToPadding(false);
        scroll.addView(col, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return scroll;
    }

    private LinearLayout contentColumn() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(16), dp(14), dp(16), dp(28));
        return col;
    }

    private TextView largeTitle(String text) {
        TextView title = new TextView(this);
        title.setText(text);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 34);
        title.setTextColor(TEXT);
        title.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        title.setLetterSpacing(-0.01f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(4);
        title.setLayoutParams(lp);
        return title;
    }

    private TextView sectionTitle(String text) {
        TextView title = new TextView(this);
        title.setText(text);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        title.setTextColor(TEXT);
        title.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        lp.bottomMargin = dp(10);
        title.setLayoutParams(lp);
        return title;
    }

    private TextView tabSubtitle(String text) {
        TextView view = textView(text, 15, SECONDARY, Typeface.NORMAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(14);
        view.setLayoutParams(lp);
        return view;
    }

    private TextView textView(String text, float sizeSp, int color, int style) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        view.setTextColor(color);
        view.setTypeface(Typeface.create("sans-serif", style));
        view.setLineSpacing(0f, 1.08f);
        return view;
    }

    private TextView mediumText(String text, float sizeSp, int color) {
        TextView view = textView(text, sizeSp, color, Typeface.NORMAL);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(rounded(CARD, dp(18)));
        card.setPadding(dp(16), dp(16), dp(16), dp(16));
        if (Build.VERSION.SDK_INT >= 21) card.setElevation(dp(1));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(14);
        card.setLayoutParams(lp);
        return card;
    }

    private LinearLayout itemListCard(List<StoreItem> items) {
        LinearLayout card = card();
        card.setPadding(dp(14), dp(4), dp(14), dp(4));
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) card.addView(separator());
            card.addView(itemRow(items.get(i), false));
        }
        return card;
    }

    private View itemRow(final StoreItem item, boolean large) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(10), 0, dp(10));

        int iconSize = dp(large ? 64 : 54);
        TextView icon = new TextView(this);
        icon.setText(item.iconLetter);
        icon.setTextColor(Color.WHITE);
        icon.setTextSize(TypedValue.COMPLEX_UNIT_SP, large ? 26 : 22);
        icon.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        icon.setGravity(Gravity.CENTER);
        icon.setBackground(rounded(item.iconColor, dp(13)));
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(iconSize, iconSize);
        iconLp.rightMargin = dp(12);
        row.addView(icon, iconLp);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams textsLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(texts, textsLp);

        TextView name = textView(item.name, large ? 19 : 16, TEXT, Typeface.NORMAL);
        name.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        name.setMaxLines(2);
        texts.addView(name);
        if (item.subtitle != null && !item.subtitle.isEmpty()) {
            TextView sub = textView(item.subtitle, 12.5f, SECONDARY, Typeface.NORMAL);
            sub.setMaxLines(1);
            texts.addView(sub);
        }
        if (item.description != null && !item.description.isEmpty()) {
            TextView desc = textView(item.description, 13, SECONDARY, Typeface.NORMAL);
            desc.setMaxLines(large ? 4 : 2);
            desc.setEllipsize(android.text.TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            dlp.topMargin = dp(3);
            texts.addView(desc, dlp);
        }

        final String key = item.key;
        GetButton button = new GetButton(this);
        InstallState state = stateFor(item);
        button.apply(state.state, state.doneLabel);
        button.setOnClickListener(v -> onItemClicked(item));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(34));
        blp.leftMargin = dp(10);
        row.addView(button, blp);
        List<GetButton> list = buttonRefs.get(key);
        if (list == null) {
            list = new ArrayList<>();
            buttonRefs.put(key, list);
        }
        list.add(button);
        return row;
    }

    private void addFeaturedCard(LinearLayout card, final StoreItem item) {
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView icon = new TextView(this);
        icon.setText(item.iconLetter);
        icon.setTextColor(Color.WHITE);
        icon.setTextSize(TypedValue.COMPLEX_UNIT_SP, 34);
        icon.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        icon.setGravity(Gravity.CENTER);
        icon.setBackground(rounded(item.iconColor, dp(19)));
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(84), dp(84));
        iconLp.rightMargin = dp(14);
        top.addView(icon, iconLp);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        top.addView(texts, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView name = textView(item.name, 24, TEXT, Typeface.BOLD);
        name.setMaxLines(2);
        texts.addView(name);
        if (item.subtitle != null && !item.subtitle.isEmpty()) {
            TextView sub = textView(item.subtitle, 13, SECONDARY, Typeface.NORMAL);
            texts.addView(sub);
        }
        card.addView(top);

        if (item.description != null && !item.description.isEmpty()) {
            TextView desc = textView(item.description, 15, TEXT, Typeface.NORMAL);
            desc.setMaxLines(4);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            dlp.topMargin = dp(12);
            card.addView(desc, dlp);
        }

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.END);
        final String key = item.key;
        GetButton button = new GetButton(this);
        InstallState state = stateFor(item);
        button.apply(state.state, state.doneLabel);
        button.setOnClickListener(v -> onItemClicked(item));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(36));
        actions.addView(button, blp);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        alp.topMargin = dp(14);
        card.addView(actions, alp);
        List<GetButton> list = buttonRefs.get(key);
        if (list == null) {
            list = new ArrayList<>();
            buttonRefs.put(key, list);
        }
        list.add(button);
    }

    private LinearLayout loadingCard(String message) {
        LinearLayout card = card();
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        ProgressBar spinner = new ProgressBar(this, null,
                android.R.attr.progressBarStyleSmall);
        spinner.setIndeterminateTintList(ColorStateList.valueOf(BLUE));
        row.addView(spinner, new LinearLayout.LayoutParams(dp(22), dp(22)));
        TextView text = textView(message, 15, SECONDARY, Typeface.NORMAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.leftMargin = dp(10);
        row.addView(text, tlp);
        card.addView(row);
        return card;
    }

    private LinearLayout errorCard(String message) {
        LinearLayout card = card();
        card.addView(textView("Não foi possível carregar o catálogo", 17, TEXT,
                Typeface.BOLD));
        TextView detail = textView(message == null || message.isEmpty()
                ? "Verifique a conexão e tente novamente." : message,
                13, SECONDARY, Typeface.NORMAL);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = dp(4);
        dlp.bottomMargin = dp(12);
        card.addView(detail, dlp);
        card.addView(pillButton("TENTAR NOVAMENTE", v -> loadFdroid(true)));
        return card;
    }

    private LinearLayout infoCard(String title, String body) {
        LinearLayout card = card();
        card.addView(mediumText(title, 17, TEXT));
        TextView text = textView(body, 13, SECONDARY, Typeface.NORMAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(4);
        card.addView(text, lp);
        return card;
    }

    private TextView pillButton(String label, View.OnClickListener listener) {
        TextView button = new TextView(this);
        button.setText(label);
        button.setTextColor(Color.WHITE);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setGravity(Gravity.CENTER);
        button.setPadding(dp(18), 0, dp(18), 0);
        button.setMinHeight(dp(36));
        button.setBackground(rounded(BLUE, dp(100)));
        button.setClickable(true);
        button.setFocusable(true);
        button.setOnClickListener(listener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(36));
        button.setLayoutParams(lp);
        return button;
    }

    private View separator() {
        View view = new View(this);
        view.setBackgroundColor(SEPARATOR);
        view.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.5f))));
        return view;
    }

    private GradientDrawable rounded(int color, float radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.RECTANGLE);
        drawable.setColor(color);
        drawable.setCornerRadius(radius);
        return drawable;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static String firstLetter(String name) {
        if (name == null) return "?";
        String trimmed = name.trim();
        if (trimmed.isEmpty()) return "?";
        int cp = Character.toUpperCase(trimmed.codePointAt(0));
        return new String(Character.toChars(cp));
    }

    private static int colorFor(String key) {
        int hash = key == null ? 0 : (key.hashCode() & 0x7fffffff);
        return ICON_COLORS[hash % ICON_COLORS.length];
    }

    private static void appendPart(StringBuilder builder, String part) {
        if (part == null || part.isEmpty()) return;
        if (builder.length() > 0) builder.append(" • ");
        builder.append(part);
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    // ------------------------------------------------------------------------------------
    // Custom controls
    // ------------------------------------------------------------------------------------

    /** Blue pill "OBTER" button that swaps its label for a circular progress spinner. */
    private static final class GetButton extends FrameLayout {
        enum State { IDLE, BUSY, DONE, ERROR }

        private final TextView label;
        private final ProgressBar spinner;
        private State state = State.IDLE;
        private String doneLabel = "ABRIR";

        GetButton(Context context) {
            super(context);
            setClickable(true);
            setFocusable(true);
            setMinimumWidth(Math.round(88 * context.getResources().getDisplayMetrics().density));
            setBackground(pill(context));
            setPadding(Math.round(14 * context.getResources().getDisplayMetrics().density),
                    0,
                    Math.round(14 * context.getResources().getDisplayMetrics().density),
                    0);
            label = new TextView(context);
            label.setTextColor(Color.WHITE);
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            label.setGravity(Gravity.CENTER);
            LayoutParams labelLp = new LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
            addView(label, labelLp);
            spinner = new ProgressBar(context, null,
                    android.R.attr.progressBarStyleSmall);
            spinner.setIndeterminate(true);
            spinner.setIndeterminateTintList(ColorStateList.valueOf(Color.WHITE));
            int size = Math.round(20 * context.getResources().getDisplayMetrics().density);
            LayoutParams spinnerLp = new LayoutParams(size, size, Gravity.CENTER);
            addView(spinner, spinnerLp);
            spinner.setVisibility(GONE);
            apply(State.IDLE, "ABRIR");
        }

        private static GradientDrawable pill(Context context) {
            GradientDrawable drawable = new GradientDrawable();
            drawable.setShape(GradientDrawable.RECTANGLE);
            drawable.setColor(BLUE);
            drawable.setCornerRadius(100 * context.getResources().getDisplayMetrics().density);
            return drawable;
        }

        void apply(State next, String done) {
            if (done != null && !done.isEmpty()) doneLabel = done;
            state = next == null ? State.IDLE : next;
            if (state == State.BUSY) {
                label.setVisibility(INVISIBLE);
                spinner.setVisibility(VISIBLE);
                setContentDescription("Baixando");
            } else {
                spinner.setVisibility(GONE);
                label.setVisibility(VISIBLE);
                switch (state) {
                    case DONE:
                        label.setText(doneLabel);
                        setContentDescription(doneLabel);
                        break;
                    case ERROR:
                        label.setText("TENTAR");
                        setContentDescription("Tentar novamente");
                        break;
                    case IDLE:
                    default:
                        label.setText("OBTER");
                        setContentDescription("Obter");
                        break;
                }
            }
            setClickable(state != State.BUSY);
        }
    }

    /** Minimal Canvas-drawn Apple-ish tab icon (today, games, apps, search). */
    private static final class TabIconView extends View {
        private final int kind;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean selected;

        TabIconView(Context context, int kind) {
            super(context);
            this.kind = kind;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeWidth(Math.max(1.5f, 1.8f * getResources().getDisplayMetrics().density));
        }

        void setSelectedState(boolean value) {
            if (selected == value) return;
            selected = value;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth();
            float h = getHeight();
            float pad = Math.max(2f, w * 0.09f);
            paint.setColor(selected ? BLUE : SECONDARY);
            paint.setStyle(Paint.Style.STROKE);
            switch (kind) {
                case 0: { // Today: calendar card
                    RectF r = new RectF(pad, pad + h * 0.08f, w - pad, h - pad);
                    canvas.drawRoundRect(r, w * 0.18f, w * 0.18f, paint);
                    canvas.drawLine(pad, h * 0.34f, w - pad, h * 0.34f, paint);
                    paint.setStyle(Paint.Style.FILL);
                    canvas.drawCircle(w * 0.5f, h * 0.62f, w * 0.11f, paint);
                    break;
                }
                case 1: { // Games: controller-like rounded shape with plus and buttons
                    RectF r = new RectF(pad * 0.4f, h * 0.22f, w - pad * 0.4f, h * 0.80f);
                    canvas.drawRoundRect(r, h * 0.30f, h * 0.30f, paint);
                    canvas.drawLine(w * 0.30f, h * 0.45f, w * 0.30f, h * 0.59f, paint);
                    canvas.drawLine(w * 0.23f, h * 0.52f, w * 0.37f, h * 0.52f, paint);
                    paint.setStyle(Paint.Style.FILL);
                    canvas.drawCircle(w * 0.68f, h * 0.45f, w * 0.045f, paint);
                    canvas.drawCircle(w * 0.76f, h * 0.55f, w * 0.045f, paint);
                    break;
                }
                case 2: { // Apps: four rounded tiles
                    paint.setStyle(Paint.Style.FILL);
                    float gap = w * 0.10f;
                    float size = (w - pad * 2 - gap) / 2f;
                    for (int row = 0; row < 2; row++) {
                        for (int col = 0; col < 2; col++) {
                            float left = pad + col * (size + gap);
                            float top = pad + row * (size + gap);
                            canvas.drawRoundRect(new RectF(left, top, left + size, top + size),
                                    size * 0.30f, size * 0.30f, paint);
                        }
                    }
                    break;
                }
                case 3: // Search: circle + handle
                default: {
                    float radius = w * 0.25f;
                    canvas.drawCircle(w * 0.43f, h * 0.43f, radius, paint);
                    canvas.drawLine(w * 0.61f, h * 0.61f, w - pad * 0.5f, h - pad * 0.5f, paint);
                    break;
                }
            }
        }
    }
}
