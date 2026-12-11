package com.signal.network.pro.net;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.VpnService;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import com.signal.network.pro.AppLogger;
import com.signal.network.pro.LicenseManager;
import com.signal.network.pro.R;
import com.signal.network.pro.SignalConfig;

import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class CoreLinkService extends VpnService implements Runnable {

    private static final String TAG = "CoreLinkNet";
    private static final int NOTIF_ID = 418;

    // ── Intent actions ─────────────────────────────────────────────────────
    public static final String ACTION_STOP        = "com.signal.network.pro.net.HALT";
    public static final String ACTION_SET_APP     = "com.signal.network.pro.net.BIND_TARGET";
    public static final String ACTION_FREEZE      = "com.signal.network.pro.net.TOGGLE_FRZ";
    public static final String ACTION_GHOST       = "com.signal.network.pro.net.TOGGLE_GHO";
    public static final String ACTION_AUTO_FREEZE = "com.signal.network.pro.net.TOGGLE_AFRZ";
    public static final String ACTION_TELEPORT    = "com.signal.network.pro.net.TOGGLE_TEL";
    public static final String ACTION_SYNC_FEATURES = "com.signal.network.pro.net.SYNC_FEATURES";
    public static final String EXTRA_TARGET_PKG   = "target_pkg";

    // ── Feature availability & active flags ────────────────────────────────
    public static volatile boolean allowFreeze   = true;
    public static volatile boolean allowGhost    = true;
    public static volatile boolean allowTeleport = true;
    public static volatile boolean isFreeze      = false;
    public static volatile boolean isGhost       = false;
    public static volatile boolean isAutoFreeze  = false;

    // ── Teleport ───────────────────────────────────────────────────────────
    public static volatile boolean isTeleport      = false;
    public static volatile long    teleportBlockUntil = 0L;
    /** One recorded movement packet and the moment it was recorded. */
    static final class TelPkt {
        final byte[] data; final long t;
        /** The flow this packet was recorded on: it is replayed to exactly that flow. */
        final int srcIp, srcPrt, dstIp, dstPrt;
        TelPkt(byte[] data, long t, int srcIp, int srcPrt, int dstIp, int dstPrt) {
            this.data = data; this.t = t;
            this.srcIp = srcIp; this.srcPrt = srcPrt; this.dstIp = dstIp; this.dstPrt = dstPrt;
        }
    }
    public static final java.util.concurrent.ConcurrentLinkedQueue<TelPkt> teleportQueue =
        new java.util.concurrent.ConcurrentLinkedQueue<TelPkt>();

    public static volatile int telDstIp  = 0;
    public static volatile int telDstPrt = 0;
    public static volatile int telSrcIp  = 0;
    public static volatile int telSrcPrt = 0;

    // ── TCP flags ──────────────────────────────────────────────────────────
    private static final int FIN = 0x01;
    private static final int SYN = 0x02;
    private static final int RST = 0x04;
    private static final int PSH = 0x08;
    private static final int ACK = 0x10;

    // ── Auto-Freeze ────────────────────────────────────────────────────────
    private volatile long lastFireTimestamp = 0;
    private final Handler  mainHandler    = new Handler(Looper.getMainLooper());
    private final Runnable stopFreezeTask = new Runnable() {
        @Override public void run() {
            if (System.currentTimeMillis() - lastFireTimestamp >= SignalConfig.AUTO_FREEZE_TIMEOUT_MS
                    && isAutoFreeze) {
                boolean wasFrz = isFreeze;
                if (wasFrz) {
                    AppLogger.endFeatureUse("AFRZ", "CoreLinkService.stopFreezeTask",
                            "AutoFreeze expired -> isFreeze=false buf=" + freezeBufSize.get(), false);
                }
                transitionFreezeOff();
            }
        }
    };

    // ── Engine ─────────────────────────────────────────────────────────────
    private volatile boolean     running   = false;
    private volatile String      targetPkg = "";
    private ParcelFileDescriptor tunFd;
    private volatile Thread      vpnThread;
    private ExecutorService      threadPool;
    private static volatile String activeTunAddress = "";
    private static volatile String activeDnsList = "";

    /** The live service object, so every "stop" in the app can close the tunnel directly (see requestStop). */
    private static volatile CoreLinkService instance;
    /** True once shutdown() ran on this object; the object may still linger until the system unbinds it. */
    private volatile boolean stopped = false;

    public static boolean isTunnelRunning() {
        CoreLinkService s = instance;
        return s != null && s.running;
    }

    public static String getActiveTunAddress() { return activeTunAddress; }
    public static String getActiveDnsList() { return activeDnsList; }
    public static boolean isTeleportReplaying() { return teleportReplaying; }
    public static int getFreezeBufCount() {
        CoreLinkService s = instance;
        return s != null ? s.freezeBufSize.get() : 0;
    }

    public static boolean isAnyFeatureActive() {
        return (allowFreeze && (isFreeze || isAutoFreeze))
                || (allowGhost && isGhost)
                || (allowTeleport && (isTeleport || teleportReplaying));
    }

    /**
     * Really stops the VPN: closes the tunnel and removes the VPN key icon.
     * stopService() alone is NOT enough for a VpnService: the system keeps the service bound while the
     * tunnel exists, so onDestroy() (and therefore shutdown()) never ran and the tunnel stayed up forever.
     * Safe to call from any thread, and when the service is not running (then it does nothing).
     */
    public static void requestStop() {
        final CoreLinkService s = instance;
        if (s == null) return;
        AppLogger.event("VPN", "CoreLinkService.requestStop", "Stop requested");
        s.runControl(new Runnable() { @Override public void run() { s.shutdown(); } });
    }

    /** Synchronizes feature availability with Settings and server state; disables any turned-off feature completely. */
    public static void syncFeatureToggles(Context ctx) {
        if (ctx == null) return;
        boolean prevFrz = allowFreeze, prevGho = allowGhost, prevTel = allowTeleport;
        boolean frz = SignalConfig.isBtnFrzVisible(ctx) && !SignalConfig.isFeatureLocked(ctx, "freeze");
        boolean gho = SignalConfig.isBtnGhoVisible(ctx) && !SignalConfig.isFeatureLocked(ctx, "ghost");
        boolean tel = SignalConfig.isBtnTelVisible(ctx) && !SignalConfig.isFeatureLocked(ctx, "teleport");
        allowFreeze = frz;
        allowGhost = gho;
        allowTeleport = tel;
        if (prevFrz != frz || prevGho != gho || prevTel != tel) {
            AppLogger.feature("TOGGLE", "CoreLinkService.syncFeatureToggles",
                    "allowFRZ=" + frz + " allowGHO=" + gho + " allowTEL=" + tel);
        }
        if (!frz) disableFreezeCompletely();
        if (!gho) disableGhostCompletely();
        if (!tel) disableTeleportCompletely();
    }

    public static void applyFreezeFromOverlay(Context ctx, boolean on) {
        if (!allowFreeze) { disableFreezeCompletely(); return; }
        boolean changed = (isFreeze != on);
        final CoreLinkService s = instance;
        if (changed) {
            if (on) {
                if (s != null) {
                    s.freezeEpoch.incrementAndGet();
                    s.freezeDraining = false;
                }
                isFreeze = true;
                AppLogger.startFeatureUse("FRZ", "CoreLinkService.applyFreezeFromOverlay",
                        "isFreeze=true minRate=" + (ctx != null ? SignalConfig.getFreezeMinRate(ctx) : 1));
            } else {
                AppLogger.endFeatureUse("FRZ", "CoreLinkService.applyFreezeFromOverlay",
                        "isFreeze=false pendingBuf=" + (s != null ? s.freezeBufSize.get() : 0), false);
                if (s != null) {
                    s.transitionFreezeOff();
                } else {
                    isFreeze = false;
                }
            }
        } else if (!on && s != null) {
            s.transitionFreezeOff();
        } else {
            isFreeze = on;
        }
    }

    public static void applyGhostFromOverlay(Context ctx, boolean on) {
        if (!allowGhost) { disableGhostCompletely(); return; }
        boolean changed = (isGhost != on);
        isGhost = on;
        if (changed) {
            if (on) {
                AppLogger.startFeatureUse("GHO", "CoreLinkService.applyGhostFromOverlay", "isGhost=true");
            } else {
                AppLogger.endFeatureUse("GHO", "CoreLinkService.applyGhostFromOverlay", "isGhost=false", false);
            }
        }
    }

    public static void applyTeleportFromOverlay(Context ctx, boolean on) {
        if (!allowTeleport) { disableTeleportCompletely(); return; }
        final CoreLinkService s = instance;
        if (on) {
            boolean abortedPrev = false;
            synchronized (teleportLock) {
                if (isTeleport) return;
                abortedPrev = prepareTeleportRecordingLocked();
                isTeleport = true;
            }
            if (abortedPrev) {
                AppLogger.warn("TEL", "CoreLinkService.applyTeleportFromOverlay",
                        "Aborted overlapping previous teleport replay before starting new recording");
            }
            AppLogger.startFeatureUse("TEL", "CoreLinkService.applyTeleportFromOverlay", "Recording START");
        } else {
            synchronized (teleportLock) {
                if (!isTeleport) return;
                isTeleport = false;
                if (s != null && s.running && !s.stopped) {
                    int telRun = AppLogger.endFeatureUse("TEL", "CoreLinkService.applyTeleportFromOverlay",
                            "Recording STOP -> flushing queueSize=" + teleportQueue.size(), true);
                    s.flushTeleportPackets(telRun);
                } else {
                    clearTeleportBuffersLocked();
                    AppLogger.endFeatureUse("TEL", "CoreLinkService.applyTeleportFromOverlay",
                            "Recording STOP (tunnel down -> cleared)", false);
                }
            }
        }
    }

    public static void disableFreezeCompletely() {
        boolean hadActive = isAutoFreeze || isFreeze;
        isAutoFreeze = false;
        boolean wasFreezing = isFreeze;
        final CoreLinkService s = instance;
        if (s != null) {
            s.lastFireTimestamp = 0L;
            try { s.mainHandler.removeCallbacks(s.stopFreezeTask); } catch (Throwable ignored) {}
            if ((wasFreezing || !s.freezeBuf.isEmpty()) && s.running && !s.stopped && s.curTunOut != null) {
                s.transitionFreezeOff();
            } else {
                isFreeze = false;
                s.freezeDraining = false;
                int cleared = s.freezeBuf.size();
                s.freezeBuf.clear();
                s.freezeBufSize.set(0);
                if (hadActive || cleared > 0) {
                    AppLogger.feature("FREEZE", "CoreLinkService.disableFreezeCompletely",
                            "Disabled completely, clearedBuf=" + cleared);
                }
            }
            s.resetFreezeDetector();
        } else {
            isFreeze = false;
            if (hadActive) {
                AppLogger.feature("FREEZE", "CoreLinkService.disableFreezeCompletely", "Disabled completely");
            }
        }
    }

    public static void disableGhostCompletely() {
        if (isGhost) {
            AppLogger.feature("GHOST", "CoreLinkService.disableGhostCompletely", "Disabled completely");
        }
        isGhost = false;
    }

    public static void disableTeleportCompletely() {
        synchronized (teleportLock) {
            boolean had = isTeleport || teleportReplaying || pendingReplayCount.get() > 0 || !teleportQueue.isEmpty();
            int cleared = teleportQueue.size();
            clearTeleportBuffersLocked();
            isTeleport = false;
            teleportBlockUntil = 0L;
            telDstIp = 0;
            telDstPrt = 0;
            telSrcIp = 0;
            telSrcPrt = 0;
            if (had) {
                AppLogger.feature("TELEPORT", "CoreLinkService.disableTeleportCompletely",
                        "Disabled completely, clearedQueue=" + cleared);
            }
        }
    }

    private final ConcurrentHashMap<String, UdpSession> udpSessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, TcpRelay>   tcpRelays   = new ConcurrentHashMap<>();

    // ══════════════════════════════════════════════════════════════════════
    //  FREEZE — Design V33
    // ══════════════════════════════════════════════════════════════════════

    /** Maximum enemy-update packets held in the ring-buffer while freeze is ON. */
    private static final int FREEZE_BUF_MAX = 2048;

    private final java.util.concurrent.ConcurrentLinkedQueue<byte[]> freezeBuf =
        new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final java.util.concurrent.atomic.AtomicInteger freezeBufSize =
        new java.util.concurrent.atomic.AtomicInteger(0);
    private final java.util.concurrent.atomic.AtomicInteger freezeEpoch =
        new java.util.concurrent.atomic.AtomicInteger(0);
    private final Object freezeDrainLock = new Object();
    private volatile boolean freezeDraining = false;

    // ── Steady-stream detector (which inbound sizes are player-position updates) ──
    private static final int SIZE_RING = 24;
    private static final int SIZE_MAX_TRACK = 1600;
    private final long[][] sizeSeen = new long[SIZE_MAX_TRACK][SIZE_RING];
    private final int[] sizeIdx = new int[SIZE_MAX_TRACK];
    private final Object sizeLock = new Object();
    private volatile int freezeMinRate = SignalConfig.FREEZE_MIN_RATE_DEFAULT;
    private volatile long rateReadAt = 0L;

    /** Records an inbound packet size; true when this size arrived at least freezeMinRate times in the last second. */
    private boolean observeInboundSize(int n) {
        if (n <= 0) return false;
        long now = System.currentTimeMillis();
        if (now - rateReadAt > 1000L) { rateReadAt = now; freezeMinRate = SignalConfig.getFreezeMinRate(this); }
        int need = Math.max(1, Math.min(SIZE_RING, freezeMinRate));
        if (need <= 1) return true;   // default: every inbound game packet counts as a state update (full freeze)
        int bucket = Math.min(n, SIZE_MAX_TRACK - 1);
        synchronized (sizeLock) {
            long[] r = sizeSeen[bucket];
            int i = sizeIdx[bucket];
            r[i] = now;
            sizeIdx[bucket] = (i + 1) % SIZE_RING;
            int c = 0;
            for (int k = 0; k < SIZE_RING; k++) if (r[k] != 0 && now - r[k] <= 1000L) c++;
            return c >= need;
        }
    }

    private void resetFreezeDetector() {
        synchronized (sizeLock) {
            for (int i = 0; i < sizeSeen.length; i++) {
                java.util.Arrays.fill(sizeSeen[i], 0L);
                sizeIdx[i] = 0;
            }
        }
    }

    private void transitionFreezeOff() {
        final FileOutputStream out = curTunOut;
        if (running && !stopped && out != null && !freezeBuf.isEmpty()) {
            freezeDraining = true;
            isFreeze = false;
            scheduleDrainFreezeBuf();
        } else {
            isFreeze = false;
            freezeDraining = false;
            freezeBuf.clear();
            freezeBufSize.set(0);
        }
    }

    private void scheduleDrainFreezeBuf() {
        final FileOutputStream out = curTunOut;
        if (!running || stopped || out == null) {
            freezeDraining = false;
            freezeBuf.clear();
            freezeBufSize.set(0);
            return;
        }
        if (freezeBuf.isEmpty()) {
            freezeDraining = false;
            freezeBufSize.set(0);
            return;
        }
        final int expectedEpoch = freezeEpoch.get();
        freezeDraining = true;
        if (!submitTask(new Runnable() {
            @Override public void run() { drainFreezeBuf(out, expectedEpoch); }
        })) {
            freezeDraining = false;
            freezeBuf.clear();
            freezeBufSize.set(0);
        }
    }

    /**
     * Drain all buffered packets into TUN immediately (called on defreeze).
     */
    private void drainFreezeBuf(FileOutputStream tunOut, int expectedEpoch) {
        if (tunOut == null || !running || stopped || curTunOut != tunOut) {
            freezeDraining = false;
            freezeBuf.clear();
            freezeBufSize.set(0);
            return;
        }
        synchronized (freezeDrainLock) {
            if (isFreeze || freezeEpoch.get() != expectedEpoch) return;
            drainFreezeBufLocked(tunOut);
        }
    }

    /** Must be called with {@link #freezeDrainLock} held. */
    private void drainFreezeBufLocked(FileOutputStream tunOut) {
        try {
            byte[] pkt;
            int drained = 0;
            while ((pkt = freezeBuf.poll()) != null) {
                if (freezeBufSize.decrementAndGet() < 0) freezeBufSize.set(0);
                if (!running || stopped || curTunOut != tunOut) {
                    freezeBuf.clear();
                    freezeBufSize.set(0);
                    break;
                }
                synchronized (tunOut) {
                    if (!running || stopped || curTunOut != tunOut) break;
                    try {
                        tunOut.write(pkt, 0, pkt.length);
                        drained++;
                        AppLogger.freezeDrained.incrementAndGet();
                    } catch (Exception e) {
                        if (running && !stopped && curTunOut == tunOut) {
                            AppLogger.error("FREEZE", "CoreLinkService.drainFreezeBuf",
                                    "Failed writing buffered pkt len=" + pkt.length, e);
                        }
                    }
                }
            }
            if (freezeBuf.isEmpty()) freezeBufSize.set(0);
            if (drained > 0) {
                AppLogger.packetMod("FREEZE", "CoreLinkService.drainFreezeBuf",
                        "DRAIN_ALL count=" + drained);
            }
        } finally {
            if (freezeBuf.isEmpty() || !running || stopped || curTunOut != tunOut) {
                freezeDraining = false;
            }
        }
    }

    // ──────────────────────────────────────────────────────────────────────
    //  Inner classes
    // ──────────────────────────────────────────────────────────────────────
    private static final class UdpSession {
        final DatagramSocket socket;
        volatile long lastTouch;
        UdpSession(DatagramSocket s) { socket = s; lastTouch = System.currentTimeMillis(); }
    }

    private final class TcpRelay {
        final int srcIp, srcPort, dstIp, dstPort;
        Socket       serverSocket;
        java.io.InputStream  serverIn;
        java.io.OutputStream serverOut;
        final java.util.ArrayList<byte[]> pendingOut = new java.util.ArrayList<>();
        volatile int     seq, ack;
        volatile boolean live = true, ready = false, clientFin = false, serverFin = false;
        volatile long    lastTouch;
        volatile long    closedAt = 0L;

        TcpRelay(int sIp, int sPt, int dIp, int dPt, int clientIsn) {
            srcIp = sIp; srcPort = sPt; dstIp = dIp; dstPort = dPt;
            ack = clientIsn + 1;
            seq = (int)(System.nanoTime() & 0x3FFFFFFF) + 1;
            lastTouch = System.currentTimeMillis();
        }
        void closeUpstream() {
            try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
        }
        void markClosedGrace() {
            if (closedAt == 0L) closedAt = System.currentTimeMillis();
            closeUpstream();
        }
        void kill() {
            live = false;
            if (closedAt == 0L) closedAt = System.currentTimeMillis();
            synchronized (this) {
                pendingOut.clear();
            }
            closeUpstream();
        }
    }

    // ──────────────────────────────────────────────────────────────────────
    //  Lifecycle
    // ──────────────────────────────────────────────────────────────────────
    @Override public void onCreate() {
        super.onCreate();
        AppLogger.init(this);
        threadPool = Executors.newCachedThreadPool();
        teleportReplayPool = Executors.newSingleThreadExecutor();
        instance = this;
        syncFeatureToggles(this);
        startForegroundNotification();
        AppLogger.event("VPN", "CoreLinkService.onCreate", "Service created");
    }

    /**
     * After an explicit stop this object can still receive a start command (it lives until the system
     * unbinds it, which happens a moment after the tunnel is gone). Give it a fresh working state then.
     */
    private synchronized void reviveIfStopped() {
        if (!stopped) return;
        stopped = false;
        if (threadPool == null) threadPool = Executors.newCachedThreadPool();
        if (teleportReplayPool == null) teleportReplayPool = Executors.newSingleThreadExecutor();
        control = Executors.newSingleThreadExecutor();
        instance = this;
        syncFeatureToggles(this);
        startForegroundNotification();
        AppLogger.event("VPN", "CoreLinkService.reviveIfStopped", "Service revived");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || intent.getAction() == null) return START_NOT_STICKY;
        String action = intent.getAction();
        AppLogger.event("VPN", "CoreLinkService.onStartCommand", "action=" + action);
        if (!ACTION_STOP.equals(action)) {
            reviveIfStopped();
            syncFeatureToggles(this);
        }

        if (ACTION_SYNC_FEATURES.equals(action)) {
            return START_NOT_STICKY;

        } else if (ACTION_SET_APP.equals(action)) {
            String pkg = intent.getStringExtra(EXTRA_TARGET_PKG);
            if (pkg == null) pkg = intent.getStringExtra("PACKAGE");
            final String chosen = pkg != null ? pkg : "";
            AppLogger.event("VPN", "CoreLinkService.ACTION_SET_APP", "targetPkg=" + chosen);
            runControl(new Runnable() { @Override public void run() { targetPkg = chosen; restartVpn(); } });

        } else if (ACTION_STOP.equals(action)) {
            runControl(new Runnable() { @Override public void run() { shutdown(); } });
            return START_NOT_STICKY;

        } else if (ACTION_FREEZE.equals(action)) {
            if (!allowFreeze) { disableFreezeCompletely(); return START_NOT_STICKY; }
            boolean on = !isFreeze;
            if (on) {
                freezeEpoch.incrementAndGet();
                freezeDraining = false;
                isFreeze = true;
                AppLogger.startFeatureUse("FRZ", "CoreLinkService.ACTION_FREEZE", "isFreeze=true");
            } else {
                AppLogger.endFeatureUse("FRZ", "CoreLinkService.ACTION_FREEZE", "isFreeze=false", false);
                transitionFreezeOff();
            }
            ensureRunning();

        } else if (ACTION_GHOST.equals(action)) {
            if (!allowGhost) { disableGhostCompletely(); return START_NOT_STICKY; }
            boolean on = !isGhost;
            isGhost = on;
            if (on) AppLogger.startFeatureUse("GHO", "CoreLinkService.ACTION_GHOST", "isGhost=true");
            else AppLogger.endFeatureUse("GHO", "CoreLinkService.ACTION_GHOST", "isGhost=false", false);
            ensureRunning();

        } else if (ACTION_AUTO_FREEZE.equals(action)) {
            if (!allowFreeze) { disableFreezeCompletely(); return START_NOT_STICKY; }
            isAutoFreeze = !isAutoFreeze;
            AppLogger.feature("AFRZ", "CoreLinkService.ACTION_AUTO_FREEZE", "isAutoFreeze=" + isAutoFreeze);
            if (!isAutoFreeze) {
                boolean wasFrz = isFreeze;
                mainHandler.removeCallbacks(stopFreezeTask);
                if (wasFrz) AppLogger.endFeatureUse("AFRZ", "CoreLinkService.ACTION_AUTO_FREEZE", "AutoFreeze disabled", false);
                transitionFreezeOff();
            }
            ensureRunning();

        } else if (ACTION_TELEPORT.equals(action)) {
            if (!allowTeleport) { disableTeleportCompletely(); return START_NOT_STICKY; }
            boolean startedNow = false;
            boolean abortedPrev = false;
            synchronized (teleportLock) {
                if (!isTeleport) {
                    abortedPrev = prepareTeleportRecordingLocked();
                    isTeleport = true;
                    startedNow = true;
                } else {
                    isTeleport = false;
                    if (running && !stopped) {
                        int telRun = AppLogger.endFeatureUse("TEL", "CoreLinkService.ACTION_TELEPORT",
                                "Recording STOP -> flushing queueSize=" + teleportQueue.size(), true);
                        flushTeleportPackets(telRun);
                    } else {
                        clearTeleportBuffersLocked();
                        AppLogger.endFeatureUse("TEL", "CoreLinkService.ACTION_TELEPORT",
                                "Recording STOP (tunnel down -> cleared)", false);
                    }
                }
            }
            if (abortedPrev) {
                AppLogger.warn("TEL", "CoreLinkService.ACTION_TELEPORT",
                        "Aborted overlapping previous teleport replay before starting new recording");
            }
            if (startedNow) {
                AppLogger.startFeatureUse("TEL", "CoreLinkService.ACTION_TELEPORT", "Recording START");
            }
            ensureRunning();

        }
        return START_NOT_STICKY;
    }

    /** Start / stop work runs in order on its own thread (falls back to the caller if that thread is gone). */
    private volatile java.util.concurrent.ExecutorService control = Executors.newSingleThreadExecutor();

    private void runControl(Runnable r) {
        try { control.execute(r); }
        catch (Throwable rejected) {
            AppLogger.warn("VPN", "CoreLinkService.runControl", "Control executor rejected, running inline");
            try { r.run(); } catch (Throwable ignored) {}
        }
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        AppLogger.event("VPN", "CoreLinkService.onTaskRemoved", "Task removed -> shutdown");
        shutdown();
        super.onTaskRemoved(rootIntent);
    }
    @Override public void onRevoke() {
        AppLogger.warn("VPN", "CoreLinkService.onRevoke", "VPN permission revoked by system/user");
        shutdown();
        super.onRevoke();
    }
    @Override public void onDestroy() {
        AppLogger.event("VPN", "CoreLinkService.onDestroy", "Service destroyed");
        shutdown();
        if (instance == this) instance = null;
        super.onDestroy();
    }
    @Override public android.os.IBinder onBind(Intent intent) { return null; }

    // ──────────────────────────────────────────────────────────────────────
    //  Engine control
    // ──────────────────────────────────────────────────────────────────────
    private synchronized void ensureRunning() {
        if (stopped) return;
        if (!running || vpnThread == null || !vpnThread.isAlive()) {
            running = true;
            vpnThread = new Thread(this, "CoreLink-tunnel");
            vpnThread.start();
        }
    }

    private synchronized void restartVpn() {
        if (stopped) return;
        haltEngine(false);
        running = true;
        vpnThread = new Thread(this, "CoreLink-tunnel");
        vpnThread.start();
    }

    private boolean submitTask(Runnable task) {
        if (stopped || !running) return false;
        ExecutorService pool = threadPool;
        if (pool == null) return false;
        try {
            pool.execute(task);
            return true;
        } catch (Throwable rejected) {
            return false;
        }
    }

    private void haltEngine(boolean resetFlags) {
        running = false;
        Thread vt = vpnThread;
        vpnThread = null;
        if (vt != null) { vt.interrupt(); }
        teardownTunnel();
        // Always invalidate stale buffered packets / active replay epochs across tunnel restarts
        synchronized (teleportLock) {
            teleportAbortEpoch.incrementAndGet();
            teleportRecordEpoch.incrementAndGet();
            pendingReplayCount.set(0);
            pendingReplayTail.clear();
            teleportReplaying = false;
            teleportQueue.clear();
            telOriginAnchor = null;
            lastOriginPulseMs = 0L;
            if (resetFlags) {
                isTeleport = false;
                teleportBlockUntil = 0L;
            }
        }
        freezeDraining = false;
        freezeBuf.clear();
        freezeBufSize.set(0);
        if (resetFlags) {
            isFreeze = isGhost = isAutoFreeze = false;
            mainHandler.removeCallbacks(stopFreezeTask);
        }
    }

    private synchronized void shutdown() {
        if (stopped) return;
        AppLogger.event("VPN", "CoreLinkService.shutdown", "Shutting down VPN engine");
        stopped = true;
        haltEngine(true);
        ExecutorService pool = threadPool;
        threadPool = null;
        if (pool != null) { pool.shutdownNow(); }
        ExecutorService repPool = teleportReplayPool;
        teleportReplayPool = null;
        if (repPool != null) { repPool.shutdownNow(); }
        synchronized (teleportLock) {
            teleportAbortEpoch.incrementAndGet();
            teleportRecordEpoch.incrementAndGet();
            pendingReplayCount.set(0);
            pendingReplayTail.clear();
            isTeleport = teleportReplaying = false;
            teleportBlockUntil = 0L;
            telOriginAnchor = null;
            lastOriginPulseMs = 0L;
            teleportQueue.clear();
        }
        freezeDraining = false;
        freezeBuf.clear();
        freezeBufSize.set(0);
        stopForeground(true);
        try { control.shutdown(); } catch (Throwable ignored) {}
        stopSelf();
    }

    // ──────────────────────────────────────────────────────────────────────
    //  Main tunnel thread
    // ──────────────────────────────────────────────────────────────────────
    @Override public void run() {
        try { runTunnel(); }
        catch (Exception e) {
            Log.e(TAG, "run: " + e.getMessage());
            AppLogger.error("VPN", "CoreLinkService.run", "Tunnel loop crashed", e);
        } finally {
            if (vpnThread == Thread.currentThread()) { teardownTunnel(); running = false; }
        }
    }

    private void runTunnel() throws Exception {
        syncFeatureToggles(this);
        Builder b = new Builder();
        b.setSession(getString(R.string.vpn_session));
        String tunAddr = SignalConfig.generateTunAddress();
        b.addAddress(tunAddr, SignalConfig.TUN_PREFIX);
        b.addRoute("0.0.0.0", 0);
        b.setMtu(SignalConfig.TUN_MTU);
        b.setBlocking(true);

        List<String> dnsServers = resolveSystemDns();
        StringBuilder dnsLog = new StringBuilder();
        for (String dns : dnsServers) {
            try {
                b.addDnsServer(dns);
                if (dnsLog.length() > 0) dnsLog.append(',');
                dnsLog.append(dns);
            } catch (Exception e) {
                AppLogger.warn("VPN", "CoreLinkService.runTunnel", "addDnsServer failed for " + dns + ": " + e.getMessage());
            }
        }
        activeTunAddress = tunAddr;
        activeDnsList = dnsLog.toString();
        try { b.addDisallowedApplication(getPackageName()); } catch (Exception ignored) {}

        List<ApplicationInfo> allApps;
        try { allApps = getPackageManager().getInstalledApplications(PackageManager.GET_META_DATA); }
        catch (Exception e) {
            allApps = new ArrayList<>();
            AppLogger.error("VPN", "CoreLinkService.runTunnel", "getInstalledApplications failed", e);
        }

        // [TEMP_LOG_START]
        boolean targetFound = false;
        int disallowedCount = 0;
        // [TEMP_LOG_END]
        if (!targetPkg.isEmpty()) {
            for (ApplicationInfo app : allApps) {
                if (app.packageName.equals(targetPkg)) {
                    // [TEMP_LOG_START]
                    targetFound = true;
                    // [TEMP_LOG_END]
                } else if (!app.packageName.equals(getPackageName())) {
                    try {
                        b.addDisallowedApplication(app.packageName);
                        // [TEMP_LOG_START]
                        disallowedCount++;
                        // [TEMP_LOG_END]
                    } catch (Exception ignored) {}
                }
            }
        } else {
            for (ApplicationInfo app : allApps) {
                if (!app.packageName.equals(getPackageName())) {
                    try {
                        b.addDisallowedApplication(app.packageName);
                        // [TEMP_LOG_START]
                        disallowedCount++;
                        // [TEMP_LOG_END]
                    } catch (Exception ignored) {}
                }
            }
        }
        // [TEMP_LOG_START]
        AppLogger.event("VPN", "CoreLinkService.runTunnel",
                "Target isolation targetPkg=" + (targetPkg.isEmpty() ? "<none>" : targetPkg)
                        + " found=" + targetFound + " disallowed=" + disallowedCount
                        + " installed=" + allApps.size());
        // [TEMP_LOG_END]

        final ParcelFileDescriptor myFd = b.establish();
        if (myFd == null) {
            running = false;
            AppLogger.error("VPN", "CoreLinkService.runTunnel",
                    "Builder.establish() returned null (VPN permission missing or revoked)", null);
            return;
        }
        tunFd = myFd;

        final FileInputStream  tunIn  = new FileInputStream(myFd.getFileDescriptor());
        final FileOutputStream tunOut = new FileOutputStream(myFd.getFileDescriptor());
        curTunOut = tunOut;
        LicenseManager.onNetworkTransition("TUN_UP");

        try {
            Log.i(TAG, "Route UP — target=" + targetPkg);
            AppLogger.event("VPN", "CoreLinkService.runTunnel",
                    "Tunnel UP | target=" + (targetPkg.isEmpty() ? "<none>" : targetPkg)
                            + " | tunIp=" + tunAddr + "/" + SignalConfig.TUN_PREFIX
                            + " | mtu=" + SignalConfig.TUN_MTU
                            + " | dns=" + activeDnsList);
            startSessionCleanup(tunOut);

            final android.system.StructPollfd pfd = new android.system.StructPollfd();
            pfd.fd = myFd.getFileDescriptor();
            pfd.events = (short) android.system.OsConstants.POLLIN;
            final android.system.StructPollfd[] pfds = new android.system.StructPollfd[]{ pfd };

            byte[] buf = new byte[65536];
            while (running && myFd.getFileDescriptor().valid()) {
                try {
                    pfd.revents = 0;
                    int ready = android.system.Os.poll(pfds, 250);
                    if (ready <= 0) continue;
                    if ((pfd.revents & android.system.OsConstants.POLLIN) == 0) break;
                } catch (android.system.ErrnoException e) {
                    if (e.errno == android.system.OsConstants.EINTR) continue;
                    if (running) {
                        Log.w(TAG, "tun poll: " + e.getMessage());
                        AppLogger.error("VPN", "CoreLinkService.runTunnel", "TUN poll ErrnoException errno=" + e.errno, e);
                    }
                    break;
                } catch (Exception e) {
                    if (running) {
                        Log.w(TAG, "tun poll: " + e.getMessage());
                        AppLogger.error("VPN", "CoreLinkService.runTunnel", "TUN poll Exception", e);
                    }
                    break;
                }

                int n;
                try { n = tunIn.read(buf); }
                catch (Exception e) {
                    if (running) {
                        Log.w(TAG, "tun read: " + e.getMessage());
                        AppLogger.error("VPN", "CoreLinkService.runTunnel", "TUN read Exception", e);
                    }
                    break;
                }
                if (n < 20) {
                    if (n > 0) {
                        AppLogger.otherProtoPkts.incrementAndGet();
                        AppLogger.packetMod("PKT", "CoreLinkService.runTunnel",
                                "DROP TRUNCATED_IP len=" + n + " hex=" + AppLogger.hexSnippet(buf, 0, n, 12));
                    }
                    continue;
                }
                int ipVer = (buf[0] >> 4) & 0x0F;
                if (ipVer != 4) {
                    AppLogger.otherProtoPkts.incrementAndGet();
                    AppLogger.packetMod("IPv" + ipVer, "CoreLinkService.runTunnel",
                            "SKIP NON-IPv4 PACKET ver=" + ipVer + " len=" + n);
                    continue;
                }
                int ihl = (buf[0] & 0x0F) << 2;
                if (ihl < 20 || ihl > n) {
                    AppLogger.otherProtoPkts.incrementAndGet();
                    AppLogger.packetMod("PKT", "CoreLinkService.runTunnel",
                            "DROP BAD_IHL ihl=" + ihl + " n=" + n);
                    continue;
                }

                int proto = buf[9] & 0xFF;
                if      (proto == 17) handleUdp(buf, n, ihl, tunOut);
                else if (proto == 6)  handleTcp(buf, n, ihl, tunOut);
                else {
                    AppLogger.otherProtoPkts.incrementAndGet();
                    AppLogger.packetMod("PROTO", "CoreLinkService.runTunnel",
                            "SKIP OTHER_IPv4 proto=" + proto + " " + AppLogger.ipStr(readInt(buf, 12))
                                    + " -> " + AppLogger.ipStr(readInt(buf, 16)) + " len=" + n);
                }
            }
        } finally {
            safeClose(tunIn);
            safeClose(tunOut);
            try { myFd.close(); } catch (Exception ignored) {}
            if (tunFd == myFd) tunFd = null;
        }
    }

    private void startSessionCleanup(final FileOutputStream tunOut) {
        submitTask(new Runnable() {
            @Override public void run() {
                while (running && !stopped) {
                    try { Thread.sleep(SignalConfig.SESSION_CLEAN_INTERVAL_MS); }
                    catch (InterruptedException e) { break; }
                    long now = System.currentTimeMillis();
                    // [TEMP_LOG_START]
                    int killedTcp = 0;
                    int killedUdp = 0;
                    // [TEMP_LOG_END]
                    for (Map.Entry<String, TcpRelay> e : tcpRelays.entrySet()) {
                        TcpRelay r = e.getValue();
                        long idle = now - r.lastTouch;
                        boolean closedExpired = r.closedAt > 0L && (now - r.closedAt) >= 5_000L;
                        boolean halfCloseExpired = r.closedAt == 0L && (r.clientFin || r.serverFin) && idle > 15_000L;
                        if (!r.live || closedExpired || halfCloseExpired || idle > SignalConfig.TCP_SESSION_TIMEOUT_MS) {
                            tcpRelays.remove(e.getKey(), r); r.kill();
                            // [TEMP_LOG_START]
                            killedTcp++;
                            // [TEMP_LOG_END]
                        }
                    }
                    for (Map.Entry<String, UdpSession> e : udpSessions.entrySet()) {
                        UdpSession s = e.getValue();
                        if (s.socket.isClosed() || (now - s.lastTouch) > SignalConfig.UDP_SESSION_TIMEOUT_MS) {
                            udpSessions.remove(e.getKey()); closeSocket(s.socket);
                            // [TEMP_LOG_START]
                            killedUdp++;
                            // [TEMP_LOG_END]
                        }
                    }
                    // [TEMP_LOG_START]
                    if (killedTcp > 0 || killedUdp > 0) {
                        AppLogger.event("VPN", "CoreLinkService.startSessionCleanup",
                                "Cleaned expired sessions tcp=" + killedTcp + " udp=" + killedUdp
                                        + " remTcp=" + tcpRelays.size() + " remUdp=" + udpSessions.size());
                    }
                    // [TEMP_LOG_END]
                }
            }
        });
    }

    // ──────────────────────────────────────────────────────────────────────
    //  TCP
    // ──────────────────────────────────────────────────────────────────────
    private void handleTcp(byte[] pkt, int len, int ihl, final FileOutputStream tunOut) {
        if (!running || stopped || curTunOut != tunOut) return;
        if (len < ihl + 20) {
            // [TEMP_LOG_START]
            AppLogger.packetDrop("PKT", "CoreLinkService.handleTcp",
                    "DROP TRUNCATED_TCP len=" + len + " ihl=" + ihl);
            // [TEMP_LOG_END]
            return;
        }
        final int srcIp  = readInt(pkt, 12);
        final int dstIp  = readInt(pkt, 16);
        final int srcPrt = readUShort(pkt, ihl);
        final int dstPrt = readUShort(pkt, ihl + 2);
        final int seq    = readInt(pkt, ihl + 4);
        final int ackNum = readInt(pkt, ihl + 8);
        final int flags  = pkt[ihl + 13] & 0xFF;

        int dataOffset = ((pkt[ihl + 12] & 0xFF) >> 4) << 2;
        if (dataOffset < 20) dataOffset = 20;
        int payloadOffset = ihl + dataOffset;
        int payloadLen    = payloadOffset >= len ? 0 : len - payloadOffset;

        boolean isSyn = (flags & SYN) != 0 && (flags & ACK) == 0;
        boolean isFin = (flags & FIN) != 0;
        boolean isRst = (flags & RST) != 0;
        final String key = srcIp + ":" + srcPrt + "-" + dstIp + ":" + dstPrt;

        if (isSyn) {
            TcpRelay existing = tcpRelays.get(key);
            if (existing != null && existing.live && !existing.ready && existing.ack == seq + 1) {
                existing.lastTouch = System.currentTimeMillis();
                return;
            }
            AppLogger.tcpEvents.incrementAndGet();
            AppLogger.packetPass("PKT", "CoreLinkService.handleTcp",
                    "OUT TCP SYN " + AppLogger.ipStr(srcIp) + ":" + srcPrt + " -> " + AppLogger.ipStr(dstIp) + ":" + dstPrt);
            TcpRelay old = tcpRelays.remove(key);
            if (old != null) old.kill();
            final TcpRelay relay = new TcpRelay(srcIp, srcPrt, dstIp, dstPrt, seq);
            tcpRelays.put(key, relay);
            if (!submitTask(new Runnable() {
                @Override public void run() { connectTcpRelay(relay, key, tunOut); }
            })) {
                tcpRelays.remove(key, relay);
                relay.kill();
            }
            return;
        }

        TcpRelay relay = tcpRelays.get(key);
        if (relay == null || !relay.live) {
            if (!isRst) {
                sendStatelessTcpRst(srcIp, srcPrt, dstIp, dstPrt, seq, ackNum, flags, payloadLen, tunOut);
                AppLogger.packetMod("PKT", "CoreLinkService.handleTcp",
                        "RST_ORPHAN_TCP flags=0x" + Integer.toHexString(flags)
                                + " " + AppLogger.ipStr(srcIp) + ":" + srcPrt
                                + " -> " + AppLogger.ipStr(dstIp) + ":" + dstPrt
                                + " payload=" + payloadLen + " relayNull=" + (relay == null));
            }
            return;
        }
        relay.lastTouch = System.currentTimeMillis();

        if (isRst) {
            AppLogger.tcpEvents.incrementAndGet();
            AppLogger.packetPass("PKT", "CoreLinkService.handleTcp",
                    "OUT TCP RST " + AppLogger.ipStr(srcIp) + ":" + srcPrt + " -> " + AppLogger.ipStr(dstIp) + ":" + dstPrt);
            tcpRelays.remove(key, relay); relay.kill(); return;
        }

        if (relay.closedAt > 0L || (relay.clientFin && relay.serverFin)) {
            if (payloadLen == 0) {
                if (isFin) {
                    if (seq >= relay.ack) relay.ack = seq + 1;
                    sendTcp(relay, ACK, null, 0, 0, tunOut);
                }
                return;
            }
            sendTcp(relay, RST | ACK, null, 0, 0, tunOut);
            tcpRelays.remove(key, relay);
            relay.kill();
            return;
        }

        if (relay.closedAt > 0L || (relay.clientFin && relay.serverFin)) {
            if (payloadLen == 0) {
                if (isFin) {
                    if (seq >= relay.ack) relay.ack = seq + 1;
                    sendTcp(relay, ACK, null, 0, 0, tunOut);
                }
                return;
            }
            sendTcp(relay, RST | ACK, null, 0, 0, tunOut);
            tcpRelays.remove(key, relay);
            relay.kill();
            return;
        }

        if (payloadLen > 0) {
            if (relay.serverFin || relay.clientFin) {
                sendTcp(relay, RST | ACK, null, 0, 0, tunOut);
                tcpRelays.remove(key, relay);
                relay.kill();
                return;
            }
            boolean bufferedEarly = false;
            synchronized (relay) {
                if (!relay.live) return;
                if (!relay.ready) {
                    if (relay.pendingOut.size() < 64) {
                        byte[] copy = new byte[payloadLen];
                        System.arraycopy(pkt, payloadOffset, copy, 0, payloadLen);
                        relay.pendingOut.add(copy);
                        relay.ack = seq + payloadLen + (isFin ? 1 : 0);
                        bufferedEarly = true;
                        AppLogger.tcpDataPkts.incrementAndGet();
                        AppLogger.packetMod("PKT", "CoreLinkService.handleTcp",
                                "HOLD/QUEUE TCP_EARLY_OUT " + AppLogger.ipStr(srcIp) + ":" + srcPrt
                                        + " -> " + AppLogger.ipStr(dstIp) + ":" + dstPrt + " len=" + payloadLen);
                    } else {
                        // [TEMP_LOG_START]
                        AppLogger.pktDropped.incrementAndGet();
                        // [TEMP_LOG_END]
                        AppLogger.warn("PKT", "CoreLinkService.handleTcp",
                                "TCP early buffer full -> dropping chunk " + AppLogger.ipStr(dstIp) + ":" + dstPrt);
                        return;
                    }
                }
            }
            if (bufferedEarly) {
                if (!isFin) {
                    sendTcp(relay, ACK, null, 0, 0, tunOut);
                    return;
                }
            } else if (relay.ready && relay.serverOut != null && relay.live) {
                try {
                    relay.serverOut.write(pkt, payloadOffset, payloadLen);
                    relay.serverOut.flush();
                    relay.ack = seq + payloadLen + (isFin ? 1 : 0);
                    if (!isFin) {
                        sendTcp(relay, ACK, null, 0, 0, tunOut);
                    }
                    AppLogger.tcpDataPkts.incrementAndGet();
                    AppLogger.packetPass("PKT", "CoreLinkService.handleTcp",
                            "OUT TCP DATA " + AppLogger.ipStr(srcIp) + ":" + srcPrt
                                    + " -> " + AppLogger.ipStr(dstIp) + ":" + dstPrt + " len=" + payloadLen);
                } catch (Exception e) {
                    Log.w(TAG, "fwd→srv: " + e.getMessage());
                    AppLogger.error("PKT", "CoreLinkService.handleTcp",
                            "TCP fwd->srv error " + AppLogger.ipStr(dstIp) + ":" + dstPrt, e);
                    sendTcp(relay, RST | ACK, null, 0, 0, tunOut);
                    tcpRelays.remove(key, relay); relay.kill();
                    return;
                }
            }
        }

        if (isFin) {
            AppLogger.tcpEvents.incrementAndGet();
            AppLogger.packetPass("PKT", "CoreLinkService.handleTcp",
                    "OUT TCP FIN " + AppLogger.ipStr(srcIp) + ":" + srcPrt + " -> " + AppLogger.ipStr(dstIp) + ":" + dstPrt);
            if (payloadLen == 0) {
                relay.ack = seq + 1;
            }
            relay.clientFin = true;
            sendTcp(relay, ACK, null, 0, 0, tunOut);
            boolean bothClosed = false;
            synchronized (relay) {
                if (relay.serverFin) {
                    bothClosed = true;
                } else if (relay.ready && relay.serverSocket != null && relay.live) {
                    try { relay.serverSocket.shutdownOutput(); } catch (Exception ignored) {}
                }
            }
            if (bothClosed) {
                relay.markClosedGrace();
            }
            return;
        }

        if (payloadLen == 0 && relay.clientFin && relay.serverFin) {
            relay.markClosedGrace();
        }
    }

    private void connectTcpRelay(final TcpRelay r, final String key, final FileOutputStream tunOut) {
        Socket s = null;
        try {
            synchronized (r) {
                if (!r.live || !running || stopped || curTunOut != tunOut) return;
                s = new Socket();
                r.serverSocket = s;
            }
            protect(s);
            s.setTcpNoDelay(true); s.setSoTimeout(30000); s.setKeepAlive(true);
            s.setPerformancePreferences(0, 1, 2);
            s.setReceiveBufferSize(65536); s.setSendBufferSize(65536);
            InetAddress dst = InetAddress.getByAddress(intToBytes(r.dstIp));
            s.connect(new InetSocketAddress(dst, r.dstPort), 8000);
            if (!r.live || !running || stopped || curTunOut != tunOut || tcpRelays.get(key) != r) {
                try { s.close(); } catch (Exception ignored) {}
                tcpRelays.remove(key, r);
                r.kill();
                return;
            }
            r.serverIn = s.getInputStream(); r.serverOut = s.getOutputStream();
            sendTcp(r, SYN | ACK, null, 0, 0, tunOut); r.seq++;
            synchronized (r) {
                if (!r.live || !running || stopped || curTunOut != tunOut) return;
                if (!r.pendingOut.isEmpty()) {
                    for (int i = 0; i < r.pendingOut.size(); i++) {
                        byte[] chunk = r.pendingOut.get(i);
                        r.serverOut.write(chunk, 0, chunk.length);
                    }
                    r.serverOut.flush();
                    AppLogger.packetMod("PKT", "CoreLinkService.connectTcpRelay",
                            "FLUSH TCP_EARLY_OUT chunks=" + r.pendingOut.size() + " to "
                                    + AppLogger.ipStr(r.dstIp) + ":" + r.dstPort);
                    r.pendingOut.clear();
                }
                r.ready = true;
                if (r.clientFin) {
                    try { s.shutdownOutput(); } catch (Exception ignored) {}
                }
            }
            AppLogger.tcpEvents.incrementAndGet();
            AppLogger.packetPass("PKT", "CoreLinkService.connectTcpRelay",
                    "TCP CONNECTED " + AppLogger.ipStr(r.dstIp) + ":" + r.dstPort);
            final TcpRelay fr = r; final String fk = key; final FileOutputStream fo = tunOut;
            if (!submitTask(new Runnable() {
                @Override public void run() { relayServerToTun(fr, fk, fo); }
            })) {
                tcpRelays.remove(key, r);
                r.kill();
            }
        } catch (Exception e) {
            if (running && !stopped && r.live && curTunOut == tunOut) {
                Log.w(TAG, "connect→" + r.dstPort + ": " + e.getMessage());
                AppLogger.error("PKT", "CoreLinkService.connectTcpRelay",
                        "TCP connect failed " + AppLogger.ipStr(r.dstIp) + ":" + r.dstPort, e);
                sendTcp(r, RST | ACK, null, 0, 0, tunOut);
            }
            tcpRelays.remove(key, r); r.kill();
        }
    }

    private void relayServerToTun(TcpRelay r, String key, FileOutputStream tunOut) {
        byte[] buf = new byte[SignalConfig.TCP_MSS];
        boolean fatalErr = false;
        try {
            while (running && !stopped && r.live && curTunOut == tunOut) {
                int n;
                try {
                    n = r.serverIn.read(buf, 0, SignalConfig.TCP_MSS);
                } catch (java.net.SocketTimeoutException ste) {
                    long idleLimit = (r.clientFin || r.serverFin) ? 15_000L : SignalConfig.TCP_SESSION_TIMEOUT_MS;
                    if ((System.currentTimeMillis() - r.lastTouch) >= idleLimit) {
                        break;
                    }
                    continue;
                } catch (Exception e) {
                    if (running && !stopped && r.live && !r.clientFin && curTunOut == tunOut) {
                        fatalErr = true;
                        AppLogger.warn("PKT", "CoreLinkService.relayServerToTun",
                                "TCP read closed/err " + AppLogger.ipStr(r.dstIp) + ":" + r.dstPort
                                        + " type=" + e.getClass().getSimpleName() + " msg=" + e.getMessage());
                    }
                    break;
                }
                if (n <= 0) break;
                int off = 0;
                while (off < n && r.live && running && !stopped && curTunOut == tunOut) {
                    int chunk = Math.min(SignalConfig.TCP_MSS, n - off);
                    sendTcp(r, PSH | ACK, buf, off, chunk, tunOut);
                    r.seq += chunk; off += chunk;
                }
                AppLogger.tcpDataPkts.incrementAndGet();
                AppLogger.packetPass("PKT", "CoreLinkService.relayServerToTun",
                        "IN TCP DATA " + AppLogger.ipStr(r.dstIp) + ":" + r.dstPort
                                + " -> " + AppLogger.ipStr(r.srcIp) + ":" + r.srcPort + " len=" + n);
                r.lastTouch = System.currentTimeMillis();
            }
        } catch (Exception e) {
            if (running && !stopped && r.live && curTunOut == tunOut) {
                fatalErr = true;
                Log.w(TAG, "relay←srv: " + e.getMessage());
                AppLogger.error("PKT", "CoreLinkService.relayServerToTun",
                        "TCP relay<-srv error " + AppLogger.ipStr(r.dstIp) + ":" + r.dstPort, e);
            }
        } finally {
            boolean sendFin = false;
            boolean killNow = true;
            synchronized (r) {
                r.serverFin = true;
                if (running && !stopped && r.live && curTunOut == tunOut) {
                    if (fatalErr) {
                        sendTcp(r, RST | ACK, null, 0, 0, tunOut);
                    } else {
                        sendFin = true;
                        if (!r.clientFin) {
                            // Keep relay alive briefly until client sends FIN/ACK so 4-way close completes without orphan RST.
                            killNow = false;
                            r.lastTouch = System.currentTimeMillis();
                        }
                    }
                }
            }
            if (sendFin) {
                sendTcp(r, FIN | ACK, null, 0, 0, tunOut);
                r.seq++;
            }
            if (killNow) {
                if (fatalErr) {
                    tcpRelays.remove(key, r);
                    r.kill();
                } else {
                    // Mutual 4-way FIN complete: retain relay briefly in TIME_WAIT grace so trailing client ACKs do not emit RST_ORPHAN_TCP.
                    r.markClosedGrace();
                }
            } else {
                r.closeUpstream();
            }
        }
    }

    private void sendStatelessTcpRst(int srcIp, int srcPrt, int dstIp, int dstPrt,
                                     int inSeq, int inAck, int inFlags, int payloadLen, FileOutputStream tunOut) {
        if (!running || stopped || tunOut == null || curTunOut != tunOut) return;
        int rstFlags;
        int rstSeq;
        int rstAck;
        if ((inFlags & ACK) != 0) {
            rstFlags = RST;
            rstSeq = inAck;
            rstAck = 0;
        } else {
            rstFlags = RST | ACK;
            rstSeq = 0;
            int step = payloadLen + (((inFlags & (SYN | FIN)) != 0) ? 1 : 0);
            rstAck = inSeq + step;
        }
        writeTcpIpPacket(dstIp, dstPrt, srcIp, srcPrt, rstSeq, rstAck, rstFlags, null, 0, 0, tunOut);
    }

    private void sendTcp(TcpRelay r, int flags, byte[] data, int dOff, int dLen, FileOutputStream tunOut) {
        if (!running || stopped || tunOut == null || curTunOut != tunOut) return;
        if (!r.live && (flags & RST) == 0) return;
        writeTcpIpPacket(r.dstIp, r.dstPort, r.srcIp, r.srcPort, r.seq, r.ack, flags, data, dOff, dLen, tunOut);
    }

    private void writeTcpIpPacket(int ipSrc, int ptSrc, int ipDst, int ptDst,
                                  int tcpSeq, int tcpAck, int flags,
                                  byte[] data, int dOff, int dLen, FileOutputStream tunOut) {
        int optLen = 0; byte[] opts = null;
        if ((flags & SYN) != 0 && (flags & ACK) != 0) {
            int mss = SignalConfig.TCP_MSS;
            opts = new byte[]{ 2, 4, (byte)(mss >> 8), (byte)(mss & 0xFF), 1, 0, 0, 0 };
            optLen = opts.length;
        }
        int tcpHeaderLen = ((20 + optLen + 3) / 4) * 4;
        int totalLen = 20 + tcpHeaderLen + dLen;
        byte[] pkt = new byte[totalLen];

        pkt[0] = 0x45; pkt[1] = 0x10;
        writeShort(pkt, 2, totalLen); writeShort(pkt, 4, 0);
        pkt[6] = 0x40; pkt[7] = 0x00; pkt[8] = 64; pkt[9] = 6;
        writeInt(pkt, 12, ipSrc); writeInt(pkt, 16, ipDst);
        writeShort(pkt, 20, ptSrc); writeShort(pkt, 22, ptDst);
        writeInt(pkt, 24, tcpSeq); writeInt(pkt, 28, tcpAck);
        pkt[32] = (byte)((tcpHeaderLen >> 2) << 4); pkt[33] = (byte)flags;
        pkt[34] = (byte)0xFF; pkt[35] = (byte)0xFF;

        if (opts != null) System.arraycopy(opts, 0, pkt, 40, opts.length);
        if (data != null && dLen > 0) System.arraycopy(data, dOff, pkt, 20 + tcpHeaderLen, dLen);

        int sum = 0;
        for (int i = 0; i < 20; i += 2) sum += ((pkt[i] & 0xFF) << 8) | (pkt[i+1] & 0xFF);
        while ((sum >> 16) != 0) sum = (sum & 0xFFFF) + (sum >> 16);
        sum = ~sum & 0xFFFF;
        pkt[10] = (byte)(sum >> 8); pkt[11] = (byte)(sum & 0xFF);

        int tcpLen = tcpHeaderLen + dLen;
        byte[] pseudo = new byte[12 + tcpLen];
        writeInt(pseudo, 0, ipSrc); writeInt(pseudo, 4, ipDst);
        pseudo[9] = 6; pseudo[10] = (byte)(tcpLen >> 8); pseudo[11] = (byte)(tcpLen & 0xFF);
        System.arraycopy(pkt, 20, pseudo, 12, tcpLen);
        int tc = 0;
        for (int i = 0; i < pseudo.length - 1; i += 2) tc += ((pseudo[i] & 0xFF) << 8) | (pseudo[i+1] & 0xFF);
        if ((pseudo.length & 1) != 0) tc += (pseudo[pseudo.length-1] & 0xFF) << 8;
        while ((tc >> 16) != 0) tc = (tc & 0xFFFF) + (tc >> 16);
        tc = ~tc & 0xFFFF;
        pkt[36] = (byte)(tc >> 8); pkt[37] = (byte)(tc & 0xFF);

        synchronized (tunOut) {
            if (!running || stopped || curTunOut != tunOut) return;
            try { tunOut.write(pkt, 0, totalLen); }
            catch (Exception e) {
                if (running && !stopped && curTunOut == tunOut) {
                    Log.w(TAG, "sendTcp: " + e.getMessage());
                    AppLogger.error("PKT", "CoreLinkService.sendTcp", "tunOut.write failed", e);
                }
            }
        }
    }

    // ──────────────────────────────────────────────────────────────────────
    //  UDP — Teleport
    // ──────────────────────────────────────────────────────────────────────
    private static final int REPLAY_MS = 25;

    private static volatile boolean teleportReplaying = false;
    private static final Object     teleportLock      = new Object();
    private static final java.util.concurrent.atomic.AtomicInteger teleportAbortEpoch =
        new java.util.concurrent.atomic.AtomicInteger(0);
    private static final java.util.concurrent.atomic.AtomicInteger teleportRecordEpoch =
        new java.util.concurrent.atomic.AtomicInteger(0);
    private static final java.util.concurrent.atomic.AtomicInteger pendingReplayCount =
        new java.util.concurrent.atomic.AtomicInteger(0);
    private static final java.util.concurrent.ConcurrentLinkedQueue<TelPkt> pendingReplayTail =
        new java.util.concurrent.ConcurrentLinkedQueue<TelPkt>();
    private volatile ExecutorService teleportReplayPool;
    private volatile FileOutputStream curTunOut = null;

    private static final int TELEPORT_RECORD_MAX = 4096;
    private static final long TEL_ORIGIN_KEEPALIVE_MS = 3500L;
    private static volatile TelPkt telOriginAnchor = null;
    private static volatile long lastOriginPulseMs = 0L;
    private static volatile boolean originKeepaliveSentInRun = false;

    /** Must be called with teleportLock held. Clears active recording/replay buffers and increments epochs. */
    private static void clearTeleportBuffersLocked() {
        teleportAbortEpoch.incrementAndGet();
        teleportRecordEpoch.incrementAndGet();
        pendingReplayCount.set(0);
        pendingReplayTail.clear();
        teleportReplaying = false;
        teleportQueue.clear();
        telOriginAnchor = null;
        lastOriginPulseMs = 0L;
        originKeepaliveSentInRun = false;
    }

    /** Must be called with teleportLock held before starting a new recording; aborts any lingering prior replay cleanly. */
    private static boolean prepareTeleportRecordingLocked() {
        boolean aborted = teleportReplaying || pendingReplayCount.get() > 0 || !teleportQueue.isEmpty();
        clearTeleportBuffersLocked();
        return aborted;
    }

    /** Must be called with teleportLock held. Returns origin anchor if a periodic keepalive pulse is due. */
    private static TelPkt recordTeleport(byte[] payload, int srcIp, int srcPrt, int dstIp, int dstPrt) {
        long now = System.currentTimeMillis();
        if (teleportQueue.size() >= TELEPORT_RECORD_MAX) {
            // Preserve the very first origin hop while trimming excess older middle frames
            TelPkt first = teleportQueue.poll();
            int toDrop = TELEPORT_RECORD_MAX / 8;
            for (int i = 0; i < toDrop; i++) {
                if (teleportQueue.poll() == null) break;
            }
            if (first != null) {
                java.util.List<TelPkt> rest = drainTeleportQueue();
                teleportQueue.offer(first);
                for (int i = 0; i < rest.size(); i++) teleportQueue.offer(rest.get(i));
            }
            AppLogger.warn("TELEPORT", "CoreLinkService.recordTeleport",
                    "Teleport buffer reached " + TELEPORT_RECORD_MAX + " -> compacted preserving origin & tail");
        }
        TelPkt rec = new TelPkt(payload, now, srcIp, srcPrt, dstIp, dstPrt);
        teleportQueue.offer(rec);

        if (isTeleport && !teleportReplaying && pendingReplayCount.get() == 0) {
            if (telOriginAnchor == null) {
                telOriginAnchor = rec;
                lastOriginPulseMs = now;
            } else if (telOriginAnchor.dstIp == dstIp && telOriginAnchor.dstPrt == dstPrt
                    && telOriginAnchor.srcIp == srcIp && telOriginAnchor.srcPrt == srcPrt
                    && (now - lastOriginPulseMs) >= TEL_ORIGIN_KEEPALIVE_MS) {
                lastOriginPulseMs = now;
                return telOriginAnchor;
            }
        }
        return null;
    }

    private static final int TELEPORT_MAX_HOPS           = 1200;
    private static final int TELEPORT_PRESERVE_TAIL      = 12;
    private static final int TELEPORT_LOSSLESS_THRESHOLD = 54;
    private static final int TELEPORT_LONG_TARGET_HOPS   = 58;
    private static final int TELEPORT_MAX_TAIL_HOPS      = 120;
    private static final int TELEPORT_TAIL_PRESERVE      = 16;

    private static boolean isNonGameUdpPort(int port) {
        return port == 53 || port == 80 || port == 123 || port == 443
                || port == 5353 || port == 6008 || port == 7008 || port == 8001;
    }

    private static boolean isFfReliableKeyframe(TelPkt p) {
        if (p == null || p.data == null || p.data.length < 8) return false;
        int k = p.data[7] & 0xFF;
        return ((p.data[2] & 0xFF) ^ k) == 0x04;
    }

    private static boolean isFf07d1Packet(byte[] payload, int len) {
        if (payload == null || len < 10) return false;
        int k = payload[7] & 0xFF;
        return ((payload[4] & 0xFF) ^ k) == 0xD1 && ((payload[5] & 0xFF) ^ k) == 0x07;
    }

    private static boolean isKnownFfNonMovementPacket(byte[] payload, int len) {
        if (payload == null || len < 8) return false;
        int k = payload[7] & 0xFF;
        int msgType = ((((payload[5] & 0xFF) ^ k) << 8) | ((payload[4] & 0xFF) ^ k));
        if (msgType == 0x07D1) return false;
        int hi = (msgType >>> 8) & 0xFF;
        return msgType == 0x07D0 || msgType == 0x07D2 || msgType == 0x07D6
                || hi == 0x00 || hi == 0x02 || hi == 0x03 || hi == 0x06;
    }

    private static java.util.List<TelPkt> sampleEvenlyPreservingEnds(java.util.List<TelPkt> src, int maxTotal, int preserveLast) {
        java.util.List<TelPkt> out = new ArrayList<TelPkt>();
        if (src.isEmpty()) return out;
        if (src.size() <= maxTotal) { out.addAll(src); return out; }
        int keepTail = Math.min(preserveLast, Math.max(1, src.size() - 1));
        int preserveTailStart = Math.max(1, src.size() - keepTail);
        out.add(src.get(0));
        int midBudget = Math.max(0, maxTotal - 1 - (src.size() - preserveTailStart));
        int midAvailable = preserveTailStart - 1;
        if (midBudget > 0 && midAvailable > 0) {
            if (midAvailable <= midBudget) {
                for (int i = 1; i < preserveTailStart; i++) out.add(src.get(i));
            } else {
                int lastAdded = 0;
                for (int k = 1; k <= midBudget; k++) {
                    int idx = 1 + (int) Math.floor((k * (double) midAvailable) / (midBudget + 1));
                    if (idx <= lastAdded) idx = lastAdded + 1;
                    if (idx >= preserveTailStart) break;
                    out.add(src.get(idx));
                    lastAdded = idx;
                }
            }
        }
        for (int i = preserveTailStart; i < src.size(); i++) {
            TelPkt p = src.get(i);
            if (out.get(out.size() - 1) != p) out.add(p);
        }
        return out;
    }

    private static java.util.List<TelPkt> chunkHops(java.util.List<TelPkt> all, long chunkMs, boolean skipDuplicateOrigin) {
        java.util.List<TelPkt> out = new ArrayList<TelPkt>();
        if (all.isEmpty()) return out;
        int startIdx = (skipDuplicateOrigin && all.size() >= 4) ? 1 : 0;
        java.util.List<TelPkt> src = startIdx == 0 ? all : all.subList(startIdx, all.size());

        // Default tuning (chunkMs <= 50):
        // - Up to ~5.4s (54 hops): replay 100% of recorded trajectory hops verbatim.
        // - Long runs (6s+ like TEL #21): compact redundant non-keyframe 0x00 ticks while preserving
        //   all reliable 0x04 keyframes, length/state transitions, and final arrival packets verbatim
        //   so total replay burst remains well inside server anti-speedcheck margins.
        if (chunkMs <= 50L) {
            if (src.size() <= TELEPORT_LOSSLESS_THRESHOLD) {
                out.addAll(src);
                return out;
            }
            int preserveTailStart = Math.max(1, src.size() - TELEPORT_PRESERVE_TAIL);
            TelPkt lastKept = src.get(0);
            out.add(lastKept);
            long minNonKeyIntervalMs = src.size() > 110 ? 285L : 190L;
            for (int i = 1; i < preserveTailStart; i++) {
                TelPkt p = src.get(i);
                boolean keyframe = isFfReliableKeyframe(p);
                boolean lenChanged = p.data.length != lastKept.data.length;
                if (keyframe || lenChanged || (p.t - lastKept.t) >= minNonKeyIntervalMs) {
                    out.add(p);
                    lastKept = p;
                }
            }
            for (int i = preserveTailStart; i < src.size(); i++) {
                TelPkt p = src.get(i);
                if (out.get(out.size() - 1) != p) out.add(p);
            }
            if (out.size() > TELEPORT_LONG_TARGET_HOPS) {
                return sampleEvenlyPreservingEnds(out, TELEPORT_LONG_TARGET_HOPS, TELEPORT_PRESERVE_TAIL);
            }
            return out;
        }
        if (src.size() <= TELEPORT_PRESERVE_TAIL + 1) { out.addAll(src); return out; }
        // Keep origin + time-sampled trajectory, then ALWAYS preserve final arrival packets verbatim
        int preserveTailStart = Math.max(1, src.size() - TELEPORT_PRESERVE_TAIL);
        out.add(src.get(0));
        long tLast = src.get(0).t;
        for (int i = 1; i < preserveTailStart; i++) {
            TelPkt p = src.get(i);
            if (p.t - tLast >= chunkMs) {
                out.add(p);
                tLast = p.t;
            }
        }
        for (int i = preserveTailStart; i < src.size(); i++) {
            TelPkt p = src.get(i);
            if (out.get(out.size() - 1) != p) out.add(p);
        }
        if (out.size() > TELEPORT_MAX_HOPS) {
            return sampleEvenlyPreservingEnds(out, TELEPORT_MAX_HOPS, TELEPORT_PRESERVE_TAIL);
        }
        return out;
    }

    private static java.util.List<TelPkt> drainTeleportQueue() {
        java.util.List<TelPkt> all = new ArrayList<TelPkt>();
        TelPkt p;
        while ((p = teleportQueue.poll()) != null) all.add(p);
        return all;
    }

    /** Live session of the flow a hop was recorded on (re-created when it was closed in the meantime). */
    private UdpSession telSession(TelPkt hop) throws Exception {
        final String key = hop.srcIp + "_" + hop.srcPrt + "_" + hop.dstIp + "_" + hop.dstPrt;
        synchronized (udpSessions) {
            UdpSession cur = udpSessions.get(key);
            if (cur != null && !cur.socket.isClosed()) return cur;
            DatagramSocket sock = new DatagramSocket();
            protect(sock);
            sock.setSoTimeout(60000);
            sock.setReceiveBufferSize(131072);
            sock.setSendBufferSize(131072);
            final UdpSession fresh = new UdpSession(sock);
            UdpSession prev = udpSessions.put(key, fresh);
            if (prev != null) closeSocket(prev.socket);
            final FileOutputStream fo = curTunOut;
            final int fSrcIp = hop.srcIp, fSrcPrt = hop.srcPrt, fDstPrt = hop.dstPrt;
            if (fo != null) {
                submitTask(new Runnable() {
                    @Override public void run() { udpReceiveLoop(key, fresh, fSrcIp, fSrcPrt, fDstPrt, fo); }
                });
            }
            return fresh;
        }
    }

    private boolean isReplayValid(int myAbortEpoch) {
        return running && !stopped && allowTeleport && teleportAbortEpoch.get() == myAbortEpoch;
    }

    private static boolean sleepUntilNano(long targetNano) {
        long remNs = targetNano - System.nanoTime();
        if (remNs <= 0L) return true;
        long ms = remNs / 1_000_000L;
        int ns = (int) (remNs % 1_000_000L);
        try {
            if (ms > 0L || ns > 0) Thread.sleep(ms, ns);
            return true;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void sendTelHop(TelPkt hop, int myAbortEpoch) {
        final String key = hop.srcIp + "_" + hop.srcPrt + "_" + hop.dstIp + "_" + hop.dstPrt;
        for (int attempt = 0; attempt < 2; attempt++) {
            if (!isReplayValid(myAbortEpoch)) return;
            try {
                UdpSession s = telSession(hop);
                s.lastTouch = System.currentTimeMillis();
                s.socket.send(new DatagramPacket(hop.data, hop.data.length,
                        InetAddress.getByAddress(intToBytes(hop.dstIp)), hop.dstPrt));
                AppLogger.teleportReplayedHops.incrementAndGet();
                AppLogger.packetMod("TELEPORT", "CoreLinkService.sendTelHop",
                        "REPLAY HOP " + AppLogger.ipStr(hop.srcIp) + ":" + hop.srcPrt
                                + " -> " + AppLogger.ipStr(hop.dstIp) + ":" + hop.dstPrt
                                + " len=" + hop.data.length + " attempt=" + (attempt + 1)
                                + " hex=" + AppLogger.hexSnippet(hop.data, 0, hop.data.length, 10));
                return;
            } catch (Exception e) {
                if (!running || stopped || teleportAbortEpoch.get() != myAbortEpoch) return;
                Log.w(TAG, "teleport hop send: " + e.getMessage());
                AppLogger.error("TELEPORT", "CoreLinkService.sendTelHop",
                        "Replay hop failed attempt=" + (attempt + 1) + " flow=" + key, e);
                UdpSession broken = udpSessions.remove(key);
                if (broken != null) closeSocket(broken.socket);
            }
        }
    }

    private void sendOriginKeepaliveAsync(final TelPkt anchor, final int expectedRecordEpoch, final int expectedAbortEpoch) {
        if (anchor == null || !running || stopped || !allowTeleport) return;
        submitTask(new Runnable() {
            @Override public void run() {
                if (!running || stopped || !allowTeleport || !isTeleport || teleportReplaying
                        || pendingReplayCount.get() > 0
                        || teleportRecordEpoch.get() != expectedRecordEpoch
                        || teleportAbortEpoch.get() != expectedAbortEpoch) return;
                final String key = anchor.srcIp + "_" + anchor.srcPrt + "_" + anchor.dstIp + "_" + anchor.dstPrt;
                try {
                    UdpSession s = telSession(anchor);
                    s.lastTouch = System.currentTimeMillis();
                    s.socket.send(new DatagramPacket(anchor.data, anchor.data.length,
                            InetAddress.getByAddress(intToBytes(anchor.dstIp)), anchor.dstPrt));
                    originKeepaliveSentInRun = true;
                    AppLogger.packetMod("TELEPORT", "CoreLinkService.originKeepalive",
                            "ORIGIN_KEEPALIVE " + AppLogger.ipStr(anchor.srcIp) + ":" + anchor.srcPrt
                                    + " -> " + AppLogger.ipStr(anchor.dstIp) + ":" + anchor.dstPrt
                                    + " len=" + anchor.data.length);
                } catch (Exception e) {
                    if (running && !stopped && isTeleport
                            && teleportRecordEpoch.get() == expectedRecordEpoch
                            && teleportAbortEpoch.get() == expectedAbortEpoch) {
                        AppLogger.warn("TELEPORT", "CoreLinkService.originKeepalive",
                                "Keepalive failed flow=" + key + " err=" + e.getMessage());
                    }
                }
            }
        });
    }

    private void flushTeleportPackets(final int telRunNum) {
        final long chunkMs = SignalConfig.getTeleportChunkMs(this);
        final long gapMs   = SignalConfig.getTeleportGapMs(this);

        final java.util.List<TelPkt> firstPlan;
        final int recordedTotal;
        final int myAbortEpoch;
        final int myRecordEpoch;
        final ExecutorService replayExec;
        synchronized (teleportLock) {
            boolean originAlreadyPulsed = originKeepaliveSentInRun;
            telOriginAnchor = null;
            lastOriginPulseMs = 0L;
            originKeepaliveSentInRun = false;
            replayExec = teleportReplayPool;
            myAbortEpoch = teleportAbortEpoch.get();
            myRecordEpoch = teleportRecordEpoch.get();
            if (!running || stopped || !allowTeleport || teleportQueue.isEmpty() || replayExec == null) {
                AppLogger.endTeleportReplayRun(telRunNum, "CoreLinkService.flushTeleportPackets",
                        "Nothing to flush (queueEmpty=" + teleportQueue.isEmpty() + ")");
                teleportQueue.clear();
                if (pendingReplayCount.get() == 0) teleportReplaying = false;
                return;
            }
            java.util.List<TelPkt> raw = drainTeleportQueue();
            recordedTotal = raw.size();
            firstPlan = chunkHops(raw, chunkMs, originAlreadyPulsed);
            pendingReplayCount.incrementAndGet();
            teleportReplaying = true;
        }
        AppLogger.feature(telRunNum > 0 ? ("TEL #" + telRunNum) : "TELEPORT", "CoreLinkService.flushTeleportPackets",
                "Replay start recorded=" + recordedTotal + " plannedHops=" + firstPlan.size()
                        + " chunkMs=" + chunkMs + " gapMs=" + gapMs);

        try {
            replayExec.execute(new Runnable() {
                @Override public void run() {
                    boolean completedClean = false;
                    try {
                        // Precision deadline-compensated pacing:
                        // - Keep Phase 1 crisp (~0.3s..1.25s) so server speed-accumulator stays green
                        //   and fewer tail hops pile up behind combat/gloo packets.
                        final int planSize = firstPlan.size();
                        final long defaultTargetGap = planSize <= 35 ? 23L
                                : (planSize <= 58 ? 21L : Math.max(16L, 1220L / Math.max(1, planSize)));
                        final long effGap = (gapMs == SignalConfig.TELEPORT_HOP_GAP_MS_DEFAULT)
                                ? defaultTargetGap
                                : Math.max(14L, Math.min(60L, gapMs));
                        final long tailGap = Math.max(18L, Math.min(22L, effGap));
                        final long effStepNs = effGap * 1_000_000L;
                        final long tailStepNs = tailGap * 1_000_000L;

                        // Phase 1: replay the recorded trajectory ONCE in strict chronological order
                        long nextDeadlineNs = System.nanoTime();
                        for (int h = 0; h < firstPlan.size(); h++) {
                            if (!isReplayValid(myAbortEpoch)) return;
                            sendTelHop(firstPlan.get(h), myAbortEpoch);
                            if (h < firstPlan.size() - 1) {
                                nextDeadlineNs += effStepNs;
                                long nowNs = System.nanoTime();
                                if (nextDeadlineNs < nowNs - 40_000_000L) nextDeadlineNs = nowNs;
                                if (!sleepUntilNano(nextDeadlineNs)) return;
                            }
                        }

                        // Phase 2: drain handed-off tail or current run's stragglers atomically until empty,
                        // clearing teleportReplaying inside the same lock check so zero live hops are dropped.
                        int totalTail = 0;
                        long tailDeadlineNs = System.nanoTime();
                        for (int pass = 0; pass < 8; pass++) {
                            java.util.List<TelPkt> tail = new ArrayList<TelPkt>();
                            synchronized (teleportLock) {
                                if (!isReplayValid(myAbortEpoch)) return;
                                TelPkt tp;
                                while ((tp = pendingReplayTail.poll()) != null) tail.add(tp);
                                if (!isTeleport && teleportRecordEpoch.get() == myRecordEpoch) {
                                    java.util.List<TelPkt> cur = drainTeleportQueue();
                                    if (!cur.isEmpty()) tail.addAll(cur);
                                }
                                if (tail.isEmpty()) {
                                    int rem = pendingReplayCount.decrementAndGet();
                                    if (rem <= 0) {
                                        pendingReplayCount.set(0);
                                        teleportReplaying = false;
                                    }
                                    completedClean = true;
                                    AppLogger.endTeleportReplayRun(telRunNum, "CoreLinkService.flushTeleportPackets",
                                            "Replay completed tail=" + totalTail + " stragglers=0");
                                    return;
                                }
                            }
                            if (tail.size() > TELEPORT_MAX_TAIL_HOPS) {
                                tail = sampleEvenlyPreservingEnds(tail, TELEPORT_MAX_TAIL_HOPS, TELEPORT_TAIL_PRESERVE);
                            }
                            tailDeadlineNs += tailStepNs;
                            long nowNs = System.nanoTime();
                            if (tailDeadlineNs < nowNs - 40_000_000L) tailDeadlineNs = nowNs;
                            if (!sleepUntilNano(tailDeadlineNs)) return;
                            totalTail += tail.size();
                            for (int i = 0; i < tail.size(); i++) {
                                if (!isReplayValid(myAbortEpoch)) return;
                                sendTelHop(tail.get(i), myAbortEpoch);
                                if (i < tail.size() - 1) {
                                    tailDeadlineNs += tailStepNs;
                                    long curNs = System.nanoTime();
                                    if (tailDeadlineNs < curNs - 40_000_000L) tailDeadlineNs = curNs;
                                    if (!sleepUntilNano(tailDeadlineNs)) return;
                                }
                            }
                        }

                        // Safety fallback after max passes: atomically turn off interception before sending any final tail
                        java.util.List<TelPkt> stragglers = new ArrayList<TelPkt>();
                        synchronized (teleportLock) {
                            if (!isReplayValid(myAbortEpoch)) return;
                            TelPkt tp;
                            while ((tp = pendingReplayTail.poll()) != null) stragglers.add(tp);
                            if (!isTeleport && teleportRecordEpoch.get() == myRecordEpoch) {
                                java.util.List<TelPkt> cur = drainTeleportQueue();
                                if (!cur.isEmpty()) stragglers.addAll(cur);
                            }
                            int rem = pendingReplayCount.decrementAndGet();
                            if (rem <= 0) {
                                pendingReplayCount.set(0);
                                teleportReplaying = false;
                            }
                        }
                        if (!stragglers.isEmpty()) {
                            tailDeadlineNs += tailStepNs;
                            if (!sleepUntilNano(tailDeadlineNs)) return;
                        }
                        for (int i = 0; i < stragglers.size(); i++) {
                            if (!isReplayValid(myAbortEpoch)) break;
                            sendTelHop(stragglers.get(i), myAbortEpoch);
                            if (i < stragglers.size() - 1) {
                                tailDeadlineNs += tailStepNs;
                                if (!sleepUntilNano(tailDeadlineNs)) return;
                            }
                        }
                        completedClean = true;
                        AppLogger.endTeleportReplayRun(telRunNum, "CoreLinkService.flushTeleportPackets",
                                "Replay completed tail=" + totalTail + " stragglers=" + stragglers.size());
                    } catch (Exception e) {
                        if (running && !stopped && teleportAbortEpoch.get() == myAbortEpoch) {
                            Log.w(TAG, "teleport replay: " + e.getMessage());
                            AppLogger.error("TELEPORT", "CoreLinkService.flushTeleportPackets", "Replay loop error", e);
                        }
                    } finally {
                        synchronized (teleportLock) {
                            if (teleportAbortEpoch.get() == myAbortEpoch) {
                                if (!completedClean) {
                                    int rem = pendingReplayCount.decrementAndGet();
                                    if (rem <= 0) {
                                        pendingReplayCount.set(0);
                                        teleportReplaying = false;
                                    }
                                    AppLogger.endTeleportReplayRun(telRunNum, "CoreLinkService.flushTeleportPackets",
                                            "Replay interrupted/aborted");
                                }
                                if (!isTeleport && teleportRecordEpoch.get() == myRecordEpoch) {
                                    teleportQueue.clear();
                                }
                            }
                        }
                    }
                }
            });
        } catch (Throwable rejected) {
            synchronized (teleportLock) {
                if (teleportAbortEpoch.get() == myAbortEpoch) {
                    int rem = pendingReplayCount.decrementAndGet();
                    if (rem <= 0) {
                        pendingReplayCount.set(0);
                        teleportReplaying = false;
                    }
                    if (!isTeleport && teleportRecordEpoch.get() == myRecordEpoch) {
                        teleportQueue.clear();
                    }
                }
            }
            AppLogger.warn("TELEPORT", "CoreLinkService.flushTeleportPackets", "Replay executor unavailable during shutdown");
            AppLogger.endTeleportReplayRun(telRunNum, "CoreLinkService.flushTeleportPackets", "Executor unavailable");
        }
    }

    // ──────────────────────────────────────────────────────────────────────
    //  UDP — outbound handler (client → server)
    // ──────────────────────────────────────────────────────────────────────
    private void handleUdp(byte[] pkt, int len, int ihl, final FileOutputStream tunOut) {
        if (!running || stopped || curTunOut != tunOut) return;
        if (len < ihl + 8) {
            // [TEMP_LOG_START]
            AppLogger.packetDrop("PKT", "CoreLinkService.handleUdp",
                    "DROP TRUNCATED_UDP len=" + len + " ihl=" + ihl);
            // [TEMP_LOG_END]
            return;
        }
        int ipTotalLen = ((pkt[2] & 0xFF) << 8) | (pkt[3] & 0xFF);
        if (ipTotalLen > len) ipTotalLen = len;
        int dataLen    = ipTotalLen - ihl - 8;
        if (dataLen <= 0 || dataLen > 60000) {
            // [TEMP_LOG_START]
            AppLogger.packetDrop("PKT", "CoreLinkService.handleUdp",
                    "DROP INVALID_UDP_LEN dataLen=" + dataLen + " ipTotalLen=" + ipTotalLen + " len=" + len);
            // [TEMP_LOG_END]
            return;
        }

        final int srcIp  = readInt(pkt, 12);
        final int dstIp  = readInt(pkt, 16);
        final int srcPrt = readUShort(pkt, ihl);
        final int dstPrt = readUShort(pkt, ihl + 2);

        byte[] payload = new byte[dataLen];
        System.arraycopy(pkt, ihl + 8, payload, 0, dataLen);

        // DNS AAAA → immediate empty reply (only when a feature is active)
        if (isAnyFeatureActive() && dstPrt == 53 && dataLen >= 12 && isAaaaQuery(payload, dataLen)) {
            AppLogger.dnsAaaaIntercepted.incrementAndGet();
            AppLogger.packetMod("DNS", "CoreLinkService.handleUdp",
                    "INTERCEPT AAAA " + AppLogger.ipStr(srcIp) + ":" + srcPrt + " -> " + AppLogger.ipStr(dstIp) + ":53 len=" + dataLen);
            injectUdp(emptyAaaaReply(payload, dataLen), dataLen, dstIp, 53, srcIp, srcPrt, tunOut);
            return;
        }

        final boolean isGameUdp = !isNonGameUdpPort(dstPrt);

        // Auto-Freeze: detect fire packets on real game match ports (excluding voice 6008/7008 & telemetry 8001)
        if (allowFreeze && isAutoFreeze && isGameUdp) {
            boolean isGamePort = (dstPrt >= 10000 && dstPrt <= 10100)
                    || (dstPrt >= 7000 && dstPrt <= 8100)
                    || (dstPrt >= 17500 && dstPrt <= 17510)
                    || (dstPrt >= 20000 && dstPrt <= 30000);
            if (isGamePort && dataLen >= SignalConfig.FIRE_PKT_MIN && dataLen <= SignalConfig.FIRE_PKT_MAX) {
                lastFireTimestamp = System.currentTimeMillis();
                if (!isFreeze) {
                    freezeEpoch.incrementAndGet();
                    freezeDraining = false;
                    isFreeze = true;
                    AppLogger.startFeatureUse("AFRZ", "CoreLinkService.handleUdp",
                            "AutoFreeze FIRE start dst=" + AppLogger.ipStr(dstIp) + ":" + dstPrt + " payload=" + dataLen);
                }
                AppLogger.autoFreezeTriggers.incrementAndGet();
                AppLogger.feature("AFRZ", "CoreLinkService.handleUdp",
                        "AutoFreeze FIRE trigger " + AppLogger.ipStr(dstIp) + ":" + dstPrt + " payload=" + dataLen);
                mainHandler.removeCallbacks(stopFreezeTask);
                mainHandler.postDelayed(stopFreezeTask, SignalConfig.AUTO_FREEZE_TIMEOUT_MS);
            }
        }

        // Ghost: suppress outbound movement only (never drop DNS, voice, telemetry, or control ports)
        boolean isMovement = (dataLen >= 40 && dataLen <= 200);
        if (allowGhost && isGhost && isMovement && isGameUdp) {
            AppLogger.ghostDropped.incrementAndGet();
            AppLogger.packetMod("GHOST", "CoreLinkService.handleUdp",
                    "DROP OUT UDP " + AppLogger.ipStr(srcIp) + ":" + srcPrt + " -> " + AppLogger.ipStr(dstIp) + ":" + dstPrt
                            + " payload=" + dataLen + " total=" + ipTotalLen
                            + " hex=" + AppLogger.hexSnippet(payload, 0, dataLen, 10));
            return;
        }

        // Teleport: detect session XOR-invariant 0x07D1 movement frames (48..160B) while explicitly excluding
        // non-movement combat/gloo/voice/control frames (0x00xx, 0x02xx, 0x03xx, 0x06xx, 0x07D0, 0x07D2, 0x07D6).
        boolean isFf07d1 = isFf07d1Packet(payload, dataLen);
        boolean isKnownNonMove = isKnownFfNonMovementPacket(payload, dataLen);
        boolean isLegacyFfHdr = dataLen >= 8 && payload[6] == (byte) 0x87 && payload[7] == (byte) 0x87;
        boolean isLegacyFfAction = isLegacyFfHdr && (((payload[2] ^ (byte) 0x87) & 0x01) != 0);
        boolean isTeleportMovement = isFf07d1
                ? (dataLen >= 48 && dataLen <= 160 && !isLegacyFfAction)
                : (!isKnownNonMove && dataLen >= 55 && dataLen <= 160 && !isLegacyFfAction);
        if (allowTeleport && isTeleportMovement && isGameUdp) {
            TelPkt originPulse = null;
            int recEpoch = 0;
            int abEpoch = 0;
            synchronized (teleportLock) {
                if (isTeleport || teleportReplaying || pendingReplayCount.get() > 0) {
                    telDstIp = dstIp; telDstPrt = dstPrt;
                    telSrcIp = srcIp; telSrcPrt = srcPrt;
                    originPulse = recordTeleport(payload, srcIp, srcPrt, dstIp, dstPrt);
                    recEpoch = teleportRecordEpoch.get();
                    abEpoch = teleportAbortEpoch.get();
                    AppLogger.teleportRecorded.incrementAndGet();
                    AppLogger.packetMod("TELEPORT", "CoreLinkService.handleUdp",
                            "HOLD/REC OUT UDP " + AppLogger.ipStr(srcIp) + ":" + srcPrt + " -> " + AppLogger.ipStr(dstIp) + ":" + dstPrt
                                    + " payload=" + dataLen + " queueSize=" + teleportQueue.size()
                                    + " hex=" + AppLogger.hexSnippet(payload, 0, dataLen, 10));
                    if (originPulse != null) {
                        sendOriginKeepaliveAsync(originPulse, recEpoch, abEpoch);
                    }
                    return;
                }
            }
        }

        // Forward outbound packet to server (unchanged in all cases)
        final String sessionKey = srcIp + "_" + srcPrt + "_" + dstIp + "_" + dstPrt;
        UdpSession session = udpSessions.get(sessionKey);
        if (session == null || session.socket.isClosed()) {
            synchronized (udpSessions) {
                session = udpSessions.get(sessionKey);
                if (session == null || session.socket.isClosed()) {
                    try {
                        DatagramSocket sock = new DatagramSocket();
                        protect(sock); sock.setSoTimeout(60000);
                        sock.setReceiveBufferSize(131072); sock.setSendBufferSize(131072);
                        final UdpSession fs = new UdpSession(sock);
                        UdpSession prev = udpSessions.put(sessionKey, fs);
                        if (prev != null) closeSocket(prev.socket);
                        session = fs;
                        final int fSrc = srcIp, fSPt = srcPrt, fDPt = dstPrt;
                        final FileOutputStream fo = tunOut;
                        if (!submitTask(new Runnable() {
                            @Override public void run() { udpReceiveLoop(sessionKey, fs, fSrc, fSPt, fDPt, fo); }
                        })) {
                            // [TEMP_LOG_START]
                            AppLogger.error("PKT", "CoreLinkService.handleUdp",
                                    "Executor rejected UDP receive loop for " + sessionKey, null);
                            // [TEMP_LOG_END]
                            udpSessions.remove(sessionKey, fs);
                            closeSocket(sock);
                            return;
                        }
                    } catch (Exception e) {
                        Log.w(TAG, "udp create: " + e.getMessage());
                        AppLogger.error("PKT", "CoreLinkService.handleUdp",
                                "UDP socket create failed " + AppLogger.ipStr(dstIp) + ":" + dstPrt, e);
                        return;
                    }
                }
            }
        }

        try {
            if (session != null && !session.socket.isClosed()) {
                session.lastTouch = System.currentTimeMillis();
                session.socket.send(new DatagramPacket(
                    payload, dataLen,
                    InetAddress.getByAddress(intToBytes(dstIp)), dstPrt));
                AppLogger.udpOutPass.incrementAndGet();
                // [TEMP_LOG_START]
                String extraHex = (isGameUdp && dataLen != 24)
                        ? (" hex=" + AppLogger.hexSnippet(payload, 0, dataLen, 8))
                        : "";
                AppLogger.packetPass("PKT", "CoreLinkService.handleUdp",
                        "OUT UDP " + AppLogger.ipStr(srcIp) + ":" + srcPrt + " -> " + AppLogger.ipStr(dstIp) + ":" + dstPrt
                                + " payload=" + dataLen + " total=" + ipTotalLen + extraHex);
                // [TEMP_LOG_END]
            }
        } catch (Exception e) {
            Log.w(TAG, "udp send: " + e.getMessage());
            AppLogger.error("PKT", "CoreLinkService.handleUdp",
                    "UDP send failed " + AppLogger.ipStr(dstIp) + ":" + dstPrt + " len=" + dataLen, e);
        }
    }

    // ──────────────────────────────────────────────────────────────────────
    //  UDP receive loop — inbound: server → client
    // ──────────────────────────────────────────────────────────────────────
    private void udpReceiveLoop(String sessionKey, UdpSession sess, int srcIp, int srcPrt, int dstPrt, FileOutputStream tunOut) {
        byte[] buf = new byte[65535];
        try {
            while (running && !stopped && curTunOut == tunOut && !sess.socket.isClosed()) {
                DatagramPacket rp = new DatagramPacket(buf, buf.length);
                try {
                    sess.socket.receive(rp);
                } catch (java.net.SocketTimeoutException ste) {
                    return;
                } catch (Exception e) {
                    // [TEMP_LOG_START]
                    if (running && !stopped && curTunOut == tunOut && !sess.socket.isClosed()) {
                        AppLogger.warn("PKT", "CoreLinkService.udpReceiveLoop",
                                "UDP receive closed/err flow=" + sessionKey + " msg=" + e.getMessage());
                    }
                    // [TEMP_LOG_END]
                    return;
                }
                int n = rp.getLength();
                if (n <= 0) continue;

                sess.lastTouch = System.currentTimeMillis();
                byte[] addr = rp.getAddress().getAddress();
                if (addr.length != 4) continue;
                int remoteIp = readInt(addr, 0);

                boolean isGameUdp = !isNonGameUdpPort(dstPrt);
                boolean steadyStream = false;
                if (allowFreeze && isGameUdp && (isFreeze || isAutoFreeze || freezeDraining || !freezeBuf.isEmpty())) {
                    boolean heldByFreeze = false;
                    synchronized (freezeDrainLock) {
                        boolean observed = observeInboundSize(n);
                        steadyStream = observed && (isFreeze || isAutoFreeze);
                        if (isFreeze && steadyStream) {
                            int total = 28 + n;
                            byte[] ipPkt = new byte[total];
                            buildUdpIpPacket(ipPkt, rp.getData(), n,
                                    remoteIp, dstPrt, srcIp, srcPrt);
                            while (freezeBufSize.get() >= FREEZE_BUF_MAX) {
                                if (freezeBuf.poll() != null) {
                                    if (freezeBufSize.decrementAndGet() < 0) freezeBufSize.set(0);
                                    AppLogger.freezeOverflow.incrementAndGet();
                                    AppLogger.warn("FREEZE", "CoreLinkService.udpReceiveLoop",
                                            "Freeze buffer full (" + FREEZE_BUF_MAX + "), dropped oldest pkt");
                                } else {
                                    break;
                                }
                            }
                            freezeBuf.offer(ipPkt);
                            int curBuf = freezeBufSize.incrementAndGet();
                            AppLogger.freezeHeld.incrementAndGet();
                            AppLogger.packetMod("FREEZE", "CoreLinkService.udpReceiveLoop",
                                    "HOLD IN UDP " + AppLogger.ipStr(remoteIp) + ":" + dstPrt + " -> " + AppLogger.ipStr(srcIp) + ":" + srcPrt
                                            + " payload=" + n + " steady=true buf=" + curBuf + "/" + FREEZE_BUF_MAX);
                            heldByFreeze = true;
                        } else if (!isFreeze && (freezeDraining || !freezeBuf.isEmpty())) {
                            drainFreezeBufLocked(tunOut);
                        }
                    }
                    if (heldByFreeze) continue;
                }

                // [TEMP_LOG_START]
                if (isTeleport && isGameUdp && n >= 300) {
                    AppLogger.event("TELEPORT", "CoreLinkService.udpReceiveLoop",
                            "Large inbound sync packet during TEL n=" + n
                                    + " from=" + AppLogger.ipStr(remoteIp) + ":" + dstPrt
                                    + " hex=" + AppLogger.hexSnippet(rp.getData(), 0, n, 10));
                }
                // [TEMP_LOG_END]

                AppLogger.udpInPass.incrementAndGet();
                AppLogger.packetPass("PKT", "CoreLinkService.udpReceiveLoop",
                        "IN UDP " + AppLogger.ipStr(remoteIp) + ":" + dstPrt + " -> " + AppLogger.ipStr(srcIp) + ":" + srcPrt
                                + " payload=" + n + " total=" + (28 + n) + " steady=" + steadyStream);
                injectUdp(rp.getData(), n, remoteIp, dstPrt, srcIp, srcPrt, tunOut);
            }
        } catch (Exception e) {
            if (running && !stopped && curTunOut == tunOut) {
                AppLogger.error("PKT", "CoreLinkService.udpReceiveLoop", "Receive loop error", e);
            }
        } finally {
            if (sessionKey != null) udpSessions.remove(sessionKey, sess);
            closeSocket(sess.socket);
        }
    }

    // ──────────────────────────────────────────────────────────────────────
    //  Packet helpers
    // ──────────────────────────────────────────────────────────────────────
    private static void buildUdpIpPacket(byte[] out, byte[] data, int dataLen,
                                          int srcIp, int srcPrt, int dstIp, int dstPrt) {
        int total = 28 + dataLen;
        out[0] = 0x45; out[1] = 0x00;
        writeShort(out, 2, total); writeShort(out, 4, 0);
        out[6] = 0x40; out[7] = 0x00; out[8] = 64; out[9] = 17;
        writeInt(out, 12, srcIp); writeInt(out, 16, dstIp);
        int ic = 0;
        for (int i = 0; i < 20; i += 2) ic += ((out[i] & 0xFF) << 8) | (out[i+1] & 0xFF);
        while ((ic >> 16) != 0) ic = (ic & 0xFFFF) + (ic >> 16);
        ic = ~ic & 0xFFFF;
        out[10] = (byte)(ic >> 8); out[11] = (byte)(ic & 0xFF);
        writeShort(out, 20, srcPrt); writeShort(out, 22, dstPrt);
        int udpLen = 8 + dataLen;
        out[24] = (byte)(udpLen >> 8); out[25] = (byte)(udpLen & 0xFF);
        out[26] = 0; out[27] = 0;
        System.arraycopy(data, 0, out, 28, dataLen);
    }

    private void injectUdp(byte[] data, int dataLen, int srcIp, int srcPrt,
                            int dstIp, int dstPrt, FileOutputStream tunOut) {
        if (!running || stopped || tunOut == null || curTunOut != tunOut) return;
        int total = 28 + dataLen;
        byte[] pkt = new byte[total];
        buildUdpIpPacket(pkt, data, dataLen, srcIp, srcPrt, dstIp, dstPrt);
        synchronized (tunOut) {
            if (!running || stopped || curTunOut != tunOut) return;
            try { tunOut.write(pkt, 0, total); }
            catch (Exception e) {
                if (running && !stopped && curTunOut == tunOut) {
                    Log.w(TAG, "injectUdp: " + e.getMessage());
                    AppLogger.error("PKT", "CoreLinkService.injectUdp", "tunOut.write failed total=" + total, e);
                }
            }
        }
    }

    // ──────────────────────────────────────────────────────────────────────
    //  DNS helpers
    // ──────────────────────────────────────────────────────────────────────
    private boolean isAaaaQuery(byte[] d, int len) {
        if ((d[2] & 0x80) != 0) return false;
        if (((d[4] & 0xFF) << 8 | (d[5] & 0xFF)) < 1) return false;
        int pos = 12;
        while (pos < len) {
            int l = d[pos] & 0xFF;
            if (l == 0)             { pos++; break; }
            if ((l & 0xC0) == 0xC0) { pos += 2; break; }
            pos += 1 + l;
        }
        if (pos + 4 > len) return false;
        return ((d[pos] & 0xFF) << 8 | (d[pos+1] & 0xFF)) == 28;
    }

    private byte[] emptyAaaaReply(byte[] query, int len) {
        byte[] reply = new byte[len];
        System.arraycopy(query, 0, reply, 0, len);
        reply[2] = (byte)0x81; reply[3] = (byte)0x80;
        reply[6] = reply[7] = reply[8] = reply[9] = reply[10] = reply[11] = 0;
        return reply;
    }

    // ──────────────────────────────────────────────────────────────────────
    //  System DNS
    // ──────────────────────────────────────────────────────────────────────
    private List<String> resolveSystemDns() {
        List<String> dns = new ArrayList<>();
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null && Build.VERSION.SDK_INT >= 23) {
                Network net = cm.getActiveNetwork();
                if (net != null) {
                    LinkProperties lp = cm.getLinkProperties(net);
                    if (lp != null)
                        for (InetAddress a : lp.getDnsServers()) {
                            String ip = a.getHostAddress();
                            if (ip != null && !ip.contains(":") && !a.isLoopbackAddress()) dns.add(ip);
                        }
                }
            }
        } catch (Exception ignored) {}
        if (!dns.contains(SignalConfig.DNS_PRIMARY)) dns.add(SignalConfig.DNS_PRIMARY);
        if (!dns.contains(SignalConfig.DNS_SECONDARY)) dns.add(SignalConfig.DNS_SECONDARY);
        return dns;
    }

    // ──────────────────────────────────────────────────────────────────────
    //  Teardown / notification / helpers
    // ──────────────────────────────────────────────────────────────────────
    private void teardownTunnel() {
        boolean hadTun = tunFd != null || curTunOut != null || !udpSessions.isEmpty() || !tcpRelays.isEmpty();
        curTunOut = null;
        for (UdpSession s : udpSessions.values()) closeSocket(s.socket);
        udpSessions.clear();
        for (TcpRelay r : tcpRelays.values()) r.kill();
        tcpRelays.clear();
        if (tunFd != null) { try { tunFd.close(); } catch (Exception ignored) {} tunFd = null; }
        activeTunAddress = "";
        activeDnsList = "";
        if (hadTun) {
            LicenseManager.onNetworkTransition("TUN_DOWN");
            AppLogger.event("VPN", "CoreLinkService.teardownTunnel", "Tunnel torn down");
        }
    }

    private void startForegroundNotification() {
        String ch = getString(R.string.ch_vpn);
        String chName = getString(R.string.ch_vpn_name);
        String title = getString(R.string.notif_vpn_title);
        String text = getString(R.string.notif_vpn_text);
        Notification notif;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(
                new NotificationChannel(ch, chName, NotificationManager.IMPORTANCE_LOW));
            notif = new Notification.Builder(this, ch)
                .setContentTitle(title).setContentText(text)
                .setSmallIcon(android.R.drawable.ic_lock_lock).build();
        } else {
            notif = new Notification.Builder(this)
                .setContentTitle(title).setContentText(text)
                .setSmallIcon(android.R.drawable.ic_lock_lock).build();
        }
        startForeground(NOTIF_ID, notif);
    }

    private static int readInt(byte[] b, int o) {
        return ((b[o]&0xFF)<<24)|((b[o+1]&0xFF)<<16)|((b[o+2]&0xFF)<<8)|(b[o+3]&0xFF);
    }
    private static int readUShort(byte[] b, int o) { return ((b[o]&0xFF)<<8)|(b[o+1]&0xFF); }
    private static void writeInt(byte[] b, int o, int v) {
        b[o]=(byte)(v>>24); b[o+1]=(byte)(v>>16); b[o+2]=(byte)(v>>8); b[o+3]=(byte)v;
    }
    private static void writeShort(byte[] b, int o, int v) { b[o]=(byte)(v>>8); b[o+1]=(byte)(v&0xFF); }
    private static byte[] intToBytes(int v) {
        return new byte[]{ (byte)(v>>24),(byte)(v>>16),(byte)(v>>8),(byte)v };
    }
    private static void closeSocket(DatagramSocket s) { try { if(s!=null) s.close(); } catch(Exception ignored){} }
    private static void safeClose(java.io.Closeable c) { try { if(c!=null) c.close(); } catch(Exception ignored){} }
}
