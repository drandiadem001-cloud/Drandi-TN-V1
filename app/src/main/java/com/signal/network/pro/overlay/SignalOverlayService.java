package com.signal.network.pro.overlay;

import android.app.Service;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.GradientDrawable;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.LinearGradient;
import android.graphics.PathMeasure;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.Toast;
import android.media.AudioManager;
import android.media.ToneGenerator;

import com.signal.network.pro.AppLogger;
import com.signal.network.pro.FeatureSync;
import com.signal.network.pro.ServerState;
import com.signal.network.pro.SignalConfig;
import com.signal.network.pro.net.CoreLinkService;

public class SignalOverlayService extends Service {

    public static final String ACTION_UPDATE_BUTTONS = "com.signal.network.pro.UPDATE_BUTTONS";
    public static volatile boolean isRunning = false;


    // Red & dark palette matching The Mentalist theme
    private static final int CLR_ACTIVE   = 0xFFCC0000;  // deep red — ON (kept for reference)
    private static final int CLR_ACTIVE_BG = 0xFF3A0808; // dark red tint behind the design — ON
    private static final int CLR_INACTIVE = 0xFF1A0A0A;  // very dark — OFF
    private static final int CLR_TEXT_ON  = 0xFFFFFFFF;  // white on red
    private static final int CLR_TEXT_OFF = 0xFFCC3333;  // red text on dark

    private WindowManager wm;
    // Index: 0 = FRZ, 1 = GHO, 2 = TEL. A button View exists ONLY while the
    // server allows it and the user wants it; a locked button has no window at all.
    private static final String[] IDS = new String[]{"FRZ", "GHO", "TEL"};
    private static final String[] FEATURES = new String[]{"freeze", "ghost", "teleport"};
    private final TimerButton[] btns = new TimerButton[3];
    /** Design (icon) shown inside each button, same order as IDS. Files: res/drawable/ic_freeze|ic_ghost|ic_teleport.png */
    private static final String[] ICON_RES = new String[]{"ic_freeze", "ic_ghost", "ic_teleport"};
    private final Bitmap[] iconBmps = new Bitmap[3];
    private final WindowManager.LayoutParams[] lps = new WindowManager.LayoutParams[3];
    private final int[] posX = new int[]{60, 60, 60};
    private final int[] posY = new int[]{220, 340, 460};

    private final ServerState.Listener stateListener = new ServerState.Listener() {
        @Override public void onServerStateChanged() {
            // Runs on the main thread the instant the server answer changes.
            refreshConfig();
            syncButtons();
        }
    };

    private boolean freezeActive    = false;
    private boolean ghostActive     = false;
    private boolean teleportActive  = false;
    private boolean posLocked       = false;

    private int     cfgSize;
    private int     cfgAlpha;        // background transparency
    private int     cfgDesignAlpha;  // design + frame transparency
    private int     cfgIconSize;
    private int     cfgShape;
    private boolean cfgSound;
    private boolean antiCapture;

    private boolean frzVisible;
    private boolean ghoVisible;
    private boolean telVisible;

    // ── Computer shortcuts ────────────────────────────────────────────────────
    /** The running service (null when stopped). Used by {@link HotkeyService} to reach it. */
    private static volatile SignalOverlayService instance;
    private boolean pcMode;
    /** Floating buttons are hidden AND untouchable; the features and their sounds keep working. */
    private boolean buttonsHidden = false;
    /** Pause key pressed: every other shortcut is ignored until it is pressed again. */
    private volatile boolean hotkeysPaused = false;

    // ── Auto-off timer of every button ────────────────────────────────────────
    private final Handler ui = new Handler();
    private final long[] timerTotal = new long[3];
    private final long[] timerEndAt = new long[3];   // SystemClock.elapsedRealtime() at which the feature turns off; 0 = no timer
    private final Runnable[] timerExpire = new Runnable[3];

    // [TEMP_LOG_START]
    private FloatingLogOverlay floatingLogOverlay;
    private TempUsageHudOverlay usageHudOverlay;
    // [TEMP_LOG_END]

    static boolean areHotkeysPaused() {
        SignalOverlayService s = instance;
        return s != null && s.hotkeysPaused;
    }

    /** Called by {@link HotkeyService} for a key the user assigned. Always handled on the main thread. */
    static void dispatchHotkey(final String action) {
        final SignalOverlayService s = instance;
        if (s == null) return;
        s.ui.post(new Runnable() {
            @Override public void run() {
                if (instance == s) s.handleHotkey(action);
            }
        });
    }

    @Override
    public void onCreate() {
        super.onCreate();
        AppLogger.init(this);
        isRunning = true;
        instance  = this;
        wm        = (WindowManager) getSystemService(WINDOW_SERVICE);
        try { SignalConfig.sfxPreload(this, SignalConfig.SFX_FEATURE_ON); } catch (Throwable ignored) {}
        posLocked = SignalConfig.isLocked(this);
        loadSavedPositions();
        refreshConfig();
        ServerState.addListener(stateListener);
        try { com.signal.network.pro.Heartbeat.start(this); } catch (Throwable ignored) {}
        FeatureSync.acquire(this);
        // [TEMP_LOG_START]
        floatingLogOverlay = new FloatingLogOverlay(this, wm);
        usageHudOverlay = new TempUsageHudOverlay(this, wm);
        // [TEMP_LOG_END]
        AppLogger.event("OVERLAY", "SignalOverlayService.onCreate", "Overlay service created");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        boolean settingsPreview = intent != null && intent.getBooleanExtra("SETTINGS_PREVIEW", false);
        if (!SignalConfig.areOverlayControlsEnabled(this) && !settingsPreview) {
            AppLogger.event("OVERLAY", "SignalOverlayService.onStartCommand", "Overlay controls disabled -> stopSelf");
            stopSelf();
            return START_NOT_STICKY;
        }
        AppLogger.event("OVERLAY", "SignalOverlayService.onStartCommand",
                "preview=" + settingsPreview + " frzVis=" + SignalConfig.isBtnFrzVisible(this)
                        + " ghoVis=" + SignalConfig.isBtnGhoVisible(this)
                        + " telVis=" + SignalConfig.isBtnTelVisible(this));
        // Editing the buttons' look in Settings: always show them so the change can be seen.
        if (settingsPreview) buttonsHidden = false;
        // The TN badge + countdown appear as soon as the service starts (and in the Settings preview,
        // so their transparency can be adjusted live).
        refreshConfig();
        showHud();
        applyHudAlpha();
        syncButtons();
        return START_NOT_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        try {
            CoreLinkService.disableFreezeCompletely();
            CoreLinkService.disableGhostCompletely();
            CoreLinkService.disableTeleportCompletely();
        } catch (Exception ignored) {}
        AppLogger.event("OVERLAY", "SignalOverlayService.onTaskRemoved", "Overlay task removed");
        stopSelf();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        isRunning = false;
        if (instance == this) instance = null;
        hideHud();
        for (int i = 0; i < 3; i++) cancelTimer(i);
        ServerState.removeListener(stateListener);
        com.signal.network.pro.FeatureSync.release();
        for (int i = 0; i < 3; i++) { detach(i); iconBmps[i] = null; }
        // [TEMP_LOG_START]
        try { if (floatingLogOverlay != null) { floatingLogOverlay.destroy(); floatingLogOverlay = null; } } catch (Throwable ignored) {}
        try { if (usageHudOverlay != null) { usageHudOverlay.destroy(); usageHudOverlay = null; } } catch (Throwable ignored) {}
        // [TEMP_LOG_END]
        try {
            CoreLinkService.disableFreezeCompletely();
            CoreLinkService.disableGhostCompletely();
            CoreLinkService.disableTeleportCompletely();
        } catch (Exception ignored) {}
        try { if (beepToneGen != null) { beepToneGen.release(); beepToneGen = null; } } catch (Throwable ignored) {}
        AppLogger.event("OVERLAY", "SignalOverlayService.onDestroy", "Overlay service destroyed");
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent i) { return null; }

