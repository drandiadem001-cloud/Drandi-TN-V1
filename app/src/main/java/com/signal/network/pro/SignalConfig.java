package com.signal.network.pro;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

public final class SignalConfig {
    public static final long AUTO_FREEZE_TIMEOUT_MS = 250L;
    /** Default teleport hop: one recorded position per this much recorded time (50 = every packet, the original safe replay). */
    public static final int FREEZE_MIN_RATE_DEFAULT = 1;
    public static final int TELEPORT_CHUNK_MS_DEFAULT = 50;
    /** Default pause between two hops when the teleport is released. */
    public static final int TELEPORT_HOP_GAP_MS_DEFAULT = 25;


    private static final String PREFS_NAME       = "signal_config";
    private static final String KEY_BTN_SIZE     = "btn_size";
    private static final String KEY_BTN_ALPHA    = "btn_alpha";
    private static final String KEY_BTN_ICON_SIZE = "btn_icon_size";
    private static final String KEY_BTN_DESIGN_ALPHA = "btn_design_alpha";
    private static final String KEY_HUD_ALPHA = "hud_alpha";
    private static final String KEY_BTN_SHAPE    = "btn_shape";
    private static final String KEY_BTN_SOUND    = "btn_sound";
    private static final String KEY_ANTI_CAPTURE = "anti_capture_enabled";
    private static final String KEY_TARGET_PKG   = "target_pkg";
    private static final String KEY_LOCKED       = "overlay_locked";
    private static final String KEY_LANGUAGE     = "app_language";
    private static final String KEY_LICENSE_KEY  = "license_key";
    private static final String KEY_KEY_VALID    = "key_valid";
    private static final String KEY_LAST_CODE_ENTRY = "last_code_entry_enabled";
    private static final String KEY_LAST_APP_ACTIVE = "last_app_active";
    private static final String KEY_LOCALLY_BLOCKED = "locally_blocked";
    private static final String KEY_BLOCKED_LICENSE_KEY = "blocked_license_key";
    private static final String KEY_PAID_FEATURES = "paid_feature_catalog";
    private static final String KEY_UNLOCKED_FEATURES = "unlocked_features";
    private static final String KEY_PAID_CATALOG_RECEIVED = "paid_catalog_received";
    private static final String KEY_REMOTE_FEATURES_ENABLED = "remote_features_enabled";
    private static final String KEY_REMOTE_FEATURE_CONTROLS_RECEIVED = "remote_feature_controls_received";
    private static final String KEY_OVERLAY_CONTROLS_ENABLED = "overlay_controls_enabled";
    private static final String KEY_FORCE_UPDATE = "force_update_required";
    private static final String KEY_UPDATE_URL = "force_update_url";
    private static final String KEY_UPDATE_BUTTON = "force_update_button";
    private static final String KEY_UPDATE_MESSAGE = "force_update_message";
    private static final String KEY_PAID_ITEMS_CACHE = "paid_items_cache";
    private static final String KEY_SERVER_TIMER_EXPIRY = "server_timer_expiry_ms";
    private static final String KEY_SERVER_TIMER_ENABLED = "server_timer_enabled";
    private static final String KEY_SERVER_BINDING = "server_binding";
    private static final String KEY_CURRENT_KEY_ID = "current_key_id";

    // Per-button visibility keys
    private static final String KEY_BTN_FRZ_VISIBLE = "btn_frz_visible";
    private static final String KEY_BTN_GHO_VISIBLE = "btn_gho_visible";
    private static final String KEY_BTN_TEL_VISIBLE = "btn_tel_visible";

    // Language constants
    public static final String LANG_EN = "en";
    public static final String LANG_AR = "ar";
    public static final String LANG_FR = "fr";
    public static final String LANG_HI = "hi";

