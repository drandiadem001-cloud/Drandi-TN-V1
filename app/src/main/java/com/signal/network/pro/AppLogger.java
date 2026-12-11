package com.signal.network.pro;

import android.app.Activity;
import android.app.Application;
import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.res.Configuration;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Bundle;
import android.os.Debug;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;

import com.signal.network.pro.net.CoreLinkService;
import com.signal.network.pro.overlay.HotkeyService;
import com.signal.network.pro.overlay.SignalOverlayService;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Thread-safe, non-blocking, deep diagnostic and packet logger.
 * Records application lifecycle, server/API calls, VPN tunnel state, per-feature numbered runs,
 * EVERY traversing packet, every modified/intercepted/held/dropped/replayed packet, and high-precision errors.
 */
public final class AppLogger {

    private static final String LOG_FILE = "drandi_diag_log.txt";
    private static final String PREV_LOG_FILE = "drandi_diag_log.prev.txt";
    private static final long MAX_FILE_BYTES = 8L * 1024L * 1024L; // 8 MB per file (up to 16 MB total)
    private static final int MEMORY_MAX_LINES = 10000;
    private static final int QUEUE_CAPACITY = 32768;

    public static final int FILTER_ALL = 0;
    public static final int FILTER_PACKETS = 1;
    public static final int FILTER_FEATURES = 2;
    public static final int FILTER_ERRORS = 3;
    public static final int FILTER_MODIFIED = 4;
    public static final int FILTER_APP_NET = 5;

    public static final class LogEntry {
        public final long seq;
        public final String level;
        public final String category;
        public final String where;
        public final String runTag;
        public final String line;

        LogEntry(long seq, String level, String category, String where, String runTag, String line) {
            this.seq = seq;
            this.level = level;
            this.category = category;
            this.where = where;
            this.runTag = runTag;
            this.line = line;
        }
    }

    public interface LogListener {
        void onNewLog(LogEntry entry);
    }

    private static volatile Context appCtx;
    private static final AtomicBoolean started = new AtomicBoolean(false);
    private static final AtomicBoolean lifecycleHookInstalled = new AtomicBoolean(false);
    private static final LinkedBlockingQueue<String> writeQueue = new LinkedBlockingQueue<>(QUEUE_CAPACITY);
    private static final Object memLock = new Object();
    private static final Object fileLock = new Object();
    private static final ArrayDeque<LogEntry> memEntries = new ArrayDeque<>(MEMORY_MAX_LINES);
    private static final CopyOnWriteArrayList<LogListener> listeners = new CopyOnWriteArrayList<>();

