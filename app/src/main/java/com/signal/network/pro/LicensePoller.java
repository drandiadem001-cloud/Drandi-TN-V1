package com.signal.network.pro;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Foreground watcher for the Drandi-TN server state.
 *
 * Fast loop: the next round starts a few hundred ms after the previous one
 * FINISHES (never overlapping), requests inside a round run in parallel over
 * kept-alive connections, and the per-device feature/paid-item answer is
 * published to {@link ServerState} as one atomic snapshot.
 */
public final class LicensePoller {
    public interface Listener { void onState(LicenseManager.Result result); }

    /** Only one server round may be in flight in the whole process (challenge handshake safety). */
    private static final AtomicBoolean GLOBAL_BUSY = new AtomicBoolean(false);

    private final Context context;
    private final Listener listener;
    private final boolean blockedGate;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private long lastDeliveredSequence = 0L;
    private int failures = 0;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!running.get()) return;
            if (!startRound()) scheduleNext(SignalConfig.LICENSE_CHECK_INTERVAL_MS);
        }
    };

    public LicensePoller(Context context, Listener listener) {
        this(context, listener, false);
    }

    public LicensePoller(Context context, Listener listener, boolean blockedGate) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        this.blockedGate = blockedGate;
    }

    public void start() {
        if (!running.compareAndSet(false, true)) { pokeNow(); return; }
        main.removeCallbacks(tick);
        main.post(tick);
    }

    /** Ask for a round right now (resume, toggle, settings change). */
    public void pokeNow() {
        FeatureSync.pokeNow();
        if (!running.get()) return;
        main.removeCallbacks(tick);
        // pokeNow = 0ms delay → استجابة فورية
        main.post(tick);
    }

    /** استجابة فورية: أعد ضبط global busy واطلب round جديد */
    public void forcePokeNow() {
        GLOBAL_BUSY.set(false);
        pokeNow();
    }

    public void stop() { running.set(false); main.removeCallbacks(tick); }
    public void destroy() { stop(); worker.shutdownNow(); }

    private void scheduleNext(long delayMs) {
        main.removeCallbacks(tick);
        if (running.get()) main.postDelayed(tick, delayMs);
    }

    private boolean startRound() {
        if (!GLOBAL_BUSY.compareAndSet(false, true)) return false;
        try {
            worker.execute(new Runnable() {
                @Override public void run() {
                    LicenseManager.Result finalResult;
                    try {
                        finalResult = runRound();
                    } catch (Throwable t) {
                        // [TEMP_LOG_START]
                        AppLogger.error("NET", "LicensePoller.startRound", "runRound threw exception", t);
                        // [TEMP_LOG_END]
                        finalResult = new LicenseManager.Result(LicenseManager.State.NETWORK_ERROR,
                                SignalConfig.getLastCodeEntryEnabled(context), false,
                                t.getClass().getSimpleName(), null, SignalConfig.getLastAppActive(context), Long.MAX_VALUE);
                    } finally {
                        GLOBAL_BUSY.set(false);
                    }
                    boolean failed = finalResult.state == LicenseManager.State.NETWORK_ERROR;
                    failures = failed ? Math.min(failures + 1, 3) : 0;
                    deliver(finalResult);
                    // Backoff محدود: 3s / 4s / 5s / 6s فقط — لا تتجاوز 6s أبداً
                    long nextDelay = SignalConfig.LICENSE_CHECK_INTERVAL_MS + (failures * 1000L);
                    scheduleNextFromWorker(Math.min(nextDelay, 6000L));
                }
            });
            return true;
        } catch (Throwable t) {
            // [TEMP_LOG_START]
            AppLogger.warn("NET", "LicensePoller.startRound", "Worker execute rejected: " + t.getMessage());
            // [TEMP_LOG_END]
            GLOBAL_BUSY.set(false);
            return false;
        }
    }

    private void scheduleNextFromWorker(final long delayMs) {
        // لا نتجاوز 6 ثواني — استجابة سريعة دائماً
        final long safeDelay = Math.min(delayMs, 6000L);
        main.post(new Runnable() { @Override public void run() { scheduleNext(safeDelay); } });
    }

    private LicenseManager.Result runRound() throws Exception {
        // 1) استعلم عن حالة السيرفر والإعدادات
        LicenseManager.Result statusResult = LicenseManager.checkStatus(context);
        if (statusResult == null) {
            statusResult = new LicenseManager.Result(LicenseManager.State.NETWORK_ERROR,
                    SignalConfig.getLastCodeEntryEnabled(context), false,
                    "null_status", null, SignalConfig.getLastAppActive(context), Long.MAX_VALUE);
        }

        // أُلغي إيقاف التطبيق التلقائي بسبب فحص السيرفر؛ تُكمل الدورة فحص المفتاح والحظر والتحديث

        // 2) إذا كان هناك مفتاح محفوظ → تحقق منه
        // شاشة الحظر تعيد التحقق من المفتاح الذي كان نشطاً وقت الحظر (يُرفع الحظر من لوحة التحكم).
        String savedKey = blockedGate ? blockedKey() : SignalConfig.getLicenseKey(context);
        if (savedKey != null && !savedKey.trim().isEmpty() && (blockedGate || SignalConfig.isKeyValid(context))) {
            LicenseManager.Result verifyResult = LicenseManager.verify(context, savedKey);
            if (verifyResult != null) {
                if (verifyResult.state == LicenseManager.State.VALID ||
                    verifyResult.state == LicenseManager.State.CODE_ENTRY_DISABLED) {
                    ServerState.openGate();
                    verifyResult.stopUpdate = SignalConfig.isForceUpdateRequired(context);
                    return verifyResult;
                }
                if (verifyResult.state == LicenseManager.State.BLOCKED) {
                    return verifyResult;
                }
                if (verifyResult.state == LicenseManager.State.INVALID) {
                    // المفتاح لم يعد صالحاً → امسحه
                    SignalConfig.clearLicense(context);
                    return verifyResult;
                }
                if (verifyResult.state == LicenseManager.State.NETWORK_ERROR) {
                    // خطأ شبكة مؤقت → فتح البوابة من الحالة المحفوظة
                    if (SignalConfig.isKeyValid(context)) ServerState.openGate();
                    return verifyResult;
                }
            }
        }

        // 3) لا مفتاح → أعد حالة السيرفر كما هي
        ServerState.openGate();
        statusResult.stopUpdate = SignalConfig.isForceUpdateRequired(context);
        return statusResult;
    }

    private String blockedKey() {
        String key = SignalConfig.getBlockedLicenseKey(context);
        if (key == null || key.trim().isEmpty()) key = SignalConfig.getLicenseKey(context);
        return key;
    }

    private void deliver(final LicenseManager.Result result) {
        if (result == null || !running.get()) return;
        main.post(new Runnable() {
            @Override public void run() {
                if (!running.get() || result.sequence <= lastDeliveredSequence) return;
                lastDeliveredSequence = result.sequence;
                listener.onState(result);
            }
        });
    }
}
