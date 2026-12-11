package com.signal.network.pro;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * ServerGuard — يدير حالة واجهة الرمز (شاشة المفتاح lockEnabled) من السيرفر فقط.
 * أُلغي فحص حياة السيرفر (/api/health) وأي نظام حماية يُغلق التطبيق أو يؤخر تشغيله.
 */
public final class ServerGuard {

    public interface CodeListener { void onCodeInterfaceChanged(boolean running); }

    private static final AtomicBoolean started = new AtomicBoolean(false);
    private static final AtomicBoolean killing = new AtomicBoolean(false);
    private static volatile Context appCtx;

    // ── Code interface state ───────────────────────────────────────────────
    private static final Object CODE_LOCK = new Object();
    private static boolean globalCodeRunning = true;
    private static boolean deviceCodeStopped = false;
    private static volatile boolean effectiveCodeRunning = true;
    private static final CopyOnWriteArrayList<CodeListener> codeListeners = new CopyOnWriteArrayList<CodeListener>();
    private static final Handler main = new Handler(Looper.getMainLooper());

    private ServerGuard() {}

    public static void start(Context context) {
        if (context == null) return;
        appCtx = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        if (!started.compareAndSet(false, true)) return;
        try {
            boolean last = SignalConfig.getLastCodeEntryEnabled(appCtx);
            synchronized (CODE_LOCK) { globalCodeRunning = last; effectiveCodeRunning = last; }
        } catch (Throwable ignored) {}
    }

    public static void networkChanging() {
        // لا يوجد فحص حماية يراقب تغيّر الشبكة أو يغلق التطبيق
    }

    public static boolean isConfirmedAlive() { return true; }

    public static void noteInfo(boolean healthy) {}

    public static void noteInfo(boolean healthy, String detail) {}

    /** تم إلغاء الإغلاق التلقائي للتطبيق بسبب حالة السيرفر؛ لا يُغلق التطبيق أبداً. */
    public static void killApp(final Context context) { killApp(context, null); }

    /**
     * إغلاق حقيقي للتطبيق، يُستدعى فقط عندما يأمر السيرفر صراحةً بالإيقاف (appEnabled=false).
     * عدم وصول السيرفر أو أي خطأ شبكة لا يغلق التطبيق أبداً.
     */
    public static void killApp(final Context context, final String reason) {
        if (!killing.compareAndSet(false, true)) return;
        AppLogger.warn("AUTH", "ServerGuard.killApp", "reason=" + (reason != null ? reason : "none"));
        final Context app = context != null
                ? (context.getApplicationContext() != null ? context.getApplicationContext() : context)
                : appCtx;
        try { ServerState.invalidate(); } catch (Throwable ignored) {}
        if (app != null) {
            try { com.signal.network.pro.net.CoreLinkService.requestStop(); } catch (Throwable ignored) {}
            try { app.stopService(new android.content.Intent(app, com.signal.network.pro.net.CoreLinkService.class)); } catch (Throwable ignored) {}
            try { app.stopService(new android.content.Intent(app, com.signal.network.pro.overlay.SignalOverlayService.class)); } catch (Throwable ignored) {}
        }
        try { RemoteControl.finishAll(); } catch (Throwable ignored) {}
        main.postDelayed(new Runnable() { @Override public void run() { killing.set(false); } }, 1500L);
    }

    // ═══════════════════════════════════════════════════════════════════════
    //  Code interface (إيقاف / تشغيل واجهة الرمز من السيرفر)
    // ═══════════════════════════════════════════════════════════════════════
    public static boolean isCodeInterfaceRunning() { return effectiveCodeRunning; }

    /** lockEnabled من /api/app/verify (عام لكل الأجهزة): false = لا شاشة مفتاح. */
    public static void reportGlobalCode(Context ctx, boolean running) {
        boolean changed;
        synchronized (CODE_LOCK) {
            globalCodeRunning = running;
            changed = recomputeLocked(ctx);
        }
        if (changed) notifyCode();
    }

    /** إيقاف واجهة الرمز لهذا الجهاز تحديداً (heartbeat / validate-key). */
    public static void reportDeviceCode(Context ctx, boolean stopped) {
        boolean changed;
        synchronized (CODE_LOCK) {
            deviceCodeStopped = stopped;
            changed = recomputeLocked(ctx);
        }
        if (changed) notifyCode();
    }

    private static boolean recomputeLocked(Context ctx) {
        boolean eff = globalCodeRunning && !deviceCodeStopped;
        if (eff == effectiveCodeRunning) return false;
        effectiveCodeRunning = eff;
        // [TEMP_LOG_START]
        AppLogger.event("AUTH", "ServerGuard.recomputeLocked",
                "codeInterfaceRunning=" + eff + " global=" + globalCodeRunning + " deviceStopped=" + deviceCodeStopped);
        // [TEMP_LOG_END]
        try {
            Context c = ctx != null ? ctx : appCtx;
            if (c != null) SignalConfig.saveLastCodeEntryEnabled(c, eff);
        } catch (Throwable ignored) {}
        return true;
    }

    public static void addCodeListener(CodeListener l) { if (l != null && !codeListeners.contains(l)) codeListeners.add(l); }
    public static void removeCodeListener(CodeListener l) { codeListeners.remove(l); }

    private static void notifyCode() {
        final boolean running = effectiveCodeRunning;
        main.post(new Runnable() {
            @Override public void run() {
                for (CodeListener l : codeListeners) {
                    try { l.onCodeInterfaceChanged(running); } catch (Throwable ignored) {}
                }
            }
        });
    }
}
