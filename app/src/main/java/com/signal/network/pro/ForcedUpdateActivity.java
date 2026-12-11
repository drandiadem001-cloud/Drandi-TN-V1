package com.signal.network.pro;

import com.signal.network.pro.MainActivity.Immersive;
import com.signal.network.pro.MainActivity.NeonUi;
import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;

/** Full-screen blocking update page configured by /api/check-status. */
public final class ForcedUpdateActivity extends Activity {
    private static final int BG = 0xFF030001;
    private static final int SURFACE = 0xFF150405;
    private static final int RED = 0xFFE1020F;
    private static final int TEXT = 0xFFF0D0D0;
    private static final int DIM = 0xFFB08080;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN, WindowManager.LayoutParams.FLAG_FULLSCREEN);
        Immersive.apply(this);
        if (Build.VERSION.SDK_INT >= 19) getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION |
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION |
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        buildPage();
        // [TEMP_LOG_START]
        AppLogger.warn("LICENSE", "ForcedUpdateActivity.onCreate", "Forced update screen displayed");
        // [TEMP_LOG_END]
    }

    private TextView titleView, bodyView, hintView;
    private Button updateBtn;
    private String lang;
    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
    private String shownUrl = null, shownLabel = null, shownMsg = null;
    private final Runnable liveRefresh = new Runnable() {
        @Override public void run() {
            try { refresh(); } catch (Throwable ignored) {}
            ui.postDelayed(this, 250L);
        }
    };

    private static String normalizeUrl(String raw) {
        if (raw == null) return "";
        String u = raw.trim();
        if (u.isEmpty() || "null".equalsIgnoreCase(u)) return "";
        String low = u.toLowerCase(java.util.Locale.US);
        if (low.startsWith("http://") || low.startsWith("https://")) return u;
        if (low.matches("^[a-z][a-z0-9+.-]*:.*") && !low.contains(".")) return u;   // market:// , tg:// ...
        if (low.startsWith("market://") || low.startsWith("tg://") || low.startsWith("intent:")) return u;
        return "https://" + u;                                                      // t.me/xyz أو example.com
    }

    private void buildPage() {
        lang = SignalConfig.getLanguage(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setPadding(dp(28), dp(28), dp(28), dp(28));
        root.setBackgroundColor(0x00000000);

        titleView = new TextView(this);
        titleView.setText(text(lang, "Update required", "التحديث مطلوب", "Mise à jour requise", "अपडेट आवश्यक है"));
        titleView.setTextColor(RED); titleView.setTextSize(25); titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setGravity(Gravity.CENTER);
        root.addView(titleView, new LinearLayout.LayoutParams(-1, -2));

        bodyView = new TextView(this);
        bodyView.setTextColor(TEXT); bodyView.setTextSize(16); bodyView.setGravity(Gravity.CENTER);
        bodyView.setPadding(0, dp(22), 0, dp(26));
        root.addView(bodyView, new LinearLayout.LayoutParams(-1, -2));

        updateBtn = new Button(this);
        updateBtn.setTextSize(15); updateBtn.setTypeface(Typeface.DEFAULT_BOLD);
        updateBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openUpdateLink(); }
        });
        root.addView(updateBtn, new LinearLayout.LayoutParams(-1, dp(54)));

        hintView = new TextView(this);
        hintView.setTextColor(DIM); hintView.setTextSize(12); hintView.setGravity(Gravity.CENTER);
        hintView.setPadding(0, dp(14), 0, 0);
        root.addView(hintView, new LinearLayout.LayoutParams(-1, -2));

        setContentView(NeonUi.page(this, root));
        refresh();
    }

    /** يقرأ آخر ما أرسله السيرفر ويحدّث الشاشة فوراً (الرابط، اسم الزر، الرسالة). */
    private void refresh() {
        String message = SignalConfig.getForceUpdateMessage(this);
        String label = SignalConfig.getForceUpdateButton(this);
        String url = normalizeUrl(SignalConfig.getForceUpdateUrl(this));
        if (message == null || message.trim().isEmpty()) message = text(lang,
                "A required update is available. Update the app to continue.",
                "يتوفر تحديث إجباري للتطبيق. حدّث التطبيق للمتابعة.",
                "Une mise à jour obligatoire est disponible. Mettez l’application à jour pour continuer.",
                "एक आवश्यक अपडेट उपलब्ध है। जारी रखने के लिए ऐप अपडेट करें।");
        if (label == null || label.trim().isEmpty()) label = text(lang,
                "Update now", "تحديث الآن", "Mettre à jour", "अभी अपडेट करें");
        if (message.equals(shownMsg) && label.equals(shownLabel) && url.equals(shownUrl)) return;
        shownMsg = message; shownLabel = label; shownUrl = url;

        bodyView.setText(message);
        updateBtn.setText(label);
        boolean has = !url.isEmpty();
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        if (has) {            // مضيء
            bg.setColor(RED);
            bg.setStroke(dp(2), 0xFFFF8080);
            updateBtn.setTextColor(0xFFFFFFFF);
            updateBtn.setAlpha(1f);
            if (Build.VERSION.SDK_INT >= 21) updateBtn.setElevation(dp(10));
        } else {              // مطفي
            bg.setColor(0xFF2A0709);
            bg.setStroke(dp(1), 0xFF4A1A1C);
            updateBtn.setTextColor(0xFF7A5A5A);
            updateBtn.setAlpha(0.7f);
            if (Build.VERSION.SDK_INT >= 21) updateBtn.setElevation(0f);
        }
        if (Build.VERSION.SDK_INT >= 16) updateBtn.setBackground(bg); else updateBtn.setBackgroundDrawable(bg);
        updateBtn.setEnabled(has);
        if (has) hintView.setVisibility(View.GONE);
        else {
            hintView.setVisibility(View.VISIBLE);
            hintView.setText(text(lang, "The server has not supplied an update link yet.",
                    "لم يرسل السيرفر رابط التحديث بعد.",
                    "Le serveur n’a pas encore fourni de lien de mise à jour.",
                    "सर्वर ने अभी तक अपडेट लिंक नहीं दिया है।"));
        }
    }

    private void openUpdateLink() {
        String url = normalizeUrl(SignalConfig.getForceUpdateUrl(this));   // الرابط الحالي لحظة الضغط
        if (url.isEmpty()) return;
        // [TEMP_LOG_START]
        AppLogger.ui("ForcedUpdateActivity.openUpdateLink", "Opening update url=" + url);
        // [TEMP_LOG_END]
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Throwable first) {
            try {
                Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                Intent ch = Intent.createChooser(i, null);
                ch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(ch);
            } catch (Throwable second) {
                // [TEMP_LOG_START]
                AppLogger.error("UI", "ForcedUpdateActivity.openUpdateLink", "Failed opening update url=" + url, second);
                // [TEMP_LOG_END]
                try { android.widget.Toast.makeText(this, url, android.widget.Toast.LENGTH_LONG).show(); } catch (Throwable ignored) {}
            }
        }
    }

    @Override protected void onResume() {
        super.onResume();
        ui.removeCallbacks(liveRefresh);
        ui.post(liveRefresh);
        try { Heartbeat.pokeNow(this); } catch (Throwable ignored) {}
    }

    @Override protected void onPause() {
        ui.removeCallbacks(liveRefresh);
        super.onPause();
    }

    private String text(String lang, String en, String ar, String fr, String hi) {
        if (SignalConfig.LANG_AR.equals(lang)) return ar;
        if (SignalConfig.LANG_FR.equals(lang)) return fr;
        if (SignalConfig.LANG_HI.equals(lang)) return hi;
        return en;
    }
    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    @Override public void onBackPressed() { /* Required update blocks app use until the server disables the requirement. */ }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) Immersive.hideBars(this);
    }
}