    // ── Server / License constants ─────────────────────────────────────────
    // سيرفر التحكم الجديد (Drandi-TN Control Server) — رابط أساسي وحيد، بدون "/" في النهاية.
    public static final String SERVER_BASE_URL        = "https://project--eacec009-0f2b-4176-a97e-1c4e6499d5aa.lovable.app";
    // Endpoints التي يستعملها التطبيق فقط (لا شيء من لوحة الإدارة داخل التطبيق)
    /** يتغيّر مع كل سيرفر جديد: أي حالة مخزّنة من سيرفر قديم تُمسح مرة واحدة عند أول تشغيل. */
    private static final String SERVER_BINDING = "drandi-tn-ctrl-lovable-v1";
    public static final String API_VERIFY             = "/api/public/app/verify";        // POST كل ثانية
    public static final String API_VALIDATE_KEY       = "/api/public/app/validate-key";  // POST
    public static final String API_TIMER              = "/api/public/app/timer";         // POST
    public static final String API_HEALTH             = "/api/public/health";            // GET بلا جسم: فحص حياة خفيف، يردّ 200 دائماً
    public static final boolean CODE_ENTRY_ENABLED    = true;
    /** كل كم يُعاد التحقق من المفتاح المحفوظ (حظر/تعطيل/انتهاء). */
    public static final long LICENSE_CHECK_INTERVAL_MS = 3000L;
    public static final long SPLASH_DURATION_MS = 3000L;
    public static final int NETWORK_TIMEOUT_MS = 8000;

    // Network / tunnel constants
    public static final String TUN_ADDRESS   = "172.24.64.2";
    public static final int    TUN_PREFIX    = 24;
    public static final int    TUN_MTU       = 1440;
    public static final int    TCP_MSS       = 1400;
    public static final String DNS_PRIMARY   = "1.1.1.1";
    public static final String DNS_SECONDARY = "1.0.0.1";
    public static final int    SESSION_CLEAN_INTERVAL_MS = 30_000;
    public static final int    UDP_SESSION_TIMEOUT_MS    = 60_000;
    public static final int    TCP_SESSION_TIMEOUT_MS    = 600_000;
    public static final int    FIRE_PKT_MIN  = 15;
    public static final int    FIRE_PKT_MAX  = 80;

    public static String generateTunAddress() {
        try {
            int b2 = 18 + RNG.nextInt(14);   // 172.18.x.x .. 172.31.x.x (avoids 172.17 Docker & 10.0.2 emulator)
            int b3 = 10 + RNG.nextInt(240);  // 10 .. 249
            int b4 = 2 + RNG.nextInt(249);   // 2 .. 250
            return "172." + b2 + "." + b3 + "." + b4;
        } catch (Throwable ignored) {
            return TUN_ADDRESS;
        }
    }

    private SignalConfig() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    /**
     * Call once at process start. Everything the app stores that came FROM a server (license key,
     * block state, paid-item map, entitlements, update screen, countdown ...) belongs to ONE server
     * app. If this build is bound to a different one than the stored state came from (e.g. the
     * app was updated to a new server), that state is dropped so no stale value can show the wrong
     * screen. UI preferences (button layout, language, target app ...) are never touched.
     */
    public static void migrateServerIfChanged(Context ctx) {
        SharedPreferences p = prefs(ctx);
        if (SERVER_BINDING.equals(p.getString(KEY_SERVER_BINDING, null))) return;
        p.edit()
            .remove(KEY_LICENSE_KEY).remove(KEY_BLOCKED_LICENSE_KEY)
            .putBoolean(KEY_KEY_VALID, false).putBoolean(KEY_LOCALLY_BLOCKED, false)
            .remove(KEY_PAID_FEATURES).remove(KEY_PAID_CATALOG_RECEIVED).remove(KEY_PAID_ITEMS_CACHE)
            .remove(KEY_UNLOCKED_FEATURES)
            .remove(KEY_REMOTE_FEATURES_ENABLED).remove(KEY_REMOTE_FEATURE_CONTROLS_RECEIVED)
            .putBoolean(KEY_FORCE_UPDATE, false).remove(KEY_UPDATE_URL).remove(KEY_UPDATE_BUTTON).remove(KEY_UPDATE_MESSAGE)
            .remove(KEY_SERVER_TIMER_EXPIRY).putBoolean(KEY_SERVER_TIMER_ENABLED, false)
            .remove(KEY_LAST_CODE_ENTRY).remove(KEY_LAST_APP_ACTIVE)
            .putString(KEY_SERVER_BINDING, SERVER_BINDING)
            .apply();   // apply(): visible in-process immediately, no disk wait on the main thread
    }

