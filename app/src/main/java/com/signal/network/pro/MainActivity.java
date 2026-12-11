package com.signal.network.pro;

import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.StateListDrawable;
import android.graphics.ColorFilter;
import android.graphics.PixelFormat;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.BroadcastReceiver;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.BitmapShader;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.CornerPathEffect;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import java.util.Locale;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.provider.Settings;
import android.view.Gravity;
import android.view.KeyEvent;
import android.app.Dialog;
import android.content.DialogInterface;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.widget.EditText;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

import com.signal.network.pro.net.CoreLinkService;
import com.signal.network.pro.overlay.HotkeyService;
import com.signal.network.pro.overlay.SignalOverlayService;

public class MainActivity extends Activity {

    private static final int REQ_VPN     = 1001;
    private static final int REQ_OVERLAY = 1002;
    private static final int REQ_APP_PICKER = 1003;

    private static final int CLR_BG       = 0xFF030001;
    private static final int CLR_SURFACE  = 0xFF150405;
    private static final int CLR_SURFACE2 = 0xFF1E0608;
    private static final int CLR_RED      = 0xFFE1020F;
    private static final int CLR_RED_DIM  = 0xFF8A0008;
    private static final int CLR_TEXT     = 0xFFF4F0F0;
    private static final int CLR_TEXT_DIM = 0xFF9A8A8A;
    private static final int CLR_BORDER   = 0xFFE1020F;
    private static final int CLR_ON       = 0xFFFF3333;
    private static final int CLR_OFF      = 0xFF1A0505;

    private String lang;

    private FxViews.GlowButton vpnToggle;
    private FxViews.GlowButton appPickBtn;
    private FxViews.TimerPanel timerPanel;
    private long timerStartMs = 0L;
    private final Handler timerHandler = new Handler();
    private final Runnable timerTick = new Runnable() {
        @Override public void run() {
            updateTimer();
            timerHandler.postDelayed(this, 500);
        }
    };
    /** True when the server timer is being displayed (countdown mode). */
    private boolean serverTimerMode = false;
    private ImageView appIconView;
    private TextView  tvTarget;

    private View    mainPage;
    private View    settingsPage;
    private boolean showingSettings = false;

    private String  targetPkg;
    private boolean vpnActive;
    private boolean awaitingPermission;
    /** When the last permission request was started; a stale request can never block Start. */
    private long    awaitingSince = 0L;
    /** Start was tapped before the server confirmed anything: start automatically once it does. */
    private boolean pendingStart = false;
    private boolean pickerOpening = false;
    private static final long PERMISSION_GUARD_MS = 1500L;
    private static final long PENDING_START_MS    = 6000L;
    private final Runnable pendingStartTimeout = new Runnable() {
        @Override public void run() {
            if (!pendingStart) return;
            pendingStart = false;
            // [TEMP_LOG_START]
            AppLogger.warn("NET", "MainActivity.pendingStartTimeout", "Pending Start timed out waiting for server confirmation");
            // [TEMP_LOG_END]
            if (isFinishing()) return;
            refreshVpnButtonLock();
            android.widget.Toast.makeText(MainActivity.this,
                s("Network service is unavailable right now", "الخدمة غير متاحة حاليًا", "Service indisponible pour le moment", "सेवा अभी उपलब्ध नहीं है"),
                android.widget.Toast.LENGTH_SHORT).show();
        }
    };

    private int     cfgSize;
    private int     cfgAlpha;
    private int     cfgDesignAlpha;
    private int     cfgIconSize;
    private int     cfgShape;
    private boolean cfgSound;
    private boolean frzVisible;
    private boolean ghoVisible;
    private boolean telVisible;

    private boolean licenseTransitioning = false;
    private LicensePoller licensePoller;

    private final ServerState.Listener serverStateListener = new ServerState.Listener() {
        @Override public void onServerStateChanged() {
            // Instant: runs on the main thread as soon as the server answer changes.
            refreshPaidFeatureLabels(settingsPage);
            refreshFeatureSettingsVisibility();
            refreshTimerRows();
            refreshVpnButtonLock();
            CoreLinkService.syncFeatureToggles(MainActivity.this);
            // Stop-update: if server says stop, halt the VPN immediately
            if (ServerState.isStopUpdateActive() && vpnActive) {
                // [TEMP_LOG_START]
                AppLogger.warn("SERVER", "MainActivity.serverStateListener", "Server stop-update active -> halting VPN");
                // [TEMP_LOG_END]
                haltAllServices();
                vpnActive = false;
                styleVpnButton(false);
            }
            // Start was tapped before the server answered: continue now that it has.
            if (pendingStart && !vpnActive && !awaitingPermission && anyFeatureAvailable()
                    && !ServerState.isStopUpdateActive()) {
                pendingStart = false;
                timerHandler.removeCallbacks(pendingStartTimeout);
                // [TEMP_LOG_START]
                AppLogger.event("APP", "MainActivity.serverStateListener", "Pending start unblocked by server reply");
                // [TEMP_LOG_END]
                requestPermissionsAndStart();
            }
        }
    };

    /** تشغيل واجهة الرمز من السيرفر مجدداً → عودة شاشة المفتاح لمن لم يُفعّل. */
    private final ServerGuard.CodeListener codeInterfaceListener = new ServerGuard.CodeListener() {
        @Override public void onCodeInterfaceChanged(boolean running) {
            if (!running || licenseTransitioning || isFinishing()) return;
            // أُعيد تشغيل واجهة الرمز من السيرفر: إن لم يكن الجهاز مفعّلاً، ترجع شاشة المفتاح.
            String saved = SignalConfig.getLicenseKey(MainActivity.this);
            boolean activated = SignalConfig.isOfflineKeyActive(MainActivity.this)
                    || (saved != null && !saved.trim().isEmpty() && SignalConfig.isKeyValid(MainActivity.this));
            if (activated) return;
            licenseTransitioning = true;
            haltAllServices();
            goToKeyScreen();
        }
    };

    private final LicensePoller.Listener licenseListener = new LicensePoller.Listener() {
        @Override public void onState(LicenseManager.Result result) {
            if (result == null) return;
            // Floating buttons and settings rows follow ServerState directly (see
            // serverStateListener), so nothing is rebuilt on every poll tick.
            // Apply stop-update flag from server instantly.
            if (result.stopUpdate && vpnActive) {
                ServerState.setStopUpdate(true);
                haltAllServices();
                vpnActive = false;
                styleVpnButton(false);
            } else if (!result.stopUpdate) {
                ServerState.setStopUpdate(false);
            }
            if (licenseTransitioning) return;
            if (result.state == LicenseManager.State.BLOCKED) {
                licenseTransitioning = true;
                // [TEMP_LOG_START]
                AppLogger.warn("LICENSE", "MainActivity.licenseListener", "BLOCKED -> opening BlockedActivity");
                // [TEMP_LOG_END]
                haltAllServices();
                startActivity(new Intent(MainActivity.this, BlockedActivity.class));
                finish();
            } else if (result.state == LicenseManager.State.FORCE_UPDATE) {
                licenseTransitioning = true;
                // [TEMP_LOG_START]
                AppLogger.warn("LICENSE", "MainActivity.licenseListener", "FORCE_UPDATE -> opening ForcedUpdateActivity");
                // [TEMP_LOG_END]
                haltAllServices();
                startActivity(new Intent(MainActivity.this, ForcedUpdateActivity.class));
                finish();
            } else if (SignalConfig.isOfflineKeyActive(MainActivity.this)) {
                // المفتاح الدائم مفعّل محلياً: لا نعود أبداً لشاشة المفتاح بسبب حالة السيرفر.
                return;
            } else if (result.state == LicenseManager.State.INVALID) {
                licenseTransitioning = true;
                // [TEMP_LOG_START]
                AppLogger.warn("LICENSE", "MainActivity.licenseListener", "INVALID -> returning to KeyActivity");
                // [TEMP_LOG_END]
                haltAllServices();
                SignalConfig.clearLicense(MainActivity.this);
                goToKeyScreen();
            } else if (result.codeEntryEnabled && SignalConfig.getLicenseKey(MainActivity.this) == null) {
                // Server re-enabled key entry while the user is already inside Main.
                // Return to the key screen only when no local key is available.
                licenseTransitioning = true;
                // [TEMP_LOG_START]
                AppLogger.warn("LICENSE", "MainActivity.licenseListener", "codeEntryEnabled without local key -> KeyActivity");
                // [TEMP_LOG_END]
                haltAllServices();
                goToKeyScreen();
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        AppLogger.init(this);
        AppLogger.event("APP", "MainActivity.onCreate", "MainActivity started");

        // Full-screen — remove ALL bars including status bar
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN, WindowManager.LayoutParams.FLAG_FULLSCREEN);
        Immersive.apply(this);
        if (Build.VERSION.SDK_INT >= 19) {
            getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
        if (getActionBar() != null) getActionBar().hide();
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            if (getWindow().getInsetsController() != null) getWindow().getInsetsController().hide(android.view.WindowInsets.Type.statusBars() | android.view.WindowInsets.Type.navigationBars());
        }

        lang = SignalConfig.getLanguage(this);
        vpnActive          = false;
        awaitingPermission = false;
        cfgSize   = SignalConfig.getBtnSize(this);
        cfgAlpha  = SignalConfig.getBtnAlpha(this);
        cfgDesignAlpha = SignalConfig.getBtnDesignAlpha(this);
        cfgIconSize = SignalConfig.getBtnIconSize(this);
        cfgShape  = SignalConfig.getBtnShape(this);
        cfgSound  = SignalConfig.getBtnSound(this);
        targetPkg = SignalConfig.getTargetPkg(this);
        frzVisible = SignalConfig.isBtnFrzVisible(this);
        ghoVisible = SignalConfig.isBtnGhoVisible(this);
        telVisible = SignalConfig.isBtnTelVisible(this);

        try { SignalOverlayService.prewarmIcons(getApplicationContext()); } catch (Throwable ignored) {}
        try { SignalConfig.sfxPreload(this, SignalConfig.SFX_START); SignalConfig.sfxPreload(this, SignalConfig.SFX_SETTINGS_ON); } catch (Throwable ignored) {}
        setContentView(buildRoot());
        restoreAppIcon();
        ServerState.addListener(serverStateListener);
        ServerGuard.addCodeListener(codeInterfaceListener);
        licensePoller = new LicensePoller(this, licenseListener);
        licensePoller.start();
        FeatureSync.acquire(this);
        // بدء Heartbeat بسرعة 3 ثواني للاستجابة الفورية لأوامر السيرفر
        try { Heartbeat.start(this); } catch (Throwable ignored) {}
        // The displayed server countdown is independent of VPN Start/Stop and screen navigation.
        timerHandler.removeCallbacks(timerTick);
        timerHandler.post(timerTick);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && Build.VERSION.SDK_INT >= 19) {
            getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Every step is isolated: returning from another screen (e.g. the app picker) must never
        // be able to crash the app because one refresh step failed.
        try { if (awaitingPermission) awaitingPermission = false; } catch (Throwable ignored) {}
        pickerOpening = false;
        try { if (licensePoller != null) licensePoller.start(); } catch (Throwable ignored) {}
        // استعلام فوري من السيرفر عند كل onResume بدلاً من انتظار الـ interval
        try { if (licensePoller != null) licensePoller.pokeNow(); } catch (Throwable ignored) {}
        try { FeatureSync.pokeNow(); } catch (Throwable ignored) {}
        try { Heartbeat.pokeNow(this); } catch (Throwable ignored) {}
        try { TimerSync.start(getApplicationContext()); } catch (Throwable ignored) {}   // counter synced right away
        try { refreshPaidFeatureLabels(settingsPage); } catch (Throwable ignored) {}
        try { refreshFeatureSettingsVisibility(); } catch (Throwable ignored) {}
        try { refreshTimerRows(); } catch (Throwable ignored) {}
        try { CoreLinkService.syncFeatureToggles(this); } catch (Throwable ignored) {}
        try { refreshPcState(); } catch (Throwable ignored) {}   // the user may just have allowed keyboard access in Android's settings
        try { refreshVpnButtonLock(); } catch (Throwable ignored) {}
        try {
            if (ServerState.isStopUpdateActive() && vpnActive) {
                haltAllServices(); vpnActive = false; styleVpnButton(false);
            }
        } catch (Throwable ignored) {}
        // Sync server timer immediately on resume
        try { updateTimer(); } catch (Throwable ignored) {}
        // Re-hide system UI on resume
        try { Immersive.hideBars(this); } catch (Throwable ignored) {}
    }

    @Override
    protected void onPause() {
        super.onPause();
        dismissKeyDialogs();
        pendingStart = false;
        timerHandler.removeCallbacks(pendingStartTimeout);
        // Make sure every setting is on disk before the screen can go away.
        SignalConfig.saveOverlayNow(this, cfgSize, cfgAlpha, cfgIconSize, cfgShape, cfgSound);
        SignalConfig.saveBtnDesignAlpha(this, cfgDesignAlpha, true);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        dismissKeyDialogs();
        timerHandler.removeCallbacks(timerTick);
        timerHandler.removeCallbacks(pendingStartTimeout);
        ServerState.removeListener(serverStateListener);
        ServerGuard.removeCodeListener(codeInterfaceListener);
        if (licensePoller != null) licensePoller.destroy();
        FeatureSync.release();
        haltAllServices();
    }


    private void refreshPaidFeatureLabels(View root) {
        if (root == null) return;
        if (root instanceof TextView) {
            Object tag = root.getTag();
            if (tag instanceof String && ((String) tag).startsWith("paid-feature:")) {
                String featureId = ((String) tag).substring("paid-feature:".length());
                CharSequence description = root.getContentDescription();
                String baseLabel = description == null ? "" : description.toString();
                boolean locked = SignalConfig.isFeatureLocked(this, featureId);
                ((TextView) root).setText(locked ? baseLabel + " - " + s("Unavailable","غير متاحة","Indisponible","उपलब्ध नहीं") : baseLabel);
                if (root.getParent() instanceof android.view.ViewGroup) {
                    android.view.ViewGroup row = (android.view.ViewGroup) root.getParent();
                    // Hide the entire row when the server has disabled this feature.
                    row.setVisibility(locked ? View.GONE : View.VISIBLE);
                    for (int i = 0; i < row.getChildCount(); i++) {
                        View child = row.getChildAt(i);
                        if (child instanceof Switch) {
                            Switch sw = (Switch) child;
                            sw.setOnCheckedChangeListener(null);
                            sw.setEnabled(!locked);
                            sw.setAlpha(locked ? 0.45f : 1f);
        styleSwitch(sw);
                            boolean checked = !locked && ("freeze".equals(featureId) ? SignalConfig.isBtnFrzVisible(this) : "ghost".equals(featureId) ? SignalConfig.isBtnGhoVisible(this) : SignalConfig.isBtnTelVisible(this));
                            sw.setChecked(checked);
                            if (!locked) sw.setOnCheckedChangeListener(featureVisibilityListener(featureId));
                        }
                    }
                }
            }
        }
        if (root instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) refreshPaidFeatureLabels(group.getChildAt(i));
        }
        // After refreshing paid feature labels, re-apply lock state to settings controls
        if (root == settingsPage && settingsPage != null) {
            applySettingsLockState(settingsPage);
        }
    }

    /** Keep general overlay customization editable regardless of remote feature locks. */
    private void applySettingsLockState(View root) {
        if (root == null) return;
        // Feature-specific controls remain governed by their own server permission.
        // Size, transparency, icon size, shape and sound are local preferences and
        // must never be disabled just because every server feature is currently locked.
        applySettingsLockRecursive(root, true);
    }

