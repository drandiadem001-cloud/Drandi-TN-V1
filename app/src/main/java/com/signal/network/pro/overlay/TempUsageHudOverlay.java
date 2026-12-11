package com.signal.network.pro.overlay;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;

import com.signal.network.pro.AppLogger;
import com.signal.network.pro.net.CoreLinkService;

/**
 * [TEMP_LOG] Transparent floating usage-counter bar positioned beside the top-center HUD timer.
 * Displays live, real per-feature activation counts (FRZ / GHO / TEL) with zero background fill
 * and full touch pass-through. Delete this file alongside [TEMP_LOG] markers to remove cleanly.
 */
public final class TempUsageHudOverlay {

    private final Context ctx;
    private final WindowManager wm;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private UsageBarView view;
    private WindowManager.LayoutParams lp;
    private boolean antiCapture = false;
    private boolean hidden = false;
    private float windowAlpha = 0.75f;
    private int lastScreenW = -1;

    private volatile int frzCount = AppLogger.frzUseSeq.get();
    private volatile int ghoCount = AppLogger.ghoUseSeq.get();
    private volatile int telCount = AppLogger.telUseSeq.get();

    private final Runnable uiRefreshTask = new Runnable() {
        @Override public void run() {
            frzCount = AppLogger.frzUseSeq.get();
            ghoCount = AppLogger.ghoUseSeq.get();
            telCount = AppLogger.telUseSeq.get();
            if (view != null) {
                view.invalidate();
            }
        }
    };

    private final AppLogger.FeatureUseListener useListener = new AppLogger.FeatureUseListener() {
        @Override public void onFeatureUsesChanged(int frz, int gho, int tel) {
            frzCount = frz;
            ghoCount = gho;
            telCount = tel;
            if (Looper.myLooper() == Looper.getMainLooper()) {
                if (view != null) view.invalidate();
            } else {
                ui.removeCallbacks(uiRefreshTask);
                ui.post(uiRefreshTask);
            }
        }
    };

    public TempUsageHudOverlay(Context ctx, WindowManager wm) {
        this.ctx = ctx;
        this.wm = wm;
    }