    /** Restores the last saved place of every button (kept inside the visible screen). */
    private void loadSavedPositions() {
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        int w = dm.widthPixels, h = dm.heightPixels;
        int sz = dpToPx(SignalConfig.getBtnSize(this));
        for (int i = 0; i < 3; i++) {
            int x = SignalConfig.getBtnX(this, i, posX[i]);
            int y = SignalConfig.getBtnY(this, i, posY[i]);
            posX[i] = Math.max(0, Math.min(x, Math.max(0, w - sz)));
            posY[i] = Math.max(0, Math.min(y, Math.max(0, h - sz)));
        }
    }

    private android.os.Vibrator vibrator;

    /** One very short tick; many in a row while dragging feel like a fine texture under the finger. */
    private void hapticTick(boolean strong) {
        try {
            if (vibrator == null) vibrator = (android.os.Vibrator) getSystemService(VIBRATOR_SERVICE);
            if (vibrator == null || !vibrator.hasVibrator()) return;
            long ms = strong ? 22L : 6L;
            if (Build.VERSION.SDK_INT >= 26) {
                vibrator.vibrate(android.os.VibrationEffect.createOneShot(ms, strong ? 200 : 90));
            } else {
                vibrator.vibrate(ms);
            }
        } catch (Throwable ignored) {}
    }

    private void refreshConfig() {
        cfgSize  = SignalConfig.getBtnSize(this);
        cfgAlpha = SignalConfig.getBtnAlpha(this);
        cfgDesignAlpha = SignalConfig.getBtnDesignAlpha(this);
        cfgIconSize = SignalConfig.getBtnIconSize(this);
        cfgShape = SignalConfig.getBtnShape(this);
        cfgSound = SignalConfig.getBtnSound(this);
        antiCapture = SignalConfig.isAntiCaptureEnabled(this);
        frzVisible = SignalConfig.isBtnFrzVisible(this);
        ghoVisible = SignalConfig.isBtnGhoVisible(this);
        telVisible = SignalConfig.isBtnTelVisible(this);
        pcMode = SignalConfig.isPcModeEnabled(this);
        applyHudAlpha();
        if (!pcMode) {
            // Shortcuts switched off: never leave the buttons hidden / the shortcuts paused with no key to undo it.
            buttonsHidden = false;
            hotkeysPaused = false;
        }
    }

    private String getBtnLabel(String key) {
        String lang = SignalConfig.getLanguage(this);
        if ("FRZ".equals(key)) {
            if (SignalConfig.LANG_AR.equals(lang)) return "تجميد";
            if (SignalConfig.LANG_FR.equals(lang)) return "Geler";
            if (SignalConfig.LANG_HI.equals(lang)) return "फ्रीज";
            return "Freeze";
        } else if ("GHO".equals(key)) {
            if (SignalConfig.LANG_AR.equals(lang)) return "اختفاء";
            if (SignalConfig.LANG_FR.equals(lang)) return "Ghost";
            if (SignalConfig.LANG_HI.equals(lang)) return "घोस्ट";
            return "Ghost";
        } else if ("TEL".equals(key)) {
            if (SignalConfig.LANG_AR.equals(lang)) return "انتقال";
            if (SignalConfig.LANG_FR.equals(lang)) return "Téléport";
            if (SignalConfig.LANG_HI.equals(lang)) return "टेलीपोर्ट";
            return "Teleport";
        }
        return key;
    }

    private boolean userWants(int i) { return i == 0 ? frzVisible : i == 1 ? ghoVisible : telVisible; }

    private boolean isActive(int i) { return i == 0 ? freezeActive : i == 1 ? ghostActive : teleportActive; }

    private void setActive(int i, boolean v) {
        if (i == 0) freezeActive = v; else if (i == 1) ghostActive = v; else teleportActive = v;
    }

    private boolean allowed(int i) {
        return userWants(i) && !SignalConfig.isFeatureLocked(this, FEATURES[i]);
    }

    /**
     * Makes the on-screen buttons match the server + user settings exactly:
     * a button is added only when allowed and removed the moment it is locked.
     */
    private void syncButtons() {
        CoreLinkService.syncFeatureToggles(this);
        for (int i = 0; i < 3; i++) {
            boolean enabled = allowed(i);
            if (!enabled) deactivate(i);
            if (enabled) {
                if (btns[i] == null) attach(i);
            } else {
                detach(i);
            }
        }
        applyConfigToAll();
    }

    private void deactivate(int i) {
        cancelTimer(i);
        setActive(i, false);
        if (i == 0) CoreLinkService.disableFreezeCompletely();
        else if (i == 1) CoreLinkService.disableGhostCompletely();
        else CoreLinkService.disableTeleportCompletely();
    }