    public static int     getBtnSize  (Context ctx) { return prefs(ctx).getInt    (KEY_BTN_SIZE,  70);  }
    public static int     getBtnAlpha (Context ctx) { return prefs(ctx).getInt    (KEY_BTN_ALPHA, 80);  }
    /**
     * Transparency of the DESIGN, the FRAME and the button content: 10..100 (default 100 = fully visible).
     * Independent from {@link #getBtnAlpha}, which controls only the button BACKGROUND.
     */
    public static int     getBtnDesignAlpha(Context ctx) { return Math.max(10, Math.min(100, prefs(ctx).getInt(KEY_BTN_DESIGN_ALPHA, 100))); }
    public static void    saveBtnDesignAlpha(Context ctx, int v, boolean sync) {
        SharedPreferences.Editor e = prefs(ctx).edit().putInt(KEY_BTN_DESIGN_ALPHA, Math.max(10, Math.min(100, v)));
        if (sync) e.commit(); else e.apply();
    }
    /** Transparency of the TN badge + timer shown over the game: 25..100 (default 100). Never fully invisible. */
    public static int     getHudAlpha(Context ctx) { return Math.max(25, Math.min(100, prefs(ctx).getInt(KEY_HUD_ALPHA, 100))); }
    public static void    saveHudAlpha(Context ctx, int v, boolean sync) {
        SharedPreferences.Editor e = prefs(ctx).edit().putInt(KEY_HUD_ALPHA, Math.max(25, Math.min(100, v)));
        if (sync) e.commit(); else e.apply();
    }
    /** Size of the design (icon) inside each floating button: 0..100 (default 70). */
    public static int     getBtnIconSize(Context ctx) { return Math.max(0, Math.min(100, prefs(ctx).getInt(KEY_BTN_ICON_SIZE, 70))); }
    public static int     getBtnShape (Context ctx) { return prefs(ctx).getInt    (KEY_BTN_SHAPE, 25);  }
    public static boolean getBtnSound (Context ctx) { return prefs(ctx).getBoolean(KEY_BTN_SOUND, true);}
    public static boolean isAntiCaptureEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_ANTI_CAPTURE, false); }
    public static void    saveAntiCaptureEnabled(Context ctx, boolean enabled) { prefs(ctx).edit().putBoolean(KEY_ANTI_CAPTURE, enabled).apply(); }
    public static String  getTargetPkg(Context ctx) { return prefs(ctx).getString (KEY_TARGET_PKG, null);}
    public static boolean isLocked    (Context ctx) { return prefs(ctx).getBoolean(KEY_LOCKED, false);  }
    public static String  getLanguage (Context ctx) { return prefs(ctx).getString (KEY_LANGUAGE, LANG_EN);}
    public static String  getLicenseKey(Context ctx){ return prefs(ctx).getString (KEY_LICENSE_KEY, null);}
    public static boolean isKeyValid  (Context ctx) { return prefs(ctx).getBoolean(KEY_KEY_VALID, false);}
    public static boolean getLastCodeEntryEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_LAST_CODE_ENTRY, CODE_ENTRY_ENABLED); }
    public static boolean getLastAppActive(Context ctx) { return prefs(ctx).getBoolean(KEY_LAST_APP_ACTIVE, true); }
    public static boolean isLocallyBlocked(Context ctx) { return prefs(ctx).getBoolean(KEY_LOCALLY_BLOCKED, false); }
    public static String getBlockedLicenseKey(Context ctx) { return prefs(ctx).getString(KEY_BLOCKED_LICENSE_KEY, null); }

    public static boolean areOverlayControlsEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_OVERLAY_CONTROLS_ENABLED, false); }
    public static void saveOverlayControlsEnabled(Context ctx, boolean enabled) { prefs(ctx).edit().putBoolean(KEY_OVERLAY_CONTROLS_ENABLED, enabled).apply(); }
    public static boolean isForceUpdateRequired(Context ctx) { return prefs(ctx).getBoolean(KEY_FORCE_UPDATE, false); }
    public static String getForceUpdateUrl(Context ctx) { return prefs(ctx).getString(KEY_UPDATE_URL, ""); }
    public static String getForceUpdateButton(Context ctx) { return prefs(ctx).getString(KEY_UPDATE_BUTTON, ""); }
    public static String getForceUpdateMessage(Context ctx) { return prefs(ctx).getString(KEY_UPDATE_MESSAGE, ""); }
    public static void saveForceUpdate(Context ctx, boolean required, String url, String button, String message) {
        prefs(ctx).edit().putBoolean(KEY_FORCE_UPDATE, required)
                .putString(KEY_UPDATE_URL, url == null ? "" : url.trim())
                .putString(KEY_UPDATE_BUTTON, button == null ? "" : button.trim())
                .putString(KEY_UPDATE_MESSAGE, message == null ? "" : message.trim()).apply();
    }

    public static boolean isBtnFrzVisible(Context ctx) { return prefs(ctx).getBoolean(KEY_BTN_FRZ_VISIBLE, true); }
    public static boolean isBtnGhoVisible(Context ctx) { return prefs(ctx).getBoolean(KEY_BTN_GHO_VISIBLE, true); }
    public static boolean isBtnTelVisible(Context ctx) { return prefs(ctx).getBoolean(KEY_BTN_TEL_VISIBLE, true); }

    /** Paid catalog retained for compatibility with older server responses. */
    public static Set<String> getPaidFeatureCatalog(Context ctx) {
        return decodeFeatureSet(prefs(ctx).getString(KEY_PAID_FEATURES, ""));
    }

    /** True only after the server has explicitly supplied the paid/free catalog. */
    public static boolean hasPaidFeatureCatalog(Context ctx) {
        return prefs(ctx).getBoolean(KEY_PAID_CATALOG_RECEIVED, false);
    }

    public static Set<String> getUnlockedFeatures(Context ctx) {
        return decodeFeatureSet(prefs(ctx).getString(KEY_UNLOCKED_FEATURES, ""));
    }

    public static void savePaidFeatureCatalog(Context ctx, Set<String> features) {
        prefs(ctx).edit().putString(KEY_PAID_FEATURES, encodeFeatureSet(features))
                .putBoolean(KEY_PAID_CATALOG_RECEIVED, true).apply();
    }

    public static void saveUnlockedFeatures(Context ctx, Set<String> features) {
        prefs(ctx).edit().putString(KEY_UNLOCKED_FEATURES, encodeFeatureSet(features)).apply();
    }

    public static void clearUnlockedFeatures(Context ctx) {
        prefs(ctx).edit().remove(KEY_UNLOCKED_FEATURES).apply();
    }

    /** Server's global on/off switch. Only a positive, explicit server response can enable a feature. */
    public static boolean hasRemoteFeatureControls(Context ctx) {
        return prefs(ctx).getBoolean(KEY_REMOTE_FEATURE_CONTROLS_RECEIVED, false);
    }

    public static Set<String> getRemoteEnabledFeatures(Context ctx) {
        return decodeFeatureSet(prefs(ctx).getString(KEY_REMOTE_FEATURES_ENABLED, ""));
    }

    public static void saveRemoteEnabledFeatures(Context ctx, Set<String> enabledFeatures) {
        prefs(ctx).edit().putString(KEY_REMOTE_FEATURES_ENABLED, encodeFeatureSet(enabledFeatures))
                .putBoolean(KEY_REMOTE_FEATURE_CONTROLS_RECEIVED, true).apply();
    }

    /** Clear stale optional switches when the current server API omits them. */
    public static void clearRemoteFeatureControls(Context ctx) {
        prefs(ctx).edit().remove(KEY_REMOTE_FEATURES_ENABLED)
                .putBoolean(KEY_REMOTE_FEATURE_CONTROLS_RECEIVED, false).apply();
    }

    /** Server-authoritative feature gate. Reads ONLY the in-memory ServerState: fail-closed, never from disk. */
    public static boolean isFeatureLocked(Context ctx, String featureNameOrId) {
        return ServerState.isLocked(featureNameOrId);
    }

    /** Maps translated display names to stable IDs; unknown IDs remain normalized. */
    public static String normalizeFeatureId(String value) {
        if (value == null) return "";
        String raw = value.trim().toLowerCase(Locale.ROOT);
        String compact = raw.replaceAll("[\\s_\\-]+", "");
        if (compact.equals("frz") || compact.equals("freeze") || compact.equals("تجميد")
                || compact.equals("geler") || compact.equals("फ्रीज") || compact.equals("फ्रीज़")) return "freeze";
        if (compact.equals("gho") || compact.equals("ghost") || compact.equals("اختفاء")
                || compact.equals("fantome") || compact.equals("fantôme") || compact.equals("घोस्ट")) return "ghost";
        if (compact.equals("tel") || compact.equals("teleport") || compact.equals("انتقال")
                || compact.equals("téléport") || compact.equals("teleportation") || compact.equals("टेलीपोर्ट")) return "teleport";
        return compact;
    }

    private static Set<String> decodeFeatureSet(String encoded) {
        Set<String> out = new HashSet<String>();
        if (encoded == null || encoded.trim().isEmpty()) return out;
        try {
            JSONArray a = new JSONArray(encoded);
            for (int i = 0; i < a.length(); i++) {
                String id = normalizeFeatureId(a.optString(i, ""));
                if (!id.isEmpty()) out.add(id);
            }
        } catch (Exception ignored) {
            for (String item : encoded.split(",")) {
                String id = normalizeFeatureId(item);
                if (!id.isEmpty()) out.add(id);
            }
        }
        return out;
    }

    private static String encodeFeatureSet(Set<String> features) {
        JSONArray a = new JSONArray();
        if (features != null) for (String feature : features) {
            String id = normalizeFeatureId(feature);
            if (!id.isEmpty()) a.put(id);
        }
        return a.toString();
    }

    /** Mapping of paid items (name/connectionKey/isPaid) from the last check-status; NOT an entitlement. */
    public static String getPaidItemsCache(Context ctx) { return prefs(ctx).getString(KEY_PAID_ITEMS_CACHE, null); }
    public static void savePaidItemsCache(Context ctx, String json) { prefs(ctx).edit().putString(KEY_PAID_ITEMS_CACHE, json).apply(); }

    // ── Floating-button positions (auto-saved after every drag) ───────────────
    public static int getBtnX(Context ctx, int index, int def) { return prefs(ctx).getInt("btn_pos_x_" + index, def); }
    public static int getBtnY(Context ctx, int index, int def) { return prefs(ctx).getInt("btn_pos_y_" + index, def); }
    public static void saveBtnPosition(Context ctx, int index, int x, int y, boolean sync) {
        SharedPreferences.Editor e = prefs(ctx).edit().putInt("btn_pos_x_" + index, x).putInt("btn_pos_y_" + index, y);
        if (sync) e.commit(); else e.apply();
    }

    /** Synchronous variant used when the screen is paused so nothing can be lost if the process dies. */
    public static void saveOverlayNow(Context ctx, int size, int alpha, int iconSize, int shape, boolean sound) {
        prefs(ctx).edit()
            .putInt(KEY_BTN_SIZE, size).putInt(KEY_BTN_ALPHA, alpha).putInt(KEY_BTN_ICON_SIZE, iconSize)
            .putInt(KEY_BTN_SHAPE, shape).putBoolean(KEY_BTN_SOUND, sound).commit();
    }

    // [TEMP_LOG_START]
    public static int getLogBtnX(Context ctx, int def) { return prefs(ctx).getInt("temp_log_btn_x", def); }
    public static int getLogBtnY(Context ctx, int def) { return prefs(ctx).getInt("temp_log_btn_y", def); }
    public static void saveLogBtnPos(Context ctx, int x, int y) {
        prefs(ctx).edit().putInt("temp_log_btn_x", x).putInt("temp_log_btn_y", y).apply();
    }
    public static int getLogWinX(Context ctx, int def) { return prefs(ctx).getInt("temp_log_win_x", def); }
    public static int getLogWinY(Context ctx, int def) { return prefs(ctx).getInt("temp_log_win_y", def); }
    public static void saveLogWinPos(Context ctx, int x, int y) {
        prefs(ctx).edit().putInt("temp_log_win_x", x).putInt("temp_log_win_y", y).apply();
    }
    // [TEMP_LOG_END]

    // ── Teleport tuning (changeable live from Settings, read when the teleport is released) ──
    public static int getTeleportChunkMs(Context ctx) { return Math.max(50, Math.min(3000, prefs(ctx).getInt("tp_chunk_ms", TELEPORT_CHUNK_MS_DEFAULT))); }
    public static int getTeleportGapMs(Context ctx)   { return Math.max(1, Math.min(100, prefs(ctx).getInt("tp_gap_ms", TELEPORT_HOP_GAP_MS_DEFAULT))); }
    public static void saveTeleportTuning(Context ctx, int chunkMs, int gapMs) {
        prefs(ctx).edit().putInt("tp_chunk_ms", chunkMs).putInt("tp_gap_ms", gapMs).apply();
    }

    /** Freeze holds only packet sizes that repeat at least this many times per second (position streams). */
    public static int getFreezeMinRate(Context ctx) { return Math.max(1, Math.min(20, prefs(ctx).getInt("freeze_min_rate2", FREEZE_MIN_RATE_DEFAULT))); }
    public static void saveFreezeMinRate(Context ctx, int v) { prefs(ctx).edit().putInt("freeze_min_rate2", v).apply(); }

    // ── Computer (keyboard shortcuts) ─────────────────────────────────────────
    /** Shortcut actions. The string is also the suffix of the stored preference key. */
    public static final String HK_FREEZE   = "freeze";
    public static final String HK_GHOST    = "ghost";
    public static final String HK_TELEPORT = "teleport";
    /** Hides / shows the floating buttons (the features keep working while hidden). */
    public static final String HK_HIDE     = "hide";
    /** Pauses / resumes every other shortcut (the pause key itself always keeps working). */
    public static final String HK_PAUSE    = "pause";
    public static final String[] HK_ALL = new String[]{HK_FREEZE, HK_GHOST, HK_TELEPORT, HK_HIDE, HK_PAUSE};

    private static final String KEY_PC_MODE = "pc_mode_enabled";

    public static boolean isPcModeEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_PC_MODE, false); }
    public static void savePcModeEnabled(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_PC_MODE, v).apply(); }

    /** Android key code assigned to the action, or 0 when none is assigned. */
    public static int getHotkey(Context ctx, String action) { return prefs(ctx).getInt("hotkey_" + action, 0); }
    public static void saveHotkey(Context ctx, String action, int keyCode) {
        prefs(ctx).edit().putInt("hotkey_" + action, Math.max(0, keyCode)).apply();
    }

    /** The action a key code is assigned to, or null. */
    public static String getHotkeyOwner(Context ctx, int keyCode) {
        if (keyCode <= 0) return null;
        SharedPreferences p = prefs(ctx);
        for (String a : HK_ALL) if (p.getInt("hotkey_" + a, 0) == keyCode) return a;
        return null;
    }

    // ── Auto-off timer of every floating button (0 = Freeze, 1 = Ghost, 2 = Teleport) ──
    public static final int BTN_TIMER_MIN_SECS = 1;
    public static final int BTN_TIMER_MAX_SECS = 3600;
    public static final int BTN_TIMER_DEFAULT_SECS = 10;

    public static boolean isBtnTimerEnabled(Context ctx, int index) { return prefs(ctx).getBoolean("btn_timer_on_" + index, false); }
    public static void saveBtnTimerEnabled(Context ctx, int index, boolean on) { prefs(ctx).edit().putBoolean("btn_timer_on_" + index, on).apply(); }
    public static int getBtnTimerSecs(Context ctx, int index) {
        return Math.max(BTN_TIMER_MIN_SECS, Math.min(BTN_TIMER_MAX_SECS, prefs(ctx).getInt("btn_timer_secs_" + index, BTN_TIMER_DEFAULT_SECS)));
    }
    public static void saveBtnTimerSecs(Context ctx, int index, int secs) {
        prefs(ctx).edit().putInt("btn_timer_secs_" + index, Math.max(BTN_TIMER_MIN_SECS, Math.min(BTN_TIMER_MAX_SECS, secs))).apply();
    }

    public static void saveBtnFrzVisible(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_BTN_FRZ_VISIBLE, v).apply(); }
    public static void saveBtnGhoVisible(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_BTN_GHO_VISIBLE, v).apply(); }
    public static void saveBtnTelVisible(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_BTN_TEL_VISIBLE, v).apply(); }

    public static void saveOverlay(Context ctx, int size, int alpha, int shape, boolean sound) {
        saveOverlay(ctx, size, alpha, getBtnIconSize(ctx), shape, sound);
    }

    public static void saveOverlay(Context ctx, int size, int alpha, int iconSize, int shape, boolean sound) {
        prefs(ctx).edit()
            .putInt    (KEY_BTN_SIZE,  size)
            .putInt    (KEY_BTN_ALPHA, alpha)
            .putInt    (KEY_BTN_ICON_SIZE, iconSize)
            .putInt    (KEY_BTN_SHAPE, shape)
            .putBoolean(KEY_BTN_SOUND, sound)
            .apply();
    }

    public static void saveTargetPkg(Context ctx, String pkg) {
        prefs(ctx).edit().putString(KEY_TARGET_PKG, pkg).apply();
    }

    public static void saveLocked(Context ctx, boolean locked) {
        prefs(ctx).edit().putBoolean(KEY_LOCKED, locked).apply();
    }

    public static void saveLanguage(Context ctx, String lang) {
        prefs(ctx).edit().putString(KEY_LANGUAGE, lang).apply();
    }

    public static void saveLicenseKey(Context ctx, String key) {
        prefs(ctx).edit().putString(KEY_LICENSE_KEY, key).apply();
    }

    public static void saveKeyValid(Context ctx, boolean valid) {
        prefs(ctx).edit().putBoolean(KEY_KEY_VALID, valid).apply();
    }

    public static void clearLicense(Context ctx) {
        prefs(ctx).edit()
            .remove(KEY_LICENSE_KEY)
            .putBoolean(KEY_KEY_VALID, false)
            .remove(KEY_UNLOCKED_FEATURES)
            .remove(KEY_CURRENT_KEY_ID)
            .apply();
    }

    public static void saveLastCodeEntryEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_LAST_CODE_ENTRY, enabled).apply();
    }

    public static void saveLastAppActive(Context ctx, boolean active) {
        prefs(ctx).edit().putBoolean(KEY_LAST_APP_ACTIVE, active).apply();
    }

    public static void saveLocallyBlocked(Context ctx, boolean blocked) {
        prefs(ctx).edit().putBoolean(KEY_LOCALLY_BLOCKED, blocked).apply();
    }

    public static void saveBlockedLicenseKey(Context ctx, String key) {
        if (key == null || key.trim().isEmpty()) return;
        prefs(ctx).edit().putString(KEY_BLOCKED_LICENSE_KEY, key.trim()).apply();
    }

    public static void clearBlockedLicenseKey(Context ctx) {
        prefs(ctx).edit().remove(KEY_BLOCKED_LICENSE_KEY).apply();
    }

    /** keyId الذي أعاده السيرفر عند التسجيل — مطلوب في heartbeat */
    public static String getCurrentKeyId(Context ctx) {
        return prefs(ctx).getString(KEY_CURRENT_KEY_ID, null);
    }
    public static void saveCurrentKeyId(Context ctx, String keyId) {
        if (keyId == null || keyId.trim().isEmpty()) return;
        prefs(ctx).edit().putString(KEY_CURRENT_KEY_ID, keyId.trim()).apply();
    }
    public static void clearCurrentKeyId(Context ctx) {
        prefs(ctx).edit().remove(KEY_CURRENT_KEY_ID).apply();
    }

    /** Server-side countdown timer: absolute expiry epoch in ms (0 = no timer). */
    public static long getServerTimerExpiryMs(Context ctx) { return prefs(ctx).getLong(KEY_SERVER_TIMER_EXPIRY, 0L); }
    public static boolean isServerTimerEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_SERVER_TIMER_ENABLED, false); }
    /** Like saveServerTimer, but ignores sub-2.5s jitter so the on-screen countdown never stutters. */
    public static void saveServerTimerSmooth(Context ctx, boolean enabled, long expiryEpochMs) {
        if (enabled && expiryEpochMs > 0L && isServerTimerEnabled(ctx)) {
            long cur = getServerTimerExpiryMs(ctx);
            if (cur > System.currentTimeMillis() && Math.abs(cur - expiryEpochMs) < 2500L) return;
        }
        saveServerTimer(ctx, enabled, expiryEpochMs);
    }
    public static void saveServerTimer(Context ctx, boolean enabled, long expiryEpochMs) {
        prefs(ctx).edit()
            .putBoolean(KEY_SERVER_TIMER_ENABLED, enabled)
            .putLong(KEY_SERVER_TIMER_EXPIRY, expiryEpochMs)
            .apply();
    }

    public static float shapeToCornerDp(int shapeVal, int sizeDp) {
        float maxRadius = sizeDp / 2f;
        float fraction  = 1f - (shapeVal / 100f);
        return maxRadius * fraction;
    }

    private static final java.util.Random RNG = new java.util.Random();

    public static void jitterDelay() {
        try { Thread.sleep(RNG.nextInt(8) + 1); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    public static void movementDelay() {
        try { Thread.sleep(RNG.nextInt(4) + 1); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    // ── Offline (lifetime) key — kept inside SignalConfig on purpose: no separate class file that could be
    //    missing from the built APK (that was the NoClassDefFoundError). Every method is crash-proof. ──
    /** SHA-256 للمفتاح الدائم (بأحرف كبيرة). */
    private static final String OL_KEY_HASH = "b2b25f248b0e3014c3e47c00486b32f782e7d160101edf051f594ea7b2ed9155";
    private static final String OL_PREFS = "drandi_offline_lic";
    public static final int OL_INVALID = 0, OL_SUCCESS = 1, OL_ALREADY = 2;

    private static SharedPreferences olPrefs(Context ctx) { return ctx.getSharedPreferences(OL_PREFS, Context.MODE_PRIVATE); }

    private static String olSha256(String input) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] bytes = md.digest(input.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : bytes) sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (Throwable e) { return ""; }
    }

    /** يفعّل المفتاح الدائم: OL_SUCCESS / OL_ALREADY / OL_INVALID. */
    public static int offlineActivate(Context ctx, String rawKey) {
        try {
            if (rawKey == null) return OL_INVALID;
            String hash = olSha256(rawKey.trim().toUpperCase(Locale.US));
            if (!OL_KEY_HASH.equals(hash)) return OL_INVALID;
            if (isOfflineKeyActive(ctx)) return OL_ALREADY;
            olPrefs(ctx).edit().putBoolean("ol_activated", true).putString("ol_tier", "TIER_LIFETIME")
                .putLong("ol_start_ms", System.currentTimeMillis()).putString("ol_key_hash", hash).apply();
            return OL_SUCCESS;
        } catch (Throwable t) { return OL_INVALID; }
    }

    /** هل المفتاح المحلي نشط وصالح (لا يعتمد على الشبكة)؟ */
    public static boolean isOfflineKeyActive(android.content.Context ctx) {
        try {
            SharedPreferences p = olPrefs(ctx);
            return p.getBoolean("ol_activated", false)
                    && "TIER_LIFETIME".equals(p.getString("ol_tier", null))
                    && OL_KEY_HASH.equals(p.getString("ol_key_hash", null));
        } catch (Throwable t) { return false; }
    }

    public static boolean isOfflineKeyExpired(Context ctx) { return !isOfflineKeyActive(ctx); }

    public static void clearOfflineActivation(Context ctx) {
        try { olPrefs(ctx).edit().remove("ol_activated").remove("ol_tier").remove("ol_start_ms").remove("ol_key_hash").apply(); }
        catch (Throwable ignored) {}
    }

    // ── UI sounds (kept inside SignalConfig on purpose: no separate class file that could be missing
    //    from the built APK; every entry point is wrapped, so a sound problem can never crash the app) ──
    public static final String SFX_FEATURE_ON  = "snd_feature_on";
    public static final String SFX_SETTINGS_ON = "snd_settings_on";
    public static final String SFX_START       = "snd_start";

    /** Decodes a sound in advance for instant playback. Safe to call many times; never throws. */
    public static synchronized void sfxPreload(Context ctx, String name) {
        SoundFx.preload(ctx, name);
    }

    /** Plays a sound; never throws. Falls back to MediaPlayer if the pool sample is not ready yet. */
    public static synchronized void sfxPlay(Context ctx, String name) {
        SoundFx.play(ctx, name);
    }
}
