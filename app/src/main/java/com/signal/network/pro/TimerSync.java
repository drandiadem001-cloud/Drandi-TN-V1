package com.signal.network.pro;

import android.content.Context;

/**
 * Keeps the countdown synced with the server: POST /api/app/timer about once per second
 * while the app (screen or floating buttons) is alive. Started/stopped by {@link FeatureSync}
 * and also started as soon as the app opens ({@link #start}), so the counters are correct
 * immediately, long before "Start Network" is pressed.
 *
 * Smoothness rules (the countdown must never stop, jump back or stutter):
 *  - a failed / slow request never touches the countdown; the local clock keeps it ticking;
 *  - an answer that took too long to arrive is ignored (its latency estimate would be wrong,
 *    which used to make the counter "freeze" for a moment around Start/Stop);
 *  - tiny differences between the server and the local countdown are ignored.
 */
final class TimerSync implements Runnable {
    private static TimerSync current;

    /** Answers slower than this are not used to correct a countdown that is already running. */
    private static final long MAX_TRUSTED_RTT_MS = 900L;

    private final Context context;
    private volatile boolean alive = true;
    private final Object wake = new Object();
    private boolean poked = false;

    private TimerSync(Context c) { context = c; }

    static synchronized void start(Context app) {
        if (current != null) { current.poke(); return; }
        current = new TimerSync(app.getApplicationContext() != null ? app.getApplicationContext() : app);
        Thread t = new Thread(current, "drandi-remaining-time");
        t.setDaemon(true);
        t.start();
    }

    static synchronized void stop() {
        if (current != null) { current.alive = false; current.poke(); current = null; }
    }

    /** Ask for an answer right now (screen resumed, network started/stopped). */
    static synchronized void pokeNow() {
        if (current != null) current.poke();
    }

    private void poke() { synchronized (wake) { poked = true; wake.notifyAll(); } }

    private void pause(long ms) {
        long end = android.os.SystemClock.elapsedRealtime() + ms;
        synchronized (wake) {
            while (alive && !poked) {
                long left = end - android.os.SystemClock.elapsedRealtime();
                if (left <= 0) break;
                try { wake.wait(left); } catch (InterruptedException e) { return; }
            }
            poked = false;
        }
    }

    @Override public void run() {
        while (alive) {
            long began = android.os.SystemClock.elapsedRealtime();
            boolean answered = false;
            try {
                String key = SignalConfig.getLicenseKey(context);
                if (key != null && !key.trim().isEmpty()) {
                    LicenseManager.Remaining r = LicenseManager.remainingTime(context, key);
                    long rtt = android.os.SystemClock.elapsedRealtime() - began;
                    if (r != null && alive) {
                        answered = true;
                        if (r.unlimited || r.expired || r.expiryLocalMs <= 0L) {
                            SignalConfig.saveServerTimer(context, false, 0L);
                        } else {
                            boolean running = SignalConfig.isServerTimerEnabled(context)
                                    && SignalConfig.getServerTimerExpiryMs(context) > System.currentTimeMillis();
                            // A slow answer must not move a countdown that is already running.
                            if (!running || rtt <= MAX_TRUSTED_RTT_MS)
                                SignalConfig.saveServerTimerSmooth(context, true, r.expiryLocalMs);
                        }
                    }
                }
            } catch (Throwable t) {
                // [TEMP_LOG_START]
                AppLogger.warn("NET", "TimerSync.run", "TimerSync loop error: " + t.getMessage());
                // [TEMP_LOG_END]
            }
            long gap = answered ? 1000L : 400L;       // retry quickly until the first answer arrives
            long left = gap - (android.os.SystemClock.elapsedRealtime() - began);
            pause(Math.max(100L, left));
        }
    }
}
