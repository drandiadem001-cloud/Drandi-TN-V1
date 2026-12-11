package com.signal.network.pro;

import com.signal.network.pro.MainActivity.Immersive;
import com.signal.network.pro.MainActivity.NeonUi;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.ProgressBar;
import android.content.Context;
import android.util.LruCache;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class AppPickerActivity extends Activity {

    private static final int CLR_BG = 0xFF0A0000;
    private static final int CLR_SURFACE = 0xFF150505;
    private static final int CLR_SURFACE2 = 0xFF1E0608;
    private static final int CLR_RED = 0xFFCC0000;
    private static final int CLR_RED_DIM = 0xFF880000;
    private static final int CLR_TEXT = 0xFFF0D0D0;
    private static final int CLR_TEXT_DIM = 0xFF9A8A8A;
    private static final int CLR_BORDER = 0xFF3A1010;

    private ListView listView;
    private ProgressBar progress;
    private TextView countView;
    private AppAdapter adapter;
    private final List<AppItem> allApps = new ArrayList<AppItem>();
    private final List<AppItem> visibleApps = new ArrayList<AppItem>();
    private String selectedPackage;

    // Icons are loaded only for the rows that are on screen (and kept as small bitmaps in a bounded
    // cache). Holding the Drawable of every installed app used to exhaust memory on big app lists.
    private volatile boolean destroyed = false;
    private boolean choosing = false;
    private int iconPx;
    private ExecutorService iconExec;
    private LruCache<String, Bitmap> iconCache;
    private final Set<String> loadingIcons = new HashSet<String>();   // UI thread only

    @Override public void finish() {
        try { super.finish(); } catch (Throwable ignored) {}
        try { Transitions.back(this); } catch (Throwable ignored) {}
    }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN, WindowManager.LayoutParams.FLAG_FULLSCREEN);
        Immersive.apply(this);
        if (Build.VERSION.SDK_INT >= 19) {
            getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
        selectedPackage = getIntent() != null ? getIntent().getStringExtra("selectedPackage") : null;
        iconPx = dp(50);
        iconExec = Executors.newFixedThreadPool(2);
        iconCache = new LruCache<String, Bitmap>(8 * 1024 * 1024) {
            @Override protected int sizeOf(String key, Bitmap value) { return value.getByteCount(); }
        };
        try {
            setContentView(NeonUi.page(this, buildUi()));
            loadApps();
        } catch (Throwable e) {
            android.widget.Toast.makeText(this, "Unable to load applications", android.widget.Toast.LENGTH_LONG).show();
            setResult(RESULT_CANCELED);
            finish();
        }
    }

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0x00000000);
        root.setPadding(dp(18), dp(40), dp(18), dp(24));

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView back = new TextView(this);
        back.setText("‹");
        back.setTextColor(CLR_RED);
        back.setTextSize(34);
        back.setGravity(Gravity.CENTER);
        header.addView(back, new LinearLayout.LayoutParams(dp(44), dp(44)));
        back.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.setPadding(dp(8), 0, 0, 0);
        TextView title = text("Select application", 19, CLR_TEXT, true);
        TextView sub = text("Choose the target app for the network service", 11, CLR_TEXT_DIM, false);
        titles.addView(title);
        titles.addView(sub);
        header.addView(titles, new LinearLayout.LayoutParams(0, -2, 1f));
        root.addView(header);

        EditText search = new EditText(this);
        setBg(search, NeonUi.panel(this, 16, true));
        search.setHint("Search applications...");
        search.setHintTextColor(CLR_TEXT_DIM);
        search.setTextColor(CLR_TEXT);
        search.setTextSize(14);
        search.setSingleLine(true);
        search.setPadding(dp(16), dp(4), dp(16), dp(4));
        LinearLayout.LayoutParams searchLp = new LinearLayout.LayoutParams(-1, dp(50));
        searchLp.setMargins(0, dp(16), 0, dp(10));
        root.addView(search, searchLp);

        countView = text("Loading...", 11, CLR_TEXT_DIM, false);
        LinearLayout.LayoutParams countLp = new LinearLayout.LayoutParams(-1, -2);
        countLp.setMargins(dp(4), 0, dp(4), dp(8));
        root.addView(countView, countLp);

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(dp(28), dp(28));
        plp.gravity = Gravity.CENTER_HORIZONTAL;
        root.addView(progress, plp);

        listView = new ListView(this);
        listView.setDivider(null);
        listView.setDividerHeight(0);
        listView.setVerticalScrollBarEnabled(false);
        listView.setBackgroundColor(0x00000000);
        listView.setCacheColorHint(0x00000000);
        adapter = new AppAdapter(this, visibleApps);
        listView.setAdapter(adapter);
        listView.setVisibility(View.GONE);
        root.addView(listView, new LinearLayout.LayoutParams(-1, 0, 1f));

        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
            @Override public void onTextChanged(CharSequence s, int st, int before, int count) { filter(s.toString()); }
            @Override public void afterTextChanged(Editable e) {}
        });

        listView.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override public void onItemClick(android.widget.AdapterView<?> parent, View view, int position, long id) {
                // Guard against stale adapter positions if the list is filtered
                // at the same moment the user taps an item.
                if (choosing || position < 0 || position >= visibleApps.size()) return;
                try {
                    if (isFinishing() || (Build.VERSION.SDK_INT >= 17 && isDestroyed())) return;
                    // Re-read from the adapter's current data rather than trusting a stale row.
                    Object rowItem = parent.getItemAtPosition(position);
                    if (!(rowItem instanceof AppItem)) return;
                    AppItem item = (AppItem) rowItem;
                    if (item == null || item.packageName == null || item.packageName.trim().isEmpty()) return;
                    String packageName = item.packageName.trim();
                    String label = item.label == null || item.label.trim().isEmpty() ? packageName : item.label;
                    // Validate that the selected package still exists before returning it.
                    getPackageManager().getApplicationInfo(packageName, 0);
                    Intent result = new Intent();
                    result.putExtra("PACKAGE", packageName);
                    result.putExtra("LABEL", label);
                    choosing = true;
                    // [TEMP_LOG_START]
                    AppLogger.ui("AppPickerActivity.select", "Selected target=" + packageName + " (" + label + ")");
                    // [TEMP_LOG_END]
                    setResult(RESULT_OK, result);
                    finish();
                } catch (Exception e) {
                    // [TEMP_LOG_START]
                    AppLogger.warn("UI", "AppPickerActivity.select", "Target selection failed: " + e.getMessage());
                    // [TEMP_LOG_END]
                    android.widget.Toast.makeText(AppPickerActivity.this,
                        "This application is no longer available. Refresh and try again.",
                        android.widget.Toast.LENGTH_SHORT).show();
                }
            }
        });

        return root;
    }

    private void loadApps() {
        Thread loader = new Thread(new Runnable() {
            @Override public void run() {
                final List<AppItem> loaded = new ArrayList<AppItem>();
                try {
                    final PackageManager pm = getPackageManager();
                    final String self = getPackageName();
                    // One query for every launchable package, instead of one lookup per installed app.
                    Set<String> launchable = new HashSet<String>();
                    try {
                        Intent main = new Intent(Intent.ACTION_MAIN, null);
                        main.addCategory(Intent.CATEGORY_LAUNCHER);
                        List<ResolveInfo> found = pm.queryIntentActivities(main, 0);
                        if (found != null) {
                            for (ResolveInfo ri : found) {
                                if (ri != null && ri.activityInfo != null && ri.activityInfo.packageName != null)
                                    launchable.add(ri.activityInfo.packageName);
                            }
                        }
                    } catch (Throwable ignored) { }
                    List<ApplicationInfo> installed = pm.getInstalledApplications(0);
                    for (ApplicationInfo info : installed) {
                        if (destroyed) return;            // screen closed: stop working immediately
                        try {
                            if (info == null || info.packageName == null || info.packageName.equals(self)) continue;
                            if (launchable.isEmpty()) {
                                if (pm.getLaunchIntentForPackage(info.packageName) == null) continue;
                            } else if (!launchable.contains(info.packageName)) {
                                continue;
                            }
                            CharSequence appLabel = pm.getApplicationLabel(info);
                            String label = appLabel == null ? info.packageName : appLabel.toString();
                            loaded.add(new AppItem(info.packageName, label));
                        } catch (Exception ignored) { }
                    }
                } catch (Throwable ignored) {
                    // Keep an empty list rather than letting package-manager failures crash the picker.
                }
                if (destroyed) return;
                Collections.sort(loaded, new Comparator<AppItem>() {
                    @Override public int compare(AppItem a, AppItem b) {
                        return a.label.compareToIgnoreCase(b.label);
                    }
                });
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (destroyed || isFinishing() || (Build.VERSION.SDK_INT >= 17 && isDestroyed())
                                || listView == null || progress == null) return;
                        try {
                            allApps.clear();
                            allApps.addAll(loaded);
                            filter("");
                            progress.setVisibility(View.GONE);
                            listView.setVisibility(View.VISIBLE);
                            // [TEMP_LOG_START]
                            AppLogger.event("UI", "AppPickerActivity.loadApps", "Loaded launchable apps count=" + loaded.size());
                            // [TEMP_LOG_END]
                            if (loaded.isEmpty() && countView != null)
                                countView.setText("No launchable applications found");
                        } catch (RuntimeException uiError) {
                            // [TEMP_LOG_START]
                            AppLogger.error("UI", "AppPickerActivity.loadApps", "Failed rendering app list", uiError);
                            // [TEMP_LOG_END]
                            progress.setVisibility(View.GONE);
                            if (countView != null) countView.setText("Unable to display applications");
                        }
                    }
                });
            }
        }, "drandi-app-loader");
        loader.setDaemon(true);
        loader.start();
    }

    /** Draws an app icon into a small fixed-size bitmap (runs on a worker thread). */
    private static Bitmap toBitmap(Drawable d, int px) {
        if (d == null || px <= 0) return null;
        Bitmap bm = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bm);
        d.setBounds(0, 0, px, px);
        d.draw(c);
        return bm;
    }

    private void loadIcon(final String pkgName) {
        if (destroyed || iconExec == null || pkgName == null) return;
        if (!loadingIcons.add(pkgName)) return;                 // already queued
        try {
            iconExec.execute(new Runnable() {
                @Override public void run() {
                    Bitmap bm = null;
                    try {
                        if (destroyed) return;
                        bm = toBitmap(getPackageManager().getApplicationIcon(pkgName), iconPx);
                    } catch (Throwable ignored) { }
                    final Bitmap result = bm;
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            loadingIcons.remove(pkgName);
                            if (destroyed || isFinishing() || result == null) return;
                            iconCache.put(pkgName, result);
                            applyIcon(pkgName, result);
                        }
                    });
                }
            });
        } catch (Throwable rejected) {
            loadingIcons.remove(pkgName);
        }
    }

    /** Puts a freshly loaded icon into the visible row that is showing that package (if any). */
    private void applyIcon(String pkgName, Bitmap bm) {
        if (listView == null) return;
        for (int i = 0; i < listView.getChildCount(); i++) {
            View child = listView.getChildAt(i);
            Object tag = child == null ? null : child.getTag();
            if (tag instanceof Holder) {
                Holder hh = (Holder) tag;
                if (hh.icon != null && pkgName.equals(hh.icon.getTag())) hh.icon.setImageBitmap(bm);
            }
        }
    }

    @Override protected void onDestroy() {
        destroyed = true;
        // Let go of everything the list holds BEFORE the previous screen resumes (memory + stale views).
        try { if (listView != null) { listView.setOnItemClickListener(null); listView.setAdapter(null); } } catch (Throwable ignored) { }
        try { if (iconExec != null) iconExec.shutdown(); } catch (Throwable ignored) { }
        try { if (iconCache != null) iconCache.evictAll(); } catch (Throwable ignored) { }
        try { visibleApps.clear(); allApps.clear(); } catch (Throwable ignored) { }
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        // Plain cancel: no result, no work, just close.
        choosing = true;
        // [TEMP_LOG_START]
        AppLogger.ui("AppPickerActivity.onBackPressed", "Canceled target selection");
        // [TEMP_LOG_END]
        try { setResult(RESULT_CANCELED); } catch (Throwable ignored) { }
        finish();
    }

    private void filter(String query) {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.US);
        visibleApps.clear();
        for (AppItem item : allApps) {
            if (q.isEmpty() || item.label.toLowerCase(Locale.US).contains(q)
                || item.packageName.toLowerCase(Locale.US).contains(q)) {
                visibleApps.add(item);
            }
        }
        if (countView != null) countView.setText(visibleApps.size() + " applications");
        if (adapter != null) adapter.notifyDataSetChanged();
    }

    private TextView text(String value, float size, int color, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(value);
        tv.setTextSize(size);
        tv.setTextColor(color);
        tv.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        return tv;
    }

    private GradientDrawable rounded(int color, int stroke, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(color);
        gd.setCornerRadius(dp(radiusDp));
        gd.setStroke(dp(1), stroke);
        return gd;
    }

    private void setBg(View v, Drawable d) {
        if (Build.VERSION.SDK_INT >= 16) v.setBackground(d); else v.setBackgroundDrawable(d);
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private static final class AppItem {
        final String packageName, label;
        AppItem(String packageName, String label) {
            this.packageName = packageName; this.label = label;
        }
    }

    private final class AppAdapter extends BaseAdapter {
        private final Context context;
        private final List<AppItem> data;
        AppAdapter(Context context, List<AppItem> data) { this.context = context; this.data = data; }
        @Override public int getCount() { return data.size(); }
        @Override public Object getItem(int position) { return data.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override public View getView(int position, View convertView, android.view.ViewGroup parent) {
            Holder h;
            if (convertView == null) {
                LinearLayout row = new LinearLayout(context);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(14), dp(10), dp(14), dp(10));

                ImageView icon = new ImageView(context);
                icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                row.addView(icon, new LinearLayout.LayoutParams(dp(50), dp(50)));

                LinearLayout names = new LinearLayout(context);
                names.setOrientation(LinearLayout.VERTICAL);
                names.setPadding(dp(12), 0, 0, 0);
                TextView name = text("", 14, CLR_TEXT, true);
                TextView pkg = text("", 10, CLR_TEXT_DIM, false);
                names.addView(name); names.addView(pkg);
                row.addView(names, new LinearLayout.LayoutParams(0, -2, 1f));

                TextView check = text("✓", 22, CLR_RED, true);
                check.setGravity(Gravity.CENTER);
                row.addView(check, new LinearLayout.LayoutParams(dp(38), dp(50)));

                setBg(row, NeonUi.panel(context, 16, false));     // once per row, not on every scroll bind

                h = new Holder(row, icon, name, pkg, check);
                convertView = row;
                convertView.setTag(h);
            } else {
                h = (Holder) convertView.getTag();
            }

            AppItem item = position >= 0 && position < data.size() ? data.get(position) : null;
            if (h.icon != null) {
                String iconPkg = item == null ? null : item.packageName;
                h.icon.setTag(iconPkg);
                Bitmap cachedIcon = (iconPkg == null || iconCache == null) ? null : iconCache.get(iconPkg);
                if (cachedIcon != null) {
                    h.icon.setImageBitmap(cachedIcon);
                } else {
                    h.icon.setImageDrawable(null);
                    loadIcon(iconPkg);
                }
            }
            h.name.setText(item == null || item.label == null ? "Unknown application" : item.label);
            h.pkg.setText(item == null || item.packageName == null ? "" : item.packageName);
            h.check.setVisibility(item != null && item.packageName != null && item.packageName.equals(selectedPackage) ? View.VISIBLE : View.INVISIBLE);

            return convertView;
        }
    }

    private static final class Holder {
        final LinearLayout row; final ImageView icon; final TextView name, pkg, check;
        Holder(LinearLayout row, ImageView icon, TextView name, TextView pkg, TextView check) {
            this.row=row; this.icon=icon; this.name=name; this.pkg=pkg; this.check=check;
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) Immersive.hideBars(this);
    }
}
