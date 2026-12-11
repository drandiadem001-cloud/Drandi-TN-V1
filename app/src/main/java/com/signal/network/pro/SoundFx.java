package com.signal.network.pro;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.SoundPool;
import android.os.Build;

import java.util.HashMap;

/**
 * Sound effects engine with Anti-Capture audio protection.
 * On Android 10 (API 29)+, sets ALLOW_CAPTURE_BY_NONE when anti-capture is enabled,
 * so button & UI sounds play normally through the speaker without leaking into screen recordings.
 */
public final class SoundFx {

    private static SoundPool sfxPool;
    private static Boolean lastAntiCapturePolicy = null;
    private static final HashMap<String, Integer> SFX_IDS = new HashMap<String, Integer>();
    private static final HashMap<String, Integer> SFX_STREAMS = new HashMap<String, Integer>();
    private static final HashMap<String, MediaPlayer> SFX_PLAYERS = new HashMap<String, MediaPlayer>();

    private SoundFx() {}

    public static AudioAttributes buildAudioAttributes(Context ctx) {
        AudioAttributes.Builder b = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION);
        if (Build.VERSION.SDK_INT >= 29) {
            boolean anti = ctx != null && SignalConfig.isAntiCaptureEnabled(ctx);
            b.setAllowedCapturePolicy(anti
                    ? AudioAttributes.ALLOW_CAPTURE_BY_NONE
                    : AudioAttributes.ALLOW_CAPTURE_BY_ALL);
        }
        return b.build();
    }

    public static synchronized void refreshPolicy(Context ctx) {
        if (ctx == null) return;
        boolean anti = SignalConfig.isAntiCaptureEnabled(ctx);
        if (lastAntiCapturePolicy != null && lastAntiCapturePolicy.booleanValue() == anti) return;
        lastAntiCapturePolicy = anti;
        releasePoolAndPlayers();
    }

    private static void releasePoolAndPlayers() {
        try {
            if (sfxPool != null) {
                sfxPool.release();
                sfxPool = null;
            }
        } catch (Throwable ignored) {}
        SFX_IDS.clear();
        SFX_STREAMS.clear();
        for (MediaPlayer mp : SFX_PLAYERS.values()) {
            try { if (mp != null) mp.release(); } catch (Throwable ignored) {}
        }
        SFX_PLAYERS.clear();
    }

    public static synchronized void preload(Context ctx, String name) {
        try {
            if (ctx == null || name == null) return;
            Context app = ctx.getApplicationContext();
            if (app == null) app = ctx;
            refreshPolicy(app);
            if (SFX_IDS.containsKey(name)) return;
            int rid = app.getResources().getIdentifier(name, "raw", app.getPackageName());
            if (rid == 0) return;
            if (sfxPool == null) {
                if (Build.VERSION.SDK_INT >= 21) {
                    sfxPool = new SoundPool.Builder()
                            .setMaxStreams(3)
                            .setAudioAttributes(buildAudioAttributes(app))
                            .build();
                } else {
                    sfxPool = new SoundPool(3, AudioManager.STREAM_MUSIC, 0);
                }
            }
            SFX_IDS.put(name, sfxPool.load(app, rid, 1));
        } catch (Throwable t) {
            // [TEMP_LOG_START]
            AppLogger.warn("APP", "SoundFx.preload", "Sound preload failed name=" + name + ": " + t.getMessage());
            // [TEMP_LOG_END]
        }
    }

    public static synchronized void play(Context ctx, String name) {
        if (ctx == null || name == null) return;
        Context app = ctx.getApplicationContext();
        if (app == null) app = ctx;
        refreshPolicy(app);
        try {
            Integer id = SFX_IDS.get(name);
            if (id == null) {
                preload(app, name);
                id = SFX_IDS.get(name);
            }
            if (sfxPool != null && id != null) {
                Integer prev = SFX_STREAMS.get(name);
                if (prev != null) {
                    try { sfxPool.stop(prev); } catch (Throwable ignored) {}
                }
                int stream = sfxPool.play(id, 1f, 1f, 1, 0, 1f);
                if (stream != 0) {
                    SFX_STREAMS.put(name, stream);
                    return;
                }
            }
        } catch (Throwable ignored) {}
        try {
            int rid = app.getResources().getIdentifier(name, "raw", app.getPackageName());
            if (rid == 0) return;
            MediaPlayer old = SFX_PLAYERS.remove(name);
            if (old != null) {
                try { old.release(); } catch (Throwable ignored) {}
            }
            MediaPlayer mp = createMediaPlayer(app, rid);
            if (mp == null) return;
            SFX_PLAYERS.put(name, mp);
            mp.start();
        } catch (Throwable t) {
            // [TEMP_LOG_START]
            AppLogger.warn("APP", "SoundFx.play", "MediaPlayer fallback play failed name=" + name + ": " + t.getMessage());
            // [TEMP_LOG_END]
        }
    }

    public static MediaPlayer createMediaPlayer(Context ctx, int rawResId) {
        try {
            Context app = ctx.getApplicationContext();
            if (app == null) app = ctx;
            AssetFileDescriptor afd = app.getResources().openRawResourceFd(rawResId);
            if (afd == null) return null;
            MediaPlayer mp = new MediaPlayer();
            try {
                if (Build.VERSION.SDK_INT >= 21) {
                    mp.setAudioAttributes(buildAudioAttributes(app));
                } else {
                    mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
                }
                mp.setDataSource(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
                mp.prepare();
                return mp;
            } finally {
                try { afd.close(); } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            // [TEMP_LOG_START]
            AppLogger.warn("APP", "SoundFx.createMediaPlayer", "Failed preparing MediaPlayer: " + t.getMessage());
            // [TEMP_LOG_END]
            return null;
        }
    }
}