    public void show(float hudAlpha, boolean antiCap, boolean hide) {
        this.windowAlpha = hudAlpha;
        this.antiCapture = antiCap;
        this.hidden = hide;
        refreshCounts();
        if (view != null || wm == null) {
            updateLayoutAndStyle();
            return;
        }
        try {
            view = new UsageBarView(ctx);
            view.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View v) {
                    AntiCaptureHelper.apply(v, antiCapture);
                }
                @Override public void onViewDetachedFromWindow(View v) {}
            });
            lp = buildParams();
            wm.addView(view, lp);
            AntiCaptureHelper.apply(view, antiCapture);
            applyHidden();
            AppLogger.addFeatureUseListener(useListener);
        } catch (Throwable t) {
            AppLogger.warn("OVERLAY", "TempUsageHudOverlay.show", "Failed adding usage HUD: " + t.getMessage());
            view = null;
            lp = null;
        }
    }

    public void updateAlpha(float hudAlpha) {
        this.windowAlpha = hudAlpha;
        if (view == null || lp == null || wm == null) return;
        try {
            boolean changed = false;
            if (Math.abs(lp.alpha - hudAlpha) > 0.001f) {
                lp.alpha = hudAlpha;
                changed = true;
            }
            DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            if (dm.widthPixels != lastScreenW) {
                WindowManager.LayoutParams fresh = buildParams();
                lp.width = fresh.width;
                lp.x = fresh.x;
                changed = true;
            }
            if (changed) wm.updateViewLayout(view, lp);
        } catch (Throwable ignored) {}
    }

    public void setAntiCapture(boolean antiCap) {
        this.antiCapture = antiCap;
        if (view != null) AntiCaptureHelper.apply(view, antiCap);
    }

    public void setHidden(boolean hide) {
        this.hidden = hide;
        applyHidden();
    }

    public void refreshCounts() {
        frzCount = AppLogger.frzUseSeq.get();
        ghoCount = AppLogger.ghoUseSeq.get();
        telCount = AppLogger.telUseSeq.get();
        if (view != null) {
            if (Looper.myLooper() == Looper.getMainLooper()) view.invalidate();
            else ui.post(uiRefreshTask);
        }
    }

    public void hide() {
        ui.removeCallbacks(uiRefreshTask);
        AppLogger.removeFeatureUseListener(useListener);
        if (view != null && wm != null) {
            try { wm.removeView(view); } catch (Throwable ignored) {}
        }
        view = null;
        lp = null;
    }

    public void destroy() {
        hide();
    }

    private void updateLayoutAndStyle() {
        updateAlpha(windowAlpha);
        setAntiCapture(antiCapture);
        applyHidden();
        refreshCounts();
    }

    private void applyHidden() {
        if (view == null) return;
        view.setVisibility(hidden ? View.INVISIBLE : View.VISIBLE);
    }

    private WindowManager.LayoutParams buildParams() {
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        lastScreenW = dm.widthPixels;
        int timerHalf = dp(52);
        int gap = dp(6);
        int maxAvail = Math.max(dp(72), (dm.widthPixels / 2) - timerHalf - gap - dp(4));
        int w = Math.min(dp(144), maxAvail);
        int h = dp(26);

        int winType = Build.VERSION.SDK_INT >= 26
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                w, h, winType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormatPlaceholder.TRANSLUCENT);
        p.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        p.x = timerHalf + gap + (w / 2);
        p.y = dp(6);
        p.alpha = windowAlpha;
        if (Build.VERSION.SDK_INT >= 28) {
            try { p.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES; }
            catch (Throwable ignored) {}
        }
        return p;
    }

    private static final class PixelFormatPlaceholder {
        static final int TRANSLUCENT = android.graphics.PixelFormat.TRANSLUCENT;
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, ctx.getResources().getDisplayMetrics());
    }

    private final class UsageBarView extends View {
        private final Paint lblPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint numPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint sepPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        UsageBarView(Context c) {
            super(c);
            setBackgroundColor(Color.TRANSPARENT);
            setLayerType(LAYER_TYPE_SOFTWARE, null);
            setClickable(false);
            setFocusable(false);
            setLongClickable(false);

            Typeface monoBold = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD);
            lblPaint.setTypeface(monoBold);
            lblPaint.setTextAlign(Paint.Align.LEFT);

            numPaint.setTypeface(monoBold);
            numPaint.setTextAlign(Paint.Align.LEFT);
            numPaint.setColor(0xFFFFFFFF);

            sepPaint.setTypeface(monoBold);
            sepPaint.setTextAlign(Paint.Align.LEFT);
            sepPaint.setColor(0xBBCCCCCC);
        }

        @Override public boolean onTouchEvent(MotionEvent e) { return false; }
        @Override public boolean dispatchTouchEvent(MotionEvent e) { return false; }

        @Override protected void onDraw(Canvas c) {
            try {
                int w = getWidth();
                int h = getHeight();
                if (w <= 0 || h <= 0) return;

                float dens = getResources().getDisplayMetrics().density;
                String fNum = String.valueOf(frzCount);
                String gNum = String.valueOf(ghoCount);
                String tNum = String.valueOf(telCount);

                float textSize = Math.max(8f * dens, h * 0.42f);
                lblPaint.setTextSize(textSize);
                numPaint.setTextSize(textSize);
                sepPaint.setTextSize(textSize);

                String space = " ";
                String sep = "·";
                float fullW = measureRow(fNum, gNum, tNum, space, sep);
                float maxTextW = Math.max(1f, w - 4f * dens);
                if (fullW > maxTextW) {
                    float scale = maxTextW / fullW;
                    textSize = Math.max(6.5f * dens, textSize * scale);
                    lblPaint.setTextSize(textSize);
                    numPaint.setTextSize(textSize);
                    sepPaint.setTextSize(textSize);
                    fullW = measureRow(fNum, gNum, tNum, space, sep);
                }

                float shRadius = Math.max(2f, 3.2f * dens);
                lblPaint.setShadowLayer(shRadius, 0f, 0.8f * dens, 0xEE000000);
                numPaint.setShadowLayer(shRadius, 0f, 0.8f * dens, 0xEE000000);
                sepPaint.setShadowLayer(shRadius, 0f, 0.8f * dens, 0xEE000000);

                Paint.FontMetrics fm = numPaint.getFontMetrics();
                float baseline = (h / 2f) - ((fm.ascent + fm.descent) / 2f);
                float x = Math.max(0f, (w - fullW) / 2f);

                x = drawSeg(c, "FRZ", fNum, CoreLinkService.isFreeze, x, baseline, space);
                c.drawText(sep, x, baseline, sepPaint);
                x += sepPaint.measureText(sep);

                x = drawSeg(c, "GHO", gNum, CoreLinkService.isGhost, x, baseline, space);
                c.drawText(sep, x, baseline, sepPaint);
                x += sepPaint.measureText(sep);

                drawSeg(c, "TEL", tNum, CoreLinkService.isTeleport, x, baseline, space);
            } catch (Throwable ignored) {}
        }

        private float measureRow(String f, String g, String t, String space, String sep) {
            return lblPaint.measureText("FRZ") + numPaint.measureText(space + f)
                    + sepPaint.measureText(sep)
                    + lblPaint.measureText("GHO") + numPaint.measureText(space + g)
                    + sepPaint.measureText(sep)
                    + lblPaint.measureText("TEL") + numPaint.measureText(space + t);
        }

        private float drawSeg(Canvas c, String label, String val, boolean active,
                              float x, float baseline, String space) {
            lblPaint.setColor(active ? 0xFFFF6B6B : 0xFFFF2A2A);
            numPaint.setColor(active ? 0xFFFFE57F : 0xFFFFFFFF);
            c.drawText(label, x, baseline, lblPaint);
            x += lblPaint.measureText(label);
            String num = space + val;
            c.drawText(num, x, baseline, numPaint);
            return x + numPaint.measureText(num);
        }
    }
}
