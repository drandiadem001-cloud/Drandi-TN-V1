package com.signal.network.pro;

import com.signal.network.pro.MainActivity.Immersive;
import com.signal.network.pro.MainActivity.NeonUi;
import android.app.Activity;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.signal.network.pro.net.CoreLinkService;
import com.signal.network.pro.overlay.SignalOverlayService;

/**
 * Blocking gate. While the server still considers the device blocked, no other
 * activity is allowed to replace this screen. Unblocking is confirmed by
 * re-validating the license that was active when the block was detected.
 */
public class BlockedActivity extends Activity {
    private LicensePoller poller;
    private boolean leaving;

    private final LicensePoller.Listener listener = new LicensePoller.Listener() {
        @Override public void onState(LicenseManager.Result result) {
            if (result == null || leaving || isFinishing()) return;

            if (result.state == LicenseManager.State.BLOCKED) {
                RemoteControl.setBanned(BlockedActivity.this, true);
                stopServices();
                return;
            }



            // A successful verification of the previously blocked key is the
            // only condition that clears the block and restores the app.
            if (RemoteControl.isBanned()) return;   // الحظر ما زال قائماً في السيرفر

            if (result.state == LicenseManager.State.VALID) {
                leaving = true;
                // [TEMP_LOG_START]
                AppLogger.event("LICENSE", "BlockedActivity.listener", "Block cleared (VALID) -> MainActivity");
                // [TEMP_LOG_END]
                // Fully clear ALL block state so re-entry into the app is clean
                RemoteControl.setBanned(BlockedActivity.this, false);
                SignalConfig.clearBlockedLicenseKey(BlockedActivity.this);
                SignalConfig.saveKeyValid(BlockedActivity.this, true);
                stopServices();
                Intent i = new Intent(BlockedActivity.this, MainActivity.class);
                i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                startActivity(i);
                overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
                finish();
                return;
            }

            if (result.state == LicenseManager.State.INVALID) {
                leaving = true;
                // [TEMP_LOG_START]
                AppLogger.warn("LICENSE", "BlockedActivity.listener",
                        "Block cleared / key revoked (INVALID) codeEntry=" + result.codeEntryEnabled);
                // [TEMP_LOG_END]
                // Key no longer valid means the block is also lifted (key was revoked)
                RemoteControl.setBanned(BlockedActivity.this, false);
                SignalConfig.clearBlockedLicenseKey(BlockedActivity.this);
                SignalConfig.saveKeyValid(BlockedActivity.this, false);
                stopServices();
                // If the server has also disabled key entry, the key screen must
                // remain hidden. Otherwise return to the normal key screen.
                if (result.codeEntryEnabled) {
                    startActivity(new Intent(BlockedActivity.this, KeyActivity.class));
                } else {
                    startActivity(new Intent(BlockedActivity.this, MainActivity.class));
                }
                overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
                finish();
            }
            // NETWORK_ERROR/UNKNOWN: stay on the blocking screen. This prevents
            // a transient network failure from accidentally opening Main/Key.
        }
    };

    private static final int BG = 0xFF030001;
    private static final int SURFACE = 0xFF150405;
    private static final int RED = 0xFFE1020F;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        fullscreen();
        stopServices();
        setContentView(NeonUi.page(this, buildUi()));
        // [TEMP_LOG_START]
        AppLogger.warn("LICENSE", "BlockedActivity.onCreate", "Blocked gate displayed");
        // [TEMP_LOG_END]
        poller = new LicensePoller(this, listener, true);
        poller.start();
    }

    private void fullscreen() {
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                             WindowManager.LayoutParams.FLAG_FULLSCREEN);
        Immersive.apply(this);
        if (Build.VERSION.SDK_INT >= 19) {
            getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            if (getWindow().getInsetsController() != null) {
                getWindow().getInsetsController().hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
            }
        }
    }

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(0x00000000);
        root.setPadding(dp(28), dp(28), dp(28), dp(28));

        ImageView icon = new ImageView(this);
        icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        icon.setPadding(dp(10), dp(10), dp(10), dp(10));
        GradientDrawable ig = new GradientDrawable();
        ig.setShape(GradientDrawable.OVAL); ig.setColor(SURFACE); ig.setStroke(dp(2), RED);
        icon.setBackground(ig);
        int rid = getResources().getIdentifier("app_icon", "drawable", getPackageName());
        if (rid != 0) icon.setImageResource(rid);
        root.addView(icon, lp(118,118,0,0,0,26));

        TextView title = new TextView(this);
        final String lang = SignalConfig.getLanguage(this);
        title.setText(tr(lang, "You have been blocked", "تم حظرك", "Vous avez été bloqué", "आपको ब्लॉक कर दिया गया है"));
        title.setTextColor(RED); title.setTextSize(32);
        title.setTypeface(Typeface.DEFAULT_BOLD); title.setGravity(Gravity.CENTER);
        root.addView(title, lp(-1,-2,0,0,0,10));

        TextView sub = new TextView(this);
        sub.setText(tr(lang, "The app cannot be used right now.", "لا يمكن استخدام التطبيق حاليًا.",
                "L'application ne peut pas être utilisée pour le moment.", "अभी ऐप का उपयोग नहीं किया जा सकता।"));
        sub.setTextColor(0xFFE8CACA); sub.setTextSize(15); sub.setGravity(Gravity.CENTER);
        root.addView(sub, lp(-1,-2,0,0,0,24));
        return root;
    }

    private static String tr(String lang, String en, String ar, String fr, String hi) {
        if (SignalConfig.LANG_AR.equals(lang)) return ar;
        if (SignalConfig.LANG_FR.equals(lang)) return fr;
        if (SignalConfig.LANG_HI.equals(lang)) return hi;
        return en;
    }

    private void stopServices() {
        try { CoreLinkService.requestStop(); } catch (Exception ignored) {}
        try { stopService(new Intent(this, CoreLinkService.class)); } catch (Exception ignored) {}
        try { stopService(new Intent(this, SignalOverlayService.class)); } catch (Exception ignored) {}
    }

    private LinearLayout.LayoutParams lp(int w,int h,int l,int t,int r,int b){
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(w<0?w:dp(w),h<0?h:dp(h));
        p.gravity=Gravity.CENTER_HORIZONTAL; p.setMargins(dp(l),dp(t),dp(r),dp(b)); return p;
    }

    @Override protected void onResume() {
        super.onResume();
        if (!leaving && poller != null) poller.start();
    }

    @Override public void onBackPressed() {
        // Do not allow Back to expose the key/main screen while blocked.
    }

    @Override protected void onDestroy() {
        if (poller != null) poller.destroy();
        stopServices();
        super.onDestroy();
    }

    private int dp(int v){ return Math.round(v*getResources().getDisplayMetrics().density); }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) Immersive.hideBars(this);
    }
}
