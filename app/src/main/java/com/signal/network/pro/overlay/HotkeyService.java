package com.signal.network.pro.overlay;

import android.accessibilityservice.AccessibilityService;
import android.content.ComponentName;
import android.content.Context;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

import com.signal.network.pro.AppLogger;
import com.signal.network.pro.SignalConfig;

/**
 * Receives the physical-keyboard keys of the computer even while another app (the game) is in front,
 * and forwards ONLY the keys the user assigned in Settings to {@link SignalOverlayService}.
 *
 * Every other key is returned untouched (never consumed, never stored, never logged), and nothing
 * is consumed at all while the shortcuts feature is off or the floating-button service is not running.
 */
public class HotkeyService extends AccessibilityService {

    /** True while Settings is waiting for the user to press a key to assign: shortcuts must not fire then. */
    public static volatile boolean capturing = false;

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        try {
            if (event == null || capturing) return false;
            if (!SignalConfig.isPcModeEnabled(this)) return false;
            if (!SignalOverlayService.isRunning) return false;
            String action = SignalConfig.getHotkeyOwner(this, event.getKeyCode());
            if (action == null) return false;
            if (SignalConfig.HK_FREEZE.equals(action) && !SignalConfig.isBtnFrzVisible(this)) return false;
            if (SignalConfig.HK_GHOST.equals(action) && !SignalConfig.isBtnGhoVisible(this)) return false;
            if (SignalConfig.HK_TELEPORT.equals(action) && !SignalConfig.isBtnTelVisible(this)) return false;
            // While paused, only the pause key itself is handled: all others reach the game normally.
            if (!SignalConfig.HK_PAUSE.equals(action) && SignalOverlayService.areHotkeysPaused()) return false;
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                // [TEMP_LOG_START]
                AppLogger.ui("HotkeyService.onKeyEvent",
                        "Dispatched assigned hotkey action=" + action + " keyCode=" + event.getKeyCode());
                // [TEMP_LOG_END]
                SignalOverlayService.dispatchHotkey(action);
            }
            return true; // consumed (both DOWN and UP) so the game never sees the shortcut key
        } catch (Throwable t) {
            // [TEMP_LOG_START]
            AppLogger.error("HOTKEY", "HotkeyService.onKeyEvent", "Accessibility key dispatch error", t);
            // [TEMP_LOG_END]
            return false;
        }
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) { /* not used: this service only filters keys */ }

    @Override public void onInterrupt() { }

    /** True when the user has switched this service on in Android's accessibility settings. */
    public static boolean isEnabled(Context ctx) {
        try {
            String enabled = Settings.Secure.getString(ctx.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (TextUtils.isEmpty(enabled)) return false;
            ComponentName me = new ComponentName(ctx, HotkeyService.class);
            String full = me.flattenToString();
            String shortName = me.flattenToShortString();
            TextUtils.SimpleStringSplitter sp = new TextUtils.SimpleStringSplitter(':');
            sp.setString(enabled);
            while (sp.hasNext()) {
                String item = sp.next();
                if (item.equalsIgnoreCase(full) || item.equalsIgnoreCase(shortName)) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }
}