    private void applySettingsLockRecursive(View v, boolean enable) {
        if (v == null) return;
        Object tag = v.getTag();
        if (tag instanceof String) {
            String t = (String) tag;
            // Check overlay first: it also begins with "settings:" but is never server-locked.
            if (t.equals("settings:overlay")) {
                v.setEnabled(true);
                v.setAlpha(1f);
                v.setClickable(true);
                v.setFocusable(true);
                return;
            }
            // Only feature-specific controls are governed by remote feature permissions.
            if (t.startsWith("settings:")) {
                String feature = t.substring("settings:".length());
                boolean featureEnabled = !SignalConfig.isFeatureLocked(this, feature);
                v.setEnabled(featureEnabled);
                v.setAlpha(featureEnabled ? 1f : 0.45f);
                return;
            }
        }
        if (v instanceof android.widget.SeekBar || v instanceof android.widget.Switch) {
            // SeekBar/Switch: lock based on their own settings: tag if present
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) applySettingsLockRecursive(g.getChildAt(i), enable);
        }
    }

    private CompoundButton.OnCheckedChangeListener featureVisibilityListener(final String featureId) {
        return new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton button, boolean enabled) {
                if ("freeze".equals(featureId)) { frzVisible = enabled; SignalConfig.saveBtnFrzVisible(MainActivity.this, enabled); }
                else if ("ghost".equals(featureId)) { ghoVisible = enabled; SignalConfig.saveBtnGhoVisible(MainActivity.this, enabled); }
                else if ("teleport".equals(featureId)) { telVisible = enabled; SignalConfig.saveBtnTelVisible(MainActivity.this, enabled); }
                AppLogger.feature("SETTINGS", "MainActivity.featureVisibilityListener", featureId + " visible=" + enabled);
                CoreLinkService.syncFeatureToggles(MainActivity.this);
                refreshFeatureSettingsVisibility();
                refreshTimerRows();
                commitSettings();
                playSettingsOnSound(enabled);
            }
        };
    }

    /** A switch inside Settings was toggled by the user (ON or OFF) -> play the settings-switch sound. */
    private void playSettingsOnSound(boolean turnedOn) {
        try { if (cfgSound) SignalConfig.sfxPlay(this, SignalConfig.SFX_SETTINGS_ON); } catch (Throwable ignored) {}
    }

    /** "Start Network" / "Stop Network" pressed -> play its sound (pre-decoded, no delay). */
    private void playStartSound() {
        try { if (cfgSound) SignalConfig.sfxPlay(this, SignalConfig.SFX_START); } catch (Throwable ignored) {}
    }

    private void refreshOverlayEntitlements() {
        // The overlay service listens to ServerState itself; nothing to push.
    }

    private void goToKeyScreen() {
        if (isFinishing()) return;
        Intent i = new Intent(this, KeyActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(i);
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
        finish();
    }

    // ── Translated strings ─────────────────────────────────────────────────────
    private String s(String en, String ar, String fr, String hi) {
        if (SignalConfig.LANG_AR.equals(lang)) return ar;
        if (SignalConfig.LANG_FR.equals(lang)) return fr;
        if (SignalConfig.LANG_HI.equals(lang)) return hi;
        return en;
    }

    // ── Root ───────────────────────────────────────────────────────────────────
    private View buildRoot() {
        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(Immersive.BG);
        mainPage     = buildMainPage();
        settingsPage = buildSettingsPage();
        frame.addView(mainPage);
        frame.addView(settingsPage);
        settingsPage.setVisibility(View.GONE);
        return frame;
    }

    // ── Main page (neon red design) ───────────────────────────────────────────
    private void place(FrameLayout parent, View v, float rx, float ry, float rw, float rh, float sc, int topOffset) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(Math.round(rw * sc), Math.round(rh * sc));
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        lp.leftMargin = Math.round(rx * sc);
        lp.topMargin  = topOffset + Math.round(ry * sc);
        parent.addView(v, lp);
    }

    private boolean anyFeatureAvailable() {
        return !SignalConfig.isFeatureLocked(this, "freeze")
                || !SignalConfig.isFeatureLocked(this, "ghost")
                || !SignalConfig.isFeatureLocked(this, "teleport");
    }

    /**
     * Shows the Start button dimmed while no feature is available, but never makes it dead:
     * a disabled button swallowed taps silently (right after launch, before the server's first
     * answer, and after any short network blip). Tapping it now always gives a response.
     */
    private void refreshVpnButtonLock() {
        if (vpnToggle == null) return;
        vpnToggle.setEnabled(true);
        vpnToggle.setLockedLook(!vpnActive && !anyFeatureAvailable());
    }

    private View buildMainPage() {
        android.util.DisplayMetrics dm = Immersive.real(this);   // full screen, incl. under the nav bar
        final float sc = dm.widthPixels / 941f;               // design is 941 x 1671
        final int contentH = Math.round(1671f * sc);
        final int topOffset = Math.max(0, Math.round((dm.heightPixels - contentH) * 0.30f));

        FrameLayout page = new FrameLayout(this);
        page.setBackgroundColor(0xFF030001);
        page.addView(new FxViews.Background(this));

        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setHorizontalScrollBarEnabled(false);
        FrameLayout canvas = new FrameLayout(this);
        scroll.addView(canvas, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, topOffset + contentH + dp(24)));
        page.addView(scroll);

        // header: photo + ring, title, subtitle
        place(canvas, new FxViews.Avatar(this, sc), 315, 45, 310, 310, sc, topOffset);
        place(canvas, new FxViews.Title(this, sc), 0, 340, 941, 150, sc, topOffset);

        // stopwatch + divider
        timerPanel = new FxViews.TimerPanel(this, sc);
        place(canvas, timerPanel, 125, 505, 690, 130, sc, topOffset);
        place(canvas, new FxViews.Divider(this, sc), 50, 636, 842, 40, sc, topOffset);

        // Network Service card
        place(canvas, new FxViews.Card(this, sc, 833, 313, FxViews.Card.ICON_ANTENNA,
            s("Network Service","خدمة الشبكة","Service Réseau","नेटवर्क सेवा"), false), 55, 702, 833, 313, sc, topOffset);
        vpnToggle = new FxViews.GlowButton(this, sc, FxViews.GlowButton.START, 722, 140);
        vpnToggle.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                // A permission request that never reported back must not keep Start dead.
                if (awaitingPermission
                        && android.os.SystemClock.elapsedRealtime() - awaitingSince < PERMISSION_GUARD_MS) return;
                if (vpnActive) {
                    // [TEMP_LOG_START]
                    AppLogger.ui("MainActivity.vpnToggle", "STOP network service tapped");
                    // [TEMP_LOG_END]
                    pendingStart = false;
                    timerHandler.removeCallbacks(pendingStartTimeout);
                    playStartSound();            // same sound on Stop, played instantly
                    haltAllServices(); vpnActive = false; styleVpnButton(false);
                    return;
                }
                if (anyFeatureAvailable()) {
                    // [TEMP_LOG_START]
                    AppLogger.ui("MainActivity.vpnToggle", "START network service tapped (features ready)");
                    // [TEMP_LOG_END]
                    pendingStart = false;
                    timerHandler.removeCallbacks(pendingStartTimeout);
                    playStartSound();
                    requestPermissionsAndStart();
                    return;
                }
                // The server has not confirmed any feature yet (ServerState is fail-closed, so this is
                // normal right after launch). Do not ignore the tap: ask the server now and start
                // automatically the moment it answers.
                if (pendingStart) return;
                // [TEMP_LOG_START]
                AppLogger.ui("MainActivity.vpnToggle", "START tapped (waiting for server sync)");
                // [TEMP_LOG_END]
                playStartSound();
                pendingStart = true;
                android.widget.Toast.makeText(MainActivity.this,
                    s("Connecting to server...", "جارٍ الاتصال بالخادم...", "Connexion au serveur...", "सर्वर से कनेक्ट हो रहा है..."),
                    android.widget.Toast.LENGTH_SHORT).show();
                timerHandler.removeCallbacks(pendingStartTimeout);
                timerHandler.postDelayed(pendingStartTimeout, PENDING_START_MS);
                if (licensePoller != null) licensePoller.pokeNow(); else FeatureSync.pokeNow();
            }
        });
        place(canvas, vpnToggle, 110, 822, 722, 140, sc, topOffset);

        // Target App card
        place(canvas, new FxViews.Card(this, sc, 833, 299, FxViews.Card.ICON_TARGET,
            s("Target App","التطبيق المستهدف","Application Cible","लक्ष्य ऐप"), true), 55, 1046, 833, 299, sc, topOffset);
        appPickBtn = new FxViews.GlowButton(this, sc, FxViews.GlowButton.PICK, 742, 117);
        stylePickButton(s("Select App","اختيار التطبيق","Choisir l'App","ऐप चुनें"));
        appPickBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                // Two quick taps used to stack two pickers (double memory, crash on Back).
                if (pickerOpening) return;
                pickerOpening = true;
                // [TEMP_LOG_START]
                AppLogger.ui("MainActivity.appPickBtn", "Opening AppPickerActivity current=" + targetPkg);
                // [TEMP_LOG_END]
                try {
                    Intent picker = new Intent(MainActivity.this, AppPickerActivity.class);
                    picker.putExtra("selectedPackage", targetPkg);
                    startActivityForResult(picker, REQ_APP_PICKER);
                    try { Transitions.forward(MainActivity.this); } catch (Throwable ignored) {}
                } catch (Throwable e) {
                    pickerOpening = false;
                    // [TEMP_LOG_START]
                    AppLogger.error("UI", "MainActivity.appPickBtn", "Failed starting AppPickerActivity", e);
                    // [TEMP_LOG_END]
                    android.widget.Toast.makeText(MainActivity.this,
                        s("Could not open app selection", "تعذر فتح اختيار التطبيق", "Impossible d’ouvrir la sélection", "ऐप चयन नहीं खुल सका"),
                        android.widget.Toast.LENGTH_SHORT).show();
                }
            }
        });
        place(canvas, appPickBtn, 100, 1155, 742, 117, sc, topOffset);

        appIconView = new ImageView(this);
        appIconView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        appIconView.setVisibility(View.GONE);
        place(canvas, appIconView, 306, 1184, 60, 60, sc, topOffset);

        tvTarget = new TextView(this);
        tvTarget.setTextColor(0xFF8C8585);
        tvTarget.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 24f * sc);
        tvTarget.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tvTarget.setGravity(Gravity.CENTER_VERTICAL);
        tvTarget.setSingleLine(true);
        tvTarget.setEllipsize(android.text.TextUtils.TruncateAt.END);
        tvTarget.setText(s("Not selected","لم يتم الاختيار بعد","Non sélectionné","चयनित नहीं"));
        place(canvas, tvTarget, 136, 1281, 640, 38, sc, topOffset);

        // Settings row
        FxViews.GlowButton settingsBtn = new FxViews.GlowButton(this, sc, FxViews.GlowButton.SETTINGS, 842, 134);
        settingsBtn.setText(s("Settings","الإعدادات","Paramètres","सेटिंग्स"));
        settingsBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { openSettings(); }
        });
        place(canvas, settingsBtn, 50, 1382, 842, 134, sc, topOffset);

        // [TEMP_LOG_BUTTON_START]
        FxViews.GlowButton logBtn = new FxViews.GlowButton(this, sc, FxViews.GlowButton.CHOICE, 842, 116);
        logBtn.setText(s("System Log","سجل النظام","Journal Système","सिस्टम लॉग"));
        logBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { LogViewerDialog.show(MainActivity.this); }
        });
        place(canvas, logBtn, 50, 1532, 842, 116, sc, topOffset);
        // [TEMP_LOG_BUTTON_END]

        styleVpnButton(vpnActive);
        updateTimer();
        return page;
    }

    private void updateTimer() {
        if (timerPanel == null) return;
        // SERVER TIMER MODE: display the countdown from the server; cannot be tampered
        if (SignalConfig.isServerTimerEnabled(this)) {
            long expiryMs = SignalConfig.getServerTimerExpiryMs(this);
            if (expiryMs > 0L) {
                long remaining = (expiryMs - System.currentTimeMillis()) / 1000L;
                if (remaining < 0L) remaining = 0L;
                timerPanel.setSeconds(remaining);
                timerPanel.setCountdownMode(true);
                serverTimerMode = true;
                return;
            }
        }
        serverTimerMode = false;
        // LOCAL ELAPSED TIMER: only when VPN is active and no server timer
        if (vpnActive && timerStartMs > 0L) {
            timerPanel.setSeconds((android.os.SystemClock.elapsedRealtime() - timerStartMs) / 1000L);
            timerPanel.setCountdownMode(false);
        } else {
            timerPanel.setSeconds(0L);
            timerPanel.setCountdownMode(false);
        }
    }

    private void setFallbackCircle(ImageView img) {
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.OVAL);
        gd.setColor(CLR_SURFACE2);
        gd.setStroke(dp(2), CLR_RED);
        if (Build.VERSION.SDK_INT >= 16) img.setBackground(gd);
        else img.setBackgroundDrawable(gd);
    }

    private View buildDivider() {
        View v = new View(this);
        v.setBackgroundColor(CLR_BORDER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(1));
        lp.setMargins(dp(8), 0, dp(8), dp(24));
        v.setLayoutParams(lp);
        return v;
    }

    private void startOverlayService() {
        Intent oi = new Intent(this, SignalOverlayService.class);
        oi.putExtra("PACKAGE", targetPkg == null ? "" : targetPkg);
        startService(oi);
    }

    // ── Settings page ──────────────────────────────────────────────────────────
    private View buildSettingsPage() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0x00000000);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(36), dp(20), dp(80));
        root.addView(buildSettingsHeader());
        root.addView(buildDivider());
        root.addView(buildOverlayCard());
        teleportSettingsCard = buildTeleportCard();
        root.addView(teleportSettingsCard);
        freezeSettingsCard = buildFreezeCard();
        root.addView(freezeSettingsCard);
        root.addView(buildVisibilityCard());
        timerSettingsCard = buildTimerCard();
        root.addView(timerSettingsCard);
        root.addView(buildPcCard());
        root.addView(buildLanguageCard());
        refreshFeatureSettingsVisibility();
        refreshTimerRows();
        scroll.addView(root);
        return NeonUi.page(this, scroll);
    }

    private View teleportSettingsCard;
    private View freezeSettingsCard;
    private View timerSettingsCard;

    private void refreshFeatureSettingsVisibility() {
        if (teleportSettingsCard != null) {
            boolean showTel = telVisible && !SignalConfig.isFeatureLocked(this, "teleport");
            teleportSettingsCard.setVisibility(showTel ? View.VISIBLE : View.GONE);
        }
        if (freezeSettingsCard != null) {
            boolean showFrz = frzVisible && !SignalConfig.isFeatureLocked(this, "freeze");
            freezeSettingsCard.setVisibility(showFrz ? View.VISIBLE : View.GONE);
        }
    }

    private View buildSettingsHeader() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(24));
        row.setLayoutParams(lp);

        final float scB = Immersive.real(this).widthPixels / 941f;
        FxViews.GlowButton back = new FxViews.GlowButton(this, scB, FxViews.GlowButton.CHOICE, dp(96) / scB, dp(46) / scB);
        back.setText(s("Back","رجوع","Retour","वापस"));
        back.setSelectedLook(false, true);
        back.setLayoutParams(new LinearLayout.LayoutParams(dp(96), dp(46)));
        back.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { closeSettings(); }
        });
        row.addView(back);

        TextView title = new TextView(this);
        title.setText(s("Settings","الإعدادات","Paramètres","सेटिंग्स"));
        title.setTextColor(CLR_TEXT);
        title.setTextSize(20f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER);
        title.setLayoutParams(new LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(title);

        View sp = new View(this);
        sp.setLayoutParams(new LinearLayout.LayoutParams(dp(96), dp(46)));
        row.addView(sp);
        return row;
    }

    private String tpChunkText(int ms) { return s("Hop size: ","حجم القفزة: ","Taille du saut : ","छलांग: ") + ms + " ms"; }
    private String tpGapText(int ms)   { return s("Time between hops: ","الزمن بين القفزات: ","Délai entre sauts : ","छलांगों के बीच: ") + ms + " ms"; }
    private String tpSpeedText(int chunk, int gap) {
        return s("Speed vs. normal walking: x","السرعة مقارنة بالمشي العادي: x","Vitesse vs marche normale : x","सामान्य चाल की तुलना में: x")
            + String.format(java.util.Locale.US, "%.1f", chunk / (float) gap);
    }

    /** Live tuning of the teleport. Raise the hop size step by step; if the server pulls you back, go one step down. */
    private View buildTeleportCard() {
        LinearLayout card = buildCard();
        card.addView(buildSectionLabel(s("Teleport","إعدادات التيليبورت","Téléportation","टेलीपोर्ट")));
        final int[] chunk = new int[]{SignalConfig.getTeleportChunkMs(this)};
        final int[] gap = new int[]{SignalConfig.getTeleportGapMs(this)};

        final TextView lChunk = buildSettingLabel(tpChunkText(chunk[0]));
        card.addView(lChunk);
        SeekBar sbChunk = new SeekBar(this);
        NeonUi.styleSeekBar(this, sbChunk);
        sbChunk.setMax(59);                       // 50 .. 3000 ms, step 50
        sbChunk.setProgress(chunk[0] / 50 - 1);
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp1.setMargins(0, 0, 0, dp(12));
        sbChunk.setLayoutParams(lp1);
        card.addView(sbChunk);

        final TextView lGap = buildSettingLabel(tpGapText(gap[0]));
        card.addView(lGap);
        SeekBar sbGap = new SeekBar(this);
        NeonUi.styleSeekBar(this, sbGap);
        sbGap.setMax(59);                         // 1 .. 60 ms
        sbGap.setProgress(gap[0] - 1);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp2.setMargins(0, 0, 0, dp(12));
        sbGap.setLayoutParams(lp2);
        card.addView(sbGap);

        final TextView lSpeed = buildSettingLabel(tpSpeedText(chunk[0], gap[0]));
        card.addView(lSpeed);

        sbChunk.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar sb, int p, boolean f) {
                chunk[0] = (p + 1) * 50;
                lChunk.setText(tpChunkText(chunk[0])); lSpeed.setText(tpSpeedText(chunk[0], gap[0]));
                SignalConfig.saveTeleportTuning(MainActivity.this, chunk[0], gap[0]);
            }
            public void onStartTrackingTouch(SeekBar sb) {}
            public void onStopTrackingTouch(SeekBar sb) {
                // [TEMP_LOG_START]
                AppLogger.cfg("MainActivity.teleportTuning", "chunk=" + chunk[0] + " gapMs=" + gap[0]);
                // [TEMP_LOG_END]
            }
        });
        sbGap.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar sb, int p, boolean f) {
                gap[0] = p + 1;
                lGap.setText(tpGapText(gap[0])); lSpeed.setText(tpSpeedText(chunk[0], gap[0]));
                SignalConfig.saveTeleportTuning(MainActivity.this, chunk[0], gap[0]);
            }
            public void onStartTrackingTouch(SeekBar sb) {}
            public void onStopTrackingTouch(SeekBar sb) {
                // [TEMP_LOG_START]
                AppLogger.cfg("MainActivity.teleportTuning", "chunk=" + chunk[0] + " gapMs=" + gap[0]);
                // [TEMP_LOG_END]
            }
        });
        return card;
    }

    private String frzRateText(int n) {
        if (n <= 1) return s("Freeze: holds ALL player updates (strongest)","التجميد: يمسك كل تحديثات اللاعبين (الأقوى)","Gel : retient toutes les mises à jour (le plus fort)","फ्रीज़: सभी अपडेट रोकता है (सबसे मजबूत)");
        return s("Freeze: holds only streams of ≥ ","التجميد: يمسك فقط الحزم المتكررة ≥ ","Gel : flux ≥ ","फ्रीज़: केवल ≥ ") + n + s(" packets/s"," حزمة/ثانية"," paquets/s"," पैकेट/सेकंड");
    }

    /** Lower = freezes more (but may delay damage); higher = damage always instant (but may freeze less). */
    private View buildFreezeCard() {
        LinearLayout card = buildCard();
        card.addView(buildSectionLabel(s("Freeze","إعدادات التجميد","Gel","फ्रीज़")));
        final TextView l = buildSettingLabel(frzRateText(SignalConfig.getFreezeMinRate(this)));
        card.addView(l);
        SeekBar sb = new SeekBar(this);
        NeonUi.styleSeekBar(this, sb);
        sb.setTag("settings:freeze");
        sb.setMax(19);                                   // 1 .. 20
        sb.setProgress(SignalConfig.getFreezeMinRate(this) - 1);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(12));
        sb.setLayoutParams(lp);
        card.addView(sb);
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar bar, int p, boolean f) {
                l.setText(frzRateText(p + 1));
                SignalConfig.saveFreezeMinRate(MainActivity.this, p + 1);
            }
            public void onStartTrackingTouch(SeekBar bar) {}
            public void onStopTrackingTouch(SeekBar bar) {
                // [TEMP_LOG_START]
                AppLogger.cfg("MainActivity.freezeMinRate", "minRate=" + (bar.getProgress() + 1));
                // [TEMP_LOG_END]
            }
        });
        return card;
    }

    private View buildOverlayCard() {
        LinearLayout card = buildCard();
        card.addView(buildSectionLabel(s("Floating Buttons","إعدادات الأزرار العائمة","Boutons Flottants","फ्लोटिंग बटन")));

        card.addView(buildSettingLabel(s("Button Size","حجم الزر","Taille du Bouton","बटन का आकार")));
        final SeekBar sbSz = new SeekBar(this);
        NeonUi.styleSeekBar(this, sbSz);
        sbSz.setTag("settings:overlay");
        sbSz.setMax(90);
        sbSz.setProgress(cfgSize - 40);
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sbLp.setMargins(0, 0, 0, dp(18));
        sbSz.setLayoutParams(sbLp);
        card.addView(sbSz);
        sbSz.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int p, boolean f) { cfgSize = p + 40; commitSettings(); }
            public void onStartTrackingTouch(SeekBar s) {}
            public void onStopTrackingTouch(SeekBar s) {
                // [TEMP_LOG_START]
                AppLogger.cfg("MainActivity.overlayCfg", "btnSize=" + cfgSize);
                // [TEMP_LOG_END]
            }
        });

        card.addView(buildSettingLabel(s("Background Transparency","شفافية خلفية الزر","Transparence du fond","बैकग्राउंड पारदर्शिता")));
        final SeekBar sbAl = new SeekBar(this);
        NeonUi.styleSeekBar(this, sbAl);
        sbAl.setTag("settings:overlay");
        sbAl.setMax(90);
        sbAl.setProgress(cfgAlpha - 10);
        LinearLayout.LayoutParams sbAlLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sbAlLp.setMargins(0, 0, 0, dp(18));
        sbAl.setLayoutParams(sbAlLp);
        card.addView(sbAl);
        sbAl.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int p, boolean f) { cfgAlpha = p + 10; commitSettings(); }
            public void onStartTrackingTouch(SeekBar s) {}
            public void onStopTrackingTouch(SeekBar s) {
                // [TEMP_LOG_START]
                AppLogger.cfg("MainActivity.overlayCfg", "bgAlpha=" + cfgAlpha);
                // [TEMP_LOG_END]
            }
        });

        card.addView(buildSettingLabel(s("Design Transparency","شفافية التصميم","Transparence du design","डिज़ाइन पारदर्शिता")));
        final SeekBar sbDa = new SeekBar(this);
        NeonUi.styleSeekBar(this, sbDa);
        sbDa.setTag("settings:overlay");
        sbDa.setMax(90);
        sbDa.setProgress(cfgDesignAlpha - 10);
        LinearLayout.LayoutParams sbDaLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sbDaLp.setMargins(0, 0, 0, dp(18));
        sbDa.setLayoutParams(sbDaLp);
        card.addView(sbDa);
        sbDa.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int p, boolean f) {
                cfgDesignAlpha = p + 10;
                SignalConfig.saveBtnDesignAlpha(MainActivity.this, cfgDesignAlpha, false);
                commitSettings();
            }
            public void onStartTrackingTouch(SeekBar s) {}
            public void onStopTrackingTouch(SeekBar s) {
                // [TEMP_LOG_START]
                AppLogger.cfg("MainActivity.overlayCfg", "designAlpha=" + cfgDesignAlpha);
                // [TEMP_LOG_END]
            }
        });

        card.addView(buildSettingLabel(s("Counter Transparency","شفافية العداد","Transparence du compteur","काउंटर पारदर्शिता")));
        final SeekBar sbHud = new SeekBar(this);
        NeonUi.styleSeekBar(this, sbHud);
        sbHud.setTag("settings:overlay");
        sbHud.setMax(75);                                   // 25%..100%: it can become soft, never invisible
        sbHud.setProgress(SignalConfig.getHudAlpha(this) - 25);
        LinearLayout.LayoutParams sbHudLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sbHudLp.setMargins(0, 0, 0, dp(18));
        sbHud.setLayoutParams(sbHudLp);
        card.addView(sbHud);
        sbHud.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int p, boolean f) {
                SignalConfig.saveHudAlpha(MainActivity.this, p + 25, false);
                commitSettings();
            }
            public void onStartTrackingTouch(SeekBar s) {}
            public void onStopTrackingTouch(SeekBar s) {
                int v = s.getProgress() + 25;
                SignalConfig.saveHudAlpha(MainActivity.this, v, true);
                // [TEMP_LOG_START]
                AppLogger.cfg("MainActivity.overlayCfg", "hudAlpha=" + v);
                // [TEMP_LOG_END]
            }
        });

        card.addView(buildSettingLabel(s("Design Size","حجم التصميم","Taille du design","डिज़ाइन आकार")));
        final SeekBar sbIcon = new SeekBar(this);
        NeonUi.styleSeekBar(this, sbIcon);
        sbIcon.setTag("settings:overlay");
        sbIcon.setMax(100);
        sbIcon.setProgress(cfgIconSize);
        LinearLayout.LayoutParams sbIconLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sbIconLp.setMargins(0, 0, 0, dp(18));
        sbIcon.setLayoutParams(sbIconLp);
        card.addView(sbIcon);
        sbIcon.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int p, boolean f) { cfgIconSize = p; commitSettings(); }
            public void onStartTrackingTouch(SeekBar s) {}
            public void onStopTrackingTouch(SeekBar s) {
                // [TEMP_LOG_START]
                AppLogger.cfg("MainActivity.overlayCfg", "iconSize=" + cfgIconSize);
                // [TEMP_LOG_END]
            }
        });

        card.addView(buildSettingLabel(s("Button Shape","شكل الزر","Forme du Bouton","बटन आकार")));
        LinearLayout shapeRow = new LinearLayout(this);
        shapeRow.setOrientation(LinearLayout.HORIZONTAL);
        shapeRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView lCircle = new TextView(this);
        lCircle.setText("○");
        lCircle.setTextColor(CLR_RED);
        lCircle.setTextSize(20f);
        lCircle.setPadding(0, 0, dp(10), 0);

        final SeekBar sbSh = new SeekBar(this);
        NeonUi.styleSeekBar(this, sbSh);
        sbSh.setTag("settings:overlay");
        sbSh.setMax(100);
        sbSh.setProgress(cfgShape);
        sbSh.setLayoutParams(new LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView lSquare = new TextView(this);
        lSquare.setText("□");
        lSquare.setTextColor(CLR_RED);
        lSquare.setTextSize(20f);
        lSquare.setPadding(dp(10), 0, 0, 0);

        shapeRow.addView(lCircle);
        shapeRow.addView(sbSh);
        shapeRow.addView(lSquare);
        LinearLayout.LayoutParams shLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        shLp.setMargins(0, 0, 0, dp(18));
        shapeRow.setLayoutParams(shLp);
        card.addView(shapeRow);
        sbSh.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int p, boolean f) { cfgShape = p; commitSettings(); }
            public void onStartTrackingTouch(SeekBar s) {}
            public void onStopTrackingTouch(SeekBar s) {
                // [TEMP_LOG_START]
                AppLogger.cfg("MainActivity.overlayCfg", "shape=" + cfgShape);
                // [TEMP_LOG_END]
            }
        });

        card.addView(buildDivider());
        card.addView(buildSettingLabel(s("Button Sound","صوت الأزرار","Son des Boutons","बटन ध्वनि")));
        final Switch swSound = new Switch(this);
        swSound.setTag("settings:overlay");
        swSound.setText(s("Play sound on press","تشغيل الأصوات عند الضغط","Son à l'appui","दबाने पर ध्वनि बजाएं"));
        swSound.setTextColor(CLR_TEXT);
        styleSwitch(swSound);
        swSound.setThumbTextPadding(dp(10));    // small gap between the text and the switch
        swSound.setChecked(cfgSound);
        swSound.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        swSound.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(CompoundButton b, boolean checked) {
                cfgSound = checked;
                // [TEMP_LOG_START]
                AppLogger.cfg("MainActivity.overlayCfg", "sound=" + checked);
                // [TEMP_LOG_END]
                commitSettings();
                playSettingsOnSound(checked);
            }
        });
        card.addView(swSound);

        card.addView(buildDivider());
        card.addView(buildSettingLabel(s("Screen Capture Protection","الحماية من التصوير والتسجيل","Protection contre la capture","स्क्रीन कैप्चर सुरक्षा")));
        final Switch swAntiCapture = new Switch(this);
        swAntiCapture.setTag("settings:overlay");
        swAntiCapture.setText(s("Hide buttons from screenshots & recordings","إخفاء الأزرار من لقطات الشاشة والتسجيلات","Masquer les boutons des captures et enregistrements","स्क्रीनशॉट और रिकॉर्डिंग से बटन छिपाएँ"));
        swAntiCapture.setTextColor(CLR_TEXT);
        styleSwitch(swAntiCapture);
        swAntiCapture.setThumbTextPadding(dp(10));
        swAntiCapture.setChecked(SignalConfig.isAntiCaptureEnabled(this));
        swAntiCapture.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        swAntiCapture.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(CompoundButton b, boolean checked) {
                SignalConfig.saveAntiCaptureEnabled(MainActivity.this, checked);
                // [TEMP_LOG_START]
                AppLogger.cfg("MainActivity.overlayCfg", "antiCapture=" + checked);
                // [TEMP_LOG_END]
                SoundFx.refreshPolicy(MainActivity.this);
                commitSettings();
                playSettingsOnSound(checked);
            }
        });
        card.addView(swAntiCapture);
        return card;
    }

    private View buildVisibilityCard() {
        LinearLayout card = buildCard();
        card.addView(buildSectionLabel(s("Enable / Disable Buttons","تفعيل / إلغاء الأزرار العائمة","Activer / Désactiver","बटन सक्षम/अक्षम")));
        // Keep rows in the view tree so they can reappear when the server enables a
        // feature later; refreshPaidFeatureLabels hides every locked row completely.
        card.addView(buildToggleRow(s("Freeze","تجميد","Geler","फ्रीज"), "freeze", frzVisible, new CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(CompoundButton b, boolean v) {
                frzVisible = v; SignalConfig.saveBtnFrzVisible(MainActivity.this, v);
                AppLogger.feature("SETTINGS", "MainActivity.buildVisibilityCard", "freeze visible=" + v);
                CoreLinkService.syncFeatureToggles(MainActivity.this);
                refreshFeatureSettingsVisibility(); refreshTimerRows();
                commitSettings(); playSettingsOnSound(v);
            }
        }));
        card.addView(buildToggleRow(s("Ghost","اختفاء","Fantôme","घोस्ट"), "ghost", ghoVisible, new CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(CompoundButton b, boolean v) {
                ghoVisible = v; SignalConfig.saveBtnGhoVisible(MainActivity.this, v);
                AppLogger.feature("SETTINGS", "MainActivity.buildVisibilityCard", "ghost visible=" + v);
                CoreLinkService.syncFeatureToggles(MainActivity.this);
                refreshFeatureSettingsVisibility(); refreshTimerRows();
                commitSettings(); playSettingsOnSound(v);
            }
        }));
        card.addView(buildToggleRow(s("Teleport","انتقال","Téléport","टेलीपोर्ट"), "teleport", telVisible, new CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(CompoundButton b, boolean v) {
                telVisible = v; SignalConfig.saveBtnTelVisible(MainActivity.this, v);
                AppLogger.feature("SETTINGS", "MainActivity.buildVisibilityCard", "teleport visible=" + v);
                CoreLinkService.syncFeatureToggles(MainActivity.this);
                refreshFeatureSettingsVisibility(); refreshTimerRows();
                commitSettings(); playSettingsOnSound(v);
            }
        }));
        refreshPaidFeatureLabels(card);
        return card;
    }

    private View buildToggleRow(String id, String featureId, boolean on, CompoundButton.OnCheckedChangeListener l) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(12));
        row.setLayoutParams(lp);
        TextView tv = new TextView(this);
        tv.setText(id);
        tv.setTag("paid-feature:" + featureId);
        tv.setContentDescription(id);
        final boolean locked = SignalConfig.isFeatureLocked(this, featureId);
        if (locked) tv.setText(id + " - " + s("Unavailable", "غير متاحة", "Indisponible", "उपलब्ध नहीं"));
        tv.setTextColor(CLR_TEXT);
        tv.setTextSize(14f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setLayoutParams(new LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(tv);
        Switch sw = new Switch(this);
        sw.setChecked(!locked && on);
        sw.setEnabled(!locked);
        sw.setAlpha(locked ? 0.45f : 1f);
        styleSwitch(sw);
        sw.setOnCheckedChangeListener(locked ? null : l);
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        swLp.setMargins(dp(10), 0, 0, 0);       // small gap between the label and the switch
        row.addView(sw, swLp);
        return row;
    }

    // ═══════════════ Auto-off timer of every floating button ═══════════════
    private static final String[] TIMER_FEATURES = new String[]{"freeze", "ghost", "teleport"};
    private final View[] timerRows = new View[3];

    private TextView buildHintText(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(CLR_TEXT_DIM);
        tv.setTextSize(11.5f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(12));
        tv.setLayoutParams(lp);
        return tv;
    }

    /** Title on the left, neon switch on the right. The Switch is child 1 of the returned row. */
    private LinearLayout buildSwitchRow(String text, boolean on, CompoundButton.OnCheckedChangeListener l) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(10));
        row.setLayoutParams(lp);
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(CLR_TEXT);
        tv.setTextSize(14f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(tv);
        Switch sw = new Switch(this);
        styleSwitch(sw);
        sw.setChecked(on);
        sw.setOnCheckedChangeListener(l);
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        swLp.setMargins(dp(10), 0, 0, 0);       // small gap between the label and the switch
        row.addView(sw, swLp);
        return row;
    }

    private View buildTimerCard() {
        LinearLayout card = buildCard();
        card.addView(buildSectionLabel(s("Auto-off Timer","مؤقّت الإيقاف التلقائي","Minuteur d'arrêt auto","ऑटो-ऑफ टाइमर")));
        card.addView(buildHintText(s(
            "Turn it on for a button to switch that feature off by itself after the time you choose. The button shows the countdown.",
            "فعّله لأي زر ليُلغى تفعيل الميزة تلقائيًا بعد المدة التي تختارها، ويظهر العدّ التنازلي على الزر نفسه.",
            "Activez-le pour un bouton : la fonction s'arrête seule après la durée choisie. Le bouton affiche le compte à rebours.",
            "किसी बटन के लिए चालू करें: चुनी गई अवधि के बाद फ़ीचर अपने आप बंद हो जाएगा। बटन पर उलटी गिनती दिखेगी।")));
        String[] names = new String[]{
            s("Freeze","تجميد","Geler","फ्रीज"),
            s("Ghost","اختفاء","Fantôme","घोस्ट"),
            s("Teleport","انتقال","Téléport","टेलीपोर्ट")};
        for (int i = 0; i < 3; i++) {
            View row = buildTimerRow(i, names[i]);
            timerRows[i] = row;
            card.addView(row);
        }
        refreshTimerRows();
        return card;
    }

    /** A feature that is server-locked or disabled in Settings has no button, so its timer row is hidden too. */
    private void refreshTimerRows() {
        boolean anyVisible = false;
        boolean[] userVis = new boolean[]{frzVisible, ghoVisible, telVisible};
        for (int i = 0; i < 3; i++) {
            View r = timerRows[i];
            if (r == null) continue;
            boolean show = userVis[i] && !SignalConfig.isFeatureLocked(this, TIMER_FEATURES[i]);
            r.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show) anyVisible = true;
        }
        if (timerSettingsCard != null) {
            timerSettingsCard.setVisibility(anyVisible ? View.VISIBLE : View.GONE);
        }
    }

    private TextView buildStepButton(String text) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextColor(CLR_RED);
        b.setTextSize(22f);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setGravity(Gravity.CENTER);
        b.setClickable(true);
        NeonUi.setBg(b, NeonUi.panel(this, 10, false));
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(46)));
        return b;
    }

    private View buildTimerRow(final int index, String name) {
        final LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams boxLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        boxLp.setMargins(0, 0, 0, dp(6));
        box.setLayoutParams(boxLp);

        // duration controls:  [ - ]  [ 10 ]  [ + ]   (seconds)
        final LinearLayout durBox = new LinearLayout(this);
        durBox.setOrientation(LinearLayout.VERTICAL);
        durBox.addView(buildSettingLabel(s("Duration (seconds)","المدة (بالثواني)","Durée (secondes)","अवधि (सेकंड)")));
        LinearLayout ctl = new LinearLayout(this);
        ctl.setOrientation(LinearLayout.HORIZONTAL);
        ctl.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams ctlLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ctlLp.setMargins(0, 0, 0, dp(12));
        ctl.setLayoutParams(ctlLp);

        final EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_NUMBER);
        et.setSingleLine(true);
        et.setSelectAllOnFocus(true);
        et.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(4)});
        et.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        et.setGravity(Gravity.CENTER);
        et.setTextColor(CLR_TEXT);
        et.setTextSize(18f);
        et.setTypeface(Typeface.DEFAULT_BOLD);
        NeonUi.setBg(et, NeonUi.panel(this, 10, true));
        et.setPadding(dp(8), 0, dp(8), 0);
        LinearLayout.LayoutParams etLp = new LinearLayout.LayoutParams(0, dp(46), 1f);
        etLp.setMargins(dp(10), 0, dp(10), 0);
        et.setLayoutParams(etLp);
        et.setText(String.valueOf(SignalConfig.getBtnTimerSecs(this, index)));

        TextView minus = buildStepButton("−");
        TextView plus  = buildStepButton("+");
        ctl.addView(minus);
        ctl.addView(et);
        ctl.addView(plus);
        durBox.addView(ctl);
        durBox.setVisibility(SignalConfig.isBtnTimerEnabled(this, index) ? View.VISIBLE : View.GONE);

        // typing: saved live (clamped 1..3600); the field itself is tidied when the user is done
        et.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence c, int a, int b, int d) {}
            public void onTextChanged(CharSequence c, int a, int b, int d) {}
            public void afterTextChanged(Editable e) {
                String t = e.toString().trim();
                if (t.length() == 0) return;
                try {
                    int v = Integer.parseInt(t);
                    SignalConfig.saveBtnTimerSecs(MainActivity.this, index, v);
                    if (v > SignalConfig.BTN_TIMER_MAX_SECS) et.setText(String.valueOf(SignalConfig.BTN_TIMER_MAX_SECS));
                } catch (NumberFormatException ignored) {}
            }
        });
        final Runnable tidy = new Runnable() {
            public void run() { et.setText(String.valueOf(SignalConfig.getBtnTimerSecs(MainActivity.this, index))); }
        };
        et.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            public void onFocusChange(View v, boolean has) { if (!has) tidy.run(); }
        });
        et.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            public boolean onEditorAction(TextView v, int actionId, KeyEvent ev) {
                tidy.run();
                et.clearFocus();
                try {
                    android.view.inputmethod.InputMethodManager imm =
                        (android.view.inputmethod.InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
                    if (imm != null) imm.hideSoftInputFromWindow(et.getWindowToken(), 0);
                } catch (Throwable ignored) {}
                return true;
            }
        });
        minus.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                int secs = SignalConfig.getBtnTimerSecs(MainActivity.this, index) - 1;
                SignalConfig.saveBtnTimerSecs(MainActivity.this, index, secs);
                // [TEMP_LOG_START]
                AppLogger.cfg("MainActivity.timerCfg", "btn=" + index + " timerSecs=" + secs);
                // [TEMP_LOG_END]
                tidy.run();
            }
        });
        plus.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                int secs = SignalConfig.getBtnTimerSecs(MainActivity.this, index) + 1;
                SignalConfig.saveBtnTimerSecs(MainActivity.this, index, secs);
                // [TEMP_LOG_START]
                AppLogger.cfg("MainActivity.timerCfg", "btn=" + index + " timerSecs=" + secs);
                // [TEMP_LOG_END]
                tidy.run();
            }
        });

        box.addView(buildSwitchRow(name, SignalConfig.isBtnTimerEnabled(this, index), new CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(CompoundButton b, boolean on) {
                SignalConfig.saveBtnTimerEnabled(MainActivity.this, index, on);
                // [TEMP_LOG_START]
                AppLogger.cfg("MainActivity.timerCfg", "btn=" + index + " timerEnabled=" + on);
                // [TEMP_LOG_END]
                durBox.setVisibility(on ? View.VISIBLE : View.GONE);
                playSettingsOnSound(on);
            }
        }));
        box.addView(durBox);
        return box;
    }

    // ═══════════════ Computer: keyboard shortcuts ═══════════════
    private LinearLayout pcOptions;
    private View pcAccessBox;
    private FxViews.GlowButton pcPauseBtn;
    private Dialog keyCaptureDialog, keyListDialog;

    private void dismissKeyDialogs() {
        try { if (keyCaptureDialog != null) keyCaptureDialog.dismiss(); } catch (Throwable ignored) {}
        try { if (keyListDialog != null) keyListDialog.dismiss(); } catch (Throwable ignored) {}
        keyCaptureDialog = null; keyListDialog = null;
        HotkeyService.capturing = false;
    }

    private String hotkeyLabel(String action) {
        if (SignalConfig.HK_FREEZE.equals(action))   return s("Freeze","تجميد","Geler","फ्रीज");
        if (SignalConfig.HK_GHOST.equals(action))    return s("Ghost","اختفاء","Fantôme","घोस्ट");
        if (SignalConfig.HK_TELEPORT.equals(action)) return s("Teleport","انتقال","Téléport","टेलीपोर्ट");
        if (SignalConfig.HK_HIDE.equals(action))     return s("Hide / Show buttons","إخفاء / إظهار الأزرار","Masquer / Afficher les boutons","बटन छिपाएँ / दिखाएँ");
        return s("Pause key","زر الإيقاف","Touche pause","पॉज़ कुंजी");
    }

    private String keyName(int code) {
        if (code <= 0) return s("Not set","غير محدد","Non définie","सेट नहीं");
        String n = KeyEvent.keyCodeToString(code);
        if (n.startsWith("KEYCODE_")) n = n.substring(8);
        return n.replace('_', ' ');
    }

    private boolean isReservedKey(int k) {
        return k == KeyEvent.KEYCODE_BACK || k == KeyEvent.KEYCODE_HOME || k == KeyEvent.KEYCODE_APP_SWITCH
            || k == KeyEvent.KEYCODE_POWER || k == KeyEvent.KEYCODE_SLEEP || k == KeyEvent.KEYCODE_WAKEUP
            || k == KeyEvent.KEYCODE_UNKNOWN;
    }

    private FxViews.GlowButton buildChoiceButton(String text) {
        final float scL = Immersive.real(this).widthPixels / 941f;
        int btnW = Immersive.real(this).widthPixels - dp(40) - dp(44);
        FxViews.GlowButton btn = new FxViews.GlowButton(this, scL, FxViews.GlowButton.CHOICE, btnW / scL, dp(54) / scL);
        btn.setText(text);
        btn.setSelectedLook(false, false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(btnW, dp(54));
        lp.setMargins(0, 0, 0, dp(10));
        btn.setLayoutParams(lp);
        return btn;
    }

    private View buildPcCard() {
        LinearLayout card = buildCard();
        card.addView(buildSectionLabel(s("Computer","الكمبيوتر","Ordinateur","कंप्यूटर")));
        card.addView(buildSwitchRow(
            s("Keyboard shortcuts","اختصارات لوحة المفاتيح","Raccourcis clavier","कीबोर्ड शॉर्टकट"),
            SignalConfig.isPcModeEnabled(this),
            new CompoundButton.OnCheckedChangeListener() {
                public void onCheckedChanged(CompoundButton b, boolean on) {
                    SignalConfig.savePcModeEnabled(MainActivity.this, on);
                    // [TEMP_LOG_START]
                    AppLogger.cfg("MainActivity.pcCfg", "pcMode=" + on);
                    // [TEMP_LOG_END]
                    if (pcOptions != null) pcOptions.setVisibility(on ? View.VISIBLE : View.GONE);
                    refreshPcState();
                    // Switching it off must also bring back hidden buttons right away.
                    if (SignalOverlayService.isRunning) commitSettings();
                    playSettingsOnSound(on);
                }
            }));
        card.addView(buildHintText(s(
            "Control the features from your computer keyboard.",
            "تحكّم في الميزات من لوحة مفاتيح الكمبيوتر.",
            "Contrôlez les fonctions avec le clavier de l'ordinateur.",
            "कंप्यूटर कीबोर्ड से फ़ीचर नियंत्रित करें।")));

        pcOptions = new LinearLayout(this);
        pcOptions.setOrientation(LinearLayout.VERTICAL);
        pcOptions.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // keyboard access (Android needs the user to allow it once, in its own settings)
        LinearLayout access = new LinearLayout(this);
        access.setOrientation(LinearLayout.VERTICAL);
        access.addView(buildHintText(s(
            "Allow keyboard access once so the shortcuts also work over the game.",
            "اسمح بالوصول إلى لوحة المفاتيح مرة واحدة كي تعمل الاختصارات فوق اللعبة أيضًا.",
            "Autorisez l'accès au clavier une fois pour que les raccourcis marchent aussi dans le jeu.",
            "एक बार कीबोर्ड एक्सेस की अनुमति दें ताकि शॉर्टकट गेम के ऊपर भी काम करें।")));
        FxViews.GlowButton allow = buildChoiceButton(s("Allow keyboard access","السماح بالوصول للوحة المفاتيح","Autoriser l'accès clavier","कीबोर्ड एक्सेस दें"));
        allow.setSelectedLook(true, true);
        allow.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                // [TEMP_LOG_START]
                AppLogger.ui("MainActivity.pcCfg", "Opening Accessibility Settings for hotkey service");
                // [TEMP_LOG_END]
                try { startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); } catch (Throwable ignored) {}
            }
        });
        access.addView(allow);
        pcAccessBox = access;
        pcOptions.addView(access);

        // 1st button: customize the keys
        FxViews.GlowButton custom = buildChoiceButton(s("Customize keys","تخصيص الأزرار","Personnaliser les touches","कुंजियाँ सेट करें"));
        custom.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showCustomizeKeys(); }
        });
        pcOptions.addView(custom);

        // 2nd button: the pause key
        pcPauseBtn = buildChoiceButton("");
        pcPauseBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                showKeyCapture(SignalConfig.HK_PAUSE, new Runnable() { public void run() { refreshPcState(); } });
            }
        });
        pcOptions.addView(pcPauseBtn);
        pcOptions.addView(buildHintText(s(
            "Press the pause key to stop all shortcuts without stopping the service. Press it again to resume.",
            "اضغط زر الإيقاف لتعطيل كل الاختصارات دون إيقاف الخدمة، واضغطه مرة أخرى لاستئنافها.",
            "Appuyez sur la touche pause pour suspendre tous les raccourcis sans arrêter le service. Appuyez à nouveau pour reprendre.",
            "सेवा बंद किए बिना सभी शॉर्टकट रोकने के लिए पॉज़ कुंजी दबाएँ; फिर दबाने पर वे दोबारा चालू होंगे।")));
        card.addView(pcOptions);
        pcOptions.setVisibility(SignalConfig.isPcModeEnabled(this) ? View.VISIBLE : View.GONE);
        refreshPcState();
        return card;
    }

    /** Pause-key text and the "allow keyboard access" box follow the real state. */
    private void refreshPcState() {
        if (pcPauseBtn != null) {
            pcPauseBtn.setText(s("Pause key: ","زر الإيقاف: ","Touche pause : ","पॉज़ कुंजी: ")
                + keyName(SignalConfig.getHotkey(this, SignalConfig.HK_PAUSE)));
        }
        if (pcAccessBox != null) pcAccessBox.setVisibility(HotkeyService.isEnabled(this) ? View.GONE : View.VISIBLE);
    }

    private void toast(String msg) { android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show(); }

    private TextView buildDialogButton(String text, boolean strong) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextColor(strong ? CLR_TEXT : CLR_RED);
        b.setTextSize(13f);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setGravity(Gravity.CENTER);
        b.setClickable(true);
        NeonUi.setBg(b, NeonUi.panel(this, 10, strong));
        return b;
    }

    private Dialog newNeonDialog(LinearLayout content) {
        Dialog d = new Dialog(this);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        NeonUi.setBg(content, NeonUi.panel(this, 20, true));
        content.setPadding(dp(22), dp(22), dp(22), dp(22));
        d.setContentView(content);
        if (d.getWindow() != null) {
            d.getWindow().setBackgroundDrawable(new ColorDrawable(0x00000000));
            int w = Math.min(dp(340), Immersive.real(this).widthPixels - dp(32));
            d.getWindow().setLayout(w, WindowManager.LayoutParams.WRAP_CONTENT);
        }
        return d;
    }

    /** Waits for ONE key press on the computer keyboard and assigns it to the action. */
    private void showKeyCapture(final String action, final Runnable onChanged) {
        dismissKeyDialogs2();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText(hotkeyLabel(action));
        title.setTextColor(CLR_RED);
        title.setTextSize(15f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(title);
        TextView msg = new TextView(this);
        msg.setText(s("Press the key you want on your keyboard…","اضغط الزر الذي تريده من لوحة المفاتيح…","Appuyez sur la touche voulue de votre clavier…","अपने कीबोर्ड पर वांछित कुंजी दबाएँ…"));
        msg.setTextColor(CLR_TEXT);
        msg.setTextSize(14f);
        msg.setPadding(0, dp(14), 0, dp(6));
        box.addView(msg);
        TextView cur = new TextView(this);
        cur.setText(s("Current: ","الحالي: ","Actuelle : ","वर्तमान: ") + keyName(SignalConfig.getHotkey(this, action)));
        cur.setTextColor(CLR_TEXT_DIM);
        cur.setTextSize(12f);
        cur.setPadding(0, 0, 0, dp(16));
        box.addView(cur);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        TextView clear  = buildDialogButton(s("Clear","مسح","Effacer","हटाएँ"), false);
        TextView cancel = buildDialogButton(s("Cancel","إلغاء","Annuler","रद्द करें"), true);
        LinearLayout.LayoutParams l1 = new LinearLayout.LayoutParams(0, dp(44), 1f);
        l1.setMargins(0, 0, dp(8), 0);
        LinearLayout.LayoutParams l2 = new LinearLayout.LayoutParams(0, dp(44), 1f);
        btns.addView(clear, l1);
        btns.addView(cancel, l2);
        box.addView(btns);

        final Dialog d = newNeonDialog(box);
        final boolean[] changed = new boolean[]{false};
        clear.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                SignalConfig.saveHotkey(MainActivity.this, action, 0);
                // [TEMP_LOG_START]
                AppLogger.cfg("MainActivity.hotkey", "Cleared hotkey action=" + action);
                // [TEMP_LOG_END]
                changed[0] = true;
                d.dismiss();
            }
        });
        cancel.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { d.dismiss(); } });
        d.setOnKeyListener(new DialogInterface.OnKeyListener() {
            public boolean onKey(DialogInterface di, int keyCode, KeyEvent ev) {
                if (keyCode == KeyEvent.KEYCODE_BACK) return false;           // normal "close"
                if (ev.getAction() != KeyEvent.ACTION_DOWN || ev.getRepeatCount() > 0) return true;
                if (isReservedKey(keyCode)) {
                    toast(s("This key can't be used","لا يمكن استخدام هذا الزر","Cette touche ne peut pas être utilisée","यह कुंजी उपयोग नहीं हो सकती"));
                    return true;
                }
                String owner = SignalConfig.getHotkeyOwner(MainActivity.this, keyCode);
                if (owner != null && !owner.equals(action)) {
                    toast(s("Already used for: ","مستخدم بالفعل لـ: ","Déjà utilisée pour : ","पहले से उपयोग में: ") + hotkeyLabel(owner));
                    return true;
                }
                SignalConfig.saveHotkey(MainActivity.this, action, keyCode);
                // [TEMP_LOG_START]
                AppLogger.cfg("MainActivity.hotkey", "Assigned hotkey action=" + action + " keyCode=" + keyCode);
                // [TEMP_LOG_END]
                changed[0] = true;
                d.dismiss();
                return true;
            }
        });
        d.setOnDismissListener(new DialogInterface.OnDismissListener() {
            public void onDismiss(DialogInterface di) {
                HotkeyService.capturing = false;          // shortcuts work again
                if (keyCaptureDialog == d) keyCaptureDialog = null;
                if (changed[0] && onChanged != null) onChanged.run();
            }
        });
        keyCaptureDialog = d;
        HotkeyService.capturing = true;                   // while waiting, a key must NOT trigger its old shortcut
        d.show();
    }

    private void dismissKeyDialogs2() {
        try { if (keyCaptureDialog != null) keyCaptureDialog.dismiss(); } catch (Throwable ignored) {}
        keyCaptureDialog = null;
        HotkeyService.capturing = false;
    }

    /** List of the shortcut actions with the key of each; tap a row to change its key. */
    private void showCustomizeKeys() {
        try { if (keyListDialog != null) keyListDialog.dismiss(); } catch (Throwable ignored) {}
        java.util.List<String> enabledActions = new java.util.ArrayList<String>();
        if (frzVisible && !SignalConfig.isFeatureLocked(this, "freeze")) enabledActions.add(SignalConfig.HK_FREEZE);
        if (ghoVisible && !SignalConfig.isFeatureLocked(this, "ghost")) enabledActions.add(SignalConfig.HK_GHOST);
        if (telVisible && !SignalConfig.isFeatureLocked(this, "teleport")) enabledActions.add(SignalConfig.HK_TELEPORT);
        enabledActions.add(SignalConfig.HK_HIDE);
        final String[] actions = enabledActions.toArray(new String[0]);
        final TextView[] keyViews = new TextView[actions.length];

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText(s("Customize keys","تخصيص الأزرار","Personnaliser les touches","कुंजियाँ सेट करें"));
        title.setTextColor(CLR_RED);
        title.setTextSize(15f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(title);
        TextView hint = buildHintText(s(
            "Tap a key box, then press the key you want. Each key switches its feature on/off.",
            "اضغط على مربع الزر ثم اضغط الزر الذي تريده. كل زر يفعّل الميزة أو يلغي تفعيلها.",
            "Touchez une case puis appuyez sur la touche voulue. Chaque touche active/désactive sa fonction.",
            "किसी कुंजी-बॉक्स को दबाएँ, फिर वांछित कुंजी दबाएँ। हर कुंजी अपना फ़ीचर चालू/बंद करती है।"));
        hint.setPadding(0, dp(8), 0, 0);
        box.addView(hint);

        final Runnable refresh = new Runnable() {
            public void run() {
                for (int i = 0; i < actions.length; i++)
                    keyViews[i].setText(keyName(SignalConfig.getHotkey(MainActivity.this, actions[i])));
            }
        };
        for (int i = 0; i < actions.length; i++) {
            final String a = actions[i];
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rl.setMargins(0, 0, 0, dp(10));
            row.setLayoutParams(rl);
            TextView name = new TextView(this);
            name.setText(hotkeyLabel(a));
            name.setTextColor(CLR_TEXT);
            name.setTextSize(14f);
            name.setTypeface(Typeface.DEFAULT_BOLD);
            name.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(name);
            TextView key = buildDialogButton("", true);
            key.setSingleLine(true);
            key.setEllipsize(android.text.TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams keyLp = new LinearLayout.LayoutParams(dp(130), dp(44));
            keyLp.setMargins(dp(10), 0, 0, 0);  // small gap between the label and the key box
            key.setLayoutParams(keyLp);
            key.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { showKeyCapture(a, refresh); }
            });
            keyViews[i] = key;
            row.addView(key);
            box.addView(row);
        }
        refresh.run();

        TextView close = buildDialogButton(s("Close","إغلاق","Fermer","बंद करें"), false);
        LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44));
        cl.setMargins(0, dp(6), 0, 0);
        box.addView(close, cl);

        final Dialog d = newNeonDialog(box);
        close.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { d.dismiss(); } });
        d.setOnDismissListener(new DialogInterface.OnDismissListener() {
            public void onDismiss(DialogInterface di) { if (keyListDialog == d) keyListDialog = null; }
        });
        keyListDialog = d;
        d.show();
    }

    private View buildLanguageCard() {
        LinearLayout card = buildCard();
        card.addView(buildSectionLabel(s("Language","اللغة","Langue","भाषा")));
        String[] labels = { "English", "العربية", "Français", "हिन्दी" };
        String[] codes  = { SignalConfig.LANG_EN, SignalConfig.LANG_AR,
                            SignalConfig.LANG_FR, SignalConfig.LANG_HI };
        for (int i = 0; i < labels.length; i++) {
            final String code = codes[i];
            final float scL = Immersive.real(this).widthPixels / 941f;
            int btnW = Immersive.real(this).widthPixels - dp(40) - dp(44);
            FxViews.GlowButton btn = new FxViews.GlowButton(this, scL, FxViews.GlowButton.CHOICE, btnW / scL, dp(54) / scL);
            btn.setText(labels[i]);
            btn.setSelectedLook(lang.equals(code), false);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(btnW, dp(54));
            lp.setMargins(0, 0, 0, dp(10));
            btn.setLayoutParams(lp);
            btn.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    lang = code;
                    SignalConfig.saveLanguage(MainActivity.this, code);
                    // [TEMP_LOG_START]
                    AppLogger.cfg("MainActivity.language", "Changed language=" + code);
                    // [TEMP_LOG_END]
                    rebuildUI();
                }
            });
            card.addView(btn);
        }
        return card;
    }

    private void rebuildUI() {
        FrameLayout frame = (FrameLayout) mainPage.getParent();
        frame.removeAllViews();
        mainPage     = buildMainPage();
        settingsPage = buildSettingsPage();
        frame.addView(mainPage);
        frame.addView(settingsPage);
        settingsPage.setVisibility(View.VISIBLE);
        mainPage.setVisibility(View.GONE);
        showingSettings = true;
        restoreAppIcon();
    }

    private int pageAnimToken = 0;

    /** Slide + fade + slight scale between the main page and the settings page; safe against rapid taps. */
    private void animatePage(final View from, final View to, final boolean forward) {
        if (from == null || to == null) return;
        final int token = ++pageAnimToken;
        from.animate().cancel();
        to.animate().cancel();
        to.setVisibility(View.VISIBLE);
        to.setAlpha(0f);
        to.setTranslationX(forward ? dp(36) : -dp(36));
        to.setScaleX(0.97f); to.setScaleY(0.97f);
        from.animate().setStartDelay(0).alpha(0f).translationX(forward ? -dp(28) : dp(28)).scaleX(0.97f).scaleY(0.97f)
            .setDuration(220).withLayer().setInterpolator(new android.view.animation.AccelerateDecelerateInterpolator())
            .withEndAction(new Runnable() {
                @Override public void run() {
                    // Only the latest animation may hide/reset a page.
                    if (token != pageAnimToken) return;
                    from.setVisibility(View.GONE);
                    from.setTranslationX(0f); from.setAlpha(1f); from.setScaleX(1f); from.setScaleY(1f);
                }
            }).start();
        to.animate().alpha(1f).translationX(0f).scaleX(1f).scaleY(1f)
            .setDuration(300).setStartDelay(60).withLayer().setInterpolator(new android.view.animation.DecelerateInterpolator(1.6f))
            .start();
    }

    private void showOverlayPreviewForSettings() {
        // The floating buttons are shown temporarily while editing their appearance,
        // even when the regular overlay service is not enabled.
        Intent preview = new Intent(this, SignalOverlayService.class);
        preview.setAction(SignalOverlayService.ACTION_UPDATE_BUTTONS);
        preview.putExtra("SETTINGS_PREVIEW", true);
        try { startService(preview); } catch (Exception ignored) {}
    }

    private void openSettings() {
        showingSettings = true;
        // [TEMP_LOG_START]
        AppLogger.ui("MainActivity.openSettings", "Entered settings page");
        // [TEMP_LOG_END]
        animatePage(mainPage, settingsPage, true);
        // Refresh feature labels and lock state when entering settings
        refreshPaidFeatureLabels(settingsPage);
        refreshFeatureSettingsVisibility();
        refreshTimerRows();
        applySettingsLockState(settingsPage);
    }

    private void closeSettings() {
        showingSettings = false;
        // [TEMP_LOG_START]
        AppLogger.ui("MainActivity.closeSettings", "Exited settings page vpnActive=" + vpnActive);
        // [TEMP_LOG_END]
        animatePage(settingsPage, mainPage, false);
        if (vpnActive && SignalConfig.areOverlayControlsEnabled(this)) {
            // Network is running: keep the real floating buttons, just re-apply settings.
            Intent keep = new Intent(this, SignalOverlayService.class);
            keep.setAction(SignalOverlayService.ACTION_UPDATE_BUTTONS);
            try { startService(keep); } catch (Exception ignored) {}
        } else {
            // Only the temporary settings preview was showing: remove it.
            try { stopService(new Intent(this, SignalOverlayService.class)); } catch (Exception ignored) {}
        }
    }

    @Override
    public void onBackPressed() {
        if (showingSettings) closeSettings();
        else super.onBackPressed();
    }

    // ── VPN button ────────────────────────────────────────────────────────────
    private void styleVpnButton(boolean active) {
        if (vpnToggle == null) return;
        vpnToggle.setActive(active);
        if (active) {
            vpnToggle.setText(s("Stop Network","إيقاف الشبكة","Arrêter le Réseau","नेटवर्क बंद करें"));
            if (timerStartMs == 0L) timerStartMs = android.os.SystemClock.elapsedRealtime();
            timerHandler.removeCallbacks(timerTick);
            timerHandler.post(timerTick);
        } else {
            vpnToggle.setText(s("Start Network","تشغيل الشبكة","Démarrer le Réseau","नेटवर्क शुरू करें"));
            timerStartMs = 0L;
            // Do not stop the UI ticker: the server-authoritative countdown must keep moving
            // even when the VPN itself is stopped.
            updateTimer();
            timerHandler.removeCallbacks(timerTick); timerHandler.post(timerTick);
        }
    }

    private void stylePickButton(String text) {
        if (appPickBtn == null) return;
        appPickBtn.setText(text);
    }

    // ── Permissions ───────────────────────────────────────────────────────────
    private void requestPermissionsAndStart() {
        try { ServerGuard.networkChanging(); } catch (Throwable ignored) {}
        awaitingPermission = true;
        awaitingSince = android.os.SystemClock.elapsedRealtime();
        try {
            if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
                AppLogger.event("APP", "MainActivity.requestPermissionsAndStart", "Requesting overlay permission");
                startActivityForResult(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName())), REQ_OVERLAY);
                return;
            }
            Intent vp = VpnService.prepare(this);
            if (vp != null) {
                AppLogger.event("APP", "MainActivity.requestPermissionsAndStart", "Requesting VPN permission");
                startActivityForResult(vp, REQ_VPN);
            } else {
                launchServices();
            }
        } catch (Throwable t) {
            // If the system screen cannot open, Start must not stay blocked forever.
            awaitingPermission = false;
            AppLogger.error("APP", "MainActivity.requestPermissionsAndStart", "Failed opening permission flow", t);
            android.widget.Toast.makeText(this,
                s("Could not start the network service", "تعذر تشغيل خدمة الشبكة", "Impossible de démarrer le service réseau", "नेटवर्क सेवा शुरू नहीं हो सकी"),
                android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    private void launchServices() {
        try { ServerGuard.networkChanging(); } catch (Throwable ignored) {}
        awaitingPermission = false;
        vpnActive = true;
        CoreLinkService.syncFeatureToggles(this);
        // Starting the network enables the normal floating controls again.
        SignalConfig.saveOverlayControlsEnabled(this, true);
        styleVpnButton(true);
        String pkg = targetPkg != null ? targetPkg : "";
        AppLogger.event("VPN", "MainActivity.launchServices", "Starting CoreLinkService targetPkg=" + (pkg.isEmpty() ? "<none>" : pkg));
        Intent vi = new Intent(this, CoreLinkService.class);
        vi.setAction(CoreLinkService.ACTION_SET_APP);
        vi.putExtra(CoreLinkService.EXTRA_TARGET_PKG, pkg);
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(vi); else startService(vi);
        } catch (Throwable t) {
            vpnActive = false;
            styleVpnButton(false);
            AppLogger.error("VPN", "MainActivity.launchServices", "Failed starting CoreLinkService", t);
            android.widget.Toast.makeText(this,
                s("Could not start the network service", "تعذر تشغيل خدمة الشبكة", "Impossible de démarrer le service réseau", "नेटवर्क सेवा शुरू नहीं हो सकी"),
                android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        if (SignalConfig.areOverlayControlsEnabled(this)) startOverlayService();
        if (licensePoller != null) licensePoller.pokeNow();
    }

    private void haltAllServices() {
        AppLogger.event("VPN", "MainActivity.haltAllServices", "Stopping VPN and overlay services");
        try { ServerGuard.networkChanging(); } catch (Throwable ignored) {}
        awaitingPermission = false;
        try { CoreLinkService.requestStop(); } catch (Throwable ignored) {}
        try { stopService(new Intent(this, CoreLinkService.class)); } catch (Throwable ignored) {}
        try { stopService(new Intent(this, SignalOverlayService.class)); } catch (Throwable ignored) {}
        vpnActive = false;
        styleVpnButton(false);
    }

    private void updateAppDisplay(String appName) {
        try {
            PackageManager pm = getPackageManager();
            Drawable icon = pm.getApplicationIcon(targetPkg);
            if (appIconView != null) {
                appIconView.setImageDrawable(icon);
                appIconView.setVisibility(View.VISIBLE);
            }
            if (appPickBtn != null) appPickBtn.setShowGrid(false);
        } catch (Exception e) {
            if (appIconView != null) appIconView.setVisibility(View.GONE);
            if (appPickBtn != null) appPickBtn.setShowGrid(true);
        }
        if (tvTarget != null) { tvTarget.setText(appName); tvTarget.setTextColor(0xFFFF2A2A); }
        // Update button text using current language
        if (appPickBtn != null)
            stylePickButton(s("Change App","تغيير التطبيق","Changer d'App","ऐप बदलें"));
    }

    private void restoreAppIcon() {
        if (targetPkg == null) return;
        try {
            PackageManager pm = getPackageManager();
            String label = pm.getApplicationLabel(
                pm.getApplicationInfo(targetPkg, 0)).toString();
            updateAppDisplay(label);
        } catch (Exception e) {
            targetPkg = null;
            SignalConfig.saveTargetPkg(this, null);
        }
    }

    private void dispatchTargetUpdate() {
        // Selecting/changing a target while the VPN is OFF must only persist the
        // choice. Starting ACTION_SET_APP here used to start/restart the VPN
        // tunnel without the user's VPN consent and could crash or destabilize
        // the app. launchServices() applies the saved target after permission.
        if (!vpnActive) return;
        Intent u = new Intent(this, CoreLinkService.class);
        u.setAction(CoreLinkService.ACTION_SET_APP);
        u.putExtra(CoreLinkService.EXTRA_TARGET_PKG, targetPkg != null ? targetPkg : "");
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(u);
            else startService(u);
        } catch (Exception e) {
            // [TEMP_LOG_START]
            AppLogger.error("VPN", "MainActivity.dispatchTargetUpdate", "Failed starting CoreLinkService for target update", e);
            // [TEMP_LOG_END]
            android.widget.Toast.makeText(this,
                s("Target saved; restart the network service to apply it", "تم حفظ التطبيق المستهدف؛ أعد تشغيل خدمة الشبكة لتطبيقه", "Cible enregistrée ; redémarrez le service réseau", "लक्ष्य सहेजा गया; लागू करने के लिए नेटवर्क सेवा पुनः शुरू करें"),
                android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    private void commitSettings() {
        SignalConfig.saveOverlay(this, cfgSize, cfgAlpha, cfgIconSize, cfgShape, cfgSound);
        if (showingSettings) {
            // Preview is created only after the user changes a floating-button setting,
            // never merely by entering the Settings page.
            Intent i = new Intent(this, SignalOverlayService.class);
            i.setAction(SignalOverlayService.ACTION_UPDATE_BUTTONS);
            i.putExtra("SETTINGS_PREVIEW", true);
            try { startService(i); } catch (Exception e) {
                // [TEMP_LOG_START]
                AppLogger.warn("OVERLAY", "MainActivity.commitSettings", "Preview startService failed: " + e.getMessage());
                // [TEMP_LOG_END]
            }
        } else if (SignalConfig.areOverlayControlsEnabled(this) && vpnActive && SignalOverlayService.isRunning) {
            Intent i = new Intent(this, SignalOverlayService.class);
            i.setAction(SignalOverlayService.ACTION_UPDATE_BUTTONS);
            try { startService(i); } catch (Exception e) {
                // [TEMP_LOG_START]
                AppLogger.warn("OVERLAY", "MainActivity.commitSettings", "Update startService failed: " + e.getMessage());
                // [TEMP_LOG_END]
            }
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == LogViewerDialog.REQ_EXPORT_LOG) {
            LogViewerDialog.handleCreateDocumentResult(this, res, data);
            return;
        }
        if (req == REQ_APP_PICKER) {
            pickerOpening = false;
            try {
                if (res == RESULT_OK && data != null) {
                    String pkg = data.getStringExtra("PACKAGE");
                    String label = data.getStringExtra("LABEL");
                    if (pkg != null && !pkg.trim().isEmpty()) {
                        String candidate = pkg.trim();
                        // Validate the package before mutating persistent state or touching the VPN service.
                        getPackageManager().getApplicationInfo(candidate, 0);
                        targetPkg = candidate;
                        SignalConfig.saveTargetPkg(this, targetPkg);
                        AppLogger.event("APP", "MainActivity.onActivityResult", "Selected targetPkg=" + targetPkg);
                        updateAppDisplay(label != null && !label.trim().isEmpty() ? label : targetPkg);
                        dispatchTargetUpdate();
                    }
                }
            } catch (Throwable e) {
                AppLogger.error("APP", "MainActivity.onActivityResult", "Failed applying selected target app", e);
                try {
                    android.widget.Toast.makeText(this,
                        s("Could not apply selected application", "تعذر تطبيق التطبيق المحدد", "Impossible d’appliquer l’application choisie", "चुना गया ऐप लागू नहीं हो सका"),
                        android.widget.Toast.LENGTH_LONG).show();
                } catch (Throwable ignored) {}
            }
            return;
        }
        if (req == REQ_VPN) {
            if (res == RESULT_OK) {
                AppLogger.event("VPN", "MainActivity.onActivityResult", "VPN permission granted");
                launchServices();
            } else {
                awaitingPermission = false;
                AppLogger.warn("VPN", "MainActivity.onActivityResult", "VPN permission denied resultCode=" + res);
            }
        } else if (req == REQ_OVERLAY) {
            if (Build.VERSION.SDK_INT >= 23 && Settings.canDrawOverlays(this)) {
                AppLogger.event("OVERLAY", "MainActivity.onActivityResult", "Overlay permission granted");
                requestPermissionsAndStart();
            } else {
                awaitingPermission = false;
                AppLogger.warn("OVERLAY", "MainActivity.onActivityResult", "Overlay permission denied");
            }
        }
    }

    // ── UI helpers ────────────────────────────────────────────────────────────
    private LinearLayout buildCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        NeonUi.setBg(card, NeonUi.panel(this, 20, false));
        card.setPadding(dp(22), dp(22), dp(22), dp(22));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(14));
        card.setLayoutParams(lp);
        return card;
    }

    private TextView buildSectionLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(CLR_RED);
        tv.setTextSize(13f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setLetterSpacing(0.06f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(14));
        tv.setLayoutParams(lp);
        return tv;
    }

    private TextView buildSettingLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(CLR_TEXT);
        tv.setTextSize(12f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(6));
        tv.setLayoutParams(lp);
        return tv;
    }

    /** Neon look for switches, matching the rest of the design. */
    private void styleSwitch(Switch sw) {
        NeonUi.styleSwitch(this, sw);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    // ═══════════════ Neon UI kit (drawn in a 941 x 1671 design space) ═══════════════
    static final class FxViews {

        private FxViews() {}

        static final int RED     = 0xFFE1020F;
        static final int RED_HI  = 0xFFFF2A2A;
        static final int RED_DK  = 0xFF8A0008;
        static final int WHITE   = 0xFFF2F2F4;

        // ───────────────────────── helpers ─────────────────────────

        static Paint paint(int color, Paint.Style style, float w) {
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(color);
            p.setStyle(style);
            p.setStrokeWidth(w);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            return p;
        }

        /** A crisp stroke pen. (No blur / halo: everything is drawn razor sharp.) */
        static final class Pen {
            final Paint core;
            final Paint halo;      // kept only so older call sites still compile; it is never drawn
            final int coreA;
            final int haloA;

            Pen(int color, float w, float blur) {
                core = paint(color, Paint.Style.STROKE, w);
                halo = paint(color, Paint.Style.STROKE, w);
                coreA = Color.alpha(color);
                haloA = coreA;
            }

            Pen alpha(float m) {
                core.setAlpha((int) (coreA * m));
                return this;
            }

            void path(Canvas c, Path p) { c.drawPath(p, core); }
            void line(Canvas c, float x1, float y1, float x2, float y2) { c.drawLine(x1, y1, x2, y2, core); }
            void circle(Canvas c, float cx, float cy, float r) { c.drawCircle(cx, cy, r, core); }
            void arc(Canvas c, RectF r, float start, float sweep) { c.drawArc(r, start, sweep, false, core); }
            void rrect(Canvas c, RectF r, float rx) { c.drawRoundRect(r, rx, rx, core); }
        }

        static void fit(Paint p, String t, float maxW, float maxSize) {
            p.setTextSize(maxSize);
            float w = p.measureText(t);
            if (w > maxW && w > 0f) p.setTextSize(maxSize * maxW / w);
        }

        /** Letter-spacing breaks Arabic/Hindi joining, so only apply it to Latin text. */
        static void spacing(Paint p, String t, float ls) {
            boolean latin = true;
            for (int i = 0; i < t.length(); i++) { if (t.charAt(i) > 0x24F) { latin = false; break; } }
            p.setLetterSpacing(latin ? ls : 0f);
        }

        static float centerBaseline(Paint p, float cy) {
            return cy - (p.ascent() + p.descent()) / 2f;
        }

        static Typeface face(String family, int style) {
            try { return Typeface.create(family, style); }
            catch (Exception e) { return Typeface.create(Typeface.SANS_SERIF, style); }
        }

        // ───────────────────────── icons (all drawn around cx,cy) ─────────────────────────

        static void iconAntenna(Canvas c, float cx, float cy, Pen pen) {
            RectF in  = new RectF(cx - 13, cy - 21, cx + 13, cy + 5);
            RectF out = new RectF(cx - 25, cy - 33, cx + 25, cy + 17);
            pen.arc(c, in, 325f, 70f);   // right inner
            pen.arc(c, in, 145f, 70f);   // left inner
            pen.arc(c, out, 330f, 60f);
            pen.arc(c, out, 150f, 60f);
            Paint dot = paint(RED, Paint.Style.FILL, 1f);
            c.drawCircle(cx, cy - 8, 4.5f, dot);
            pen.line(c, cx, cy - 4, cx - 15, cy + 28);
            pen.line(c, cx, cy - 4, cx + 15, cy + 28);
            pen.line(c, cx - 9, cy + 16, cx + 9, cy + 16);
        }

        static void iconTarget(Canvas c, float cx, float cy, Pen pen) {
            pen.circle(c, cx, cy, 21);
            pen.circle(c, cx, cy, 9);
            pen.line(c, cx, cy - 31, cx, cy - 15);
            pen.line(c, cx, cy + 15, cx, cy + 31);
            pen.line(c, cx - 31, cy, cx - 15, cy);
            pen.line(c, cx + 15, cy, cx + 31, cy);
            c.drawCircle(cx, cy, 3.2f, paint(RED, Paint.Style.FILL, 1f));
        }

        static void iconGear(Canvas c, float cx, float cy, Pen pen) {
            Path p = new Path();
            final int teeth = 8;
            final float ro = 25f, ri = 19f;
            for (int i = 0; i < teeth; i++) {
                double a = Math.toRadians(i * 360.0 / teeth);
                double[] off = {-13, -8, 8, 13};
                float[] rad = {ri, ro, ro, ri};
                for (int k = 0; k < 4; k++) {
                    double ang = a + Math.toRadians(off[k]);
                    float x = cx + (float) (Math.cos(ang) * rad[k]);
                    float y = cy + (float) (Math.sin(ang) * rad[k]);
                    if (i == 0 && k == 0) p.moveTo(x, y); else p.lineTo(x, y);
                }
            }
            p.close();
            pen.path(c, p);
            pen.circle(c, cx, cy, 9);
        }

        static void iconGrid(Canvas c, float cx, float cy, Pen pen) {
            float a = 20f, g = 6f;
            float x0 = cx - g / 2 - a, x1 = cx + g / 2;
            float y0 = cy - g / 2 - a, y1 = cy + g / 2;
            pen.rrect(c, new RectF(x0, y0, x0 + a, y0 + a), 4);
            pen.rrect(c, new RectF(x1, y0, x1 + a, y0 + a), 4);
            pen.rrect(c, new RectF(x0, y1, x0 + a, y1 + a), 4);
            pen.rrect(c, new RectF(x1, y1, x1 + a, y1 + a), 4);
        }

        static void iconStopwatch(Canvas c, float cx, float cy, Pen pen) {
            pen.circle(c, cx, cy + 3, 24);
            pen.line(c, cx, cy - 21, cx, cy - 30);
            pen.line(c, cx - 7, cy - 30, cx + 7, cy - 30);
            pen.line(c, cx + 19, cy - 14, cx + 25, cy - 20);
            Path hand = new Path();
            hand.moveTo(cx, cy - 11);
            hand.lineTo(cx, cy + 3);
            hand.lineTo(cx + 10, cy + 12);
            pen.path(c, hand);
        }

        /** White rocket pointing to the upper right. */
        static void iconRocket(Canvas c, float cx, float cy, Pen pen) {
            c.save();
            c.translate(cx, cy);
            c.rotate(45f);
            Path body = new Path();
            body.moveTo(0, -25);
            body.cubicTo(11, -15, 10, 5, 7, 13);
            body.lineTo(-7, 13);
            body.cubicTo(-10, 5, -11, -15, 0, -25);
            body.close();
            pen.path(c, body);
            pen.circle(c, 0, -7, 4.2f);
            Path fl = new Path();
            fl.moveTo(-7, 3); fl.lineTo(-16, 15); fl.lineTo(-7, 13);
            pen.path(c, fl);
            Path fr = new Path();
            fr.moveTo(7, 3); fr.lineTo(16, 15); fr.lineTo(7, 13);
            pen.path(c, fr);
            Path flame = new Path();
            flame.moveTo(-4, 17); flame.quadTo(0, 31, 4, 17);
            pen.path(c, flame);
            c.restore();
        }

        static void iconDoubleChevron(Canvas c, float x, float cy, float h, float gap, Pen pen) {
            for (int i = 0; i < 2; i++) {
                Path p = new Path();
                float xx = x + i * gap;
                p.moveTo(xx, cy - h);
                p.lineTo(xx + h * 0.8f, cy);
                p.lineTo(xx, cy + h);
                pen.path(c, p);
            }
        }

        // ───────────────────────── page background ─────────────────────────

        static final class Background extends View {
            private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint bandPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Pen main  = new Pen(0xFFFF1E1E, 6f, 9f);
            private final Pen thin  = new Pen(0xCCC80012, 3f, 5f);
            private final Pen faint = new Pen(0x77B00010, 2f, 3f);
            private final Pen far   = new Pen(0x44A0000E, 2f, 0f);

            Background(Context ctx) {
                super(ctx);
                bandPaint.setStyle(Paint.Style.FILL);
            }

            @Override protected void onDraw(Canvas canvas) {
                try { draw0(canvas); } catch (Throwable ignored) { }
            }

            private void draw0(Canvas canvas) {
                int w = getWidth(), h = getHeight();
                float s = w / 941f;
                canvas.drawColor(0xFF030001);

                // soft dark-red vignette in the middle of the screen
                fill.setShader(new RadialGradient(w / 2f, h * 0.55f, w * 1.15f,
                    new int[]{0x1E300004, 0x00000000}, new float[]{0f, 1f}, Shader.TileMode.CLAMP));
                canvas.drawRect(0, 0, w, h, fill);

                // red floor glow near the bottom
                // (the rect is drawn far larger than the screen so the squash transform can never
                //  leave a hard edge / black band at the bottom)
                canvas.save();
                canvas.scale(1f, 0.42f, w / 2f, h * 0.93f);
                fill.setShader(new RadialGradient(w / 2f, h * 0.93f, w * 0.62f,
                    new int[]{0x55E00010, 0x1C900008, 0x00000000}, new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
                canvas.drawRect(-w, h * 0.93f - w * 2f, w * 2f, h * 0.93f + w * 2f, fill);
                canvas.restore();
                fill.setShader(null);

                // four corner light streaks
                corner(canvas, s, 1.00f, 0f, 0f, 1f, 1f);
                corner(canvas, s, 1.00f, w, 0f, -1f, 1f);
                corner(canvas, s, 0.60f, 0f, h, 1f, -1f);
                corner(canvas, s, 0.60f, w, h, -1f, -1f);
            }

            private void corner(Canvas c, float s, float a, float tx, float ty, float sx, float sy) {
                c.save();
                c.translate(tx, ty);
                c.scale(sx * s, sy * s);
                main.alpha(a); thin.alpha(a); faint.alpha(a); far.alpha(a);

                Path band = new Path();
                band.moveTo(0, 222); band.lineTo(0, 168); band.lineTo(170, 0); band.lineTo(226, 0); band.close();
                bandPaint.setShader(new LinearGradient(0, 200, 190, 0,
                    new int[]{0x00000000, (int) (0x50 * a) << 24 | 0xE00010, 0x00000000},
                    new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
                c.drawPath(band, bandPaint);
                bandPaint.setShader(null);

                main.line(c, 0, 222, 222, 0);
                thin.line(c, 0, 172, 172, 0);
                faint.line(c, 0, 126, 126, 0);
                faint.line(c, 0, 262, 262, 0);
                far.line(c, 0, 340, 340, 0);
                far.line(c, 0, 420, 420, 0);
                c.restore();
            }
        }

        // ───────────────────────── avatar ring + photo ─────────────────────────

        static final class Avatar extends View {
            private final float s;
            private Bitmap scaled;       // pre-scaled once to the exact on-screen size => razor sharp
            private int scaledPx = -1;
            private final Paint photo = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
            private final Paint shade = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint dark  = paint(0xFF050001, Paint.Style.FILL, 1f);
            private final Pen faint   = new Pen(0xCCC8000F, 1.8f, 0f);
            private final Pen arcs    = new Pen(0xFFE8101C, 7f, 0f);
            private final Pen ringIn  = new Pen(0xFFFF2A2A, 3.4f, 0f);
            private final Pen ringHot = new Pen(0xFFFF6A6A, 1.2f, 0f);

            static final float CX = 155f, CY = 155f;     // view is 310 x 310 design units
            static final float PHOTO_R = 116f;

            // The finished photo is shared: SplashActivity builds it in the background while the
            // loading bar runs, so the main screen never has to decode the big PNG on the UI thread.
            private static final Object CACHE_LOCK = new Object();
            private static Bitmap cachedScaled;
            private static int cachedPx = -1;

            Avatar(Context ctx, float s) {
                super(ctx);
                this.s = s;
            }

            /** Builds (off the UI thread) and caches the photo for the given design scale. */
            static void prewarm(Context ctx, float s) {
                try {
                    int target = Math.max(2, Math.round(PHOTO_R * 2f * s));
                    synchronized (CACHE_LOCK) { if (cachedScaled != null && cachedPx == target) return; }
                    Bitmap b = buildScaled(ctx.getApplicationContext(), target);
                    if (b != null) synchronized (CACHE_LOCK) { cachedScaled = b; cachedPx = target; }
                } catch (Throwable ignored) { }
            }

            /**
             * Decodes the PNG already reduced by a power of two (never below 2x the final size, so
             * the result is as sharp as before), crops the photo (the PNG's own thin ring is cut
             * away) and shrinks it in halving steps to the exact on-screen size.
             */
            private static Bitmap buildScaled(Context ctx, int target) {
                try {
                    int rid = ctx.getResources().getIdentifier("profile_circle", "drawable", ctx.getPackageName());
                    if (rid == 0) return null;
                    BitmapFactory.Options bounds = new BitmapFactory.Options();
                    bounds.inJustDecodeBounds = true;
                    bounds.inScaled = false;
                    BitmapFactory.decodeResource(ctx.getResources(), rid, bounds);
                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
                    int fullSide = Math.round(Math.min(bounds.outWidth, bounds.outHeight) * 0.89f);
                    int sample = 1;
                    while (fullSide / (sample * 2) >= target * 2) sample *= 2;

                    BitmapFactory.Options o = new BitmapFactory.Options();
                    o.inScaled = false;
                    o.inDither = false;
                    o.inPreferredConfig = Bitmap.Config.ARGB_8888;
                    o.inSampleSize = sample;
                    Bitmap src = BitmapFactory.decodeResource(ctx.getResources(), rid, o);
                    if (src == null) return null;

                    int bw = src.getWidth(), bh = src.getHeight();
                    int side = Math.round(Math.min(bw, bh) * 0.89f);
                    Bitmap cur = Bitmap.createBitmap(src, (bw - side) / 2, (bh - side) / 2, side, side);
                    if (cur != src) src.recycle();
                    while (cur.getWidth() / 2 >= target) {
                        Bitmap half = Bitmap.createScaledBitmap(cur, cur.getWidth() / 2, cur.getHeight() / 2, true);
                        if (half != cur) cur.recycle();
                        cur = half;
                    }
                    Bitmap fin = (cur.getWidth() == target) ? cur : Bitmap.createScaledBitmap(cur, target, target, true);
                    if (cur != fin) cur.recycle();
                    return fin;
                } catch (Throwable t) {
                    return null;
                }
            }

            private void prepare() {
                int target = Math.max(2, Math.round(PHOTO_R * 2f * s));
                if (target == scaledPx && scaled != null) return;
                Bitmap b = null;
                synchronized (CACHE_LOCK) { if (cachedScaled != null && cachedPx == target) b = cachedScaled; }
                if (b == null) {
                    b = buildScaled(getContext().getApplicationContext(), target);
                    if (b != null) synchronized (CACHE_LOCK) { cachedScaled = b; cachedPx = target; }
                }
                if (b != null) { scaled = b; scaledPx = target; }
            }

            @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
                super.onSizeChanged(w, h, ow, oh);
                prepare();
            }

            @Override protected void onDraw(Canvas c) {
                try { draw0(c); } catch (Throwable ignored) { }
            }

            private void draw0(Canvas c) {
                if (scaled == null) prepare();
                c.save();
                c.scale(s, s);
                final float cx = CX, cy = CY;

                // 1) the photo, clipped to a perfect anti-aliased circle
                c.drawCircle(cx, cy, PHOTO_R, dark);
                if (scaled != null) {
                    BitmapShader sh = new BitmapShader(scaled, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                    Matrix m = new Matrix();
                    m.postScale(1f / s, 1f / s);                       // 1 bitmap px == 1 screen px
                    m.postTranslate(cx - PHOTO_R, cy - PHOTO_R);
                    sh.setLocalMatrix(m);
                    photo.setShader(sh);
                    c.drawCircle(cx, cy, PHOTO_R, photo);
                    photo.setShader(null);
                }
                // soft red/dark vignette so the photo melts into the ring (as in the design)
                shade.setShader(new RadialGradient(cx, cy, PHOTO_R,
                    new int[]{0x00000000, 0x00000000, 0x00000000, 0x80700008},
                    new float[]{0f, 0.90f, 0.97f, 1f}, Shader.TileMode.CLAMP));
                c.drawCircle(cx, cy, PHOTO_R, shade);
                shade.setShader(null);

                // 2) faint outer arcs just beyond the ring
                RectF rf = new RectF(cx - 139, cy - 139, cx + 139, cy + 139);
                faint.arc(c, rf, 18f, 46f);
                faint.arc(c, rf, 200f, 36f);
                faint.arc(c, rf, 292f, 20f);
                faint.arc(c, rf, 104f, 24f);

                // 3) the segmented thick ring: bright blocks of different weights
                float[][] seg = {
                    // start, sweep, width, alpha
                    {-107f, 82f, 6.5f, 1.00f},   // top, long bright arc
                    { -20f, 12f, 3.0f, 0.80f},
                    {  -2f, 32f, 7.5f, 1.00f},   // right
                    {  38f, 30f, 6.5f, 0.95f},   // lower right
                    {  72f, 24f, 8.5f, 1.00f},  // bottom block
                    { 100f, 28f, 6.0f, 0.90f},
                    { 132f, 14f, 3.0f, 0.70f},
                    { 150f, 56f, 6.0f, 0.92f},   // left
                    { 212f, 40f, 3.2f, 0.75f},
                };
                RectF rr = new RectF(cx - 128.5f, cy - 128.5f, cx + 128.5f, cy + 128.5f);
                for (float[] g : seg) {
                    arcs.core.setStrokeWidth(g[2]);
                    arcs.alpha(g[3]);
                    arcs.core.setStrokeCap(Paint.Cap.BUTT);
                    arcs.arc(c, rr, g[0], g[1]);
                }

                // 4) thin bright inner ring hugging the photo
                ringIn.circle(c, cx, cy, 119f);
                ringHot.circle(c, cx, cy, 119f);
                c.restore();
            }
        }

        // ───────────────────────── title + subtitle ─────────────────────────

        static final class Title extends View {
            private final float s;
            private final Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint sub = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint lineL = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint lineR = new Paint(Paint.ANTI_ALIAS_FLAG);

            Title(Context ctx, float s) {
                super(ctx);
                this.s = s;
                txt.setTypeface(face("sans-serif-black", Typeface.ITALIC));
                txt.setTextAlign(Paint.Align.CENTER);
                txt.setTextSkewX(-0.12f);
                sub.setTypeface(face("sans-serif-medium", Typeface.NORMAL));
                sub.setTextAlign(Paint.Align.CENTER);
                sub.setColor(0xFFBBBBC0);
                sub.setLetterSpacing(0.2f);
                lineL.setStrokeWidth(2f); lineR.setStrokeWidth(2f);
            }

            @Override protected void onDraw(Canvas c) {
                try { draw0(c); } catch (Throwable ignored) { }
            }

            private void draw0(Canvas c) {
                c.save();
                c.scale(s, s);
                String t = "Drandi-TN";
                fit(txt, t, 470f, 100f);
                float size = txt.getTextSize();
                float base = 82f;
                txt.setShader(new LinearGradient(0, base - size * 0.72f, 0, base,
                    new int[]{0xFFFF3B3B, 0xFFE0101C, 0xFF9C0010}, new float[]{0f, 0.45f, 1f}, Shader.TileMode.CLAMP));
                c.drawText(t, 470f, base, txt);

                String st = "Network Optimizer";
                fit(sub, st, 360f, 31f);
                c.drawText(st, 470f, centerBaseline(sub, 119f), sub);

                lineL.setShader(new LinearGradient(137, 0, 272, 0, 0x00E1020F, 0xFFE1020F, Shader.TileMode.CLAMP));
                lineR.setShader(new LinearGradient(668, 0, 806, 0, 0xFFE1020F, 0x00E1020F, Shader.TileMode.CLAMP));
                c.drawLine(137, 119, 272, 119, lineL);
                c.drawLine(668, 119, 806, 119, lineR);
                c.restore();
            }
        }

        // ───────────────────────── stopwatch panel ─────────────────────────

        static final class TimerPanel extends View {
            private final float s;
            private long seconds = 0;
            private final Pen frame  = new Pen(0xFFFF2A2A, 3f, 0f);
            private final Pen chevA  = new Pen(0xFFFF2020, 13f, 8f);
            private final Pen chevB  = new Pen(0xFFE1020F, 7f, 6f);
            private final Pen chevC  = new Pen(0xCCB8000F, 5f, 4f);
            private final Pen icon   = new Pen(0xFFE8101A, 5f, 6f);
            private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint digit = new Paint(Paint.ANTI_ALIAS_FLAG);

            TimerPanel(Context ctx, float s) {
                super(ctx);
                this.s = s;
                fill.setStyle(Paint.Style.FILL);
                digit.setStyle(Paint.Style.FILL);
                digit.setColor(0xFFEC1018);
            }

            private boolean countdownMode = false;
            void setCountdownMode(boolean cd) { if (cd != countdownMode) { countdownMode = cd; invalidate(); } }
            void setSeconds(long sec) {
                if (sec < 0) sec = 0;
                if (sec == seconds) return;
                seconds = sec;
                invalidate();
            }

            @Override protected void onDraw(Canvas c) {
                try { draw0(c); } catch (Throwable ignored) { }
            }

            private void draw0(Canvas c) {
                c.save();
                c.scale(s, s);
                // local origin = ref (125, 505)
                final float ox = 125f, oy = 505f;
                c.translate(-ox, -oy);

                // centre panel (hexagon)
                Path hex = new Path();
                hex.moveTo(247, 515); hex.lineTo(690, 515); hex.lineTo(735, 570);
                hex.lineTo(690, 626); hex.lineTo(247, 626); hex.lineTo(205, 570); hex.close();
                fill.setShader(new LinearGradient(0, 515, 0, 626,
                    new int[]{0xFF3A0004, 0xFF160002, 0xFF0C0001, 0xFF2A0003},
                    new float[]{0f, 0.35f, 0.7f, 1f}, Shader.TileMode.CLAMP));
                c.drawPath(hex, fill);
                fill.setShader(null);
                frame.path(c, hex);

                // chevrons, left then mirrored right
                for (int side = 0; side < 2; side++) {
                    c.save();
                    if (side == 1) c.scale(-1f, 1f, 470f, 570f);
                    Path a = new Path();
                    a.moveTo(240, 517); a.lineTo(192, 570); a.lineTo(240, 624);
                    chevA.path(c, a);
                    Path b = new Path();
                    b.moveTo(213, 523); b.lineTo(168, 570); b.lineTo(213, 618);
                    chevB.path(c, b);
                    Path d = new Path();
                    d.moveTo(160, 551); d.lineTo(144, 570); d.lineTo(160, 589);
                    chevC.path(c, d);
                    c.restore();
                }

                iconStopwatch(c, 291f, 568f, icon);

                // 7-segment digits
                long h = seconds / 3600, m = (seconds / 60) % 60, sc = seconds % 60;
                int[] d = {(int) ((h / 10) % 10), (int) (h % 10), (int) (m / 10), (int) (m % 10), (int) (sc / 10), (int) (sc % 10)};
                float[] xs = {370f, 410f, 478f, 518f, 586f, 626f};
                float top = 545f, hgt = 50f, wd = 32f, t = 6.5f;
                Path all = new Path();
                for (int i = 0; i < 6; i++) addDigit(all, d[i], xs[i], top, wd, hgt, t);
                addColon(all, 456f, top, hgt, t);
                addColon(all, 564f, top, hgt, t);

                c.save();
                c.translate(0, top + hgt);
                c.skew(-0.2f, 0f);
                c.translate(0, -(top + hgt));
                c.drawPath(all, digit);
                c.restore();
                c.restore();
            }

            private static final int[] MASK = {0x3F, 0x06, 0x5B, 0x4F, 0x66, 0x6D, 0x7D, 0x07, 0x7F, 0x6F};

            private void addDigit(Path p, int dgt, float x, float y, float w, float h, float t) {
                int m = MASK[dgt];
                float g = 1.6f;
                float xl = x + t / 2f, xr = x + w - t / 2f;
                float yt = y + t / 2f, ym = y + h / 2f, yb = y + h - t / 2f;
                if ((m & 1) != 0)  hseg(p, xl + g, xr - g, yt, t);
                if ((m & 2) != 0)  vseg(p, xr, yt + g, ym - g, t);
                if ((m & 4) != 0)  vseg(p, xr, ym + g, yb - g, t);
                if ((m & 8) != 0)  hseg(p, xl + g, xr - g, yb, t);
                if ((m & 16) != 0) vseg(p, xl, ym + g, yb - g, t);
                if ((m & 32) != 0) vseg(p, xl, yt + g, ym - g, t);
                if ((m & 64) != 0) hseg(p, xl + g, xr - g, ym, t);
            }

            private void hseg(Path p, float x0, float x1, float cy, float t) {
                float k = t / 2f;
                p.moveTo(x0, cy); p.lineTo(x0 + k, cy - k); p.lineTo(x1 - k, cy - k);
                p.lineTo(x1, cy); p.lineTo(x1 - k, cy + k); p.lineTo(x0 + k, cy + k); p.close();
            }

            private void vseg(Path p, float cx, float y0, float y1, float t) {
                float k = t / 2f;
                p.moveTo(cx, y0); p.lineTo(cx + k, y0 + k); p.lineTo(cx + k, y1 - k);
                p.lineTo(cx, y1); p.lineTo(cx - k, y1 - k); p.lineTo(cx - k, y0 + k); p.close();
            }

            private void addColon(Path p, float x, float y, float h, float t) {
                float r = t * 0.62f;
                p.addRoundRect(new RectF(x, y + h * 0.28f - r, x + 2 * r, y + h * 0.28f + r), 2f, 2f, Path.Direction.CW);
                p.addRoundRect(new RectF(x, y + h * 0.72f - r, x + 2 * r, y + h * 0.72f + r), 2f, 2f, Path.Direction.CW);
            }
        }

        // ───────────────────────── divider with notch ─────────────────────────

        static final class Divider extends View {
            private final float s;
            private final Pen line = new Pen(0xFFE1020F, 2.5f, 5f);
            private final Pen notch = new Pen(0xFFFF2A2A, 3f, 5f);
            private final Paint fill = paint(0xFF2A0003, Paint.Style.FILL, 1f);

            Divider(Context ctx, float s) {
                super(ctx);
                this.s = s;
            }

            @Override protected void onDraw(Canvas c) {
                try { draw0(c); } catch (Throwable ignored) { }
            }

            private void draw0(Canvas c) {
                c.save();
                c.scale(s, s);
                // local origin = ref (50, 636): line at ref y = 650
                float y = 14f;
                Path tri = new Path();
                tri.moveTo(420, y); tri.lineTo(520, y);
                tri.lineTo(494, y); tri.lineTo(470, y + 18); tri.lineTo(446, y); tri.close();
                c.drawPath(tri, fill);
                line.line(c, 8, y, 420 - 26, y);
                line.line(c, 520 + 26, y, 834, y);
                line.line(c, 394, y, 446, y);
                line.line(c, 494, y, 546, y);
                Path v = new Path();
                v.moveTo(446, y); v.lineTo(470, y + 18); v.lineTo(494, y);
                notch.path(c, v);
                c.restore();
            }
        }

        // ───────────────────────── card (frame + header) ─────────────────────────

        static final class Card extends View {
            static final int ICON_ANTENNA = 0;
            static final int ICON_TARGET  = 1;

            private final float s;
            private final float w, h;
            private final int iconType;
            private final boolean statusDot;
            private final String title;
            private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint stripe = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint head = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Pen border = new Pen(0xFFE1020F, 3f, 7f);
            private final Pen icon = new Pen(0xFFFF1020, 4.5f, 5f);

            Card(Context ctx, float s, float refW, float refH, int iconType, String title, boolean statusDot) {
                super(ctx);
                this.s = s; this.w = refW; this.h = refH;
                this.iconType = iconType; this.title = title; this.statusDot = statusDot;
                fill.setStyle(Paint.Style.FILL);
                stripe.setStyle(Paint.Style.FILL);
                head.setTypeface(face("sans-serif", Typeface.BOLD));
                head.setColor(0xFFFF0A14);
                head.setLetterSpacing(0.02f);
            }

            @Override protected void onDraw(Canvas c) {
                try { draw0(c); } catch (Throwable ignored) { }
            }

            private void draw0(Canvas c) {
                c.save();
                c.scale(s, s);
                RectF r = new RectF(3, 3, w - 3, h - 3);
                fill.setShader(new LinearGradient(0, 0, 0, h,
                    new int[]{0xFF1C0203, 0xFF0B0102, 0xFF0F0102}, new float[]{0f, 0.45f, 1f}, Shader.TileMode.CLAMP));
                c.drawRoundRect(r, 36f, 36f, fill);
                fill.setShader(null);

                // border: dimmer at the corners, brightest in the middle
                border.core.setShader(new LinearGradient(0, 0, w, 0,
                    new int[]{0xFF9C000C, 0xFFFF1A22, 0xFF9C000C}, new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
                border.rrect(c, r, 36f);

                // slanted stripes, top right
                for (int i = 0; i < 4; i++) {
                    float x = w - 116f + i * 28f;
                    Path p = new Path();
                    p.moveTo(x + 8, 10); p.lineTo(x + 26, 10); p.lineTo(x + 18, 24); p.lineTo(x, 24); p.close();
                    stripe.setColor(i == 0 ? 0xFF8A0008 : 0xFFC4000F);
                    c.drawPath(p, stripe);
                }

                float iy = (iconType == ICON_ANTENNA) ? 62f : 59f;
                if (iconType == ICON_ANTENNA) iconAntenna(c, 71f, iy, icon);
                else iconTarget(c, 72f, iy, icon);

                spacing(head, title, 0.02f);
                fit(head, title, w - 129f - 40f, 36f);
                c.drawText(title, 129f, centerBaseline(head, iy - 2f), head);

                if (statusDot) {
                    c.drawCircle(59f, 254f, 7f, paint(0xFFE5010F, Paint.Style.FILL, 1f));
                }
                c.restore();
            }
        }

        // ───────────────────────── buttons ─────────────────────────

        static final class GlowButton extends Button {
            static final int START = 0, PICK = 1, SETTINGS = 2, CHOICE = 3;

            private final float s;
            private final int mode;
            private final float w, h;
            private boolean active = false;
            private boolean showGrid = true;

            private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint overlay = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Pen edge   = new Pen(0xFFFF2A2A, 3f, 9f);
            private final Pen edgeDm = new Pen(0xFFE1020F, 3f, 6f);
            private final Pen red    = new Pen(0xFFFF1A22, 4.5f, 5f);
            private final Pen whiteI = new Pen(0xFFF4F4F6, 3.6f, 2f);
            private final Pen brack  = new Pen(0xFFE1020F, 2.5f, 3f);
            private final Pen gleam  = new Pen(0x99FFFFFF, 2f, 0f);

            GlowButton(Context ctx, float s, int mode, float refW, float refH) {
                super(ctx);
                this.s = s; this.mode = mode; this.w = refW; this.h = refH;
                setBackgroundColor(0x00000000);
                setMinHeight(0);
                setMinWidth(0);
                setAllCaps(false);
                setPadding(0, 0, 0, 0);
                fill.setStyle(Paint.Style.FILL);
                overlay.setStyle(Paint.Style.FILL);
                txt.setTypeface(face("sans-serif-medium", Typeface.BOLD));
                txt.setLetterSpacing(0.05f);
                whiteI.core.setStrokeCap(Paint.Cap.ROUND);
            }

            private boolean selected = false, bright = false;
            void setSelectedLook(boolean sel, boolean br) { selected = sel; bright = br; invalidate(); }
            void setActive(boolean a) { active = a; invalidate(); }
            void setShowGrid(boolean g) { showGrid = g; invalidate(); }

            // "Looks locked" without being disabled (the default value false keeps full brightness,
            // which also matters because drawableStateChanged() can run inside the super constructor).
            private boolean lockedLook = false;

            /** Dim look only; the button itself stays tappable. */
            void setLockedLook(boolean locked) { lockedLook = locked; applyAlpha(); }

            private void applyAlpha() {
                float base = (isEnabled() ? 1f : 0.45f) * (lockedLook ? 0.45f : 1f);
                setAlpha(isPressed() ? 0.78f * base : base);
            }

            @Override protected void drawableStateChanged() {
                super.drawableStateChanged();
                applyAlpha();
            }

            private String label() {
                CharSequence cs = getText();
                return cs == null ? "" : cs.toString().toUpperCase(Locale.ROOT);
            }

            @Override protected void onDraw(Canvas c) {
                try { draw0(c); } catch (Throwable ignored) { }
            }

            private void draw0(Canvas c) {
                c.save();
                c.scale(s, s);
                if (mode == START) drawStart(c);
                else if (mode == PICK) drawPick(c);
                else if (mode == CHOICE) drawChoice(c);
                else drawSettings(c);
                c.restore();
            }

            // local origin = ref (110, 822); pill = ref x120..822, y830..953
            private void drawStart(Canvas c) {
                float L = 10f, R = 712f, T = 8f, B = 131f, cy = (T + B) / 2f, cut = 34f;
                Path pill = new Path();
                pill.moveTo(L + cut, T); pill.lineTo(R - cut, T); pill.lineTo(R, cy);
                pill.lineTo(R - cut, B); pill.lineTo(L + cut, B); pill.lineTo(L, cy); pill.close();
                CornerPathEffect round = new CornerPathEffect(20f);
                fill.setPathEffect(round);
                int[] cols = active
                    ? new int[]{0xFF6A0A10, 0xFF3A0006, 0xFF1E0003, 0xFF1A0002, 0xFF340005, 0xFF7A0A12}
                    : new int[]{0xFFFF3434, 0xFFD60C0C, 0xFF7C0000, 0xFF5C0000, 0xFF9E0505, 0xFFFF2424};
                fill.setShader(new LinearGradient(0, T, 0, B, cols,
                    new float[]{0f, 0.10f, 0.45f, 0.62f, 0.92f, 1f}, Shader.TileMode.CLAMP));
                c.drawPath(pill, fill);
                overlay.setPathEffect(round);
                overlay.setShader(new LinearGradient(L, 0, R, 0,
                    new int[]{0x80FF3030, 0x00000000, 0x00000000, 0x80FF3030},
                    new float[]{0f, 0.2f, 0.8f, 1f}, Shader.TileMode.CLAMP));
                c.drawPath(pill, overlay);
                fill.setShader(null); fill.setPathEffect(null);
                overlay.setShader(null); overlay.setPathEffect(null);

                edge.core.setPathEffect(round); edge.halo.setPathEffect(round);
                edge.path(c, pill);

                gleam.line(c, L + 44f, T + 5f, R - 44f, T + 5f);
                // faint inner chevrons at the pointed ends
                Path lc = new Path();
                lc.moveTo(L + 30, cy - 22); lc.lineTo(L + 14, cy); lc.lineTo(L + 30, cy + 22);
                brack.path(c, lc);
                Path rc = new Path();
                rc.moveTo(R - 30, cy - 22); rc.lineTo(R - 14, cy); rc.lineTo(R - 30, cy + 22);
                brack.path(c, rc);

                // corner brackets outside the pill
                for (int i = 0; i < 4; i++) {
                    boolean right = (i & 1) == 1, bottom = (i & 2) == 2;
                    float sx = right ? -1f : 1f, sy = bottom ? -1f : 1f;
                    float mx = right ? (L + R) : 0f;
                    float my = bottom ? (T + B) : 0f;
                    Path b = new Path();
                    b.moveTo(mx + sx * (L + 14), my + sy * (T + 4f));
                    b.lineTo(mx + sx * (L + 30), my + sy * (T - 6f));
                    b.moveTo(mx + sx * (L + 14), my + sy * (T + 4f));
                    b.lineTo(mx + sx * (L + 14), my + sy * (T + 16f));
                    brack.path(c, b);
                }

                iconRocket(c, 306f - 110f, 890f - 822f, whiteI);

                String t = label();
                spacing(txt, t, 0.05f);
                fit(txt, t, 288f, 37f);
                txt.setColor(0xFFF4F0F0);
                txt.setTextAlign(Paint.Align.CENTER);
                c.drawText(t, 504f - 110f, centerBaseline(txt, cy), txt);

                iconDoubleChevron(c, 730f - 110f, cy, 14f, 15f, red);
            }

            // local origin = ref (100, 1155); rect = ref x108..832, y1162..1265
            private void drawPick(Canvas c) {
                float L = 8f, R = 732f, T = 7f, B = 110f, k = 24f, cy = (T + B) / 2f;
                Path p = new Path();
                p.moveTo(L + k, T); p.lineTo(R - k, T); p.lineTo(R, T + k);
                p.lineTo(R, B - k); p.lineTo(R - k, B); p.lineTo(L + k, B);
                p.lineTo(L, B - k); p.lineTo(L, T + k); p.close();
                fill.setShader(new LinearGradient(0, T, 0, B,
                    new int[]{0xFF1E0406, 0xFF0F0103, 0xFF190305}, new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
                c.drawPath(p, fill);
                fill.setShader(null);
                edgeDm.path(c, p);

                // inner lines on both sides + outer corner ticks
                brack.line(c, L + 10f, T + 28f, L + 10f, B - 28f);
                brack.line(c, R - 10f, T + 28f, R - 10f, B - 28f);
                for (int i = 0; i < 4; i++) {
                    boolean right = (i & 1) == 1, bottom = (i & 2) == 2;
                    float sx = right ? -1f : 1f, sy = bottom ? -1f : 1f;
                    float mx = right ? (L + R) : 0f, my = bottom ? (T + B) : 0f;
                    brack.line(c, mx + sx * (L - 2f), my + sy * (T + k + 6f), mx + sx * (L + k - 2f), my + sy * (T - 4f));
                }

                if (showGrid) iconGrid(c, 336f - 100f, 1214f - 1155f, red);

                String t = label();
                txt.setColor(0xFFFF0A14);
                txt.setTextAlign(Paint.Align.CENTER);
                spacing(txt, t, 0.05f);
                fit(txt, t, 176f, 32f);
                c.drawText(t, 480f - 100f, centerBaseline(txt, cy), txt);

                iconDoubleChevron(c, 607f - 100f, cy, 12f, 13f, red);
            }

            /** Same chamfered neon button as "Select App", for any size (used inside Settings). */
            private void drawChoice(Canvas c) {
                float L = 6f, R = w - 6f, T = 6f, B = h - 6f;
                float k = Math.min(22f, (B - T) / 3f), cy = (T + B) / 2f;
                Path p = new Path();
                p.moveTo(L + k, T); p.lineTo(R - k, T); p.lineTo(R, T + k);
                p.lineTo(R, B - k); p.lineTo(R - k, B); p.lineTo(L + k, B);
                p.lineTo(L, B - k); p.lineTo(L, T + k); p.close();
                int[] cols = selected
                    ? new int[]{0xFFFF3434, 0xFFD60C0C, 0xFF7C0000, 0xFF5C0000, 0xFF9E0505, 0xFFFF2424}
                    : new int[]{0xFF1E0406, 0xFF0F0103, 0xFF190305, 0xFF190305, 0xFF0F0103, 0xFF1E0406};
                float[] pos = selected
                    ? new float[]{0f, 0.10f, 0.45f, 0.62f, 0.92f, 1f}
                    : new float[]{0f, 0.2f, 0.45f, 0.62f, 0.9f, 1f};
                fill.setShader(new LinearGradient(0, T, 0, B, cols, pos, Shader.TileMode.CLAMP));
                c.drawPath(p, fill);
                fill.setShader(null);
                if (selected || bright) edge.path(c, p); else edgeDm.path(c, p);

                float in = Math.min(28f, (B - T) * 0.28f);
                brack.line(c, L + 10f, T + in, L + 10f, B - in);
                brack.line(c, R - 10f, T + in, R - 10f, B - in);
                for (int i = 0; i < 4; i++) {
                    boolean right = (i & 1) == 1, bottom = (i & 2) == 2;
                    float sx = right ? -1f : 1f, sy = bottom ? -1f : 1f;
                    float mx = right ? (L + R) : 0f, my = bottom ? (T + B) : 0f;
                    brack.line(c, mx + sx * (L - 2f), my + sy * (T + k + 4f), mx + sx * (L + k - 2f), my + sy * (T - 4f));
                }
                if (selected) gleam.line(c, L + k + 20f, T + 5f, R - k - 20f, T + 5f);

                String t = label();
                txt.setColor(selected ? 0xFFF4F0F0 : 0xFFFF0A14);
                txt.setTextAlign(Paint.Align.CENTER);
                spacing(txt, t, 0.05f);
                fit(txt, t, w - 150f, Math.max(20f, (B - T) * 0.40f));
                c.drawText(t, w / 2f, centerBaseline(txt, cy), txt);
                if (selected) iconDoubleChevron(c, R - 62f, cy, Math.min(12f, (B - T) * 0.2f), 13f, red);
            }

            // local origin = ref (50, 1382); rr = ref x58..884, y1390..1508
            private void drawSettings(Canvas c) {
                RectF r = new RectF(8f, 8f, 834f, 126f);
                fill.setShader(new LinearGradient(0, 8, 0, 126,
                    new int[]{0xFF140103, 0xFF2C0002, 0xFF4A0204}, new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
                c.drawRoundRect(r, 38f, 38f, fill);
                fill.setShader(null);
                overlay.setShader(new LinearGradient(8, 0, 834, 0,
                    new int[]{0x00000000, 0x30FF1A1A, 0x00000000}, new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
                c.drawRoundRect(r, 38f, 38f, overlay);
                overlay.setShader(null);
                edge.rrect(c, r, 38f);

                iconGear(c, 148f - 50f, 1449f - 1382f, red);
                red.line(c, 222f - 50f, 1425f - 1382f, 222f - 50f, 1473f - 1382f);

                String t = label();
                txt.setColor(0xFFF4F0F0);
                txt.setTextAlign(Paint.Align.LEFT);
                spacing(txt, t, 0.05f);
                fit(txt, t, 480f, 34f);
                c.drawText(t, 260f - 50f, centerBaseline(txt, 67f), txt);

                Path ch = new Path();
                ch.moveTo(819f - 50f, 1436f - 1382f);
                ch.lineTo(834f - 50f, 1449f - 1382f);
                ch.lineTo(819f - 50f, 1462f - 1382f);
                red.path(c, ch);
            }
        }
    }

    static final class Immersive {
        static final int BG = 0xFF030001;

        private Immersive() {}

        @SuppressWarnings("deprecation")
        static void apply(Activity a) {
            try {
                Window w = a.getWindow();
                w.setBackgroundDrawable(new ColorDrawable(BG));
                w.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN
                         | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                         | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS);
                if (Build.VERSION.SDK_INT >= 21) {
                    w.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS
                               | WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
                    w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
                    w.setStatusBarColor(Color.TRANSPARENT);
                    w.setNavigationBarColor(Color.TRANSPARENT);
                }
                if (Build.VERSION.SDK_INT >= 28) {
                    WindowManager.LayoutParams lp = w.getAttributes();
                    lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                    w.setAttributes(lp);
                }
                if (Build.VERSION.SDK_INT >= 29) {
                    w.setNavigationBarContrastEnforced(false);
                    w.setStatusBarContrastEnforced(false);
                }
                hideBars(a);
            } catch (Throwable ignored) { }
        }

        @SuppressWarnings("deprecation")
        static void hideBars(Activity a) {
            try {
                if (Build.VERSION.SDK_INT >= 19) {
                    a.getWindow().getDecorView().setSystemUiVisibility(
                        View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
                }
            } catch (Throwable ignored) { }
        }

        /** Full physical screen size, including the area under the navigation bar. */
        static android.util.DisplayMetrics real(Activity a) {
            android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
            try { a.getWindowManager().getDefaultDisplay().getRealMetrics(dm); }
            catch (Throwable t) { dm = a.getResources().getDisplayMetrics(); }
            return dm;
        }
    }

    static final class NeonUi {
        static final int RED      = 0xFFE1020F;
        static final int RED_HI   = 0xFFFF2A2A;
        static final int TEXT     = 0xFFF4F0F0;
        static final int TEXT_DIM = 0xFF9A8A8A;
        static final int FILL_TOP = 0xFF1C0203;
        static final int FILL_BOT = 0xFF0C0102;

        private NeonUi() {}

        static int dp(Context c, float v) {
            return Math.round(v * c.getResources().getDisplayMetrics().density);
        }

        /** Page = the neon corner-streak backdrop with the real content on top. */
        static View page(Context ctx, View content) {
            try {
                FrameLayout f = new FrameLayout(ctx);
                f.setBackgroundColor(Immersive.BG);
                f.addView(new MainActivity.FxViews.Background(ctx),
                    new FrameLayout.LayoutParams(-1, -1));
                f.addView(content, new FrameLayout.LayoutParams(-1, -1));
                return f;
            } catch (Throwable t) {
                return content;
            }
        }

        /** Dark panel with a sharp red border (dim corners, bright centre) and the slanted stripes of the main cards. */
        static Drawable panel(Context c, float radiusDp, boolean bright) {
            return new PanelDrawable(c, radiusDp, bright, radiusDp >= 20f && !bright);
        }

        static final class PanelDrawable extends Drawable {
            private final float r, stroke, dens;
            private final boolean bright, stripes;
            private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint stripe = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final RectF rf = new RectF();

            PanelDrawable(Context c, float radiusDp, boolean bright, boolean stripes) {
                dens = c.getResources().getDisplayMetrics().density;
                r = radiusDp * dens;
                stroke = Math.max(2f, 1.3f * dens);
                this.bright = bright; this.stripes = stripes;
                fill.setStyle(Paint.Style.FILL);
                border.setStyle(Paint.Style.STROKE);
                border.setStrokeWidth(stroke);
                stripe.setStyle(Paint.Style.FILL);
            }

            @Override protected void onBoundsChange(Rect b) {
                fill.setShader(new LinearGradient(0, b.top, 0, b.bottom,
                    new int[]{0xFF1C0203, 0xFF0B0102, 0xFF0F0102}, new float[]{0f, 0.45f, 1f}, Shader.TileMode.CLAMP));
                border.setShader(new LinearGradient(b.left, 0, b.right, 0,
                    new int[]{0xFF9C000C, bright ? 0xFFFF3A3A : 0xFFFF1A22, 0xFF9C000C},
                    new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
            }

            @Override public void draw(Canvas c) {
                Rect b = getBounds();
                if (b.width() <= 0 || b.height() <= 0) return;
                float in = stroke / 2f + 0.5f;
                rf.set(b.left + in, b.top + in, b.right - in, b.bottom - in);
                float rr = Math.min(r, Math.min(rf.width(), rf.height()) / 2f);
                c.drawRoundRect(rf, rr, rr, fill);
                c.drawRoundRect(rf, rr, rr, border);
                if (stripes) {
                    float pitch = 11.5f * dens, wTop = 7.5f * dens, hh = 5.6f * dens, sk = 3.4f * dens;
                    float right = b.right - rr - 6f * dens;
                    float y0 = b.top + 5f * dens;
                    for (int i = 0; i < 4; i++) {
                        float x = right - (4 - i) * pitch;
                        Path p = new Path();
                        p.moveTo(x + sk, y0); p.lineTo(x + sk + wTop, y0);
                        p.lineTo(x + wTop, y0 + hh); p.lineTo(x, y0 + hh); p.close();
                        stripe.setColor(i == 0 ? 0xFF8A0008 : 0xFFC4000F);
                        c.drawPath(p, stripe);
                    }
                }
            }

            @Override public void setAlpha(int a) { fill.setAlpha(a); border.setAlpha(a); stripe.setAlpha(a); }
            @Override public void setColorFilter(ColorFilter cf) { }
            @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        }

        /** Chamfered neon slider handle (same cut corners as the buttons). */
        static final class ThumbDrawable extends Drawable {
            private final int size;
            private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint mark = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final float dens;

            ThumbDrawable(Context c, int sizePx) {
                size = sizePx;
                dens = c.getResources().getDisplayMetrics().density;
                fill.setStyle(Paint.Style.FILL);
                edge.setStyle(Paint.Style.STROKE);
                edge.setStrokeWidth(Math.max(2f, 1.5f * dens));
                edge.setColor(0xFFFF5A5A);
                mark.setStyle(Paint.Style.STROKE);
                mark.setStrokeWidth(Math.max(1.5f, 1.4f * dens));
                mark.setStrokeCap(Paint.Cap.ROUND);
                mark.setColor(0xFFF4F0F0);
            }

            @Override public int getIntrinsicWidth()  { return size; }
            @Override public int getIntrinsicHeight() { return size; }

            @Override public void draw(Canvas c) {
                Rect b = getBounds();
                float in = edge.getStrokeWidth() / 2f + 0.5f;
                float l = b.left + in, t = b.top + in, r = b.right - in, bt = b.bottom - in;
                float k = (r - l) * 0.28f;
                Path p = new Path();
                p.moveTo(l + k, t); p.lineTo(r - k, t); p.lineTo(r, t + k);
                p.lineTo(r, bt - k); p.lineTo(r - k, bt); p.lineTo(l + k, bt);
                p.lineTo(l, bt - k); p.lineTo(l, t + k); p.close();
                fill.setShader(new LinearGradient(0, t, 0, bt,
                    new int[]{0xFFFF3434, 0xFFC4000F, 0xFF7C0000}, new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
                c.drawPath(p, fill);
                c.drawPath(p, edge);
                float cx = (l + r) / 2f, cy = (t + bt) / 2f, h = (bt - t) * 0.20f;
                c.drawLine(cx, cy - h, cx, cy + h, mark);
            }

            @Override public void setAlpha(int a) { fill.setAlpha(a); edge.setAlpha(a); mark.setAlpha(a); }
            @Override public void setColorFilter(ColorFilter cf) { }
            @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        }

        /** Slider: dark engraved track, solid red fill, chamfered handle. */
        static void styleSeekBar(Context c, SeekBar sb) {
            if (sb == null) return;
            try {
                int h = dp(c, 8);
                GradientDrawable bg = new GradientDrawable();
                bg.setShape(GradientDrawable.RECTANGLE);
                bg.setCornerRadius(dp(c, 4));
                bg.setColor(0xFF140103);
                bg.setStroke(Math.max(1, dp(c, 1)), 0xFF8A0008);
                bg.setSize(0, h);
                GradientDrawable pr = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                    new int[]{0xFF8A0008, 0xFFFF2A2A});
                pr.setShape(GradientDrawable.RECTANGLE);
                pr.setCornerRadius(dp(c, 4));
                pr.setSize(0, h);
                ClipDrawable clip = new ClipDrawable(pr, Gravity.LEFT, ClipDrawable.HORIZONTAL);
                LayerDrawable ld = new LayerDrawable(new Drawable[]{bg, clip});
                ld.setId(0, android.R.id.background);
                ld.setId(1, android.R.id.progress);
                sb.setProgressDrawable(ld);
                int ts = dp(c, 26);
                sb.setThumb(new ThumbDrawable(c, ts));
                sb.setThumbOffset(ts / 2);
                sb.setPadding(ts / 2, sb.getPaddingTop(), ts / 2, sb.getPaddingBottom());
                if (Build.VERSION.SDK_INT >= 21) sb.setSplitTrack(false);
            } catch (Throwable ignored) { }
        }

        /** Perfectly round knob: always a circle, whatever size the Switch gives it. */
        static final class KnobDrawable extends Drawable {
            private final boolean on;
            private final int size;
            private final float dens;
            private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);

            KnobDrawable(Context c, boolean on, int sizePx) {
                this.on = on; this.size = sizePx;
                dens = c.getResources().getDisplayMetrics().density;
                fill.setStyle(Paint.Style.FILL);
                edge.setStyle(Paint.Style.STROKE);
                edge.setStrokeWidth(Math.max(1.5f, 1.2f * dens));
                edge.setColor(on ? 0xFFFFC8C8 : 0xFF8A6A6A);
            }

            @Override public int getIntrinsicWidth()  { return size; }
            @Override public int getIntrinsicHeight() { return size; }

            @Override public void draw(Canvas c) {
                Rect b = getBounds();
                float d = Math.min(b.width(), b.height()) - 6f * dens;       // 3dp breathing room around the knob
                if (d <= 0) return;
                float cx = b.exactCenterX(), cy = b.exactCenterY(), r = d / 2f;
                fill.setShader(new LinearGradient(0, cy - r, 0, cy + r,
                    on ? new int[]{0xFFFF4A4A, 0xFFB0000E} : new int[]{0xFF4A2A2C, 0xFF2A1416},
                    null, Shader.TileMode.CLAMP));
                c.drawCircle(cx, cy, r, fill);
                c.drawCircle(cx, cy, r - edge.getStrokeWidth() / 2f, edge);
            }

            @Override public void setAlpha(int a) { fill.setAlpha(a); edge.setAlpha(a); }
            @Override public void setColorFilter(ColorFilter cf) { }
            @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        }

        /** Switch: neon pill track + round knob; red & lit when ON, dark & dim when OFF. */
        static void styleSwitch(Context c, Switch sw) {
            if (sw == null) return;
            try {
                int tw = dp(c, 52), th = dp(c, 28);
                int sk = Math.max(2, dp(c, 1.5f));

                GradientDrawable trOn = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xFF7A0008, 0xFF2A0004});
                trOn.setShape(GradientDrawable.RECTANGLE); trOn.setCornerRadius(th / 2f);
                trOn.setStroke(sk, 0xFFFF2A2A); trOn.setSize(tw, th);
                GradientDrawable trOff = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xFF1C0203, 0xFF0B0102});
                trOff.setShape(GradientDrawable.RECTANGLE); trOff.setCornerRadius(th / 2f);
                trOff.setStroke(sk, 0xFF6A0A10); trOff.setSize(tw, th);
                StateListDrawable track = new StateListDrawable();
                track.addState(new int[]{android.R.attr.state_checked}, trOn);
                track.addState(new int[]{}, trOff);

                // knob box is a square as tall as the track, so it can never be stretched into an egg
                StateListDrawable thumb = new StateListDrawable();
                thumb.addState(new int[]{android.R.attr.state_checked}, new KnobDrawable(c, true, th));
                thumb.addState(new int[]{}, new KnobDrawable(c, false, th));

                sw.setTrackDrawable(track);
                sw.setThumbDrawable(thumb);
                sw.setSwitchMinWidth(tw);
                sw.setThumbTextPadding(0);
                if (Build.VERSION.SDK_INT >= 21) sw.setShowText(false);
            } catch (Throwable ignored) { }
        }

        static void setBg(View v, Drawable d) {
            if (Build.VERSION.SDK_INT >= 16) v.setBackground(d); else v.setBackgroundDrawable(d);
        }
    }
}
