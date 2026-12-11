package com.signal.network.pro;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * LicenseManager — الربط مع سيرفر التحكم الجديد (Drandi-TN Control Server).
 *
 * نقاط النهاية المستخدمة (كلها من التطبيق، بدون أي صلاحية Admin):
 *   POST /api/app/verify        — نبضة كل ثانية: appEnabled / lockEnabled / updateEnabled / updateUrl / updateButtonText
 *   POST /api/app/validate-key  — التحقق من المفتاح: {ok, expiresAt} أو {ok:false, reason}
 *   POST /api/app/timer         — الوقت المتبقي للمفتاح (remaining بالثواني، null = مفتاح دائم)
 *   GET  /api/health            — فحص حياة خفيف بلا جسم (يستعمله ServerGuard)
 *
 * السيرفر هو مصدر الحقيقة. أي ردّ غير صالح من السيرفر لا يُفسَّر أبداً على أنه "مسموح".
 */
public final class LicenseManager {

    public enum State {
        VALID,
        INVALID,
        BLOCKED,
        APP_DISABLED,
        FORCE_UPDATE,
        CODE_ENTRY_DISABLED,
        NETWORK_ERROR,
        UNKNOWN
    }

    // ── نتيجة التحقق ──────────────────────────────────────────────────────
    public static final class Result {
        public final State   state;
        public final boolean codeEntryEnabled;
        public final boolean challengeEnabled;
        public final String  reason;
        public final String  challenge;
        public final boolean isActive;
        public final long    sequence;
        public boolean stopUpdate = false;

        Result(State state, boolean codeEntryEnabled, boolean challengeEnabled,
               String reason, String challenge, boolean isActive, long sequence) {
            this.state              = state;
            this.codeEntryEnabled   = codeEntryEnabled;
            this.challengeEnabled   = challengeEnabled;
            this.reason             = reason;
            this.challenge          = challenge;
            this.isActive           = isActive;
            this.sequence           = sequence;
        }

        public boolean isNetworkError() { return state == State.NETWORK_ERROR; }
        public boolean isValid()        { return state == State.VALID; }
        public boolean isBlocked()      { return state == State.BLOCKED; }
    }

    // ── نتيجة نبضة القلب ─────────────────────────────────────────────────
    public static final class Beat {
        public final boolean ok, forceClose;
        public final long    intervalMs;
        Beat(boolean ok, boolean forceClose, long intervalMs) {
            this.ok = ok; this.forceClose = forceClose; this.intervalMs = intervalMs;
        }
    }

    // ── نتيجة الوقت المتبقي ───────────────────────────────────────────────
    public static final class Remaining {
        public final boolean unlimited, expired, keyActive;
        public final long    expiryLocalMs;
        Remaining(boolean unlimited, boolean expired, boolean keyActive, long expiryLocalMs) {
            this.unlimited = unlimited; this.expired = expired;
            this.keyActive = keyActive; this.expiryLocalMs = expiryLocalMs;
        }
    }

