package com.signal.network.pro;

import android.app.Activity;
import android.app.Dialog;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Temporary diagnostic log viewer dialog with category filtering and .txt export.
 */
public final class LogViewerDialog {

    public static final int REQ_EXPORT_LOG = 1099;

    private static String pendingExportReport = null;

    private LogViewerDialog() {}

    public static void show(final Activity activity) {
        if (activity == null || activity.isFinishing()) return;

        final Dialog dialog = new Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        final int[] currentFilter = new int[]{AppLogger.FILTER_ALL};
        final Handler uiHandler = new Handler(Looper.getMainLooper());

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF060203);
        int pad = dp(activity, 14);
        root.setPadding(pad, dp(activity, 28), pad, pad);

        // Top bar: title + Close
        LinearLayout topBar = new LinearLayout(activity);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(activity);
        title.setText(tr(activity, "Diagnostic & Packet Log", "سجل التشخيص والحزم", "Journal Paquets & Erreurs", "निदान और पैकेट लॉग"));
        title.setTextColor(0xFFFF2A2A);
        title.setTextSize(17f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        topBar.addView(title);

        TextView btnClose = makeButton(activity, tr(activity, "Close", "إغلاق", "Fermer", "बंद करें"), false);
        btnClose.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { dialog.dismiss(); }
        });
        topBar.addView(btnClose);
        root.addView(topBar);

        // Live stats bar
        final TextView statsView = new TextView(activity);
        statsView.setTextColor(0xFFD6B8B8);
        statsView.setTextSize(11f);
        statsView.setTypeface(Typeface.MONOSPACE);
        LinearLayout.LayoutParams statsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        statsLp.setMargins(0, dp(activity, 8), 0, dp(activity, 8));
        statsView.setLayoutParams(statsLp);
        root.addView(statsView);

        // Filter row
        HorizontalScrollView filterScroll = new HorizontalScrollView(activity);
        filterScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout filterRow = new LinearLayout(activity);
        filterRow.setOrientation(LinearLayout.HORIZONTAL);

        final TextView[] filterBtns = new TextView[6];
        String[] filterLabels = new String[]{
            tr(activity, "All", "الكل", "Tout", "सभी"),
            tr(activity, "Errors", "الأخطاء", "Erreurs", "त्रुटियाँ"),
            tr(activity, "Features#", "الميزات#", "Fonctions#", "फ़ीचर#"),
            tr(activity, "Modified", "المعدّلة", "Modifiés", "संशोधित"),
            tr(activity, "Packets", "الحزم", "Paquets", "पैकेट"),
            tr(activity, "App/Net", "التطبيق", "App/Rés", "ऐप/नेट")
        };
        final int[] filterValues = new int[]{
            AppLogger.FILTER_ALL, AppLogger.FILTER_ERRORS, AppLogger.FILTER_FEATURES,
            AppLogger.FILTER_MODIFIED, AppLogger.FILTER_PACKETS, AppLogger.FILTER_APP_NET
        };

        // Log text output inside scroll
        final ScrollView logScroll = new ScrollView(activity);
        logScroll.setBackground(panelBg(activity, 0xFF0D0405, 0xFF451215, 10));
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        scrollLp.setMargins(0, dp(activity, 8), 0, dp(activity, 10));
        logScroll.setLayoutParams(scrollLp);

        final TextView logText = new TextView(activity);
        logText.setTextColor(0xFFECE3E3);
        logText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        logText.setTypeface(Typeface.MONOSPACE);
        logText.setTextIsSelectable(true);
        int textPad = dp(activity, 10);
        logText.setPadding(textPad, textPad, textPad, textPad);
        logScroll.addView(logText);

        final java.util.concurrent.ExecutorService bgExec = java.util.concurrent.Executors.newSingleThreadExecutor();
        final java.util.concurrent.atomic.AtomicInteger refreshGen = new java.util.concurrent.atomic.AtomicInteger(0);
        final String[] lastRendered = new String[]{""};
        final String emptyMsg = tr(activity,
                "No log entries recorded yet for this filter.",
                "لا توجد سجلات مسجلة بعد لهذا التصنيف.",
                "Aucune entrée enregistrée pour ce filtre.",
                "इस फ़िल्टर के लिए अभी कोई लॉग नहीं है।");

        final Runnable refreshLog = new Runnable() {
            @Override public void run() {
                String stats = AppLogger.featureSummaryLine()
                        + "\nOUT:" + AppLogger.udpOutPass.get()
                        + " | IN:" + AppLogger.udpInPass.get()
                        + " | TCP:" + (AppLogger.tcpEvents.get() + AppLogger.tcpDataPkts.get())
                        + " | MOD:" + AppLogger.modifiedPackets.get()
                        + " | DRP:" + AppLogger.pktDropped.get()
                        + " | FRZ:" + AppLogger.freezeHeld.get()
                        + " | GHO:" + AppLogger.ghostDropped.get()
                        + " | TEL:" + AppLogger.teleportRecorded.get() + "/" + AppLogger.teleportReplayedHops.get()
                        + " | UI:" + AppLogger.uiActions.get()
                        + " | ERR:" + AppLogger.errorCount.get();
                statsView.setText(stats);

                final int filterVal = currentFilter[0];
                final int gen = refreshGen.incrementAndGet();
                try {
                    bgExec.execute(new Runnable() {
                        @Override public void run() {
                            final String raw = AppLogger.getFilteredMemoryLog(filterVal, 350);
                            final String display = raw.isEmpty() ? emptyMsg : raw;
                            uiHandler.post(new Runnable() {
                                @Override public void run() {
                                    if (!dialog.isShowing() || activity.isFinishing() || gen != refreshGen.get()) return;
                                    if (!display.equals(lastRendered[0])) {
                                        lastRendered[0] = display;
                                        logText.setText(display);
                                        logScroll.post(new Runnable() {
                                            @Override public void run() { logScroll.fullScroll(View.FOCUS_DOWN); }
                                        });
                                    }
                                }
                            });
                        }
                    });
                } catch (Throwable ignored) {}
            }
        };

        for (int i = 0; i < filterBtns.length; i++) {
            final int idx = i;
            TextView fb = makeButton(activity, filterLabels[i], i == 0);
            LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            flp.setMargins(0, 0, dp(activity, 6), 0);
            fb.setLayoutParams(flp);
            fb.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    currentFilter[0] = filterValues[idx];
                    for (int j = 0; j < filterBtns.length; j++) {
                        styleButton(activity, filterBtns[j], j == idx);
                    }
                    refreshLog.run();
                }
            });
            filterBtns[i] = fb;
            filterRow.addView(fb);
        }
        filterScroll.addView(filterRow);
        root.addView(filterScroll);
        root.addView(logScroll);

        // Bottom actions: Refresh | Clear | Download TXT
        LinearLayout bottomRow = new LinearLayout(activity);
        bottomRow.setOrientation(LinearLayout.HORIZONTAL);
        bottomRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView btnRefresh = makeButton(activity, tr(activity, "Refresh", "تحديث", "Actualiser", "रीफ़्रेश"), false);
        LinearLayout.LayoutParams blp1 = new LinearLayout.LayoutParams(0, dp(activity, 46), 1f);
        blp1.setMargins(0, 0, dp(activity, 6), 0);
        btnRefresh.setLayoutParams(blp1);
        btnRefresh.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { refreshLog.run(); }
        });

        TextView btnClear = makeButton(activity, tr(activity, "Clear", "مسح", "Effacer", "साफ़ करें"), false);
        LinearLayout.LayoutParams blp2 = new LinearLayout.LayoutParams(0, dp(activity, 46), 1f);
        blp2.setMargins(0, 0, dp(activity, 6), 0);
        btnClear.setLayoutParams(blp2);
        btnClear.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                AppLogger.clear(activity);
                lastRendered[0] = "";
                refreshLog.run();
            }
        });

        TextView btnDownload = makeButton(activity, tr(activity, "Download TXT", "تحميل TXT", "Télécharger TXT", "TXT डाउनलोड"), true);
        LinearLayout.LayoutParams blp3 = new LinearLayout.LayoutParams(0, dp(activity, 46), 1.4f);
        btnDownload.setLayoutParams(blp3);
        btnDownload.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                exportTxt(activity);
            }
        });

        bottomRow.addView(btnRefresh);
        bottomRow.addView(btnClear);
        bottomRow.addView(btnDownload);
        root.addView(bottomRow);

        final Runnable autoTicker = new Runnable() {
            @Override public void run() {
                if (!dialog.isShowing() || activity.isFinishing()) return;
                refreshLog.run();
                uiHandler.postDelayed(this, 1200L);
            }
        };

        dialog.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
            @Override public void onDismiss(android.content.DialogInterface d) {
                uiHandler.removeCallbacks(autoTicker);
                refreshGen.incrementAndGet();
                bgExec.shutdownNow();
            }
        });

        dialog.setContentView(root);
        try {
            Window w = dialog.getWindow();
            if (w != null) {
                w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
            }
        } catch (Throwable ignored) {}
        dialog.show();
        uiHandler.post(autoTicker);
    }

    public static void exportTxt(final Activity activity) {
        new Thread(new Runnable() {
            @Override public void run() {
                final String report = AppLogger.buildFullReport(activity);
                final String fileName = "DrandiTN_Log_"
                        + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date())
                        + ".txt";

                if (Build.VERSION.SDK_INT >= 29) {
                    try {
                        ContentValues cv = new ContentValues();
                        cv.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
                        cv.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
                        cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                        ContentResolver cr = activity.getContentResolver();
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
                                activity.runOnUiThread(new Runnable() {
                                    @Override public void run() {
                                        Toast.makeText(activity,
                                                tr(activity,
                                                        "Saved to Downloads: " + fileName,
                                                        "تم التحميل في التنزيلات: " + fileName,
                                                        "Enregistré dans Téléchargements : " + fileName,
                                                        "डाउनलोड में सहेजा गया: " + fileName),
                                                Toast.LENGTH_LONG).show();
                                    }
                                });
                                return;
                            }
                        }
                    } catch (Throwable t) {
                        AppLogger.error("APP", "LogViewerDialog.exportTxt", "MediaStore Downloads export failed, falling back to document picker", t);
                    }
                }

                // Fallback (API < 29 or MediaStore unavailable): zero-permission SAF CreateDocument
                pendingExportReport = report;
                activity.runOnUiThread(new Runnable() {
                    @Override public void run() {
                        try {
                            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                            intent.addCategory(Intent.CATEGORY_OPENABLE);
                            intent.setType("text/plain");
                            intent.putExtra(Intent.EXTRA_TITLE, fileName);
                            activity.startActivityForResult(intent, REQ_EXPORT_LOG);
                        } catch (Throwable t) {
                            AppLogger.error("APP", "LogViewerDialog.exportTxt", "ACTION_CREATE_DOCUMENT failed", t);
                            Toast.makeText(activity,
                                    tr(activity, "Could not save log file", "تعذر حفظ ملف السجل", "Impossible d'enregistrer le journal", "लॉग फ़ाइल सहेजी नहीं जा सकी"),
                                    Toast.LENGTH_SHORT).show();
                        }
                    }
                });
            }
        }, "CoreLink-log-export").start();
    }

    public static void handleCreateDocumentResult(final Activity activity, int resultCode, Intent data) {
        final String content = pendingExportReport;
        pendingExportReport = null;
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null || content == null) return;
        final Uri uri = data.getData();
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    OutputStream os = activity.getContentResolver().openOutputStream(uri);
                    if (os != null) {
                        try {
                            os.write(content.getBytes(StandardCharsets.UTF_8));
                            os.flush();
                        } finally {
                            os.close();
                        }
                        activity.runOnUiThread(new Runnable() {
                            @Override public void run() {
                                Toast.makeText(activity,
                                        tr(activity, "Log TXT exported", "تم حفظ ملف السجل TXT", "Journal TXT exporté", "लॉग TXT निर्यात किया गया"),
                                        Toast.LENGTH_LONG).show();
                            }
                        });
                    }
                } catch (Throwable t) {
                    AppLogger.error("APP", "LogViewerDialog.handleCreateDocumentResult", "Failed writing exported TXT", t);
                }
            }
        }, "CoreLink-log-saf").start();
    }

    private static TextView makeButton(Activity a, String label, boolean strong) {
        TextView tv = new TextView(a);
        tv.setText(label);
        tv.setGravity(Gravity.CENTER);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextSize(12.5f);
        int h = dp(a, 12), v = dp(a, 8);
        tv.setPadding(h, v, h, v);
        tv.setMinHeight(dp(a, 40));
        styleButton(a, tv, strong);
        return tv;
    }

    private static void styleButton(Activity a, TextView tv, boolean strong) {
        if (tv == null) return;
        if (strong) {
            tv.setTextColor(Color.WHITE);
            tv.setBackground(panelBg(a, 0xFFB8000B, 0xFFFF5252, 8));
        } else {
            tv.setTextColor(0xFFEBDADA);
            tv.setBackground(panelBg(a, 0xFF1F0709, 0xFF6B1E23, 8));
        }
    }

    private static GradientDrawable panelBg(Activity a, int fill, int stroke, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fill);
        gd.setStroke(dp(a, 1), stroke);
        gd.setCornerRadius(dp(a, radiusDp));
        return gd;
    }

    private static int dp(Activity a, int v) {
        return Math.round(v * a.getResources().getDisplayMetrics().density);
    }

    private static String tr(Activity a, String en, String ar, String fr, String hi) {
        String l = SignalConfig.getLanguage(a);
        if (SignalConfig.LANG_AR.equals(l)) return ar;
        if (SignalConfig.LANG_FR.equals(l)) return fr;
        if (SignalConfig.LANG_HI.equals(l)) return hi;
        return en;
    }
}