    private void applyConfigToAll() {
        for (int i = 0; i < 3; i++) {
            ImageView b = btns[i];
            if (b == null) continue;
            b.setContentDescription(getBtnLabel(IDS[i]));
            applyStyle(b, isActive(i));
            resizeBtn(b);
            AntiCaptureHelper.apply(b, antiCapture);
        }
        if (hudTimer != null) {
            AntiCaptureHelper.apply(hudTimer, antiCapture);
        }
        // [TEMP_LOG_START]
        if (floatingLogOverlay != null) {
            floatingLogOverlay.syncConfig(cfgSize, cfgAlpha, cfgDesignAlpha, cfgShape, antiCapture, buttonsHidden);
        }
        if (usageHudOverlay != null) {
            usageHudOverlay.setAntiCapture(antiCapture);
            usageHudOverlay.setHidden(buttonsHidden);
            usageHudOverlay.refreshCounts();
        }
        // [TEMP_LOG_END]
        applyHiddenState();
    }

    private void attach(int i) {
        if (btns[i] != null) return;
        TimerButton b = createButton(IDS[i], getBtnLabel(IDS[i]), posX[i], posY[i], i);
        btns[i] = b;
        if (b != null) {
            applyStyle(b, isActive(i));
            // Button re-created while its timer is still running: show the countdown again.
            if (timerEndAt[i] > 0L && isActive(i)) b.startCountdown(timerEndAt[i], timerTotal[i]);
        }
    }

    private void detach(int i) {
        TimerButton b = btns[i];
        if (b == null) return;
        if (lps[i] != null) {
            posX[i] = lps[i].x; posY[i] = lps[i].y;
            SignalConfig.saveBtnPosition(this, i, posX[i], posY[i], false);
        }
        btns[i] = null;
        lps[i] = null;
        b.stopCountdown();
        removeBtn(b);
    }

    /** Decoded designs are kept for the whole process, so pressing Start never decodes pictures on the UI thread. */
    private static final Bitmap[] ICON_CACHE = new Bitmap[3];

    private static Bitmap decodeIcon(android.content.Context ctx, int index) {
        try {
            int rid = ctx.getResources().getIdentifier(ICON_RES[index], "drawable", ctx.getPackageName());
            if (rid == 0) return null;
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inScaled = false;
            o.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeResource(ctx.getResources(), rid, o);
        } catch (Throwable t) { return null; }
    }

