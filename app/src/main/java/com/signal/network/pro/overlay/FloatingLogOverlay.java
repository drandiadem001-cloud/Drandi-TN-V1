package com.signal.network.pro.overlay;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import com.signal.network.pro.AppLogger;
import com.signal.network.pro.SignalConfig;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * [TEMP_LOG] Temporary floating log button & expandable wide compact floating diagnostic window.
 * Matches the visual style of SignalOverlayService buttons and collapses cleanly back to the button.
 */
public final class FloatingLogOverlay {

    private static final int CLR_INACTIVE = 0xFF1A0A0A;

    private final Context ctx;
    private final WindowManager wm;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private LogFabView fabView;
    private WindowManager.LayoutParams fabLp;

    private LinearLayout panelRoot;
    private WindowManager.LayoutParams panelLp;
    private TextView tvTelemetry;
    private TextView tvErrorBanner;
    private TextView tvPauseBtn;
    private ListView listView;
    private LogListAdapter adapter;
    private final TextView[] filterButtons = new TextView[6];

    private int currentFilter = AppLogger.FILTER_ALL;
    private boolean expanded = false;
    private boolean paused = false;
    private boolean hidden = false;
    private boolean antiCapture = false;

    private int cfgSize = 70;
    private int cfgAlpha = 80;
    private int cfgDesignAlpha = 100;
    private int cfgShape = 25;

    private boolean refreshScheduled = false;
    private long lastErrorSeen = -1L;
    private final java.util.concurrent.ExecutorService bgExec =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private final java.util.concurrent.atomic.AtomicInteger refreshGen =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private final java.util.concurrent.ExecutorService bgExec =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private final java.util.concurrent.atomic.AtomicInteger refreshGen =
            new java.util.concurrent.atomic.AtomicInteger(0);

    private final AppLogger.LogListener logListener = new AppLogger.LogListener() {
        @Override public void onNewLog(AppLogger.LogEntry entry) {
            scheduleRefresh();
        }
    };

    private final Runnable refreshRunnable = new Runnable() {
        @Override public void run() {
            refreshScheduled = false;
            refreshNow();
        }
    };

    public FloatingLogOverlay(Context ctx, WindowManager wm) {
        this.ctx = ctx;
        this.wm = wm;
    }

    public void syncConfig(int size, int alpha, int designAlpha, int shape, boolean antiCap, boolean hide) {
        this.cfgSize = size;
        this.cfgAlpha = alpha;
        this.cfgDesignAlpha = designAlpha;
        this.cfgShape = shape;
        this.antiCapture = antiCap;
        this.hidden = hide;

        if (fabView == null && !expanded) {
            attachFab();
        }
        styleFab();
        updateVisibility();
    }

    public void setHidden(boolean hide) {
        this.hidden = hide;
        updateVisibility();
    }

    public void destroy() {
        ui.removeCallbacks(refreshRunnable);
        refreshGen.incrementAndGet();
        bgExec.shutdownNow();
        AppLogger.removeListener(logListener);
        detachPanel(false);
        detachFab();
    }

    private void scheduleRefresh() {
        if (refreshScheduled) return;
        refreshScheduled = true;
        ui.postDelayed(refreshRunnable, 220L);
    }

    private void refreshNow() {
        long errs = AppLogger.errorCount.get();
        if (fabView != null && errs != lastErrorSeen) {
            lastErrorSeen = errs;
            fabView.setErrorCount(errs);
            styleFab();
        }
        if (!expanded || panelRoot == null) return;

        if (tvTelemetry != null) {
            String t = AppLogger.featureSummaryLine()
                    + " | MOD:" + AppLogger.modifiedPackets.get()
                    + " | OUT:" + AppLogger.udpOutPass.get()
                    + " | IN:" + AppLogger.udpInPass.get()
                    + " | TCP:" + (AppLogger.tcpEvents.get() + AppLogger.tcpDataPkts.get())
                    + " | DRP:" + AppLogger.pktDropped.get()
                    + " | UI:" + AppLogger.uiActions.get()
                    + " | ERR:" + errs
                    + " | WRN:" + AppLogger.warnCount.get();
            tvTelemetry.setText(t);
        }

        if (tvErrorBanner != null) {
            String errSum = AppLogger.getLastErrorSummary();
            if (!errSum.isEmpty()) {
                tvErrorBanner.setVisibility(View.VISIBLE);
                tvErrorBanner.setText("ERR(" + errs + "): " + errSum);
            } else {
                tvErrorBanner.setVisibility(View.GONE);
            }
        }

        if (!paused && adapter != null) {
            final int filterSnap = currentFilter;
            final int gen = refreshGen.incrementAndGet();
            try {
                bgExec.execute(new Runnable() {
                    @Override public void run() {
                        final List<AppLogger.LogEntry> entries = AppLogger.getFilteredEntries(filterSnap, 350);
                        ui.post(new Runnable() {
                            @Override public void run() {
                                if (!expanded || panelRoot == null || paused || adapter == null || gen != refreshGen.get()) return;
                                adapter.setItems(entries);
                                if (!entries.isEmpty() && listView != null) {
                                    listView.setSelection(entries.size() - 1);
                                }
                            }
                        });
                    }
                });
            } catch (Throwable ignored) {}
        }
    }

