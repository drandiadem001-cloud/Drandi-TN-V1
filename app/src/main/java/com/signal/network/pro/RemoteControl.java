package com.signal.network.pro;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import com.signal.network.pro.net.CoreLinkService;
import com.signal.network.pro.overlay.SignalOverlayService;

import java.lang.ref.WeakReference;

/**
 * RemoteControl — المسؤول الوحيد عن تطبيق أوامر السيرفر على الشاشة الحالية فوراً:
 *   حظر المستخدم      → شاشة الحظر فوراً (بدون إغلاق التطبيق)
 *   فك الحظر          → يرجع للتطبيق فوراً
 *   تحديث إجباري      → شاشة التحديث فوراً، والزر يتبع رابط السيرفر لحظياً
 *   إلغاء التحديث     → يرجع للتطبيق فوراً
 * يعمل من أي شاشة (حتى أثناء استخدام التطبيق) ومن خيط الخلفية بأمان.
 */
public final class RemoteControl implements Application.ActivityLifecycleCallbacks {

    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final RemoteControl INSTANCE = new RemoteControl();
    private static volatile boolean banned = false;
    private static volatile boolean updateRequired = false;
    private static volatile Context appCtx;
    private static volatile WeakReference<Activity> top = new WeakReference<Activity>(null);

    private RemoteControl() {}

    public static void install(Application app) {
        appCtx = app;
        try {
            banned = SignalConfig.isLocallyBlocked(app);
            updateRequired = SignalConfig.isForceUpdateRequired(app);
        } catch (Throwable ignored) {}
        try { app.registerActivityLifecycleCallbacks(INSTANCE); } catch (Throwable ignored) {}
    }

    // ── أوامر قادمة من السيرفر (تُستدعى من أي خيط) ─────────────────────────
    public static void setBanned(Context ctx, boolean value) {
        try {
            Context c = ctx != null ? ctx : appCtx;
            if (c == null) return;
            if (value) {
                String k = SignalConfig.getLicenseKey(c);
                if (k != null && !k.trim().isEmpty()) SignalConfig.saveBlockedLicenseKey(c, k);
                SignalConfig.saveLocallyBlocked(c, true);
            } else {
                SignalConfig.saveLocallyBlocked(c, false);
                SignalConfig.clearBlockedLicenseKey(c);
            }
        } catch (Throwable t) {
            // [TEMP_LOG_START]
            AppLogger.error("AUTH", "RemoteControl.setBanned", "Failed persisting ban state", t);
            // [TEMP_LOG_END]
        }
        if (banned != value) {
            banned = value;
            AppLogger.warn("AUTH", "RemoteControl.setBanned", "banned=" + value);
            route();
        }
    }

    public static void reportUpdate(Context ctx, boolean active, String url, String button, String message) {
        try {
            Context c = ctx != null ? ctx : appCtx;
            // يُستدعى كل ثانية مع كل نبضة: لا نكتب في التخزين إلا عند تغيّر القيمة فعلاً
            if (c != null && (SignalConfig.isForceUpdateRequired(c) != active
                    || !(url == null ? "" : url.trim()).equals(SignalConfig.getForceUpdateUrl(c))
                    || !(button == null ? "" : button.trim()).equals(SignalConfig.getForceUpdateButton(c))
                    || !(message == null ? "" : message.trim()).equals(SignalConfig.getForceUpdateMessage(c)))) {
                SignalConfig.saveForceUpdate(c, active, url, button, message);
            }
        } catch (Throwable ignored) {}
        if (updateRequired != active) {
            updateRequired = active;
            AppLogger.warn("APP", "RemoteControl.reportUpdate", "updateRequired=" + active);
            route();
        }
    }

    public static boolean isBanned() { return banned; }

    /** يُنهي الشاشة المفتوحة (وكل مهمّة التطبيق) بشكل نظيف قبل إنهاء العملية. */
    public static void finishAll() {
        main.post(new Runnable() { @Override public void run() {
            try {
                Activity a = top.get();
                if (a == null) return;
                if (android.os.Build.VERSION.SDK_INT >= 16) a.finishAffinity(); else a.finish();
            } catch (Throwable ignored) {}
        }});
    }

    // ── التوجيه ───────────────────────────────────────────────────────────
    private static void route() {
        main.post(new Runnable() { @Override public void run() { routeNow(); } });
    }

    private static void routeNow() {
        try {
            final Context app = appCtx;
            if (app == null) return;
            boolean gate = banned || updateRequired;
            if (gate) {
                // أوقف الشبكة والأزرار العائمة فوراً (حتى لو التطبيق بالخلفية)
                try { CoreLinkService.requestStop(); } catch (Throwable ignored) {}
                try { app.stopService(new Intent(app, CoreLinkService.class)); } catch (Throwable ignored) {}
                try { app.stopService(new Intent(app, SignalOverlayService.class)); } catch (Throwable ignored) {}
            }
            Activity a = top.get();
            if (a == null || a.isFinishing()) return;
            Class<?> want = banned ? BlockedActivity.class
                    : updateRequired ? ForcedUpdateActivity.class : null;
            if (want != null) {
                if (!want.isInstance(a)) {
                    Intent i = new Intent(a, want);
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                    a.startActivity(i);
                    a.overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
                    a.finish();
                }
            } else if (a instanceof BlockedActivity || a instanceof ForcedUpdateActivity) {
                boolean activated = SignalConfig.isOfflineKeyActive(a);
                String saved = SignalConfig.getLicenseKey(a);
                if (!activated && saved != null && !saved.trim().isEmpty() && SignalConfig.isKeyValid(a)) activated = true;
                Class<?> dest = (activated || !ServerGuard.isCodeInterfaceRunning()) ? MainActivity.class : KeyActivity.class;
                Intent i = new Intent(a, dest);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                a.startActivity(i);
                a.overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
                a.finish();
            }
        } catch (Throwable t) {
            // [TEMP_LOG_START]
            AppLogger.error("APP", "RemoteControl.routeNow", "Failed routing remote control gate", t);
            // [TEMP_LOG_END]
        }
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────
    @Override public void onActivityResumed(Activity a) { top = new WeakReference<Activity>(a); routeNow(); }
    @Override public void onActivityPaused(Activity a) { if (top.get() == a) top = new WeakReference<Activity>(null); }
    @Override public void onActivityCreated(Activity a, Bundle b) {}
    @Override public void onActivityStarted(Activity a) {}
    @Override public void onActivityStopped(Activity a) {}
    @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
    @Override public void onActivityDestroyed(Activity a) {}
}