    /** Called when the app opens: decodes the three designs on a background thread. */
    public static void prewarmIcons(final android.content.Context ctx) {
        final android.content.Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        Thread t = new Thread(new Runnable() { @Override public void run() {
            try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); } catch (Throwable ignored) {}
            for (int i = 0; i < 3; i++) {
                synchronized (ICON_CACHE) { if (ICON_CACHE[i] != null) continue; }
                Bitmap bm = decodeIcon(app, i);
                synchronized (ICON_CACHE) { if (ICON_CACHE[i] == null) ICON_CACHE[i] = bm; }
            }
        }}, "drandi-icon-prewarm");
        t.setDaemon(true);
        t.start();
    }

    /** Loads the design of a button once (no density scaling, so it stays sharp and light on memory). */
    private Bitmap loadIcon(int index) {
        if (iconBmps[index] != null) return iconBmps[index];
        synchronized (ICON_CACHE) { iconBmps[index] = ICON_CACHE[index]; }
        if (iconBmps[index] == null) {
            Bitmap bm = decodeIcon(this, index);
            if (bm != null) { synchronized (ICON_CACHE) { ICON_CACHE[index] = bm; } iconBmps[index] = bm; }
        }
        return iconBmps[index];
    }

    private TimerButton createButton(final String id, String label, int x, int y, int index) {
        final TimerButton btn = new TimerButton(this);
        btn.setContentDescription(label);
        btn.setScaleType(ImageView.ScaleType.FIT_CENTER);
        btn.setAdjustViewBounds(false);
        Bitmap bm = loadIcon(index);
        if (bm != null) btn.setImageBitmap(bm);
        updateIconSize(btn);

        int sz = dpToPx(cfgSize);
        int winType = Build.VERSION.SDK_INT >= 26
            ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            : WindowManager.LayoutParams.TYPE_PHONE;

        final WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
            sz, sz, winType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.x = x; lp.y = y;
        if (buttonsHidden) {              // created while hidden: stays invisible and untouchable
            btn.setVisibility(View.INVISIBLE);
            lp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        }

        applyStyle(btn, isActive(index));
        btn.setOnTouchListener(new TouchHandler(btn, lp, id, index));
        btn.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) {
                AntiCaptureHelper.apply(v, antiCapture);
            }
            @Override public void onViewDetachedFromWindow(View v) {}
        });
        try {
            wm.addView(btn, lp);
            AppLogger.event("OVERLAY", "SignalOverlayService.createButton", "Attached floating button " + id);
        } catch (Exception e) {
            AppLogger.error("OVERLAY", "SignalOverlayService.createButton", "wm.addView failed for " + id, e);
            stopSelf();
            return null;
        }
        AntiCaptureHelper.apply(btn, antiCapture);
        lps[index] = lp;
        return btn;
    }

    private String getDisplayBtnLabel(String buttonId, String featureId) {
        return getBtnLabel(buttonId);
    }

    private boolean isFeatureLockedForButton(String buttonId) {
        if ("FRZ".equals(buttonId)) return SignalConfig.isFeatureLocked(this, "freeze");
        if ("GHO".equals(buttonId)) return SignalConfig.isFeatureLocked(this, "ghost");
        if ("TEL".equals(buttonId)) return SignalConfig.isFeatureLocked(this, "teleport");
        return true;
    }

    /** Same colour with its alpha multiplied by f (0..1). */
    private static int withAlpha(int color, float f) {
        int a = Math.round(((color >>> 24) & 0xFF) * Math.max(0f, Math.min(1f, f)));
        return (a << 24) | (color & 0x00FFFFFF);
    }

    private void applyStyle(ImageView btn, boolean active) {
        if (btn == null) return;
        // Two independent transparencies:
        //   bgA     (old slider)  -> ONLY the button background fill
        //   designA (new slider)  -> the design (icon) and the frame (stroke)
        final float bgA = Math.max(0.10f, Math.min(1f, cfgAlpha / 100f));
        final float designA = Math.max(0.10f, Math.min(1f, cfgDesignAlpha / 100f));
        btn.setAlpha(1f); // the view itself is never faded: each part is faded separately
        GradientDrawable gd = new GradientDrawable();

        if (cfgShape == 0) {
            gd.setShape(GradientDrawable.OVAL);
        } else if (cfgShape >= 100) {
            gd.setShape(GradientDrawable.RECTANGLE);
            gd.setCornerRadius(0f);
        } else {
            gd.setShape(GradientDrawable.RECTANGLE);
            float cr = SignalConfig.shapeToCornerDp(cfgShape, cfgSize);
            gd.setCornerRadius(dpToPx((int) cr));
        }

        // ON  = the SAME dark button, but lit: a glowing red rim that fades softly toward the
        //       centre, a bright red frame and a fully bright design (no colour change).
        // OFF = dark button with a dim red frame and a dimmed design.
        if (active) {
            gd.setGradientType(GradientDrawable.RADIAL_GRADIENT);
            gd.setGradientRadius(Math.max(1, dpToPx(cfgSize)) * 0.62f);
            gd.setColors(new int[]{withAlpha(CLR_INACTIVE, bgA), withAlpha(CLR_INACTIVE, bgA), withAlpha(0xFF8A0A14, bgA)});
        } else {
            gd.setColor(withAlpha(CLR_INACTIVE, bgA));
        }
        int bw = posLocked ? dpToPx(3) : dpToPx(2);
        int bc = active ? 0xFFFF2A2A : 0xFF660000;
        gd.setStroke(bw, withAlpha(bc, designA));

        if (Build.VERSION.SDK_INT >= 16) btn.setBackground(gd);
        else btn.setBackgroundDrawable(gd);
        // The design is dimmed when OFF (as before) and follows the design transparency slider.
        btn.setImageAlpha(Math.round((active ? 255 : 115) * designA));
    }

    /** "Design size": how much of the button the design fills (0..100 -> 40%..100% of the button). */
    private void updateIconSize(ImageView btn) {
        if (btn == null) return;
        int sidePx = Math.max(1, dpToPx(cfgSize));
        float frac = 0.40f + (Math.max(0, Math.min(100, cfgIconSize)) / 100f) * 0.60f;
        int pad = Math.max(0, Math.round(sidePx * (1f - frac) / 2f));
        btn.setPadding(pad, pad, pad, pad);
    }

    private void resizeBtn(ImageView btn) {
        if (btn == null) return;
        try {
            WindowManager.LayoutParams lp = (WindowManager.LayoutParams) btn.getLayoutParams();
            int sz = dpToPx(cfgSize);
            lp.width = sz; lp.height = sz;
            updateIconSize(btn);
            wm.updateViewLayout(btn, lp);
        } catch (Exception ignored) {}
    }

    private static int indexOfId(String id) {
        for (int i = 0; i < IDS.length; i++) if (IDS[i].equals(id)) return i;
        return -1;
    }

    private String tr(String en, String ar, String fr, String hi) {
        String lang = SignalConfig.getLanguage(this);
        if (SignalConfig.LANG_AR.equals(lang)) return ar;
        if (SignalConfig.LANG_FR.equals(lang)) return fr;
        if (SignalConfig.LANG_HI.equals(lang)) return hi;
        return en;
    }

    private void showLockedToast() {
        Toast.makeText(this, tr("Premium feature. Enter a key that unlocks it.",
                "هذه ميزة مدفوعة. أدخل مفتاحًا يفتحها.",
                "Fonction payante : entrez une clé autorisée.",
                "यह भुगतान वाली सुविधा है; अधिकृत कुंजी डालें।"), Toast.LENGTH_SHORT).show();
    }

    /** A tap on a floating button. */
    private void onBtnClick(ImageView btn, String id) {
        int i = indexOfId(id);
        if (i < 0) return;
        toggleFeature(i);
    }

    private void toggleFeature(int i) {
        setFeature(i, !isActive(i), true);
    }

    /**
     * The ONE place where a feature is switched on or off: floating-button taps, keyboard shortcuts and the
     * auto-off timer all come through here, so they always behave identically (flags, teleport release,
     * look of the button, sound and the timer).
     */
    private void setFeature(int i, boolean on, boolean withSound) {
        if (isFeatureLockedForButton(IDS[i])) {
            AppLogger.warn("OVERLAY", "SignalOverlayService.setFeature", "Blocked (server locked): " + IDS[i]);
            showLockedToast();
            syncButtons();
            return;
        }
        if (!allowed(i)) {
            AppLogger.warn("OVERLAY", "SignalOverlayService.setFeature", "Blocked (disabled in settings): " + IDS[i]);
            deactivate(i);
            syncButtons();
            return;
        }
        if (isActive(i) == on) return;
        setActive(i, on);
        AppLogger.feature(IDS[i], "SignalOverlayService.setFeature",
                "feature=" + FEATURES[i] + " state=" + (on ? "ON" : "OFF"));
        if (i == 0) {
            CoreLinkService.applyFreezeFromOverlay(this, on);
        } else if (i == 1) {
            CoreLinkService.applyGhostFromOverlay(this, on);
        } else {
            CoreLinkService.applyTeleportFromOverlay(this, on);
        }
        applyStyle(btns[i], on);
        // [TEMP_LOG_START]
        if (usageHudOverlay != null) usageHudOverlay.refreshCounts();
        // [TEMP_LOG_END]
        if (on) startTimerIfEnabled(i); else cancelTimer(i);
        if (withSound && cfgSound) {
            // ON  -> the new sound.   OFF -> the original beep (unchanged).
            if (on) { try { SignalConfig.sfxPlay(this, SignalConfig.SFX_FEATURE_ON); } catch (Throwable ignored) {} }
            else playBeep(true);
        }
    }

    // ── Auto-off timer ────────────────────────────────────────────────────────
    private void startTimerIfEnabled(final int i) {
        cancelTimer(i);
        if (!SignalConfig.isBtnTimerEnabled(this, i)) return;
        final long total = SignalConfig.getBtnTimerSecs(this, i) * 1000L;
        final long now = SystemClock.elapsedRealtime();
        timerEndAt[i] = now + total;
        timerTotal[i] = total;
        AppLogger.feature(IDS[i], "SignalOverlayService.startTimerIfEnabled", "Auto-off timer started secs=" + (total / 1000L));
        timerExpire[i] = new Runnable() {
            @Override public void run() {
                long left = timerEndAt[i] - SystemClock.elapsedRealtime();
                if (timerEndAt[i] == 0L) return;
                if (left > 5L) { ui.postDelayed(this, left); return; }   // woke a hair early: wait the rest
                timerEndAt[i] = 0L;
                timerExpire[i] = null;
                if (btns[i] != null) btns[i].stopCountdown();
                AppLogger.feature(IDS[i], "SignalOverlayService.timerExpire", "Auto-off timer expired -> OFF");
                setFeature(i, false, true);
            }
        };
        ui.postDelayed(timerExpire[i], total);
        if (btns[i] != null) btns[i].startCountdown(now + total, total);
    }

    private void cancelTimer(int i) {
        if (timerExpire[i] != null) ui.removeCallbacks(timerExpire[i]);
        timerExpire[i] = null;
        timerEndAt[i] = 0L;
        if (btns[i] != null) btns[i].stopCountdown();
    }

    // ── Computer shortcuts ────────────────────────────────────────────────────
    private void handleHotkey(String action) {
        if (!pcMode || action == null) return;
        AppLogger.feature("HOTKEY", "SignalOverlayService.handleHotkey", "action=" + action);
        if (SignalConfig.HK_PAUSE.equals(action)) {
            hotkeysPaused = !hotkeysPaused;
            // [TEMP_LOG_START]
            AppLogger.ui("SignalOverlayService.handleHotkey", "hotkeysPaused=" + hotkeysPaused);
            // [TEMP_LOG_END]
            if (cfgSound) playBeep(!hotkeysPaused);
            Toast.makeText(this, hotkeysPaused
                    ? tr("Shortcuts paused", "تم إيقاف الاختصارات", "Raccourcis en pause", "शॉर्टकट रुके")
                    : tr("Shortcuts resumed", "تم استئناف الاختصارات", "Raccourcis repris", "शॉर्टकट फिर चालू"),
                    Toast.LENGTH_SHORT).show();
            return;
        }
        if (hotkeysPaused) return;
        if (SignalConfig.HK_HIDE.equals(action)) {
            buttonsHidden = !buttonsHidden;
            // [TEMP_LOG_START]
            AppLogger.ui("SignalOverlayService.handleHotkey", "buttonsHidden=" + buttonsHidden);
            // [TEMP_LOG_END]
            applyHiddenState();
            if (cfgSound) playBeep(!buttonsHidden);
            return;
        }
        int i = SignalConfig.HK_FREEZE.equals(action) ? 0
              : SignalConfig.HK_GHOST.equals(action) ? 1
              : SignalConfig.HK_TELEPORT.equals(action) ? 2 : -1;
        if (i < 0) return;
        refreshConfig();
        // Same rules as the on-screen button: a locked feature (server) or a feature the user switched off has no shortcut either.
        if (isFeatureLockedForButton(IDS[i])) { showLockedToast(); syncButtons(); return; }
        if (!allowed(i) || btns[i] == null) { deactivate(i); syncButtons(); return; }
        toggleFeature(i);
    }

    /**
     * Hidden = invisible AND not touchable (the window lets every touch through to the game below), while the
     * views, the features, the timers and the sounds stay alive exactly as before.
     */
    private void applyHiddenState() {
        for (int i = 0; i < 3; i++) {
            TimerButton b = btns[i];
            WindowManager.LayoutParams lp = lps[i];
            if (b == null || lp == null) continue;
            int flags = buttonsHidden
                    ? (lp.flags | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
                    : (lp.flags & ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
            b.setVisibility(buttonsHidden ? View.INVISIBLE : View.VISIBLE);
            if (flags != lp.flags) {
                lp.flags = flags;
                try { wm.updateViewLayout(b, lp); } catch (Exception ignored) {}
            }
        }
        // [TEMP_LOG_START]
        if (floatingLogOverlay != null) {
            floatingLogOverlay.setHidden(buttonsHidden);
        }
        if (usageHudOverlay != null) {
            usageHudOverlay.setHidden(buttonsHidden);
        }
        // [TEMP_LOG_END]
    }

    private void onLongPress(ImageView btn, WindowManager.LayoutParams lp) {
        posLocked = !posLocked;
        SignalConfig.saveLocked(this, posLocked);
        // [TEMP_LOG_START]
        AppLogger.ui("SignalOverlayService.onLongPress", "posLocked=" + posLocked);
        // [TEMP_LOG_END]
        for (int i = 0; i < 3; i++) applyStyle(btns[i], isActive(i));
        try { wm.updateViewLayout(btn, lp); } catch (Exception ignored) {}
        if (cfgSound) playBeep(false);
    }

    private ToneGenerator beepToneGen;

    private void playBeep(boolean hi) {
        try {
            if (beepToneGen == null) {
                beepToneGen = new ToneGenerator(AudioManager.STREAM_MUSIC, 70);
            }
            beepToneGen.startTone(hi ? ToneGenerator.TONE_PROP_BEEP : ToneGenerator.TONE_PROP_BEEP2, 120);
        } catch (Exception ignored) {
            try { if (beepToneGen != null) { beepToneGen.release(); beepToneGen = null; } } catch (Throwable ignored2) {}
        }
    }

    private void removeBtn(ImageView v) {
        if (v == null) return;
        try { wm.removeView(v); } catch (Exception e) {
            AppLogger.warn("OVERLAY", "SignalOverlayService.removeBtn", "wm.removeView failed: " + e.getMessage());
        }
    }



    // ── Countdown badge (top-centre) ────────────────────────────────────────────
    private HudView hudTimer;
    private WindowManager.LayoutParams hudTimerLp;
    private long hudStartMs = 0L;
    private long hudShownSeconds = -1L;
    private final Runnable hudTick = new Runnable() {
        @Override public void run() {
            if (hudTimer == null) return;
            updateHudTime();
            ui.postDelayed(this, 250L);
        }
    };

    private void showHud() {
        if (hudTimer != null) return;
        try {
            antiCapture = SignalConfig.isAntiCaptureEnabled(this);
            hudStartMs = SystemClock.elapsedRealtime();
            hudTimer = new HudView(this);
            hudTimer.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View v) {
                    AntiCaptureHelper.apply(v, antiCapture);
                }
                @Override public void onViewDetachedFromWindow(View v) {}
            });
            hudTimerLp = hudParams(dpToPx(104), dpToPx(26));
            try { wm.addView(hudTimer, hudTimerLp); } catch (Throwable t) {
                AppLogger.error("OVERLAY", "SignalOverlayService.showHud", "Failed adding HUD badge", t);
                hudTimer = null; hudTimerLp = null; return;
            }
            AntiCaptureHelper.apply(hudTimer, antiCapture);
            // [TEMP_LOG_START]
            if (usageHudOverlay != null) {
                usageHudOverlay.show(hudWindowAlpha(), antiCapture, buttonsHidden);
            }
            AppLogger.event("OVERLAY", "SignalOverlayService.showHud", "Top HUD & usage counter shown");
            // [TEMP_LOG_END]
            hudShownSeconds = -1L;
            ui.removeCallbacks(hudTick);
            updateHudTime();
            ui.postDelayed(hudTick, 250L);
        } catch (Throwable t) {
            AppLogger.error("OVERLAY", "SignalOverlayService.showHud", "Unexpected error creating HUD badge", t);
        }
    }

    /**
     * Transparency chosen in Settings. It is applied as the WINDOW alpha and never goes above 0.8:
     * Android 12+ blocks the touches that pass through an overlay window that is more opaque than that,
     * so this is what lets every tap reach the game under the counter. The lowest value is still clearly
     * visible (it never disappears).
     */
    private float hudWindowAlpha() {
        float a = SignalConfig.getHudAlpha(this) / 100f;           // 0.25 .. 1.0
        float t = Math.max(0f, Math.min(1f, (a - 0.25f) / 0.75f));
        return 0.35f + t * 0.45f;                                  // 0.35 .. 0.80
    }

    private void applyHudAlpha() {
        try {
            // [TEMP_LOG_START]
            float w = hudWindowAlpha();
            if (usageHudOverlay != null) usageHudOverlay.updateAlpha(w);
            // [TEMP_LOG_END]
            if (hudTimer == null || hudTimerLp == null) return;
            if (Math.abs(hudTimerLp.alpha - w) > 0.001f) {
                hudTimerLp.alpha = w;
                wm.updateViewLayout(hudTimer, hudTimerLp);
            }
        } catch (Throwable ignored) {}
    }

    private void hideHud() {
        ui.removeCallbacks(hudTick);
        try { if (hudTimer != null) wm.removeView(hudTimer); } catch (Throwable ignored) {}
        hudTimer = null; hudTimerLp = null;
        // [TEMP_LOG_START]
        if (usageHudOverlay != null) usageHudOverlay.hide();
        AppLogger.event("OVERLAY", "SignalOverlayService.hideHud", "Top HUD & usage counter hidden");
        // [TEMP_LOG_END]
    }

    private WindowManager.LayoutParams hudParams(int w, int h) {
        int winType = Build.VERSION.SDK_INT >= 26
            ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            : WindowManager.LayoutParams.TYPE_PHONE;
        // Pure display: never takes focus and lets every touch through to the game below.
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
            w, h, winType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        lp.x = 0;
        lp.y = dpToPx(6);
        lp.alpha = hudWindowAlpha();
        if (Build.VERSION.SDK_INT >= 28) {
            try { lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES; }
            catch (Throwable ignored) {}
        }
        return lp;
    }

    /**
     * Same source as the countdown inside the app: the server timer (expiry stored by TimerSync).
     * Without a server timer it counts up from the moment the network service was started,
     * exactly like the timer on the main screen.
     */
    private void updateHudTime() {
        HudView v = hudTimer;
        if (v == null) return;
        long sec;
        boolean countdown = false;
        try {
            long expiry = SignalConfig.isServerTimerEnabled(this) ? SignalConfig.getServerTimerExpiryMs(this) : 0L;
            if (expiry > 0L) {
                sec = (expiry - System.currentTimeMillis()) / 1000L;
                countdown = true;
            } else {
                sec = (SystemClock.elapsedRealtime() - hudStartMs) / 1000L;
            }
        } catch (Throwable t) { return; }
        if (sec < 0L) sec = 0L;
        if (sec == hudShownSeconds && v.countdown == countdown) return;
        hudShownSeconds = sec;
        v.setTime(sec, countdown);
    }

    /** Hexagon neon badge in the app's red/black style showing HH:MM:SS. Never receives a touch. */
    private static final class HudView extends View {
        private String text = "00:00:00";
        boolean countdown = false;
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint haloP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint frameP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint chev = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path hex = new Path();
        private final Path chevL = new Path();
        private final Path chevR = new Path();
        private int builtW = -1, builtH = -1;

        HudView(android.content.Context c) {
            super(c);
            fill.setStyle(Paint.Style.FILL);
            haloP.setStyle(Paint.Style.STROKE); haloP.setColor(0x55FF1A1A);
            frameP.setStyle(Paint.Style.STROKE); frameP.setColor(0xFFFF2A2A);
            chev.setStyle(Paint.Style.STROKE); chev.setColor(0xFFE1020F); chev.setStrokeCap(Paint.Cap.ROUND);
            txt.setStyle(Paint.Style.FILL);
            txt.setTextAlign(Paint.Align.CENTER);
            txt.setColor(0xFFEC1018);
            txt.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
            setLayerType(LAYER_TYPE_SOFTWARE, null);   // needed for the text glow
            setClickable(false);
            setFocusable(false);
            setLongClickable(false);
        }

        // Never take a touch: the game / app underneath receives every tap.
        @Override public boolean onTouchEvent(MotionEvent e) { return false; }
        @Override public boolean dispatchTouchEvent(MotionEvent e) { return false; }

        void setTime(long seconds, boolean cd) {
            long h = seconds / 3600, m = (seconds / 60) % 60, s = seconds % 60;
            text = String.format(java.util.Locale.US, "%02d:%02d:%02d", h, m, s);
            countdown = cd;
            invalidate();
        }

        private void build(int w, int h) {
            builtW = w; builtH = h;
            float sw = Math.max(1.5f, h * 0.075f);
            frameP.setStrokeWidth(sw);
            haloP.setStrokeWidth(sw * 2.6f);
            chev.setStrokeWidth(Math.max(1.2f, h * 0.06f));
            float in = sw * 1.8f;
            float L = in, R = w - in, T = in, B = h - in, k = h * 0.30f, cy = h / 2f;
            hex.reset();
            hex.moveTo(L + k, T); hex.lineTo(R - k, T); hex.lineTo(R, cy);
            hex.lineTo(R - k, B); hex.lineTo(L + k, B); hex.lineTo(L, cy); hex.close();
            fill.setShader(new LinearGradient(0, T, 0, B,
                new int[]{0xFF3A0004, 0xFF160002, 0xFF0C0001, 0xFF2A0003},
                new float[]{0f, 0.35f, 0.7f, 1f}, Shader.TileMode.CLAMP));
            float ci = h * 0.16f, cw = h * 0.20f;
            chevL.reset();
            chevL.moveTo(L + k * 0.55f + cw, cy - ci); chevL.lineTo(L + k * 0.55f, cy); chevL.lineTo(L + k * 0.55f + cw, cy + ci);
            chevR.reset();
            chevR.moveTo(R - k * 0.55f - cw, cy - ci); chevR.lineTo(R - k * 0.55f, cy); chevR.lineTo(R - k * 0.55f - cw, cy + ci);
            txt.setTextSize(h * 0.56f);
            txt.setLetterSpacing(0.04f);
            txt.setShadowLayer(Math.max(3f, h * 0.22f), 0f, 0f, 0xAAFF1A1A);
        }

        @Override protected void onDraw(Canvas c) {
            try {
                int w = getWidth(), h = getHeight();
                if (w <= 0 || h <= 0) return;
                if (w != builtW || h != builtH) build(w, h);
                c.drawPath(hex, fill);
                c.drawPath(hex, haloP);
                c.drawPath(hex, frameP);
                c.drawPath(chevL, chev);
                c.drawPath(chevR, chev);
                Paint.FontMetrics fm = txt.getFontMetrics();
                c.drawText(text, w / 2f, h / 2f - (fm.ascent + fm.descent) / 2f, txt);
            } catch (Throwable ignored) {}
        }
    }

    private int dpToPx(int dp) {
        return (int) TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, dp, getResources().getDisplayMetrics());
    }

    /**
     * A floating button that can show its auto-off countdown: a ring that shrinks along the button's own
     * border (it follows the chosen shape), a glowing head, a soft dark disc and the remaining time as a big
     * number in the centre that "pops" every second and pulses faster during the last 3 seconds.
     * Drawn from the system clock every frame, so it is always exactly in step with the real timer.
     */
    private final class TimerButton extends ImageView {
        private boolean counting;
        private long endAt, total;
        private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glow  = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint arc   = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dot   = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint scrim = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint txt   = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path full = new Path();
        private final Path seg  = new Path();
        private final PathMeasure pm = new PathMeasure();
        private final float[] pos = new float[2];
        private int builtW = -1, builtH = -1, builtCr = -1;
        private float pathLen;

        TimerButton(android.content.Context ctx) {
            super(ctx);
            track.setStyle(Paint.Style.STROKE);
            glow.setStyle(Paint.Style.STROKE);
            arc.setStyle(Paint.Style.STROKE);
            for (Paint p : new Paint[]{track, glow, arc}) { p.setStrokeCap(Paint.Cap.ROUND); p.setStrokeJoin(Paint.Join.ROUND); }
            dot.setStyle(Paint.Style.FILL);
            scrim.setStyle(Paint.Style.FILL);
            txt.setTextAlign(Paint.Align.CENTER);
            txt.setTypeface(Typeface.DEFAULT_BOLD);
        }

        void startCountdown(long endElapsedMs, long totalMs) {
            endAt = endElapsedMs; total = Math.max(1L, totalMs);
            counting = true;
            postInvalidateOnAnimation();
        }

        void stopCountdown() {
            if (!counting) return;
            counting = false;
            invalidate();
        }

        private float cornerPx(int w, int h) {
            float side = Math.min(w, h);
            if (cfgShape == 0) return side / 2f;
            if (cfgShape >= 100) return 0f;
            return dpToPx((int) SignalConfig.shapeToCornerDp(cfgShape, cfgSize));
        }

        /** Ring path: starts at the top centre and runs clockwise along the (shape-matching) border. */
        private void buildRing(int w, int h, int cr) {
            float inset = dpToPx(5);
            float l = inset, t = inset, r = w - inset, b = h - inset;
            float rr = Math.max(0f, Math.min(cr - inset, Math.min(r - l, b - t) / 2f));
            float cx = (l + r) / 2f;
            full.reset();
            full.moveTo(cx, t);
            full.lineTo(r - rr, t);
            if (rr > 0f) full.arcTo(new RectF(r - 2 * rr, t, r, t + 2 * rr), -90, 90);
            full.lineTo(r, b - rr);
            if (rr > 0f) full.arcTo(new RectF(r - 2 * rr, b - 2 * rr, r, b), 0, 90);
            full.lineTo(l + rr, b);
            if (rr > 0f) full.arcTo(new RectF(l, b - 2 * rr, l + 2 * rr, b), 90, 90);
            full.lineTo(l, t + rr);
            if (rr > 0f) full.arcTo(new RectF(l, t, l + 2 * rr, t + 2 * rr), 180, 90);
            full.lineTo(cx, t);
            pm.setPath(full, false);
            pathLen = pm.getLength();
            float R = Math.min(w, h) * 0.40f;
            scrim.setShader(new RadialGradient(w / 2f, h / 2f, Math.max(1f, R),
                    new int[]{0xF2120203, 0xD9120203, 0x00120203}, new float[]{0f, 0.62f, 1f}, Shader.TileMode.CLAMP));
            builtW = w; builtH = h; builtCr = cr;
        }

        @Override
        protected void onDraw(Canvas c) {
            super.onDraw(c);
            if (!counting) return;
            try { drawCountdown(c); } catch (Throwable ignored) {}
            if (counting) postInvalidateOnAnimation();
        }

        private void drawCountdown(Canvas c) {
            final int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            final float dens = getResources().getDisplayMetrics().density;
            final int cr = Math.round(cornerPx(w, h));
            if (w != builtW || h != builtH || cr != builtCr) buildRing(w, h, cr);
            if (pathLen <= 0f) return;

            final long now  = SystemClock.elapsedRealtime();
            final long left = Math.max(0L, endAt - now);
            final float frac = Math.min(1f, left / (float) total);
            final boolean urgent = left <= 3000L;
            final float pulse = 0.5f + 0.5f * (float) Math.sin(now / (urgent ? 75.0 : 260.0));
            final float cx = w / 2f, cy = h / 2f;

            // soft dark disc so the number is always readable over the design
            c.drawCircle(cx, cy, Math.min(w, h) * 0.40f, scrim);

            // ring: dim track + glowing remaining part
            track.setStrokeWidth(3f * dens);
            track.setColor(0x44FF2A2A);
            c.drawPath(full, track);
            if (frac > 0f) {
                float len = Math.min(pathLen, pathLen * frac);
                seg.reset();
                if (pm.getSegment(0f, len, seg, true)) {
                    seg.rLineTo(0f, 0f);
                    int hot = urgent ? 0xFFFF6A3A : 0xFFFF2A2A;
                    glow.setStrokeWidth(7.5f * dens);
                    glow.setColor(hot);
                    glow.setAlpha(Math.round(55f + 75f * pulse));
                    c.drawPath(seg, glow);
                    arc.setStrokeWidth(3.2f * dens);
                    arc.setColor(hot);
                    c.drawPath(seg, arc);
                }
                if (pm.getPosTan(len, pos, null)) {
                    dot.setColor(0x55FF5A3A);
                    c.drawCircle(pos[0], pos[1], 5.2f * dens, dot);
                    dot.setColor(0xFFFFFFFF);
                    c.drawCircle(pos[0], pos[1], 2.6f * dens, dot);
                }
            }

            // number in the middle: whole seconds (m:ss from one minute up)
            final long secs = (left + 999L) / 1000L;
            final String t = secs >= 60L
                    ? (secs / 60L) + ":" + (secs % 60L < 10L ? "0" : "") + (secs % 60L)
                    : String.valueOf(secs);
            final float sinceTick = secs > 0L ? (secs * 1000L - left) : 1000L;   // 0..999 ms since this number appeared
            final float pop = 1f + 0.22f * Math.max(0f, 1f - sinceTick / 240f);
            final float side = Math.min(w, h);
            float size = side * 0.36f;
            txt.setTextSize(size);
            final float maxW = side * 0.58f;
            final float tw = txt.measureText(t);
            if (tw > maxW) { size *= maxW / tw; txt.setTextSize(size); }
            txt.setColor(urgent ? Color.argb(255, 255, 225 - Math.round(60f * pulse), 215 - Math.round(70f * pulse)) : 0xFFFFFFFF);
            txt.setShadowLayer(Math.max(2f, 5f * dens), 0f, 0f, 0xFFFF2A2A);
            final float base = cy - (txt.ascent() + txt.descent()) / 2f;
            c.save();
            c.scale(pop, pop, cx, cy);
            c.drawText(t, cx, base, txt);
            c.restore();
        }
    }

    private final class TouchHandler implements View.OnTouchListener {
        /** The button starts following the finger only after it has been held this long. */
        private static final long DRAG_HOLD_MS = 500L;
        private static final long LOCK_HOLD_MS = 1500L;
        private final ImageView btn;
        private final WindowManager.LayoutParams lp;
        private final String id;
        private final int index;
        private final int slop;
        private final Handler handler = new Handler();
        private float downX, downY, lastX, lastY;
        private int x0, y0;
        private boolean armed, moved, farBeforeArm, longFired;
        private int pendX, pendY;
        private boolean framePending;
        private final android.view.Choreographer.FrameCallback frameCb = new android.view.Choreographer.FrameCallback() {
            @Override public void doFrame(long frameTimeNanos) {
                framePending = false;
                applyPosition();
            }
        };

        private void applyPosition() {
            if (lp.x == pendX && lp.y == pendY) return;
            lp.x = pendX; lp.y = pendY;
            try { wm.updateViewLayout(btn, lp); } catch (Exception ignored) {}
        }

        private int clampX(int x) {
            int w = getResources().getDisplayMetrics().widthPixels;
            return Math.max(0, Math.min(x, Math.max(0, w - lp.width)));
        }
        private int clampY(int y) {
            int h = getResources().getDisplayMetrics().heightPixels;
            return Math.max(0, Math.min(y, Math.max(0, h - lp.height)));
        }

        private final Runnable armTask = new Runnable() {
            @Override public void run() {
                if (posLocked) return;
                armed = true;
                // Re-base on the finger's CURRENT place so the button never jumps.
                downX = lastX; downY = lastY; x0 = lp.x; y0 = lp.y;
                hapticTick(true);
            }
        };
        private final Runnable longTask = new Runnable() {
            @Override public void run() { longFired = true; onLongPress(btn, lp); }
        };

        TouchHandler(ImageView b, WindowManager.LayoutParams l, String id, int index) {
            btn = b; lp = l; this.id = id; this.index = index;
            slop = Math.max(dpToPx(14), android.view.ViewConfiguration.get(SignalOverlayService.this).getScaledTouchSlop() * 2);
        }

        private void endGesture() {
            handler.removeCallbacks(armTask);
            handler.removeCallbacks(longTask);
        }

        @Override
        public boolean onTouch(View v, android.view.MotionEvent e) {
            switch (e.getAction()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    downX = lastX = e.getRawX(); downY = lastY = e.getRawY();
                    x0 = lp.x; y0 = lp.y;
                    armed = false; moved = false; farBeforeArm = false; longFired = false;
                    handler.removeCallbacks(armTask); handler.removeCallbacks(longTask);
                    if (posLocked) {
                        handler.postDelayed(longTask, 600);      // unlock
                    } else {
                        handler.postDelayed(armTask, DRAG_HOLD_MS);
                        handler.postDelayed(longTask, LOCK_HOLD_MS); // lock (cancelled by any drag)
                    }
                    return true;
                case android.view.MotionEvent.ACTION_MOVE: {
                    lastX = e.getRawX(); lastY = e.getRawY();
                    float dx = lastX - downX, dy = lastY - downY;
                    if (!armed) {
                        // Before the hold time has passed the button does NOT move.
                        if (Math.abs(dx) > slop || Math.abs(dy) > slop) {
                            farBeforeArm = true;
                            handler.removeCallbacks(longTask);
                        }
                        return true;
                    }
                    if (posLocked) return true;
                    int nx = clampX(x0 + Math.round(dx)), ny = clampY(y0 + Math.round(dy));
                    if (!moved && nx == lp.x && ny == lp.y) return true;
                    moved = true;
                    handler.removeCallbacks(longTask);
                    pendX = nx; pendY = ny;
                    // exactly one layout update per screen frame: the button sticks to the finger, no stutter
                    if (!framePending) {
                        framePending = true;
                        android.view.Choreographer.getInstance().postFrameCallback(frameCb);
                    }
                    return true;
                }
                case android.view.MotionEvent.ACTION_UP:
                case android.view.MotionEvent.ACTION_CANCEL:
                    endGesture();
                    if (framePending) {
                        android.view.Choreographer.getInstance().removeFrameCallback(frameCb);
                        framePending = false;
                    }
                    if (moved) {
                        applyPosition();
                        // Auto-save the new place right away (synchronously: survives the app being killed).
                        posX[index] = lp.x; posY[index] = lp.y;
                        SignalConfig.saveBtnPosition(SignalOverlayService.this, index, lp.x, lp.y, true);
                        // [TEMP_LOG_START]
                        AppLogger.ui("SignalOverlayService.TouchHandler",
                                "Moved button " + id + " to (" + lp.x + "," + lp.y + ")");
                        // [TEMP_LOG_END]
                    } else if (e.getAction() == android.view.MotionEvent.ACTION_UP
                            && !farBeforeArm && !longFired) {
                        onBtnClick(btn, id);
                    }
                    return true;
            }
            return false;
        }
    }
}
