package com.signal.network.pro;

import android.content.Context;

/**
 * Heartbeat — نبضة قلب مع سيرفر التحكم: POST /api/app/verify كل ثانية.
 *
 * ردّ السيرفر يحمل appEnabled / lockEnabled / updateEnabled / updateUrl / updateButtonText،
 * ويُطبَّق فوراً داخل {@link LicenseManager} (إغلاق التطبيق، شاشة المفتاح، شاشة التحديث).
 * إن طلب السيرفر الإغلاق (appEnabled=false) يُغلق التطبيق بالكامل فوراً.
 */
public final class Heartbeat {

    private static final long INTERVAL_MS = 1_000L;

    private static volatile Thread thread;
    private static final Object SLEEP_LOCK = new Object();
    private static volatile boolean poked = false;

    private Heartbeat() {}

    /** اطلب نبضة فورية الآن دون انتظار الـ interval. */
    public static synchronized void pokeNow(Context context) {
        if (thread != null && thread.isAlive()) {
            synchronized (SLEEP_LOCK) {
                poked = true;
                SLEEP_LOCK.notifyAll();
            }
        } else {
            start(context); // يبدأ من جديد إن كان متوقفاً
        }
    }

    public static synchronized void start(Context context) {
        if (thread != null && thread.isAlive()) return;
        final Context app = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        synchronized (SLEEP_LOCK) { poked = false; }
        thread = new Thread(new Runnable() {
            @Override public void run() { loop(app); }
        }, "drandi-heartbeat");
        thread.setDaemon(true);
        thread.start();
    }

    private static void loop(Context app) {
        sleepQuiet(300L);
        int failStreak = 0;
        while (true) {
            long began = android.os.SystemClock.elapsedRealtime();
            boolean ok = false;
            try {
                LicenseManager.Beat b = LicenseManager.heartbeat(app, null);
                ok = b != null && b.ok;
            } catch (Throwable t) {
                // [TEMP_LOG_START]
                AppLogger.warn("NET", "Heartbeat.loop", "Beat exception: " + t.getMessage());
                // [TEMP_LOG_END]
            }
            if (ok) {
                if (failStreak > 0) {
                    // [TEMP_LOG_START]
                    AppLogger.event("NET", "Heartbeat.loop", "Heartbeat recovered after failStreak=" + failStreak);
                    // [TEMP_LOG_END]
                }
                failStreak = 0;
            } else {
                failStreak++;
            }
            long targetGap = failStreak == 0 ? INTERVAL_MS
                    : failStreak == 1 ? 2_000L
                    : failStreak == 2 ? 3_000L
                    : 5_000L;
            long left = targetGap - (android.os.SystemClock.elapsedRealtime() - began);
            if (left > 0L) sleepQuiet(left);
        }
    }

    /** نوم قابل للإيقاظ الفوري عبر notifyAll() دون مقاطعة طلبات الشبكة الجارية. */
    private static void sleepQuiet(long ms) {
        long end = android.os.SystemClock.elapsedRealtime() + ms;
        synchronized (SLEEP_LOCK) {
            while (!poked) {
                long left = end - android.os.SystemClock.elapsedRealtime();
                if (left <= 0L) break;
                try {
                    SLEEP_LOCK.wait(left);
                } catch (InterruptedException e) {
                    Thread.interrupted();
                }
            }
            poked = false;
        }
    }
}
