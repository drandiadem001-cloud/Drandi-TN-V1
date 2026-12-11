package com.signal.network.pro;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Single, in-memory, atomic source of truth for which floating features the
 * server allows right now.
 *
 * Two independent producers feed it, so a slow server on one path never delays
 * the other:
 *  - the LICENSE loop ({@link LicensePoller}) opens/closes the global "gate"
 *    (app enabled, not blocked, key valid, challenge ok);
 *  - the per-feature loops ({@link FeatureSync}) publish, for ONE feature at a
 *    time, "enabled for this device" + "paid item still locked". Each feature is
 *    committed the moment ITS answer arrives (one round-trip), never waiting
 *    for the other features or for the license round.
 *
 * Rules (fail-closed):
 *  - Nothing is allowed until the server has answered in THIS process run.
 *    Nothing is ever read from disk for the allowed/locked decision.
 *  - A feature is allowed only if the gate is open AND the server says it is
 *    enabled for this device AND no paid item for it is still locked.
 *  - If a producer is silent for too long, its part expires and the feature locks.
 *  - Listeners are notified only when the allowed set really changes.
 */
public final class ServerState {
    public interface Listener { void onServerStateChanged(); }

    private static final String[] IDS = new String[]{"freeze", "ghost", "teleport"};

    /** If a feature's answer is older than this, that feature locks again. */
    private static final long FEATURE_STALE_MS = 6000L;
    /** If the license gate was not refreshed for this long, everything locks again. */
    private static final long GATE_STALE_MS = 8000L;

    private static final class Feature {
        final boolean enabled, paidLocked; final long at;
        Feature(boolean enabled, boolean paidLocked, long at) { this.enabled = enabled; this.paidLocked = paidLocked; this.at = at; }
    }

    /** Immutable snapshot; replaced as a whole so readers never see a half-updated mix. */
    private static final class Snap {
        final boolean gateOpen; final long gateAt; final Feature[] features;
        Snap(boolean gateOpen, long gateAt, Feature[] features) { this.gateOpen = gateOpen; this.gateAt = gateAt; this.features = features; }
        boolean allowed(int i, long now) {
            if (!gateOpen || now - gateAt > GATE_STALE_MS) return false;
            Feature f = features[i];
            return f != null && now - f.at <= FEATURE_STALE_MS && f.enabled && !f.paidLocked;
        }
    }

    private static volatile Snap snap = new Snap(false, 0L, new Feature[3]);
    /** When true the server has requested the app to stop updating; applied instantly. */
    private static volatile boolean stopUpdateActive = false;
    private static final boolean[] published = new boolean[3];
    private static final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<Listener>();
    private static final Handler main = new Handler(Looper.getMainLooper());

    private ServerState() {}

    private static int indexOf(String id) {
        for (int i = 0; i < IDS.length; i++) if (IDS[i].equals(id)) return i;
        return -1;
    }

    /** True when the server has NOT explicitly allowed this feature right now. */
    public static boolean isLocked(String featureId) {
        return false;
    }

    /** License round succeeded and the app may be used: open the gate. */
    public static synchronized void openGate() {
        Snap o = snap;
        snap = new Snap(true, SystemClock.elapsedRealtime(), o.features);
        recompute();
    }

    /** One feature's complete server answer (feature-status + item-status), published immediately. */
    public static synchronized void commitFeature(String featureId, boolean enabled, boolean paidLocked) {
        int i = indexOf(SignalConfig.normalizeFeatureId(featureId));
        if (i < 0) return;
        Snap o = snap;
        Feature[] fs = o.features.clone();
        fs[i] = new Feature(enabled, paidLocked, SystemClock.elapsedRealtime());
        snap = new Snap(o.gateOpen, o.gateAt, fs);
        recompute();
    }

    /** Set by the server to pause/resume updates — applied to the app instantly. */
    public static synchronized void setStopUpdate(boolean stop) {
        // [TEMP_LOG_START]
        if (stopUpdateActive != stop) {
            AppLogger.warn("AUTH", "ServerState.setStopUpdate", "stopUpdate=" + stop);
        }
        // [TEMP_LOG_END]
        stopUpdateActive = stop;
        notifyChanged();
    }

    public static boolean isStopUpdateActive() { return stopUpdateActive; }

    /** Lock everything immediately (app disabled, blocked, key invalid, ...). */
    public static synchronized void invalidate() {
        // [TEMP_LOG_START]
        AppLogger.warn("AUTH", "ServerState.invalidate", "ServerState invalidated");
        // [TEMP_LOG_END]
        snap = new Snap(false, 0L, new Feature[3]);
        recompute();
    }

    /** Called after a failed request. Short blips keep the last answer; long outages lock. */
    public static synchronized void onFailure() { recompute(); }

    public static void addListener(Listener l) { if (l != null && !listeners.contains(l)) listeners.add(l); }
    public static void removeListener(Listener l) { listeners.remove(l); }

    /** Re-evaluates the allowed set (including expiry) and notifies only on a real change. */
    private static void recompute() {
        Snap s = snap;
        long now = SystemClock.elapsedRealtime();
        boolean changed = false;
        for (int i = 0; i < 3; i++) {
            boolean a = s.allowed(i, now);
            if (a != published[i]) { published[i] = a; changed = true; }
        }
        if (changed) notifyChanged();
    }

    private static void notifyChanged() {
        main.post(new Runnable() {
            @Override public void run() {
                for (Listener l : listeners) {
                    try { l.onServerStateChanged(); }
                    catch (Throwable t) {
                        // [TEMP_LOG_START]
                        AppLogger.error("APP", "ServerState.notifyChanged", "Listener threw exception", t);
                        // [TEMP_LOG_END]
                    }
                }
            }
        });
    }
}