    // Fast timestamp formatting cache (avoids SimpleDateFormat allocation per packet)
    private static final Object tsLock = new Object();
    private static final SimpleDateFormat SEC_FMT = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
    private static final SimpleDateFormat FULL_FMT = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US);
    private static long cachedSec = -1L;
    private static String cachedSecStr = "";

    // Sequence & error tracking
    public static final AtomicLong entrySeq = new AtomicLong(0);
    private static volatile String lastErrorSummary = "";
    private static volatile String lastWarningSummary = "";

    // Per-feature usage numbering (#1, #2, #3...) + global usage counter
    public static final AtomicInteger globalUseSeq = new AtomicInteger(0);
    public static final AtomicInteger frzUseSeq = new AtomicInteger(0);
    public static final AtomicInteger afrzUseSeq = new AtomicInteger(0);
    public static final AtomicInteger ghoUseSeq = new AtomicInteger(0);
    public static final AtomicInteger telUseSeq = new AtomicInteger(0);

    private static volatile int activeFrzRun = 0;
    private static volatile int activeAfrzRun = 0;
    private static volatile int activeGhoRun = 0;
    private static volatile int activeTelRun = 0;
    private static volatile int activeTelReplayRun = 0;

    // Real telemetry counters
    public static final AtomicLong udpOutPass = new AtomicLong(0);
    public static final AtomicLong udpInPass = new AtomicLong(0);
    public static final AtomicLong tcpEvents = new AtomicLong(0);
    public static final AtomicLong tcpDataPkts = new AtomicLong(0);
    public static final AtomicLong otherProtoPkts = new AtomicLong(0);
    public static final AtomicLong modifiedPackets = new AtomicLong(0);
    public static final AtomicLong freezeHeld = new AtomicLong(0);
    public static final AtomicLong freezeOverflow = new AtomicLong(0);
    public static final AtomicLong freezeDrained = new AtomicLong(0);
    public static final AtomicLong autoFreezeTriggers = new AtomicLong(0);
    public static final AtomicLong ghostDropped = new AtomicLong(0);
    public static final AtomicLong teleportRecorded = new AtomicLong(0);
    public static final AtomicLong teleportReplayedHops = new AtomicLong(0);
    public static final AtomicLong dnsAaaaIntercepted = new AtomicLong(0);
    public static final AtomicLong netRequests = new AtomicLong(0);
    public static final AtomicLong netErrors = new AtomicLong(0);
    public static final AtomicLong errorCount = new AtomicLong(0);
    public static final AtomicLong warnCount = new AtomicLong(0);
    public static final AtomicLong droppedLogLines = new AtomicLong(0);
    // [TEMP_LOG_START]
    public static final AtomicLong pktDropped = new AtomicLong(0);
    public static final AtomicLong uiActions = new AtomicLong(0);
    public static final AtomicLong featureEvents = new AtomicLong(0);

    public interface FeatureUseListener {
        void onFeatureUsesChanged(int frzCount, int ghoCount, int telCount);
    }
    private static final CopyOnWriteArrayList<FeatureUseListener> usageListeners = new CopyOnWriteArrayList<>();

    public static void addFeatureUseListener(FeatureUseListener l) {
        if (l != null && !usageListeners.contains(l)) usageListeners.add(l);
    }

    public static void removeFeatureUseListener(FeatureUseListener l) {
        if (l != null) usageListeners.remove(l);
    }

    private static void notifyFeatureUseListeners() {
        if (usageListeners.isEmpty()) return;
        int f = frzUseSeq.get();
        int g = ghoUseSeq.get();
        int t = telUseSeq.get();
        for (FeatureUseListener l : usageListeners) {
            try { l.onFeatureUsesChanged(f, g, t); } catch (Throwable ignored) {}
        }
    }
    // [TEMP_LOG_END]

    private AppLogger() {}

    public static void init(Context context) {
        if (context == null) return;
        if (appCtx == null) {
            Context c = context.getApplicationContext();
            appCtx = c != null ? c : context;
        }
        if (started.compareAndSet(false, true)) {
            Thread writer = new Thread(new Runnable() {
                @Override public void run() { writerLoop(); }
            }, "CoreLink-logger");
            writer.setDaemon(true);
            writer.start();
            event("APP", "AppLogger.init",
                    "Deep logger initialized | model=" + Build.MANUFACTURER + " " + Build.MODEL
                            + " | sdk=" + Build.VERSION.SDK_INT + " | abi=" + Build.CPU_ABI);
        }
    }

    // [TEMP_LOG_START]
    private static final AtomicBoolean deepHooksInstalled = new AtomicBoolean(false);
    public static final AtomicLong slowMainLoopCount = new AtomicLong(0);
    public static final AtomicLong netCallbackEvents = new AtomicLong(0);

    public static void installLifecycleHook(Application app) {
        if (app == null || !lifecycleHookInstalled.compareAndSet(false, true)) return;
        init(app);
        try {
            app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                @Override public void onActivityCreated(Activity a, Bundle b) {
                    Intent i = a.getIntent();
                    String act = i != null ? i.getAction() : null;
                    event("LIFE", a.getClass().getSimpleName() + ".onCreate",
                            "savedState=" + (b != null) + (act != null ? " intentAction=" + act : ""));
                }
                @Override public void onActivityStarted(Activity a) {
                    event("LIFE", a.getClass().getSimpleName() + ".onStart", "visible");
                }
                @Override public void onActivityResumed(Activity a) {
                    event("LIFE", a.getClass().getSimpleName() + ".onResume", "foreground");
                }
                @Override public void onActivityPaused(Activity a) {
                    event("LIFE", a.getClass().getSimpleName() + ".onPause", "paused");
                }
                @Override public void onActivityStopped(Activity a) {
                    event("LIFE", a.getClass().getSimpleName() + ".onStop", "background");
                }
                @Override public void onActivitySaveInstanceState(Activity a, Bundle out) {}
                @Override public void onActivityDestroyed(Activity a) {
                    event("LIFE", a.getClass().getSimpleName() + ".onDestroy", "finishing=" + a.isFinishing());
                }
            });
        } catch (Throwable t) {
            error("APP", "AppLogger.installLifecycleHook", "Failed registering lifecycle hook", t);
        }
        installDeepHooks(app);
    }

    public static void installDeepHooks(Application app) {
        if (app == null || !deepHooksInstalled.compareAndSet(false, true)) return;
        try {
            app.registerComponentCallbacks(new ComponentCallbacks2() {
                @Override public void onTrimMemory(int level) {
                    String lvlName = trimLevelName(level);
                    Runtime rt = Runtime.getRuntime();
                    long maxMb = Math.max(1L, rt.maxMemory() / (1024L * 1024L));
                    long usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L);
                    long usedPct = (usedMb * 100L) / maxMb;
                    if ((level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
                            || level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE) && usedPct >= 75L) {
                        warn("SYS", "ComponentCallbacks.onTrimMemory",
                                "Critical memory pressure: " + lvlName + " (" + level + ") heap=" + usedMb + "/" + maxMb + "MB");
                    } else if (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW && usedPct >= 75L) {
                        warn("SYS", "ComponentCallbacks.onTrimMemory",
                                "Low running memory: " + lvlName + " (" + level + ") heap=" + usedMb + "/" + maxMb + "MB");
                    } else if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE) {
                        event("SYS", "ComponentCallbacks.onTrimMemory",
                                "level=" + lvlName + " (" + level + ") heap=" + usedMb + "/" + maxMb + "MB");
                    }
                }
                @Override public void onConfigurationChanged(Configuration newConfig) {
                    if (newConfig != null) {
                        event("SYS", "ComponentCallbacks.onConfigChanged",
                                "orient=" + newConfig.orientation + " screenDp=" + newConfig.screenWidthDp + "x" + newConfig.screenHeightDp);
                    }
                }
                @Override public void onLowMemory() {
                    Runtime rt = Runtime.getRuntime();
                    long maxMb = Math.max(1L, rt.maxMemory() / (1024L * 1024L));
                    long usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L);
                    long usedPct = (usedMb * 100L) / maxMb;
                    if (usedPct >= 75L) {
                        warn("SYS", "ComponentCallbacks.onLowMemory",
                                "System reported onLowMemory heap=" + usedMb + "/" + maxMb + "MB");
                    } else {
                        event("SYS", "ComponentCallbacks.onLowMemory",
                                "System reported onLowMemory (bg) heap=" + usedMb + "/" + maxMb + "MB");
                    }
                }
            });
        } catch (Throwable t) {
            error("SYS", "AppLogger.installDeepHooks", "Failed registering ComponentCallbacks2", t);
        }

        if (Build.VERSION.SDK_INT >= 24) {
            try {
                ConnectivityManager cm = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    cm.registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {
                        @Override public void onAvailable(Network network) {
                            netCallbackEvents.incrementAndGet();
                            event("NET", "NetworkCallback.onAvailable", "net=" + network);
                        }
                        @Override public void onLost(Network network) {
                            netCallbackEvents.incrementAndGet();
                            warn("NET", "NetworkCallback.onLost", "Default network lost net=" + network);
                        }
                        @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities nc) {
                            if (nc == null) return;
                            netCallbackEvents.incrementAndGet();
                            StringBuilder tr = new StringBuilder();
                            if (nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) tr.append("WIFI,");
                            if (nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) tr.append("CELL,");
                            if (nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) tr.append("VPN,");
                            if (nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) tr.append("ETH,");
                            if (tr.length() > 0) tr.setLength(tr.length() - 1);
                            boolean validated = nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                            event("NET", "NetworkCallback.onCaps", "net=" + network + " transports=" + tr + " validated=" + validated);
                        }
                        @Override public void onLinkPropertiesChanged(Network network, LinkProperties lp) {
                            if (lp == null) return;
                            event("NET", "NetworkCallback.onLinkProps",
                                    "iface=" + lp.getInterfaceName() + " dns=" + lp.getDnsServers());
                        }
                    });
                }
            } catch (Throwable t) {
                warn("NET", "AppLogger.installDeepHooks", "NetworkCallback unavailable: " + t.getMessage());
            }
        }

        // Main-thread stall / ANR-risk watchdog (zero per-frame overhead)
        Thread watchdog = new Thread(new Runnable() {
            @Override public void run() {
                final Handler mainH = new Handler(Looper.getMainLooper());
                final AtomicBoolean pong = new AtomicBoolean(false);
                final Runnable ping = new Runnable() {
                    @Override public void run() { pong.set(true); }
                };
                while (true) {
                    try {
                        Thread.sleep(2500L);
                        pong.set(false);
                        long sentAt = SystemClock.uptimeMillis();
                        if (!mainH.post(ping)) continue;
                        long deadline = sentAt + 1500L;
                        while (!pong.get() && SystemClock.uptimeMillis() < deadline) {
                            Thread.sleep(50L);
                        }
                        long delay = SystemClock.uptimeMillis() - sentAt;
                        if (!pong.get()) {
                            slowMainLoopCount.incrementAndGet();
                            StringBuilder stack = new StringBuilder();
                            try {
                                StackTraceElement[] els = Looper.getMainLooper().getThread().getStackTrace();
                                int lim = Math.min(8, els.length);
                                for (int i = 0; i < lim; i++) {
                                    if (i > 0) stack.append(" <- ");
                                    stack.append(els[i].getClassName()).append('.').append(els[i].getMethodName())
                                            .append(':').append(els[i].getLineNumber());
                                }
                            } catch (Throwable ignored) {}
                            error("SYS", "MainLooper.watchdog",
                                    "Main thread stalled >=" + delay + "ms stack=" + stack, null);
                        } else if (delay >= 400L) {
                            slowMainLoopCount.incrementAndGet();
                            warn("SYS", "MainLooper.watchdog", "Main thread slow response delay=" + delay + "ms");
                        }
                    } catch (InterruptedException ie) {
                        Thread.interrupted();
                    } catch (Throwable ignored) {}
                }
            }
        }, "CoreLink-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
        event("SYS", "AppLogger.installDeepHooks", "Deep system hooks active (Memory + NetworkCallback + MainWatchdog)");
    }

    private static String trimLevelName(int level) {
        switch (level) {
            case ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE: return "RUNNING_MODERATE";
            case ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW: return "RUNNING_LOW";
            case ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL: return "RUNNING_CRITICAL";
            case ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN: return "UI_HIDDEN";
            case ComponentCallbacks2.TRIM_MEMORY_BACKGROUND: return "BACKGROUND";
            case ComponentCallbacks2.TRIM_MEMORY_MODERATE: return "MODERATE";
            case ComponentCallbacks2.TRIM_MEMORY_COMPLETE: return "COMPLETE";
            default: return "UNKNOWN";
        }
    }
    // [TEMP_LOG_END]

    public static void addListener(LogListener l) {
        if (l != null && !listeners.contains(l)) listeners.add(l);
    }

    public static void removeListener(LogListener l) {
        if (l != null) listeners.remove(l);
    }

    public static String getLastErrorSummary() { return lastErrorSummary; }
    public static String getLastWarningSummary() { return lastWarningSummary; }

    // ── Per-feature usage numbering (#1, #2, #3...) ────────────────────────

    public static int startFeatureUse(String featureKey, String where, String detail) {
        String key = normalizeKey(featureKey);
        int g = globalUseSeq.incrementAndGet();
        int n;
        if ("FRZ".equals(key)) {
            n = frzUseSeq.incrementAndGet();
            activeFrzRun = n;
        } else if ("AFRZ".equals(key)) {
            n = afrzUseSeq.incrementAndGet();
            activeAfrzRun = n;
        } else if ("GHO".equals(key)) {
            n = ghoUseSeq.incrementAndGet();
            activeGhoRun = n;
        } else if ("TEL".equals(key)) {
            n = telUseSeq.incrementAndGet();
            activeTelRun = n;
            activeTelReplayRun = n;
        } else {
            n = g;
        }
        // [TEMP_LOG_START]
        featureEvents.incrementAndGet();
        // [TEMP_LOG_END]
        String runLabel = key + " #" + n + " | use#" + g;
        enqueue("FEAT", key + " #" + n, where,
                "[START " + runLabel + "] " + (detail != null ? detail : ""));
        // [TEMP_LOG_START]
        notifyFeatureUseListeners();
        // [TEMP_LOG_END]
        return n;
    }

    public static int endFeatureUse(String featureKey, String where, String detail, boolean keepTelReplayTag) {
        String key = normalizeKey(featureKey);
        int n = getCurrentRunNumber(key);
        String runLabel = n > 0 ? (key + " #" + n) : key;
        enqueue("FEAT", runLabel, where,
                "[END " + runLabel + "] " + (detail != null ? detail : ""));
        if ("FRZ".equals(key)) {
            activeFrzRun = 0;
        } else if ("AFRZ".equals(key)) {
            activeAfrzRun = 0;
        } else if ("GHO".equals(key)) {
            activeGhoRun = 0;
        } else if ("TEL".equals(key)) {
            activeTelRun = 0;
            if (!keepTelReplayTag) activeTelReplayRun = 0;
        }
        return n;
    }

    public static void endTeleportReplayRun(String where, String detail) {
        endTeleportReplayRun(activeTelReplayRun, where, detail);
    }

    public static void endTeleportReplayRun(int expectedRun, String where, String detail) {
        int n = expectedRun > 0 ? expectedRun : activeTelReplayRun;
        String tag = n > 0 ? ("TEL #" + n) : "TEL";
        enqueue("FEAT", tag, where, "[REPLAY_END " + tag + "] " + (detail != null ? detail : ""));
        if (activeTelReplayRun == n) {
            activeTelReplayRun = 0;
        }
    }

    public static int getCurrentRunNumber(String featureKey) {
        String key = normalizeKey(featureKey);
        if ("FRZ".equals(key)) return activeFrzRun;
        if ("AFRZ".equals(key)) return activeAfrzRun;
        if ("GHO".equals(key)) return activeGhoRun;
        if ("TEL".equals(key)) return activeTelRun > 0 ? activeTelRun : activeTelReplayRun;
        return 0;
    }

    private static String normalizeKey(String k) {
        if (k == null) return "FEAT";
        String u = k.trim().toUpperCase(Locale.US);
        if (u.startsWith("FREEZE") || "FRZ".equals(u)) return "FRZ";
        if (u.startsWith("AUTO") || "AFRZ".equals(u)) return "AFRZ";
        if (u.startsWith("GHOST") || "GHO".equals(u)) return "GHO";
        if (u.startsWith("TEL")) return "TEL";
        return u;
    }

    public static String activeRunsTag() {
        StringBuilder sb = new StringBuilder();
        if (CoreLinkService.isFreeze || activeFrzRun > 0) {
            sb.append("FRZ");
            if (activeFrzRun > 0) sb.append('#').append(activeFrzRun);
            sb.append(',');
        }
        if (CoreLinkService.isAutoFreeze || activeAfrzRun > 0) {
            sb.append("AFRZ");
            if (activeAfrzRun > 0) sb.append('#').append(activeAfrzRun);
            sb.append(',');
        }
        if (CoreLinkService.isGhost || activeGhoRun > 0) {
            sb.append("GHO");
            if (activeGhoRun > 0) sb.append('#').append(activeGhoRun);
            sb.append(',');
        }
        if (CoreLinkService.isTeleport || activeTelRun > 0) {
            sb.append("TEL_REC");
            int tr = activeTelRun > 0 ? activeTelRun : activeTelReplayRun;
            if (tr > 0) sb.append('#').append(tr);
            sb.append(',');
        }
        if (CoreLinkService.isTeleportReplaying() || (!CoreLinkService.isTeleport && activeTelReplayRun > 0)) {
            sb.append("TEL_REP");
            if (activeTelReplayRun > 0) sb.append('#').append(activeTelReplayRun);
            sb.append(',');
        }
        if (sb.length() == 0) return "NONE";
        sb.setLength(sb.length() - 1);
        return sb.toString();
    }

    public static String activeFlagsTag() {
        return activeRunsTag();
    }

    public static String featureSummaryLine() {
        return "Runs: FRZ#" + frzUseSeq.get()
                + " AFRZ#" + afrzUseSeq.get()
                + " GHO#" + ghoUseSeq.get()
                + " TEL#" + telUseSeq.get()
                + " | Active=" + activeRunsTag();
    }

    // ── Public log methods ─────────────────────────────────────────────────

    public static void event(String category, String where, String detail) {
        enqueue("INFO", category, where, detail);
    }

    public static void feature(String featureTag, String where, String detail) {
        // [TEMP_LOG_START]
        featureEvents.incrementAndGet();
        // [TEMP_LOG_END]
        String cat = featureTag;
        int n = getCurrentRunNumber(featureTag);
        if (n > 0 && featureTag != null && !featureTag.contains("#")) {
            cat = normalizeKey(featureTag) + " #" + n;
        }
        enqueue("FEAT", cat, where, detail);
    }

    // [TEMP_LOG_START]
    public static void ui(String where, String detail) {
        uiActions.incrementAndGet();
        enqueue("INFO", "UI", where, detail);
    }

    public static void cfg(String where, String detail) {
        uiActions.incrementAndGet();
        enqueue("INFO", "CFG", where, detail);
    }

    public static void packetDrop(String category, String where, String detail) {
        pktDropped.incrementAndGet();
        modifiedPackets.incrementAndGet();
        String cat = category;
        int n = getCurrentRunNumber(category);
        if (n > 0 && category != null && !category.contains("#")) {
            cat = normalizeKey(category) + " #" + n;
        }
        enqueue("PKT_MOD", cat, where, detail);
    }

    public static void flushOnCrash() {
        flushPendingToDisk();
    }
    // [TEMP_LOG_END]

    public static void packetPass(String category, String where, String detail) {
        enqueue("PKT_PASS", category, where, detail);
    }

    public static void packetMod(String category, String where, String detail) {
        modifiedPackets.incrementAndGet();
        String cat = category;
        int n = getCurrentRunNumber(category);
        if (n > 0 && category != null && !category.contains("#")) {
            cat = normalizeKey(category) + " #" + n;
        }
        enqueue("PKT_MOD", cat, where, detail);
    }

    public static void packet(String category, String where, String detail) {
        boolean isMod = "FREEZE".equals(category) || "GHOST".equals(category)
                || "TELEPORT".equals(category) || "DNS".equals(category);
        if (isMod) {
            packetMod(category, where, detail);
        } else {
            packetPass(category, where, detail);
        }
    }

    public static void warn(String category, String where, String detail) {
        warnCount.incrementAndGet();
        String runs = activeRunsTag();
        String msg = (detail != null ? detail : "") + (runs.equals("NONE") ? "" : " [runs=" + runs + "]");
        lastWarningSummary = where + ": " + trimOneLine(msg, 120);
        enqueue("WARN", category, where, msg);
    }

    public static void error(String category, String where, String detail, Throwable t) {
        errorCount.incrementAndGet();
        String runs = activeRunsTag();
        StringBuilder msg = new StringBuilder();
        if (detail != null && !detail.isEmpty()) msg.append(detail);
        msg.append(" [runs=").append(runs)
           .append(" tun=").append(CoreLinkService.isTunnelRunning() ? "UP" : "DOWN")
           .append(" frzBuf=").append(CoreLinkService.getFreezeBufCount())
           .append(" telQ=").append(CoreLinkService.teleportQueue.size()).append("]");

        if (t != null) {
            Throwable root = rootCause(t);
            String loc = findAppStackFrame(t);
            msg.append(" | exc=").append(t.getClass().getSimpleName())
               .append(": ").append(t.getMessage());
            if (root != t) {
                msg.append(" | root=").append(root.getClass().getSimpleName())
                   .append(": ").append(root.getMessage());
            }
            if (!loc.isEmpty()) {
                msg.append(" | at=").append(loc);
            }
            StringWriter sw = new StringWriter();
            t.printStackTrace(new PrintWriter(sw));
            msg.append('\n').append(sw.toString().trim());
        }

        String finalMsg = msg.toString();
        lastErrorSummary = where + " [" + runs + "]: " + trimOneLine(finalMsg, 140);
        enqueue("ERR", category, where, finalMsg);
    }

    private static Throwable rootCause(Throwable t) {
        Throwable cur = t;
        int guard = 0;
        while (cur.getCause() != null && cur.getCause() != cur && guard < 12) {
            cur = cur.getCause();
            guard++;
        }
        return cur;
    }

    private static String findAppStackFrame(Throwable t) {
        try {
            StackTraceElement[] els = t.getStackTrace();
            for (int i = 0; i < els.length; i++) {
                String cls = els[i].getClassName();
                if (cls != null && cls.startsWith("com.signal.network.pro")) {
                    return els[i].getFileName() + ":" + els[i].getLineNumber() + "(" + els[i].getMethodName() + ")";
                }
            }
            if (els.length > 0) {
                return els[0].getFileName() + ":" + els[0].getLineNumber();
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private static String trimOneLine(String s, int max) {
        if (s == null) return "";
        int nl = s.indexOf('\n');
        String one = (nl >= 0 ? s.substring(0, nl) : s).replace('\r', ' ').trim();
        return one.length() > max ? one.substring(0, max) + "..." : one;
    }

    public static String ipStr(int ip) {
        return ((ip >> 24) & 0xFF) + "." + ((ip >> 16) & 0xFF) + "."
                + ((ip >> 8) & 0xFF) + "." + (ip & 0xFF);
    }

    public static String hexSnippet(byte[] data, int off, int len, int maxBytes) {
        if (data == null || len <= 0 || off < 0 || off >= data.length) return "";
        int count = Math.min(maxBytes, Math.min(len, data.length - off));
        StringBuilder sb = new StringBuilder(count * 2 + 4);
        final char[] HEX = "0123456789ABCDEF".toCharArray();
        for (int i = 0; i < count; i++) {
            int b = data[off + i] & 0xFF;
            sb.append(HEX[b >>> 4]).append(HEX[b & 0x0F]);
        }
        if (len > count) sb.append("..");
        return sb.toString();
    }

    private static String fastTimestamp() {
        long nowMs = System.currentTimeMillis();
        long sec = nowMs / 1000L;
        int ms = (int) (nowMs % 1000L);
        String secPrefix;
        synchronized (tsLock) {
            if (sec != cachedSec) {
                cachedSec = sec;
                cachedSecStr = SEC_FMT.format(new Date(sec * 1000L));
            }
            secPrefix = cachedSecStr;
        }
        StringBuilder sb = new StringBuilder(23);
        sb.append(secPrefix).append('.');
        if (ms < 10) sb.append("00");
        else if (ms < 100) sb.append('0');
        sb.append(ms);
        return sb.toString();
    }

    private static void enqueue(String level, String category, String where, String detail) {
        String ts = fastTimestamp();
        String thread = Thread.currentThread().getName();
        String runs = activeRunsTag();
        String runSegment = "NONE".equals(runs) ? "" : ("[" + runs + "]");
        String line = ts + " [" + level + "][" + category + "]" + runSegment
                + "[" + where + "][" + thread + "] " + (detail != null ? detail : "");

        long seq = entrySeq.incrementAndGet();
        LogEntry entry = new LogEntry(seq, level, category, where, runs, line);

        synchronized (memLock) {
            if (memEntries.size() >= MEMORY_MAX_LINES) {
                memEntries.pollFirst();
            }
            memEntries.addLast(entry);
        }

        if (started.get()) {
            if (!writeQueue.offer(line)) {
                droppedLogLines.incrementAndGet();
            }
        }

        if (!listeners.isEmpty()) {
            for (LogListener l : listeners) {
                try { l.onNewLog(entry); } catch (Throwable ignored) {}
            }
        }
    }

    private static void writerLoop() {
        List<String> batch = new ArrayList<>(128);
        while (true) {
            try {
                String first = writeQueue.take();
                batch.clear();
                batch.add(first);
                writeQueue.drainTo(batch, 127);
                appendBatchToDisk(batch);
            } catch (InterruptedException ignored) {
                Thread.interrupted();
            } catch (Throwable ignored) {}
        }
    }

    private static void flushPendingToDisk() {
        List<String> batch = new ArrayList<>();
        writeQueue.drainTo(batch);
        if (!batch.isEmpty()) {
            appendBatchToDisk(batch);
        }
    }

    private static void appendBatchToDisk(List<String> batch) {
        Context ctx = appCtx;
        if (ctx == null || batch.isEmpty()) return;
        synchronized (fileLock) {
            try {
                File f = new File(ctx.getFilesDir(), LOG_FILE);
                if (f.exists() && f.length() >= MAX_FILE_BYTES) {
                    File prev = new File(ctx.getFilesDir(), PREV_LOG_FILE);
                    if (prev.exists()) prev.delete();
                    f.renameTo(prev);
                }
                BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(
                        new FileOutputStream(f, true), StandardCharsets.UTF_8));
                try {
                    for (int i = 0; i < batch.size(); i++) {
                        bw.write(batch.get(i));
                        bw.newLine();
                    }
                    bw.flush();
                } finally {
                    bw.close();
                }
            } catch (Throwable ignored) {}
        }
    }

    public static List<LogEntry> getFilteredEntries(int filter, int maxEntries) {
        int limit = Math.max(1, maxEntries);
        List<LogEntry> matched = new ArrayList<>(Math.min(limit, 512));
        synchronized (memLock) {
            java.util.Iterator<LogEntry> it = memEntries.descendingIterator();
            while (it.hasNext() && matched.size() < limit) {
                LogEntry e = it.next();
                if (matchesFilter(e, filter)) {
                    matched.add(e);
                }
            }
        }
        java.util.Collections.reverse(matched);
        return matched;
    }

    public static String getFilteredMemoryLog(int filter, int maxLines) {
        List<LogEntry> matched = getFilteredEntries(filter, maxLines);
        StringBuilder sb = new StringBuilder(matched.size() * 96);
        for (int i = 0; i < matched.size(); i++) {
            sb.append(matched.get(i).line).append('\n');
        }
        return sb.toString();
    }

    private static boolean matchesFilter(LogEntry e, int filter) {
        if (filter == FILTER_ALL) return true;
        String lvl = e.level;
        String cat = e.category;
        if (filter == FILTER_ERRORS) {
            return "ERR".equals(lvl) || "WARN".equals(lvl);
        }
        if (filter == FILTER_MODIFIED) {
            return "PKT_MOD".equals(lvl) || cat.contains("FREEZE") || cat.contains("FRZ")
                    || cat.contains("GHOST") || cat.contains("GHO")
                    || cat.contains("TELEPORT") || cat.contains("TEL") || "DNS".equals(cat);
        }
        if (filter == FILTER_FEATURES) {
            return "FEAT".equals(lvl) || "PKT_MOD".equals(lvl)
                    || "OVERLAY".equals(cat) || "HOTKEY".equals(cat) || "TOGGLE".equals(cat)
                    || cat.contains("FRZ") || cat.contains("FREEZE")
                    || cat.contains("GHO") || cat.contains("GHOST")
                    || cat.contains("TEL") || cat.contains("TELEPORT");
        }
        if (filter == FILTER_PACKETS) {
            return "PKT_PASS".equals(lvl) || "PKT_MOD".equals(lvl) || "PKT".equals(cat)
                    || "DNS".equals(cat) || "PROTO".equals(cat) || cat.startsWith("IPv");
        }
        if (filter == FILTER_APP_NET) {
            return "APP".equals(cat) || "LIFE".equals(cat) || "VPN".equals(cat)
                    || "NET".equals(cat) || "AUTH".equals(cat) || "OVERLAY".equals(cat)
                    || "SYS".equals(cat) || "HOTKEY".equals(cat) || "UI".equals(cat)
                    || "CFG".equals(cat) || "TOGGLE".equals(cat)
                    || "CRASH".equals(cat) || "ERR".equals(lvl) || "WARN".equals(lvl);
        }
        return true;
    }

    public static void clear(Context ctx) {
        init(ctx);
        writeQueue.clear();
        synchronized (memLock) {
            memEntries.clear();
        }
        synchronized (fileLock) {
            try {
                if (appCtx != null) {
                    new File(appCtx.getFilesDir(), LOG_FILE).delete();
                    new File(appCtx.getFilesDir(), PREV_LOG_FILE).delete();
                }
            } catch (Throwable ignored) {}
        }
        udpOutPass.set(0);
        udpInPass.set(0);
        tcpEvents.set(0);
        tcpDataPkts.set(0);
        otherProtoPkts.set(0);
        modifiedPackets.set(0);
        freezeHeld.set(0);
        freezeOverflow.set(0);
        freezeDrained.set(0);
        autoFreezeTriggers.set(0);
        ghostDropped.set(0);
        teleportRecorded.set(0);
        teleportReplayedHops.set(0);
        dnsAaaaIntercepted.set(0);
        netRequests.set(0);
        netErrors.set(0);
        errorCount.set(0);
        warnCount.set(0);
        droppedLogLines.set(0);
        // [TEMP_LOG_START]
        pktDropped.set(0);
        uiActions.set(0);
        featureEvents.set(0);
        // [TEMP_LOG_END]
        globalUseSeq.set(0);
        frzUseSeq.set(0);
        afrzUseSeq.set(0);
        ghoUseSeq.set(0);
        telUseSeq.set(0);
        activeFrzRun = 0;
        activeAfrzRun = 0;
        activeGhoRun = 0;
        activeTelRun = 0;
        activeTelReplayRun = 0;
        lastErrorSummary = "";
        lastWarningSummary = "";
        // [TEMP_LOG_START]
        notifyFeatureUseListeners();
        // [TEMP_LOG_END]
        event("APP", "AppLogger.clear", "Deep log & counters cleared by user");
    }

    public static String buildFullReport(Context ctx) {
        init(ctx);
        flushPendingToDisk();

        StringBuilder sb = new StringBuilder(32768);
        String now;
        synchronized (tsLock) {
            now = FULL_FMT.format(new Date());
        }
        String appVer = "unknown";
        int verCode = 0;
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            appVer = pi.versionName;
            verCode = pi.versionCode;
        } catch (Throwable ignored) {}

        sb.append("====================================================================\n");
        sb.append("DRANDI-TN DEEP DIAGNOSTIC & PACKET REPORT (REAL RUNTIME TELEMETRY)\n");
        sb.append("====================================================================\n");
        sb.append("Export Time         : ").append(now).append('\n');
        sb.append("App Package         : ").append(ctx.getPackageName()).append('\n');
        sb.append("App Version         : ").append(appVer).append(" (").append(verCode).append(")\n");
        sb.append("Device              : ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        sb.append("Android OS          : ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("UI Language         : ").append(SignalConfig.getLanguage(ctx)).append('\n');
        sb.append("Target Package      : ").append(SignalConfig.getTargetPkg(ctx)).append('\n');
        sb.append("--------------------------------------------------------------------\n");
        sb.append("VPN & TUNNEL STATE\n");
        sb.append("--------------------------------------------------------------------\n");
        sb.append("Tunnel Running      : ").append(CoreLinkService.isTunnelRunning()).append('\n');
        sb.append("Active TUN IP       : ").append(CoreLinkService.getActiveTunAddress()).append('/').append(SignalConfig.TUN_PREFIX).append('\n');
        sb.append("MTU / TCP MSS       : ").append(SignalConfig.TUN_MTU).append(" / ").append(SignalConfig.TCP_MSS).append('\n');
        sb.append("Active DNS          : ").append(CoreLinkService.getActiveDnsList()).append('\n');
        sb.append("--------------------------------------------------------------------\n");
        sb.append("FEATURE & NUMBERED RUN COUNTERS\n");
        sb.append("--------------------------------------------------------------------\n");
        sb.append("Usage Counts        : ").append(featureSummaryLine()).append('\n');
        sb.append("Settings Visible    : FRZ=").append(SignalConfig.isBtnFrzVisible(ctx))
          .append(" GHO=").append(SignalConfig.isBtnGhoVisible(ctx))
          .append(" TEL=").append(SignalConfig.isBtnTelVisible(ctx)).append('\n');
        sb.append("Server Allowed      : allowFRZ=").append(CoreLinkService.allowFreeze)
          .append(" allowGHO=").append(CoreLinkService.allowGhost)
          .append(" allowTEL=").append(CoreLinkService.allowTeleport).append('\n');
        sb.append("Features Active Now : ").append(CoreLinkService.isAnyFeatureActive()).append('\n');
        sb.append("Active Flags        : isFRZ=").append(CoreLinkService.isFreeze)
          .append(" isAFRZ=").append(CoreLinkService.isAutoFreeze)
          .append(" isGHO=").append(CoreLinkService.isGhost)
          .append(" isTEL=").append(CoreLinkService.isTeleport)
          .append(" telReplay=").append(CoreLinkService.isTeleportReplaying())
          .append(" frzBuf=").append(CoreLinkService.getFreezeBufCount())
          .append(" telQueue=").append(CoreLinkService.teleportQueue.size()).append('\n');
        sb.append("Freeze Rate Min     : ").append(SignalConfig.getFreezeMinRate(ctx)).append('\n');
        sb.append("Teleport Chunk/Gap  : ").append(SignalConfig.getTeleportChunkMs(ctx)).append("ms / ")
          .append(SignalConfig.getTeleportGapMs(ctx)).append("ms\n");
        sb.append("Overlay Running     : ").append(SignalOverlayService.isRunning).append('\n');
        sb.append("PC Shortcuts        : enabled=").append(SignalConfig.isPcModeEnabled(ctx))
          .append(" accessibility=").append(HotkeyService.isEnabled(ctx)).append('\n');
        sb.append("--------------------------------------------------------------------\n");
        sb.append("REAL PACKET, MODIFICATION & ERROR COUNTERS\n");
        sb.append("--------------------------------------------------------------------\n");
        sb.append("UDP Out Passed      : ").append(udpOutPass.get()).append('\n');
        sb.append("UDP In Passed       : ").append(udpInPass.get()).append('\n');
        sb.append("TCP Control Events  : ").append(tcpEvents.get()).append('\n');
        sb.append("TCP Data Packets    : ").append(tcpDataPkts.get()).append('\n');
        sb.append("Other Proto/IPv6    : ").append(otherProtoPkts.get()).append('\n');
        sb.append("Total Modified Pkts : ").append(modifiedPackets.get()).append('\n');
        sb.append("Freeze Held Pkts    : ").append(freezeHeld.get()).append('\n');
        sb.append("Freeze Buffer Drop  : ").append(freezeOverflow.get()).append('\n');
        sb.append("Freeze Drained Pkts : ").append(freezeDrained.get()).append('\n');
        sb.append("AutoFreeze Triggers : ").append(autoFreezeTriggers.get()).append('\n');
        sb.append("Ghost Dropped Pkts  : ").append(ghostDropped.get()).append('\n');
        sb.append("Teleport Recorded   : ").append(teleportRecorded.get()).append('\n');
        sb.append("Teleport Replayed   : ").append(teleportReplayedHops.get()).append('\n');
        sb.append("DNS AAAA Intercept  : ").append(dnsAaaaIntercepted.get()).append('\n');
        // [TEMP_LOG_START]
        sb.append("Dropped/Bad Packets : ").append(pktDropped.get()).append('\n');
        sb.append("UI / Config Events  : ").append(uiActions.get()).append('\n');
        sb.append("Feature State Events: ").append(featureEvents.get()).append('\n');
        // [TEMP_LOG_END]
        sb.append("Server Requests/Err : ").append(netRequests.get()).append(" / ").append(netErrors.get()).append('\n');
        sb.append("Errors / Warnings   : ").append(errorCount.get()).append(" / ").append(warnCount.get()).append('\n');
        sb.append("Last Error          : ").append(lastErrorSummary.isEmpty() ? "none" : lastErrorSummary).append('\n');
        sb.append("Async Queue Drops   : ").append(droppedLogLines.get()).append('\n');
        // [TEMP_LOG_START]
        appendRuntimeDiagnostics(sb);
        // [TEMP_LOG_END]
        sb.append("====================================================================\n");
        sb.append("CHRONOLOGICAL LOG ENTRIES\n");
        sb.append("====================================================================\n");

        boolean readFromDisk = false;
        synchronized (fileLock) {
            try {
                File prev = new File(ctx.getFilesDir(), PREV_LOG_FILE);
                File curr = new File(ctx.getFilesDir(), LOG_FILE);
                if (prev.exists()) {
                    appendFileToBuilder(prev, sb);
                    readFromDisk = true;
                }
                if (curr.exists()) {
                    appendFileToBuilder(curr, sb);
                    readFromDisk = true;
                }
            } catch (Throwable ignored) {}
        }

        if (!readFromDisk) {
            synchronized (memLock) {
                for (LogEntry e : memEntries) {
                    sb.append(e.line).append('\n');
                }
            }
        }
        return sb.toString();
    }

    // [TEMP_LOG_START]
    private static void appendRuntimeDiagnostics(StringBuilder sb) {
        try {
            Runtime rt = Runtime.getRuntime();
            long usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L);
            long maxMb = rt.maxMemory() / (1024L * 1024L);
            long nativeMb = Debug.getNativeHeapAllocatedSize() / (1024L * 1024L);
            int fdCount = -1;
            try {
                String[] fds = new File("/proc/self/fd").list();
                if (fds != null) fdCount = fds.length;
            } catch (Throwable ignored) {}
            int activeThreads = Thread.activeCount();
            sb.append("--------------------------------------------------------------------\n");
            sb.append("DEEP SYSTEM & PROCESS TELEMETRY\n");
            sb.append("--------------------------------------------------------------------\n");
            sb.append("Process PID         : ").append(Process.myPid()).append('\n');
            sb.append("JVM / Native Heap   : ").append(usedMb).append("MB / ").append(maxMb)
              .append("MB (native ").append(nativeMb).append("MB)\n");
            sb.append("Threads / Open FDs  : ").append(activeThreads).append(" / ").append(fdCount).append('\n');
            sb.append("UI Stalls / NetEvts : ").append(slowMainLoopCount.get()).append(" / ").append(netCallbackEvents.get()).append('\n');
            appendPidLogcatWarnings(sb);
        } catch (Throwable ignored) {}
    }

    private static void appendPidLogcatWarnings(StringBuilder sb) {
        java.lang.Process p = null;
        try {
            int pid = Process.myPid();
            String pidMarker = "(" + String.format(Locale.US, "%5d", pid) + ")";
            String pidTrimMarker = "(" + pid + ")";
            String[] cmd = Build.VERSION.SDK_INT >= 24
                    ? new String[]{"logcat", "-d", "-v", "time", "--pid=" + pid, "*:W"}
                    : new String[]{"logcat", "-d", "-v", "time", "-t", "500", "*:W"};
            p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
            ArrayDeque<String> ring = new ArrayDeque<>(150);
            try {
                String l;
                int scanned = 0;
                while ((l = br.readLine()) != null && scanned < 2000) {
                    scanned++;
                    if (l.startsWith("---------")) continue;
                    if (Build.VERSION.SDK_INT < 24 && !l.contains(pidMarker) && !l.contains(pidTrimMarker)) continue;
                    if (ring.size() >= 150) ring.pollFirst();
                    ring.addLast(l);
                }
            } finally {
                br.close();
            }
            if (!ring.isEmpty()) {
                sb.append("--------------------------------------------------------------------\n");
                sb.append("SYSTEM LOGCAT WARNINGS/ERRORS (PID ").append(pid).append(")\n");
                sb.append("--------------------------------------------------------------------\n");
                for (String line : ring) {
                    sb.append(line).append('\n');
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (p != null) {
                try { p.destroy(); } catch (Throwable ignored) {}
            }
        }
    }
    // [TEMP_LOG_END]

    private static void appendFileToBuilder(File file, StringBuilder sb) {
        try {
            BufferedReader br = new BufferedReader(new InputStreamReader(
                    new FileInputStream(file), StandardCharsets.UTF_8));
            try {
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line).append('\n');
                }
            } finally {
                br.close();
            }
        } catch (Throwable ignored) {}
    }
}