    // ── Collapsed Floating Log Button ──────────────────────────────────────

    private void attachFab() {
        if (fabView != null || wm == null) return;
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        int sz = dp(cfgSize);
        int defX = Math.max(12, dm.widthPixels - sz - dp(16));
        int defY = Math.max(80, dm.heightPixels / 3);
        int x = clamp(SignalConfig.getLogBtnX(ctx, defX), 0, Math.max(0, dm.widthPixels - sz));
        int y = clamp(SignalConfig.getLogBtnY(ctx, defY), 0, Math.max(0, dm.heightPixels - sz));

        fabView = new LogFabView(ctx);
        fabView.setContentDescription(tr("Floating Log", "السجل العائم", "Journal flottant", "फ़्लोटिंग लॉग"));
        fabView.setErrorCount(AppLogger.errorCount.get());

        int winType = Build.VERSION.SDK_INT >= 26
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        fabLp = new WindowManager.LayoutParams(
                sz, sz, winType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        fabLp.gravity = Gravity.TOP | Gravity.START;
        fabLp.x = x;
        fabLp.y = y;

        fabView.setOnTouchListener(new DragTapListener(fabView, fabLp, true, new Runnable() {
            @Override public void run() { openPanel(); }
        }));
        fabView.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) { AntiCaptureHelper.apply(v, antiCapture); }
            @Override public void onViewDetachedFromWindow(View v) {}
        });

        try {
            wm.addView(fabView, fabLp);
            AntiCaptureHelper.apply(fabView, antiCapture);
            AppLogger.addListener(logListener);
        } catch (Throwable t) {
            AppLogger.error("OVERLAY", "FloatingLogOverlay.attachFab", "Failed adding floating log button", t);
            fabView = null;
            fabLp = null;
        }
    }

    private void detachFab() {
        if (fabView == null) return;
        try {
            if (fabLp != null) SignalConfig.saveLogBtnPos(ctx, fabLp.x, fabLp.y);
            wm.removeView(fabView);
        } catch (Throwable ignored) {}
        fabView = null;
        fabLp = null;
    }

    private void styleFab() {
        if (fabView == null || fabLp == null) return;
        float bgA = Math.max(0.10f, Math.min(1f, cfgAlpha / 100f));
        float designA = Math.max(0.10f, Math.min(1f, cfgDesignAlpha / 100f));
        boolean hasErr = AppLogger.errorCount.get() > 0;

        GradientDrawable gd = new GradientDrawable();
        if (cfgShape == 0) {
            gd.setShape(GradientDrawable.OVAL);
        } else if (cfgShape >= 100) {
            gd.setShape(GradientDrawable.RECTANGLE);
            gd.setCornerRadius(0f);
        } else {
            gd.setShape(GradientDrawable.RECTANGLE);
            gd.setCornerRadius(dp((int) SignalConfig.shapeToCornerDp(cfgShape, cfgSize)));
        }
        if (hasErr) {
            gd.setGradientType(GradientDrawable.RADIAL_GRADIENT);
            gd.setGradientRadius(Math.max(1, dp(cfgSize)) * 0.62f);
            gd.setColors(new int[]{withAlpha(CLR_INACTIVE, bgA), withAlpha(CLR_INACTIVE, bgA), withAlpha(0xFF8A0A14, bgA)});
        } else {
            gd.setColor(withAlpha(CLR_INACTIVE, bgA));
        }
        gd.setStroke(dp(2), withAlpha(hasErr ? 0xFFFF2A2A : 0xFF881118, designA));
        if (Build.VERSION.SDK_INT >= 16) fabView.setBackground(gd);
        else fabView.setBackgroundDrawable(gd);
        fabView.setDesignAlpha(designA);

        int sz = dp(cfgSize);
        if (fabLp.width != sz || fabLp.height != sz) {
            fabLp.width = sz;
            fabLp.height = sz;
            try { wm.updateViewLayout(fabView, fabLp); } catch (Throwable ignored) {}
        }
        AntiCaptureHelper.apply(fabView, antiCapture);
    }

    // ── Expanded Wide Compact Floating Panel ───────────────────────────────

    private void openPanel() {
        if (expanded || wm == null) return;
        detachFab();
        expanded = true;
        attachPanel();
        refreshNow();
    }

    private void closePanelToButton() {
        if (!expanded) return;
        expanded = false;
        detachPanel(true);
        attachFab();
        styleFab();
        updateVisibility();
    }

    private void attachPanel() {
        if (panelRoot != null) return;
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        int panelW = Math.min(dp(540), Math.round(dm.widthPixels * 0.92f));
        int panelH = Math.max(dp(250), Math.min(dp(420), Math.round(dm.heightPixels * 0.45f)));

        int defX = Math.max(0, (dm.widthPixels - panelW) / 2);
        int defY = dp(42);
        int x = clamp(SignalConfig.getLogWinX(ctx, defX), 0, Math.max(0, dm.widthPixels - panelW));
        int y = clamp(SignalConfig.getLogWinY(ctx, defY), 0, Math.max(0, dm.heightPixels - panelH));

        panelRoot = new LinearLayout(ctx);
        panelRoot.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF2090203);
        bg.setStroke(dp(1) + 1, 0xFFD91E2A);
        bg.setCornerRadius(dp(12));
        if (Build.VERSION.SDK_INT >= 16) panelRoot.setBackground(bg);
        else panelRoot.setBackgroundDrawable(bg);
        int p = dp(8);
        panelRoot.setPadding(p, p, p, p);

        int winType = Build.VERSION.SDK_INT >= 26
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        panelLp = new WindowManager.LayoutParams(
                panelW, panelH, winType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        panelLp.gravity = Gravity.TOP | Gravity.START;
        panelLp.x = x;
        panelLp.y = y;

        // 1. Draggable header bar with title + Close (collapse back to floating button)
        LinearLayout header = new LinearLayout(ctx);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(4), dp(2), dp(2), dp(6));

        TextView dragTitle = new TextView(ctx);
        dragTitle.setText("≡  " + tr("DEEP LOG", "السجل العميق", "JOURNAL", "डीप लॉग"));
        dragTitle.setTextColor(0xFFFF3B47);
        dragTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        dragTitle.setTypeface(Typeface.DEFAULT_BOLD);
        dragTitle.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(dragTitle);

        TextView btnCollapse = makeChip(tr("✕ Close", "✕ إغلاق", "✕ Fermer", "✕ बंद"), true);
        btnCollapse.setMinWidth(dp(64));
        btnCollapse.setMinHeight(dp(30));
        btnCollapse.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { closePanelToButton(); }
        });
        header.addView(btnCollapse);

        header.setOnTouchListener(new DragTapListener(panelRoot, panelLp, false, null));
        panelRoot.addView(header);

        // 2. Live feature run-numbers & counters bar
        tvTelemetry = new TextView(ctx);
        tvTelemetry.setTextColor(0xFFE5CFCF);
        tvTelemetry.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        tvTelemetry.setTypeface(Typeface.MONOSPACE);
        tvTelemetry.setSingleLine(true);
        tvTelemetry.setEllipsize(TextUtils.TruncateAt.MARQUEE);
        tvTelemetry.setPadding(dp(4), 0, dp(4), dp(4));
        panelRoot.addView(tvTelemetry);

        // 3. Instant Error Strip (tap jumps directly to Errors tab)
        tvErrorBanner = new TextView(ctx);
        tvErrorBanner.setTextColor(0xFFFFFFFF);
        tvErrorBanner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        tvErrorBanner.setTypeface(Typeface.MONOSPACE);
        tvErrorBanner.setSingleLine(true);
        tvErrorBanner.setEllipsize(TextUtils.TruncateAt.END);
        tvErrorBanner.setBackground(boxBg(0xAA8E000A, 0xFFFF5252, 6));
        tvErrorBanner.setPadding(dp(6), dp(3), dp(6), dp(3));
        LinearLayout.LayoutParams ebLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ebLp.setMargins(0, 0, 0, dp(5));
        tvErrorBanner.setLayoutParams(ebLp);
        tvErrorBanner.setVisibility(View.GONE);
        tvErrorBanner.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { selectFilter(AppLogger.FILTER_ERRORS, 1); }
        });
        panelRoot.addView(tvErrorBanner);

        // 4. Filter tabs row
        HorizontalScrollView filterScroll = new HorizontalScrollView(ctx);
        filterScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout filterRow = new LinearLayout(ctx);
        filterRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] labels = new String[]{
            tr("All", "الكل", "Tout", "सभी"),
            tr("Errors", "الأخطاء", "Erreurs", "त्रुटियाँ"),
            tr("Features#", "الميزات#", "Fonctions#", "फ़ीचर#"),
            tr("Modified", "المعدّلة", "Modifiés", "संशोधित"),
            tr("Packets", "الحزم", "Paquets", "पैकेट"),
            tr("App/Net", "التطبيق", "App/Rés", "ऐप/नेट")
        };
        final int[] vals = new int[]{
            AppLogger.FILTER_ALL, AppLogger.FILTER_ERRORS, AppLogger.FILTER_FEATURES,
            AppLogger.FILTER_MODIFIED, AppLogger.FILTER_PACKETS, AppLogger.FILTER_APP_NET
        };
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            final int val = vals[i];
            boolean sel = (val == currentFilter);
            TextView tab = makeChip(labels[i], sel);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            tlp.setMargins(0, 0, dp(5), 0);
            tab.setLayoutParams(tlp);
            tab.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { selectFilter(val, idx); }
            });
            filterButtons[i] = tab;
            filterRow.addView(tab);
        }
        filterScroll.addView(filterRow);
        LinearLayout.LayoutParams fsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        fsLp.setMargins(0, 0, 0, dp(5));
        filterScroll.setLayoutParams(fsLp);
        panelRoot.addView(filterScroll);

        // 5. Log list area
        listView = new ListView(ctx);
        listView.setBackground(boxBg(0xFF0E0405, 0xFF4F151A, 8));
        listView.setDivider(null);
        listView.setDividerHeight(0);
        listView.setPadding(dp(4), dp(4), dp(4), dp(4));
        adapter = new LogListAdapter();
        listView.setAdapter(adapter);
        listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override public void onItemClick(AdapterView<?> parent, View view, int pos, long id) {
                AppLogger.LogEntry item = adapter.getItem(pos);
                if (item != null) copyToClipboard(item.line);
            }
        });
        LinearLayout.LayoutParams lvLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        lvLp.setMargins(0, 0, 0, dp(5));
        listView.setLayoutParams(lvLp);
        panelRoot.addView(listView);

        // 6. Bottom action row: Pause/Live | Clear | Export TXT
        LinearLayout bottom = new LinearLayout(ctx);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        bottom.setGravity(Gravity.CENTER_VERTICAL);

        tvPauseBtn = makeChip(paused ? tr("Resume", "استئناف", "Reprendre", "जारी") : tr("Pause", "إيقاف مؤقت", "Pause", "रोकें"), !paused);
        LinearLayout.LayoutParams blp1 = new LinearLayout.LayoutParams(0, dp(32), 1f);
        blp1.setMargins(0, 0, dp(5), 0);
        tvPauseBtn.setLayoutParams(blp1);
        tvPauseBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                paused = !paused;
                tvPauseBtn.setText(paused ? tr("Resume", "استئناف", "Reprendre", "जारी") : tr("Pause", "إيقاف مؤقت", "Pause", "रोकें"));
                styleChip(tvPauseBtn, !paused);
                if (!paused) refreshNow();
            }
        });

        TextView btnClear = makeChip(tr("Clear", "مسح", "Effacer", "साफ़"), false);
        LinearLayout.LayoutParams blp2 = new LinearLayout.LayoutParams(0, dp(32), 1f);
        blp2.setMargins(0, 0, dp(5), 0);
        btnClear.setLayoutParams(blp2);
        btnClear.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                AppLogger.clear(ctx);
                refreshNow();
            }
        });

        TextView btnExport = makeChip(tr("Save TXT", "حفظ TXT", "Exporter", "सहेजें"), true);
        LinearLayout.LayoutParams blp3 = new LinearLayout.LayoutParams(0, dp(32), 1f);
        btnExport.setLayoutParams(blp3);
        btnExport.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { exportFromOverlay(); }
        });

        bottom.addView(tvPauseBtn);
        bottom.addView(btnClear);
        bottom.addView(btnExport);
        panelRoot.addView(bottom);

        panelRoot.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) { AntiCaptureHelper.apply(v, antiCapture); }
            @Override public void onViewDetachedFromWindow(View v) {}
        });

        try {
            wm.addView(panelRoot, panelLp);
            AntiCaptureHelper.apply(panelRoot, antiCapture);
            AppLogger.addListener(logListener);
        } catch (Throwable t) {
            AppLogger.error("OVERLAY", "FloatingLogOverlay.attachPanel", "Failed adding floating log panel", t);
            panelRoot = null;
            panelLp = null;
            expanded = false;
            attachFab();
        }
    }

    private void detachPanel(boolean savePos) {
        if (panelRoot == null) return;
        try {
            if (savePos && panelLp != null) SignalConfig.saveLogWinPos(ctx, panelLp.x, panelLp.y);
            wm.removeView(panelRoot);
        } catch (Throwable ignored) {}
        panelRoot = null;
        panelLp = null;
        listView = null;
        adapter = null;
        tvTelemetry = null;
        tvErrorBanner = null;
        tvPauseBtn = null;
    }

    private void selectFilter(int filterVal, int btnIdx) {
        currentFilter = filterVal;
        for (int i = 0; i < filterButtons.length; i++) {
            if (filterButtons[i] != null) styleChip(filterButtons[i], i == btnIdx);
        }
        paused = false;
        if (tvPauseBtn != null) {
            tvPauseBtn.setText(tr("Pause", "إيقاف مؤقت", "Pause", "रोकें"));
            styleChip(tvPauseBtn, true);
        }
        refreshNow();
    }

    private void updateVisibility() {
        applyHideToWindow(fabView, fabLp);
        applyHideToWindow(panelRoot, panelLp);
    }

    private void applyHideToWindow(View v, WindowManager.LayoutParams lp) {
        if (v == null || lp == null) return;
        int flags = hidden
                ? (lp.flags | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
                : (lp.flags & ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
        v.setVisibility(hidden ? View.INVISIBLE : View.VISIBLE);
        if (flags != lp.flags) {
            lp.flags = flags;
            try { wm.updateViewLayout(v, lp); } catch (Throwable ignored) {}
        }
    }

    private void copyToClipboard(String text) {
        try {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("drandi_log", text));
                Toast.makeText(ctx, tr("Log line copied", "تم نسخ السطر", "Ligne copiée", "लॉग कॉपी किया गया"), Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable ignored) {}
    }

    private void exportFromOverlay() {
        new Thread(new Runnable() {
            @Override public void run() {
                String report = AppLogger.buildFullReport(ctx);
                final String fileName = "DrandiTN_DeepLog_"
                        + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".txt";
                if (Build.VERSION.SDK_INT >= 29) {
                    try {
                        ContentValues cv = new ContentValues();
                        cv.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
                        cv.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
                        cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                        ContentResolver cr = ctx.getContentResolver();
                        Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                        if (uri != null) {
                            OutputStream os = cr.openOutputStream(uri);
                            if (os != null) {
                                try {
                                    os.write(report.getBytes(StandardCharsets.UTF_8));
                                    os.flush();
                                } finally {
                                    os.close();
                                }
                                showToast(tr("Saved to Downloads: " + fileName,
                                        "تم الحفظ في التنزيلات: " + fileName,
                                        "Enregistré : " + fileName,
                                        "डाउनलोड में सहेजा गया: " + fileName));
                                return;
                            }
                        }
                    } catch (Throwable t) {
                        AppLogger.error("APP", "FloatingLogOverlay.exportFromOverlay", "MediaStore export failed", t);
                    }
                }
                // App-private external downloads fallback (API < 29, zero storage permission required)
                try {
                    File dir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                    if (dir == null) dir = ctx.getFilesDir();
                    if (dir != null && !dir.exists()) dir.mkdirs();
                    File out = new File(dir, fileName);
                    FileOutputStream fos = new FileOutputStream(out);
                    try {
                        fos.write(report.getBytes(StandardCharsets.UTF_8));
                        fos.flush();
                    } finally {
                        fos.close();
                    }
                    showToast(tr("Saved: " + out.getName(), "تم الحفظ: " + out.getName(),
                            "Enregistré : " + out.getName(), "सहेजा गया: " + out.getName()));
                } catch (Throwable t) {
                    AppLogger.error("APP", "FloatingLogOverlay.exportFromOverlay", "Fallback file export failed", t);
                    showToast(tr("Export failed", "فشل حفظ السجل", "Échec export", "निर्यात विफल"));
                }
            }
        }, "CoreLink-float-export").start();
    }

    private void showToast(final String msg) {
        ui.post(new Runnable() {
            @Override public void run() {
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show();
            }
        });
    }

    // ── Adapter & Styling Helpers ──────────────────────────────────────────

    private final class LogListAdapter extends BaseAdapter {
        private List<AppLogger.LogEntry> items = new ArrayList<>();

        void setItems(List<AppLogger.LogEntry> list) {
            this.items = list != null ? list : new ArrayList<AppLogger.LogEntry>();
            notifyDataSetChanged();
        }

        @Override public int getCount() { return items.size(); }
        @Override public AppLogger.LogEntry getItem(int position) { return items.get(position); }
        @Override public long getItemId(int position) { return items.get(position).seq; }

        @Override public View getView(int position, View convertView, ViewGroup parent) {
            TextView tv = (convertView instanceof TextView) ? (TextView) convertView : new TextView(ctx);
            if (convertView == null) {
                tv.setTypeface(Typeface.MONOSPACE);
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
                tv.setPadding(dp(4), dp(2), dp(4), dp(2));
            }
            AppLogger.LogEntry e = items.get(position);
            tv.setText(e.line);
            tv.setTextColor(colorForEntry(e));
            return tv;
        }
    }

    private static int colorForEntry(AppLogger.LogEntry e) {
        if ("ERR".equals(e.level)) return 0xFFFF5252;
        if ("WARN".equals(e.level)) return 0xFFFFB74D;
        if ("PKT_MOD".equals(e.level)) return 0xFFFF79C6;
        if ("FEAT".equals(e.level)) return 0xFF64FFDA;
        if ("PKT_PASS".equals(e.level)) return 0xFFD9D0D0;
        if ("VPN".equals(e.category) || "NET".equals(e.category) || "LIFE".equals(e.category)) return 0xFF80CBC4;
        return 0xFFB0BEC5;
    }

    private TextView makeChip(String label, boolean active) {
        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setGravity(Gravity.CENTER);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        tv.setPadding(dp(9), dp(4), dp(9), dp(4));
        styleChip(tv, active);
        return tv;
    }

    private void styleChip(TextView tv, boolean active) {
        if (tv == null) return;
        if (active) {
            tv.setTextColor(Color.WHITE);
            tv.setBackground(boxBg(0xFFB8000B, 0xFFFF5252, 7));
        } else {
            tv.setTextColor(0xFFEBDADA);
            tv.setBackground(boxBg(0xFF1F0709, 0xFF6B1E23, 7));
        }
    }

    private GradientDrawable boxBg(int fill, int stroke, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fill);
        gd.setStroke(dp(1), stroke);
        gd.setCornerRadius(dp(radiusDp));
        return gd;
    }

    private static int withAlpha(int color, float f) {
        int a = Math.round(((color >>> 24) & 0xFF) * Math.max(0f, Math.min(1f, f)));
        return (a << 24) | (color & 0x00FFFFFF);
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private int dp(int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    private String tr(String en, String ar, String fr, String hi) {
        String l = SignalConfig.getLanguage(ctx);
        if (SignalConfig.LANG_AR.equals(l)) return ar;
        if (SignalConfig.LANG_FR.equals(l)) return fr;
        if (SignalConfig.LANG_HI.equals(l)) return hi;
        return en;
    }

    /** Custom drawn button face matching the app's floating button look. */
    private static final class LogFabView extends View {
        private final Paint txtPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint badgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint badgeTxt = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF box = new RectF();
        private float designAlpha = 1f;
        private long errorCount = 0L;

        LogFabView(Context context) {
            super(context);
            txtPaint.setTextAlign(Paint.Align.CENTER);
            txtPaint.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
            iconPaint.setStyle(Paint.Style.STROKE);
            iconPaint.setStrokeCap(Paint.Cap.ROUND);
            badgePaint.setStyle(Paint.Style.FILL);
            badgePaint.setColor(0xFFFF1A1A);
            badgeTxt.setTextAlign(Paint.Align.CENTER);
            badgeTxt.setTypeface(Typeface.DEFAULT_BOLD);
            badgeTxt.setColor(Color.WHITE);
        }

        void setDesignAlpha(float a) {
            designAlpha = Math.max(0.10f, Math.min(1f, a));
            invalidate();
        }

        void setErrorCount(long count) {
            if (errorCount != count) {
                errorCount = count;
                invalidate();
            }
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            int a = Math.round(255f * designAlpha);
            float side = Math.min(w, h);
            float cx = w / 2f, cy = h / 2f;

            // Terminal/log lines icon
            iconPaint.setColor(withAlpha(errorCount > 0 ? 0xFFFF5252 : 0xFFE53935, designAlpha));
            iconPaint.setStrokeWidth(Math.max(2f, side * 0.055f));
            float bw = side * 0.48f, bh = side * 0.34f;
            box.set(cx - bw / 2f, cy - bh * 0.72f, cx + bw / 2f, cy + bh * 0.28f);
            c.drawRoundRect(box, side * 0.06f, side * 0.06f, iconPaint);
            float lx1 = box.left + bw * 0.20f, lx2 = box.right - bw * 0.20f;
            float ly1 = box.top + bh * 0.34f, ly2 = box.top + bh * 0.66f;
            c.drawLine(lx1, ly1, lx2, ly1, iconPaint);
            c.drawLine(lx1, ly2, lx1 + (lx2 - lx1) * 0.65f, ly2, iconPaint);

            // Label "LOG"
            txtPaint.setColor(withAlpha(0xFFFFFFFF, designAlpha));
            txtPaint.setTextSize(side * 0.21f);
            c.drawText("LOG", cx, cy + side * 0.31f, txtPaint);

            // Live error badge top-right
            if (errorCount > 0) {
                float r = side * 0.16f;
                float bx = w - r - side * 0.08f;
                float by = r + side * 0.08f;
                badgePaint.setAlpha(a);
                c.drawCircle(bx, by, r, badgePaint);
                badgeTxt.setAlpha(a);
                badgeTxt.setTextSize(r * 1.1f);
                Paint.FontMetrics fm = badgeTxt.getFontMetrics();
                String s = errorCount > 99 ? "99+" : String.valueOf(errorCount);
                c.drawText(s, bx, by - (fm.ascent + fm.descent) / 2f, badgeTxt);
            }
        }
    }

    /** Drags window cleanly via Choreographer or fires tap action if stationary. */
    private final class DragTapListener implements View.OnTouchListener {
        private final View target;
        private final WindowManager.LayoutParams lp;
        private final boolean saveAsBtn;
        private final Runnable onTap;
        private final int slop;
        private float downX, downY;
        private int startX, startY;
        private boolean moved;

        DragTapListener(View target, WindowManager.LayoutParams lp, boolean saveAsBtn, Runnable onTap) {
            this.target = target;
            this.lp = lp;
            this.saveAsBtn = saveAsBtn;
            this.onTap = onTap;
            this.slop = Math.max(dp(5), ViewConfiguration.get(ctx).getScaledTouchSlop());
        }

        @Override public boolean onTouch(View v, MotionEvent e) {
            switch (e.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    downX = e.getRawX();
                    downY = e.getRawY();
                    startX = lp.x;
                    startY = lp.y;
                    moved = false;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float dx = e.getRawX() - downX;
                    float dy = e.getRawY() - downY;
                    if (!moved && (Math.abs(dx) > slop || Math.abs(dy) > slop)) {
                        moved = true;
                    }
                    if (moved) {
                        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
                        int maxW = Math.max(0, dm.widthPixels - Math.max(1, target.getWidth()));
                        int maxH = Math.max(0, dm.heightPixels - Math.max(1, target.getHeight()));
                        lp.x = clamp(startX + Math.round(dx), 0, maxW);
                        lp.y = clamp(startY + Math.round(dy), 0, maxH);
                        try { wm.updateViewLayout(target, lp); } catch (Throwable ignored) {}
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    if (moved) {
                        if (saveAsBtn) SignalConfig.saveLogBtnPos(ctx, lp.x, lp.y);
                        else SignalConfig.saveLogWinPos(ctx, lp.x, lp.y);
                    } else if (onTap != null) {
                        onTap.run();
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    return true;
            }
            return false;
        }
    }
}