    // ── Thread pool مشترك ────────────────────────────────────────────────
    private static final ExecutorService IO = Executors.newCachedThreadPool(new ThreadFactory() {
        @Override public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "drandi-io");
            t.setDaemon(true);
            return t;
        }
    });

    static {
        try {
            System.setProperty("http.maxConnections",    "24");
            System.setProperty("http.keepAlive",         "true");
            System.setProperty("http.keepAliveDuration", "300000");
        } catch (Throwable ignored) {}
    }

    private static long sequenceCounter = 0L;
    private static synchronized long nextSequence() { return ++sequenceCounter; }

    private LicenseManager() {}

    // ════════════════════════════════════════════════════════════════════════
    //  /api/app/verify — طلب مشترك: طلب واحد فقط للسيرفر مهما كثر المستدعون
    // ════════════════════════════════════════════════════════════════════════
    private static final Object VF_LOCK = new Object();
    private static HttpResult vfCache = null;
    private static long vfAt = 0L;
    private static long vfFailAt = 0L;
    private static volatile long vfInvalidatedAt = 0L;
    private static volatile long forceConnectionCloseUntil = 0L;
    private static final long VF_TTL_MS = 800L;
    private static final long VF_FAIL_TTL_MS = 800L;
    /** آخر لحظة ردّ فيها السيرفر ردّاً سليماً على /verify (elapsedRealtime). */
    private static volatile long lastOkAt = 0L;
    // [TEMP_LOG_START]
    private static volatile String lastVerifySnapshot = "";
    private static volatile String lastTimerSnapshot = "";
    // [TEMP_LOG_END]

    /** Called when VPN TUN goes UP or tears down so pooled keep-alive sockets don't hang waiting for read timeout. */
    public static void onNetworkTransition(String reason) {
        long now = SystemClock.elapsedRealtime();
        forceConnectionCloseUntil = now + 6000L;
        vfInvalidatedAt = now;
        // [TEMP_LOG_START]
        AppLogger.event("NET", "LicenseManager.onNetworkTransition",
                "Network transition (" + reason + ") -> forcing fresh sockets for 6s");
        // [TEMP_LOG_END]
    }

    /** هل ردّ السيرفر ردّاً سليماً خلال آخر ms؟ (يوفّر على ServerGuard طلب فحص إضافي) */
    public static boolean answeredWithin(long ms) {
        long at = lastOkAt;
        return at != 0L && SystemClock.elapsedRealtime() - at <= ms;
    }

    private static HttpResult sharedVerify(Context context) throws Exception {
        synchronized (VF_LOCK) {
            long now = SystemClock.elapsedRealtime();
            if (vfCache != null && vfAt != 0L && vfAt > vfInvalidatedAt && now - vfAt < VF_TTL_MS) return vfCache;
            if (vfCache == null && vfFailAt != 0L && vfFailAt > vfInvalidatedAt && now - vfFailAt < VF_FAIL_TTL_MS) return null;
            JSONObject req = new JSONObject();
            req.put("deviceId", getDeviceId(context));
            req.put("deviceName", getDeviceName(context));
            HttpResult r = null;
            try {
                r = postJson(SignalConfig.SERVER_BASE_URL + SignalConfig.API_VERIFY, req,
                        SignalConfig.NETWORK_TIMEOUT_MS, SignalConfig.NETWORK_TIMEOUT_MS);
                vfCache = r;
                vfAt = SystemClock.elapsedRealtime();
                vfFailAt = 0L;
                return r;
            } catch (Exception e) {
                vfCache = null;
                vfAt = 0L;
                vfFailAt = SystemClock.elapsedRealtime();
                throw e;
            }
        }
    }

    /**
     * يطبّق ردّ /verify: appEnabled / lockEnabled / updateEnabled فوراً.
     * ردّ غير مفهوم (404 / 5xx / ليس JSON السيرفر) يُحتسب شذوذاً: مرتان متتاليتان = إغلاق التطبيق.
     */
    private static State handleVerifyReply(Context context, HttpResult http) {
        try {
            if (http == null) return State.NETWORK_ERROR;
            JSONObject r = parseJson(http.body);
            if (r == null || !r.has("ok")) {
                AppLogger.warn("NET", "LicenseManager.handleVerifyReply",
                        "Invalid verify reply code=" + http.code + " body=" + snippet(http.body));
                if (http.code == 404 || http.code >= 500 || (r == null && http.code >= 200 && http.code < 300)) {
                    ServerGuard.noteInfo(false, "HTTP " + http.code + " " + snippet(http.body));
                }
                return State.NETWORK_ERROR;
            }
            if (!r.optBoolean("ok", false)) {
                // السيرفر ردّ ردّاً مفهوماً برفض صريح
                ServerGuard.noteInfo(true);
                String reason = r.optString("reason", "").trim().toUpperCase(Locale.US);
                AppLogger.warn("AUTH", "LicenseManager.handleVerifyReply", "Verify rejected reason=" + reason);
                if ("DEVICE_BANNED".equals(reason)) {
                    RemoteControl.setBanned(context, true);
                    return State.BLOCKED;
                }
                if ("APP_OFF".equals(reason)) {
                    SignalConfig.saveLastAppActive(context, false);
                    ServerGuard.killApp(context, "app_off");
                    return State.APP_DISABLED;
                }
                return State.NETWORK_ERROR;
            }
            if (!r.has("appEnabled")) {
                AppLogger.warn("NET", "LicenseManager.handleVerifyReply", "Missing appEnabled field: " + snippet(http.body));
                ServerGuard.noteInfo(false, "no appEnabled field: " + snippet(http.body));
                return State.NETWORK_ERROR;
            }
            ServerGuard.noteInfo(true);
            lastOkAt = SystemClock.elapsedRealtime();

            // الحظر: السيرفر يرسل banned=true (أو reason=DEVICE_BANNED) → شاشة الحظر فوراً؛ banned=false → فك الحظر
            if (r.has("banned")) {
                boolean banned = r.optBoolean("banned", false);
                if (banned) { RemoteControl.setBanned(context, true); return State.BLOCKED; }
                if (RemoteControl.isBanned()) RemoteControl.setBanned(context, false);
            }

            boolean appEnabled    = r.optBoolean("appEnabled", true);
            boolean lockEnabled   = r.optBoolean("lockEnabled", true);
            boolean updateEnabled = r.optBoolean("updateEnabled", false);
            String url = cleanString(r.optString("updateUrl", ""));
            String btn = cleanString(r.optString("updateButtonText", ""));

            if (SignalConfig.getLastAppActive(context) != appEnabled) SignalConfig.saveLastAppActive(context, appEnabled);
            ServerGuard.reportGlobalCode(context, lockEnabled);        // lockEnabled = شاشة المفتاح
            RemoteControl.reportUpdate(context, updateEnabled, url, btn, "");

            // أمر إيقاف صريح من لوحة التحكم (appEnabled=false) = إغلاق حقيقي. تعذّر الوصول للسيرفر لا يغلق شيئاً.
            if (!appEnabled) {
                ServerGuard.killApp(context, "app_off");
                return State.APP_DISABLED;
            }
            // [TEMP_LOG_START]
            String snap = "app=" + appEnabled + " lock=" + lockEnabled + " upd=" + updateEnabled + " banned=" + r.optBoolean("banned", false);
            if (!snap.equals(lastVerifySnapshot)) {
                lastVerifySnapshot = snap;
                AppLogger.event("NET", "LicenseManager.handleVerifyReply", "Server state changed -> " + snap);
            }
            // [TEMP_LOG_END]
            return lockEnabled ? State.VALID : State.CODE_ENTRY_DISABLED;
        } catch (Throwable t) {
            AppLogger.error("NET", "LicenseManager.handleVerifyReply", "Verify reply parse error", t);
            return State.NETWORK_ERROR;
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    //  1. checkStatus  ──  POST /api/app/verify
    // ════════════════════════════════════════════════════════════════════════
    public static Result checkStatus(Context context) {
        try {
            if (!hasInternet(context)) return networkError(context);
            State s = handleVerifyReply(context, sharedVerify(context));
            switch (s) {
                case APP_DISABLED:
                    return makeResult(State.APP_DISABLED, false, false, "app_disabled", null, false);
                case BLOCKED:
                    return makeResult(State.BLOCKED, true, false, "banned", null, false);
                case CODE_ENTRY_DISABLED:
                    return makeResult(State.CODE_ENTRY_DISABLED, false, false, null, null, true);
                case VALID:
                    return makeResult(State.VALID, true, false, null, null, true);
                default:
                    return networkError(context);
            }
        } catch (java.io.IOException ioe) {
            AppLogger.warn("NET", "LicenseManager.checkStatus", "checkStatus network timeout/error: " + ioe.getMessage());
            return networkError(context);
        } catch (Throwable t) {
            AppLogger.error("NET", "LicenseManager.checkStatus", "checkStatus request failed", t);
            return networkError(context);
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    //  2. verify  ──  POST /api/app/validate-key
    // ════════════════════════════════════════════════════════════════════════
    public static Result verify(Context context, String licenseKey) {
        try {
            if (licenseKey == null || licenseKey.trim().isEmpty()) {
                return makeResult(State.INVALID, true, false, "empty_key", null, false);
            }
            if (!hasInternet(context)) return networkError(context);

            JSONObject req = new JSONObject();
            req.put("key", licenseKey.trim());
            req.put("deviceId", getDeviceId(context));
            req.put("deviceName", getDeviceName(context));

            HttpResult http = postJson(SignalConfig.SERVER_BASE_URL + SignalConfig.API_VALIDATE_KEY, req,
                    SignalConfig.NETWORK_TIMEOUT_MS, SignalConfig.NETWORK_TIMEOUT_MS);
            if (http == null) return networkError(context);

            // الرفض يأتي أحياناً مع كود 4xx لكن بجسم JSON صريح — الجسم هو الحَكَم
            JSONObject r = parseJson(http.body);
            if (r == null || !r.has("ok")) {
                // [TEMP_LOG_START]
                AppLogger.warn("AUTH", "LicenseManager.verify",
                        "Invalid /validate-key reply code=" + http.code + " body=" + snippet(http.body));
                // [TEMP_LOG_END]
                return networkError(context);
            }

            if (r.optBoolean("ok", false)) {
                if (RemoteControl.isBanned()) RemoteControl.setBanned(context, false);
                // انتهاء المفتاح (إن وُجد) — TimerSync يصحّحه من /api/app/timer خلال ثانية
                long parsedExp = 0L;
                if (r.has("expiresAt") && !r.isNull("expiresAt")) {
                    long exp = parseIsoUtc(r.optString("expiresAt", ""));
                    parsedExp = exp;
                    if (exp > System.currentTimeMillis()) SignalConfig.saveServerTimer(context, true, exp);
                } else {
                    SignalConfig.saveServerTimer(context, false, 0L);
                }
                // [TEMP_LOG_START]
                AppLogger.event("AUTH", "LicenseManager.verify",
                        "validate-key VALID keyLen=" + licenseKey.trim().length() + " hasExpiry=" + (parsedExp > 0L));
                // [TEMP_LOG_END]
                return makeResult(State.VALID, true, false, null, null, true);
            }

            String reason = r.optString("reason", "").trim().toUpperCase(Locale.US);
            // [TEMP_LOG_START]
            AppLogger.warn("AUTH", "LicenseManager.verify",
                    "validate-key REJECTED code=" + http.code + " reason=" + reason + " keyLen=" + licenseKey.trim().length());
            // [TEMP_LOG_END]
            if ("DEVICE_BANNED".equals(reason)) {
                RemoteControl.setBanned(context, true);
                return makeResult(State.BLOCKED, true, false, "banned", null, false);
            }
            if ("APP_OFF".equals(reason)) {
                SignalConfig.saveLastAppActive(context, false);
                ServerGuard.killApp(context, "app_off");
                return makeResult(State.APP_DISABLED, false, false, "app_disabled", null, false);
            }
            if ("KEY_FULL".equals(reason)) {
                return makeResult(State.INVALID, true, false, "key_max_users", null, false);
            }
            // KEY_NOT_FOUND / KEY_DISABLED / KEY_EXPIRED / MISSING / أي سبب آخر = المفتاح غير صالح
            return makeResult(State.INVALID, true, false,
                    reason.isEmpty() ? "invalid_key" : reason.toLowerCase(Locale.US), null, false);

        } catch (java.io.IOException ioe) {
            AppLogger.warn("AUTH", "LicenseManager.verify", "validate-key network timeout/error: " + ioe.getMessage());
            return networkError(context);
        } catch (Throwable t) {
            AppLogger.error("AUTH", "LicenseManager.verify", "validate-key request failed", t);
            return networkError(context);
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    //  3. heartbeat  ──  POST /api/app/verify (كل ثانية)
    // ════════════════════════════════════════════════════════════════════════
    public static Beat heartbeat(Context context, String unused) {
        try {
            if (!hasInternet(context)) return new Beat(false, false, 1000L);
            State s = handleVerifyReply(context, sharedVerify(context));
            return new Beat(s != State.NETWORK_ERROR, s == State.APP_DISABLED, 1000L);
        } catch (Throwable t) {
            AppLogger.warn("NET", "LicenseManager.heartbeat", "Heartbeat error: " + t.getMessage());
            return new Beat(false, false, 1000L);
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    //  4. remainingTime  ──  POST /api/app/timer
    // ════════════════════════════════════════════════════════════════════════
    /** null = لم يصل ردّ صالح (لا يُغيَّر العدّاد). */
    public static Remaining remainingTime(Context context, String licenseKey) {
        try {
            if (!hasInternet(context)) return null;
            JSONObject req = new JSONObject();
            req.put("deviceId", getDeviceId(context));
            req.put("deviceName", getDeviceName(context));
            HttpResult http = postJson(SignalConfig.SERVER_BASE_URL + SignalConfig.API_TIMER, req,
                    SignalConfig.NETWORK_TIMEOUT_MS, SignalConfig.NETWORK_TIMEOUT_MS);
            if (http == null) return null;
            JSONObject r = parseJson(http.body);
            if (r != null && ("DEVICE_BANNED".equalsIgnoreCase(r.optString("reason", "")) || r.optBoolean("banned", false))) {
                RemoteControl.setBanned(context, true);
                return null;
            }
            if (r == null || !r.optBoolean("ok", false)) {
                // [TEMP_LOG_START]
                AppLogger.warn("NET", "LicenseManager.remainingTime",
                        "Invalid /timer reply code=" + http.code + " body=" + snippet(http.body));
                // [TEMP_LOG_END]
                return null;
            }

            JSONObject st = r.optJSONObject("state");
            if (st == null) {
                // [TEMP_LOG_START]
                if (!"unlimited_no_state".equals(lastTimerSnapshot)) {
                    lastTimerSnapshot = "unlimited_no_state";
                    AppLogger.event("NET", "LicenseManager.remainingTime", "Timer state=null (unlimited)");
                }
                // [TEMP_LOG_END]
                return new Remaining(true, false, true, 0L);          // لا مؤقت لهذا الجهاز
            }
            boolean expired = st.optBoolean("expired", false);
            if (st.isNull("remaining") || !st.has("remaining")) {
                // [TEMP_LOG_START]
                String tSnap = expired ? "expired_null" : "unlimited";
                if (!tSnap.equals(lastTimerSnapshot)) {
                    lastTimerSnapshot = tSnap;
                    AppLogger.event("NET", "LicenseManager.remainingTime", "Timer mode=" + tSnap);
                }
                // [TEMP_LOG_END]
                return expired ? new Remaining(false, true, false, System.currentTimeMillis())
                               : new Remaining(true, false, true, 0L);             // null = مفتاح دائم
            }
            long secs = st.optLong("remaining", 0L);
            // [TEMP_LOG_START]
            String tSnap = expired ? "expired" : (secs <= 0L ? "zero" : "active");
            if (!tSnap.equals(lastTimerSnapshot)) {
                lastTimerSnapshot = tSnap;
                AppLogger.event("NET", "LicenseManager.remainingTime",
                        "Timer mode=" + tSnap + " remainingSecs=" + secs + " expired=" + expired);
            }
            // [TEMP_LOG_END]
            if (expired || secs <= 0L) return new Remaining(false, true, false, System.currentTimeMillis());
            return new Remaining(false, false, true, System.currentTimeMillis() + secs * 1000L);
        } catch (java.io.IOException ioe) {
            // [TEMP_LOG_START]
            AppLogger.warn("NET", "LicenseManager.remainingTime", "Timer request timeout/IO error: " + ioe.getMessage());
            // [TEMP_LOG_END]
            return null;
        } catch (Throwable t) {
            // [TEMP_LOG_START]
            AppLogger.error("NET", "LicenseManager.remainingTime", "Timer request unexpected failure", t);
            // [TEMP_LOG_END]
            return null;
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    //  5. verifyAsync
    // ════════════════════════════════════════════════════════════════════════
    public static java.util.concurrent.Future<Result> verifyAsync(final Context context, final String key) {
        return IO.submit(new java.util.concurrent.Callable<Result>() {
            @Override public Result call() { return verify(context, key); }
        });
    }

    // ════════════════════════════════════════════════════════════════════════
    //  مساعدات داخلية
    // ════════════════════════════════════════════════════════════════════════
    /** أول 80 حرفاً من جسم الردّ (سطر واحد) لعرضها في رسالة سبب الإغلاق. */
    private static String snippet(String body) {
        if (body == null) return "";
        String b = body.replace('\n', ' ').replace('\r', ' ').trim();
        return b.length() > 80 ? b.substring(0, 80) : b;
    }

    private static String cleanString(String s) {
        if (s == null) return "";
        s = s.trim();
        return "null".equalsIgnoreCase(s) ? "" : s;
    }

    private static JSONObject parseJson(String body) {
        try {
            if (body == null) return null;
            String b = body.trim();
            if (!b.startsWith("{")) return null;
            return new JSONObject(b);
        } catch (Throwable t) { return null; }
    }

    /** ISO-8601 بتوقيت UTC (…Z). يرجع 0 عند الفشل. */
    private static long parseIsoUtc(String s) {
        if (s == null) return 0L;
        s = s.trim();
        if (s.isEmpty()) return 0L;
        String[] patterns = new String[]{"yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", "yyyy-MM-dd'T'HH:mm:ss'Z'"};
        for (String p : patterns) {
            try {
                SimpleDateFormat f = new SimpleDateFormat(p, Locale.US);
                f.setTimeZone(TimeZone.getTimeZone("UTC"));
                Date d = f.parse(s);
                if (d != null) return d.getTime();
            } catch (Throwable ignored) {}
        }
        return 0L;
    }

    private static Result makeResult(State state, boolean codeEntry, boolean challengeEnabled,
                                     String reason, String challenge, boolean active) {
        return new Result(state, codeEntry, challengeEnabled, reason, challenge, active, nextSequence());
    }

    private static Result networkError(Context context) {
        boolean codeEntry = SignalConfig.getLastCodeEntryEnabled(context);
        boolean appActive = SignalConfig.getLastAppActive(context);
        return new Result(State.NETWORK_ERROR, codeEntry, false, "network_error", null, appActive, nextSequence());
    }

    /** معرّف ثابت لكل تثبيت: ANDROID_ID، وإن لم يتوفر فـ UUID يُخزَّن مرة واحدة. */
    private static String getDeviceId(Context context) {
        try {
            String id = Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ANDROID_ID);
            if (id != null && !id.isEmpty() && !"9774d56d682e549c".equals(id)) return id;
        } catch (Throwable ignored) {}
        try {
            SharedPreferences p = context.getSharedPreferences("drandi_device", Context.MODE_PRIVATE);
            String id = p.getString("device_uuid", null);
            if (id == null || id.isEmpty()) {
                id = UUID.randomUUID().toString();
                p.edit().putString("device_uuid", id).commit();
            }
            return id;
        } catch (Throwable t) {
            return "unknown";
        }
    }

    /**
     * اسم الجهاز الحقيقي — ثابت دائماً: الشركة المصنّعة + طراز الجهاز (من نظام التشغيل نفسه).
     * لم يعد يُقرأ من إعداد "device_name" لأنه يتغير (يعدّله المستخدم أو يختفي أحياناً)
     * فكان السيرفر يستلم أسماء مختلفة لنفس الهاتف.
     */
    private static String getDeviceName(Context context) {
        try {
            String mfr   = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.trim();
            String model = Build.MODEL        == null ? "" : Build.MODEL.trim();
            String name;
            if (model.isEmpty()) name = mfr.isEmpty() ? "Android" : mfr;
            else if (mfr.isEmpty() || model.toLowerCase(Locale.US).startsWith(mfr.toLowerCase(Locale.US))) name = model;
            else name = mfr.substring(0, 1).toUpperCase(Locale.US) + mfr.substring(1) + " " + model;
            name = name.replaceAll("[\\p{Cntrl}]", "").trim();
            if (name.length() > 48) name = name.substring(0, 48);
            return name.isEmpty() ? "Android" : name;
        } catch (Throwable t) { return "Android"; }
    }

    /** فحص الإنترنت */
    private static boolean hasInternet(Context context) {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            if (Build.VERSION.SDK_INT >= 23) {
                Network n = cm.getActiveNetwork();
                NetworkCapabilities c = n == null ? null : cm.getNetworkCapabilities(n);
                return c != null && (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                        || c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                        || c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                        || c.hasTransport(NetworkCapabilities.TRANSPORT_VPN));
            }
            android.net.NetworkInfo info = cm.getActiveNetworkInfo();
            return info != null && info.isConnected();
        } catch (Throwable e) { return false; }
    }

    // ── HTTP ─────────────────────────────────────────────────────────────

    private static final class HttpResult {
        final int code; final String body;
        HttpResult(int code, String body) { this.code = code; this.body = body; }
    }

    /** POST بجسم JSON مع إعادة محاولة فورية باتصال جديد عند فشل keep-alive */
    private static HttpResult postJson(String url, JSONObject body, int connectMs, int readMs) throws Exception {
        boolean forceClose = SystemClock.elapsedRealtime() < forceConnectionCloseUntil;
        // [TEMP_LOG_START]
        AppLogger.netRequests.incrementAndGet();
        long startedAt = SystemClock.elapsedRealtime();
        // [TEMP_LOG_END]
        try {
            HttpResult res = postJsonOnce(url, body, connectMs, readMs, forceClose);
            // [TEMP_LOG_START]
            long rtt = SystemClock.elapsedRealtime() - startedAt;
            if (res.code < 200 || res.code >= 400 || rtt >= 4500L) {
                AppLogger.warn("NET", "LicenseManager.postJson",
                        "HTTP " + res.code + " url=" + shortEndpoint(url) + " rtt=" + rtt + "ms close=" + forceClose);
            }
            // [TEMP_LOG_END]
            return res;
        } catch (java.io.IOException ioe) {
            if (forceClose) {
                try { Thread.sleep(250L); } catch (InterruptedException ignored) {}
            }
            // [TEMP_LOG_START]
            AppLogger.event("NET", "LicenseManager.postJson",
                    "Transient IOException (" + ioe.getMessage() + ") on " + shortEndpoint(url) + " -> retrying with Connection: close");
            // [TEMP_LOG_END]
            try {
                HttpResult retryRes = postJsonOnce(url, body, connectMs, readMs, true);
                // [TEMP_LOG_START]
                AppLogger.event("NET", "LicenseManager.postJson",
                        "Retry with Connection: close succeeded code=" + retryRes.code + " on " + shortEndpoint(url));
                // [TEMP_LOG_END]
                return retryRes;
            } catch (Exception retryEx) {
                // [TEMP_LOG_START]
                AppLogger.netErrors.incrementAndGet();
                // [TEMP_LOG_END]
                throw retryEx;
            }
        }
    }

    private static String shortEndpoint(String url) {
        if (url == null) return "";
        int idx = url.indexOf("/api/");
        return idx >= 0 ? url.substring(idx) : url;
    }

    private static HttpResult postJsonOnce(String url, JSONObject body, int connectMs, int readMs, boolean forceClose) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(connectMs);
            conn.setReadTimeout(readMs);
            conn.setDoOutput(true);
            conn.setUseCaches(false);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Connection", forceClose ? "close" : "keep-alive");
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(bytes.length);
            OutputStream out = conn.getOutputStream();
            try {
                out.write(bytes);
                out.flush();
            } finally {
                try { out.close(); } catch (Throwable ignored) {}
            }
            int code = conn.getResponseCode();
            InputStream stream = (code >= 200 && code < 400)
                    ? conn.getInputStream() : conn.getErrorStream();
            if (stream == null) throw new java.io.IOException("empty_response");
            BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8));
            try {
                StringBuilder sb = new StringBuilder(); String line;
                while ((line = reader.readLine()) != null) sb.append(line);
                return new HttpResult(code, sb.toString());
            } finally {
                try { reader.close(); } catch (Throwable ignored) {}
            }
        } finally {
            if (conn != null) {
                try { InputStream err = conn.getErrorStream(); if (err != null) err.close(); } catch (Throwable ignored) {}
                try { conn.getInputStream().close(); } catch (Throwable ignored) {}
                conn.disconnect();
            }
        }
    }
}
