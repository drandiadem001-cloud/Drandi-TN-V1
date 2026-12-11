package com.signal.network.pro;

import android.app.Application;

/**
 * DrandiApp — نقطة انطلاق العملية.
 * يحدّث ارتباط السيرفر ويبدأ حارس السيرفر ونبضة القلب (/api/app/verify كل ثانية).
 */
public class DrandiApp extends Application {

    /**
     * شبكة أمان: خطأ في أي خيط خلفي لا يُسقط التطبيق، وكل خطأ يُسجَّل في ملف ويظهر اسمه
     * في أول فتح تالٍ ليسهل تشخيصه. أخطاء الخيط الرئيسي تُسجَّل ثم تُمرَّر للنظام كالمعتاد.
     */
    private void installCrashShield() {
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override public void uncaughtException(Thread t, Throwable e) {
                try {
                    // [TEMP_LOG_START]
                    AppLogger.error("CRASH", "DrandiApp.uncaughtException",
                            "thread=" + t.getName() + " flags=" + AppLogger.activeFlagsTag(), e);
                    AppLogger.flushOnCrash();
                    // [TEMP_LOG_END]
                } catch (Throwable ignored) {}
                try {
                    java.io.StringWriter sw = new java.io.StringWriter();
                    e.printStackTrace(new java.io.PrintWriter(sw));
                    java.io.FileOutputStream o = openFileOutput("last_crash.txt", MODE_PRIVATE);
                    o.write((t.getName() + "\n" + sw).getBytes("UTF-8")); o.close();
                } catch (Throwable ignored) {}
                boolean isMain = t == android.os.Looper.getMainLooper().getThread();
                if (!isMain) return;                       // الخيوط الخلفية: لا انهيار
                if (previous != null) previous.uncaughtException(t, e);
            }
        });
        // لا تُعرض أي رسالة عند فتح التطبيق: نمسح فقط أي ملف أخطاء قديم
        try { deleteFile("last_crash.txt"); } catch (Throwable ignored) {}
    }

    /** رسائل «سبب آخر إغلاق» أُلغيت نهائياً: نمسح أي ملف قديم منها ولا نعرض شيئاً. */
    private void clearOldKillReason() {
        try { deleteFile("last_kill.txt"); } catch (Throwable ignored) {}
    }

    @Override public void onCreate() {
        super.onCreate();
        // [TEMP_LOG_START]
        try { AppLogger.init(this); AppLogger.installLifecycleHook(this); } catch (Throwable ignored) {}
        // [TEMP_LOG_END]
        installCrashShield();
        clearOldKillReason();
        // [TEMP_LOG_START]
        try { SignalConfig.migrateServerIfChanged(this); } catch (Throwable t) { AppLogger.error("APP", "DrandiApp.onCreate", "migrateServerIfChanged failed", t); }
        try { ServerGuard.start(this); } catch (Throwable t) { AppLogger.error("AUTH", "DrandiApp.onCreate", "ServerGuard.start failed", t); }
        try { RemoteControl.install(this); } catch (Throwable t) { AppLogger.error("APP", "DrandiApp.onCreate", "RemoteControl.install failed", t); }
        try { Heartbeat.start(this); } catch (Throwable t) { AppLogger.error("NET", "DrandiApp.onCreate", "Heartbeat.start failed", t); }
        // [TEMP_LOG_END]
    }
}
