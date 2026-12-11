package com.signal.network.pro;

import com.signal.network.pro.MainActivity.Immersive;
import android.app.Activity;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.TranslateAnimation;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.signal.network.pro.overlay.SignalOverlayService;

public class SplashActivity extends Activity {
    private static final long DURATION = SignalConfig.SPLASH_DURATION_MS;
    private static final int BG=0xFF030001, SURFACE=0xFF150405, RED=0xFFE1020F, DIM=0xFF9A8A8A;
    private final Handler handler = new Handler();
    private ProgressBar progress;
    private long started;
    private boolean finished;
    private volatile LicenseManager.Result status;
    private volatile LicenseManager.Result verification;
    private volatile boolean checkFinished;
    private volatile boolean verificationFinished;
    private volatile boolean networkFailure;
    private final java.util.concurrent.ExecutorService checkExecutor = java.util.concurrent.Executors.newFixedThreadPool(2);

    private final Runnable progressTick = new Runnable() {
        @Override public void run() {
            if (finished || progress == null) return;
            int v=(int)Math.min(100,((System.currentTimeMillis()-started)*100L)/DURATION);
            progress.setProgress(v);
            if(v<100) handler.postDelayed(this,16);
            else navigate();
        }
    };

    private final Runnable openOnFinish = new Runnable() {
        @Override public void run() {
            if (finished || isFinishing()) return;
            if (progress != null) progress.setProgress(100);
            navigate();
        }
    };

    @Override protected void onCreate(Bundle b){
        super.onCreate(b);
        // First thing on launch: play the startup sound immediately (before any UI work).
        if (b == null) playStartupSound();
        fullscreen();
        setContentView(buildUi());
        started=System.currentTimeMillis();
        try { TimerSync.start(getApplicationContext()); } catch (Throwable ignored) {}   // counters are ready the moment the app opens
        prewarmMainScreen();
        startChecks();
        animateFromBottom();
        handler.post(progressTick);
        handler.postDelayed(openOnFinish, DURATION);
    }

    /**
     * The main screen's profile photo is a 1254x1254 PNG. Decoding it on the UI thread was the
     * freeze that appeared right after the loading bar. Decode + shrink it here, in the
     * background, while the bar is still running, so the main screen opens instantly.
     */
    private void prewarmMainScreen(){
        try {
            final android.content.Context app = getApplicationContext();
            final float sc = Immersive.real(this).widthPixels / 941f;
            Thread t = new Thread(new Runnable(){ @Override public void run(){
                try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); } catch (Throwable ignored) {}
                try { MainActivity.FxViews.Avatar.prewarm(app, sc); } catch (Throwable ignored) {}
            }}, "drandi-prewarm");
            t.setDaemon(true);
            t.start();
        } catch (Throwable ignored) {}
    }

    private static android.media.MediaPlayer startupPlayer;

    private void playStartupSound(){
        try {
            int rid = getResources().getIdentifier("startup_sound", "raw", getPackageName());
            if (rid == 0) return;
            releaseStartupSound();
            android.media.MediaPlayer mp = SoundFx.createMediaPlayer(getApplicationContext(), rid);
            if (mp == null) return;
            mp.setOnCompletionListener(new android.media.MediaPlayer.OnCompletionListener() {
                @Override public void onCompletion(android.media.MediaPlayer p) { releaseStartupSound(); }
            });
            startupPlayer = mp;
            mp.start();
        } catch (Throwable ignored) {}
    }

    private static synchronized void releaseStartupSound(){
        try { if (startupPlayer != null) { startupPlayer.release(); } } catch (Throwable ignored) {}
        startupPlayer = null;
    }

    private void fullscreen(){
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,WindowManager.LayoutParams.FLAG_FULLSCREEN);
        Immersive.apply(this);
        if(Build.VERSION.SDK_INT>=19) getWindow().getDecorView().setSystemUiVisibility(
            View.SYSTEM_UI_FLAG_FULLSCREEN|View.SYSTEM_UI_FLAG_HIDE_NAVIGATION|View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            |View.SYSTEM_UI_FLAG_LAYOUT_STABLE|View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN|View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        if(Build.VERSION.SDK_INT>=30){ getWindow().setDecorFitsSystemWindows(false); if(getWindow().getInsetsController()!=null) getWindow().getInsetsController().hide(WindowInsets.Type.statusBars()|WindowInsets.Type.navigationBars()); }
    }

    private View buildUi(){
        FrameLayout root=new FrameLayout(this); root.setBackgroundColor(BG);
        int bgCount=0; try{ root.addView(new MainActivity.FxViews.Background(this),new FrameLayout.LayoutParams(-1,-1)); }catch(Throwable ignored){}
        LinearLayout center=new LinearLayout(this); center.setOrientation(LinearLayout.VERTICAL); center.setGravity(Gravity.CENTER); center.setAlpha(0f);
        center.setPadding(dp(28),dp(20),dp(28),dp(20));
        ImageView icon=new ImageView(this); icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE); icon.setPadding(dp(8),dp(8),dp(8),dp(8));
        icon.setBackground(circle(SURFACE,RED,2)); int rid=getResources().getIdentifier("app_icon","drawable",getPackageName()); if(rid!=0) icon.setImageResource(rid);
        center.addView(icon,centered(118,118,0,0,0,22));
        TextView name=new TextView(this); name.setText("Drandi-TN"); name.setTextColor(RED); name.setTextSize(34); name.setTypeface(Typeface.DEFAULT_BOLD); name.setGravity(Gravity.CENTER); name.setLetterSpacing(.10f); center.addView(name,new LinearLayout.LayoutParams(-1,-2));
        TextView sub=new TextView(this); sub.setText("Network Optimizer"); sub.setTextColor(DIM); sub.setTextSize(12); sub.setGravity(Gravity.CENTER); sub.setLetterSpacing(.14f); center.addView(sub,centeredWrap(-1,-2,0,4,0,0));
        root.addView(center,new FrameLayout.LayoutParams(-1,-2,Gravity.CENTER));

        LinearLayout bottom=new LinearLayout(this); bottom.setOrientation(LinearLayout.VERTICAL); bottom.setGravity(Gravity.CENTER); bottom.setAlpha(0f); bottom.setPadding(dp(34),0,dp(34),dp(52));
        FrameLayout.LayoutParams bp=new FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM); root.addView(bottom,bp);
        FrameLayout track=new FrameLayout(this); track.setBackground(rounded(0xFF210909,0xFF210909,5));
        progress=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal); progress.setMax(100); progress.setProgress(0); progress.setIndeterminate(false);
        GradientDrawable fill=new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,new int[]{0xFF880000,RED}); fill.setCornerRadius(dp(5));
        android.graphics.drawable.ClipDrawable clip=new android.graphics.drawable.ClipDrawable(fill,Gravity.LEFT,android.graphics.drawable.ClipDrawable.HORIZONTAL);
        android.graphics.drawable.LayerDrawable layers=new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{rounded(0xFF210909,0xFF210909,5),clip}); layers.setId(0,android.R.id.background); layers.setId(1,android.R.id.progress); progress.setProgressDrawable(layers);
        track.addView(progress,new FrameLayout.LayoutParams(-1,dp(5))); bottom.addView(track,new LinearLayout.LayoutParams(-1,dp(5)));
        return root;
    }

    private void animateFromBottom(){
        final View decor=getWindow().getDecorView();
        if(!(decor.findViewById(android.R.id.content) instanceof FrameLayout))return;
        FrameLayout c=(FrameLayout)decor.findViewById(android.R.id.content); if(c.getChildCount()==0)return;
        View root=c.getChildAt(0); if(!(root instanceof FrameLayout))return;
        FrameLayout fr=(FrameLayout)root; if(fr.getChildCount()<2)return;
        int off=fr.getChildCount()>=3?1:0;
        final View center=fr.getChildAt(off), bottom=fr.getChildAt(off+1);
        TranslateAnimation a=new TranslateAnimation(0,0,dp(90),0); a.setDuration(700); a.setInterpolator(new DecelerateInterpolator(1.4f)); center.startAnimation(a); center.setAlpha(1f);
        handler.postDelayed(new Runnable(){@Override public void run(){TranslateAnimation b=new TranslateAnimation(0,0,dp(70),0); b.setDuration(550); b.setInterpolator(new DecelerateInterpolator()); bottom.startAnimation(b); bottom.setAlpha(1f);}},220);
    }

    private void startChecks(){
        // Startup checks are serialized: status must be known before a stored
        // license is verified. This prevents a race where the splash navigates
        // to KeyActivity before the block response arrives.
        checkExecutor.execute(new Runnable(){@Override public void run(){
            // محاولات متعددة قصيرة بالتوازي مع شريط التحميل دون تأخير فتح التطبيق
            for (int attempt = 0; attempt < 3; attempt++) {
                status=LicenseManager.checkStatus(SplashActivity.this);
                if (status == null || status.state != LicenseManager.State.NETWORK_ERROR) break;
                try { Thread.sleep(800L); } catch (InterruptedException ie) { break; }
            }
            networkFailure = (status != null && status.state == LicenseManager.State.NETWORK_ERROR);

            // A locally confirmed block is authoritative until the blocking
            // gate confirms an actual unblock. Never let startup fall through
            // to the key screen while that flag is set.
            // A server-confirmed block is authoritative. A locally cached block,
            // however, must be re-verified so that an unblock performed while the
            // app was closed does not briefly show a stale blocking screen.
            if (status != null && status.state == LicenseManager.State.BLOCKED) {
                RemoteControl.setBanned(SplashActivity.this, true);
                String k = SignalConfig.getLicenseKey(SplashActivity.this);
                if (k != null && !k.trim().isEmpty()) SignalConfig.saveBlockedLicenseKey(SplashActivity.this, k);
                checkFinished=true;
                verificationFinished=true;
                onChecksFinished();
                return;
            }
            if (status != null && status.state == LicenseManager.State.FORCE_UPDATE) {
                checkFinished=true;
                verificationFinished=true;
                onChecksFinished();
                return;
            }

            String key = SignalConfig.isLocallyBlocked(SplashActivity.this)
                    ? SignalConfig.getBlockedLicenseKey(SplashActivity.this)
                    : SignalConfig.getLicenseKey(SplashActivity.this);
            if (key == null || key.trim().isEmpty()) key = SignalConfig.getLicenseKey(SplashActivity.this);
            if(key!=null&&!key.trim().isEmpty()) {
                verification=LicenseManager.verify(SplashActivity.this,key);
                if (verification != null && verification.state == LicenseManager.State.NETWORK_ERROR) networkFailure=true;
                try {
                    if (verification != null && verification.state == LicenseManager.State.VALID) {
                        LicenseManager.Remaining r = LicenseManager.remainingTime(SplashActivity.this, key);
                        if (r != null) {
                            if (r.unlimited || r.expired || r.expiryLocalMs <= 0L)
                                SignalConfig.saveServerTimer(SplashActivity.this, false, 0L);
                            else
                                SignalConfig.saveServerTimer(SplashActivity.this, true, r.expiryLocalMs);
                        }
                    }
                } catch (Throwable ignored) {}
            }
            verificationFinished=true;
            checkFinished=true;
            // [TEMP_LOG_START]
            AppLogger.event("LIFE", "SplashActivity.startChecks",
                    "status=" + (status != null ? status.state : "null")
                            + " verify=" + (verification != null ? verification.state : "null")
                            + " netFail=" + networkFailure);
            // [TEMP_LOG_END]
            onChecksFinished();
        }});
    }

    /**
     * Called from the background thread the moment both checks are done.
     * If the splash duration has already elapsed, navigate immediately on the main thread
     * instead of waiting for the next polling cycle (fixes the extra delay after the
     * progress bar reaches 100 %).
     */
    private void onChecksFinished() {
        long elapsed = System.currentTimeMillis() - started;
        if (elapsed >= DURATION) {
            handler.post(new Runnable() { @Override public void run() { navigate(); } });
        }
    }

    private void navigate(){
        if (finished || isFinishing()) return;
        finished = true;
        handler.removeCallbacks(progressTick);
        handler.removeCallbacks(openOnFinish);
        // واجهة الرمز موقوفة من السيرفر → لا تظهر شاشة المفتاح، يُفتح التطبيق مباشرة.
        if (!ServerGuard.isCodeInterfaceRunning()
                && !SignalConfig.isLocallyBlocked(this)
                && !SignalConfig.isForceUpdateRequired(this)
                && !(status != null && (status.state == LicenseManager.State.BLOCKED
                        || status.state == LicenseManager.State.FORCE_UPDATE))) {
            openMain();
            return;
        }
        // المفتاح الدائم المفعّل محلياً. الحظر والتحديث الإجباري لهما الأولوية.
        if (SignalConfig.isOfflineKeyActive(this)
                && !SignalConfig.isLocallyBlocked(this)
                && !SignalConfig.isForceUpdateRequired(this)
                && !(status != null && (status.state == LicenseManager.State.BLOCKED
                        || status.state == LicenseManager.State.FORCE_UPDATE))) {
            openMain();
            return;
        }
        // عند عدم اكتمال رد السيرفر بعد أو خطأ شبكة: نفتح الشاشة المناسبة فوراً بدون أي تأخير أو إغلاق.
        if (networkFailure
                || (status != null && status.state == LicenseManager.State.NETWORK_ERROR)
                || (verification != null && verification.state == LicenseManager.State.NETWORK_ERROR)) {
            if (SignalConfig.isLocallyBlocked(this)) { openBlocked(); return; }
            if (SignalConfig.isForceUpdateRequired(this)) { openForcedUpdate(); return; }
            String savedKey = SignalConfig.getLicenseKey(this);
            if (savedKey != null && !savedKey.trim().isEmpty() && SignalConfig.isKeyValid(this)) openMain();
            else openKey();
            return;
        }
        // Block has absolute priority over every other startup destination.
        if(SignalConfig.isLocallyBlocked(this) || (status!=null&&status.state==LicenseManager.State.BLOCKED)
                || (verification!=null&&verification.state==LicenseManager.State.BLOCKED)){
            RemoteControl.setBanned(this, true);
            openBlocked();
            return;
        }
        if((status!=null&&status.state==LicenseManager.State.FORCE_UPDATE) || SignalConfig.isForceUpdateRequired(this)){
            openForcedUpdate();return;
        }
        if(verification!=null&&verification.state==LicenseManager.State.INVALID){SignalConfig.clearLicense(this);openKey();return;}

        // ── Offline key check (priority over server key logic) ──────────────
        // If an offline key is active and not expired → go straight to main.
        if (SignalConfig.isOfflineKeyActive(this)) { openMain(); return; }
        // If an offline key WAS stored but has now expired → clear and ask for new key.
        if (getSharedPreferences("drandi_offline_lic", android.content.Context.MODE_PRIVATE)
                .getBoolean("ol_activated", false) && SignalConfig.isOfflineKeyExpired(this)) {
            SignalConfig.clearOfflineActivation(this);
            openKey();
            return;
        }

        String key=SignalConfig.getLicenseKey(this);
        if(key!=null&&!key.trim().isEmpty()&&SignalConfig.isKeyValid(this)){openMain();return;}
        openKey();
    }

    private void openMain(){
        // [TEMP_LOG_START]
        AppLogger.event("LIFE", "SplashActivity.navigate", "Opening MainActivity");
        // [TEMP_LOG_END]
        startActivity(new Intent(this,MainActivity.class));overridePendingTransition(android.R.anim.fade_in,android.R.anim.fade_out);finish();
    }
    private void openKey(){
        // [TEMP_LOG_START]
        AppLogger.event("LIFE", "SplashActivity.navigate", "Opening KeyActivity");
        // [TEMP_LOG_END]
        startActivity(new Intent(this,KeyActivity.class));overridePendingTransition(android.R.anim.fade_in,android.R.anim.fade_out);finish();
    }
    private void openBlocked(){
        // [TEMP_LOG_START]
        AppLogger.warn("LICENSE", "SplashActivity.navigate", "Opening BlockedActivity");
        // [TEMP_LOG_END]
        startActivity(new Intent(this,BlockedActivity.class));overridePendingTransition(android.R.anim.fade_in,android.R.anim.fade_out);finish();
    }
    private void openForcedUpdate(){
        // [TEMP_LOG_START]
        AppLogger.warn("LICENSE", "SplashActivity.navigate", "Opening ForcedUpdateActivity");
        // [TEMP_LOG_END]
        startActivity(new Intent(this,ForcedUpdateActivity.class));overridePendingTransition(android.R.anim.fade_in,android.R.anim.fade_out);finish();
    }

    private GradientDrawable circle(int c,int s,int w){GradientDrawable g=new GradientDrawable();g.setShape(GradientDrawable.OVAL);g.setColor(c);g.setStroke(dp(w),s);return g;}
    private GradientDrawable rounded(int c,int s,int r){GradientDrawable g=new GradientDrawable();g.setColor(c);g.setCornerRadius(dp(r));g.setStroke(dp(1),s);return g;}
    private LinearLayout.LayoutParams centered(int w,int h,int l,int t,int r,int b){LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(dp(w),dp(h));p.gravity=Gravity.CENTER_HORIZONTAL;p.setMargins(dp(l),dp(t),dp(r),dp(b));return p;}
    private LinearLayout.LayoutParams centeredWrap(int w,int h,int l,int t,int r,int b){LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(w,h);p.gravity=Gravity.CENTER_HORIZONTAL;p.setMargins(dp(l),dp(t),dp(r),dp(b));return p;}
    private int dp(int v){return Math.round(v*getResources().getDisplayMetrics().density);}
    @Override protected void onDestroy(){finished=true;handler.removeCallbacks(progressTick);handler.removeCallbacksAndMessages(null);checkExecutor.shutdown();super.onDestroy();}

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) Immersive.hideBars(this);
    }
}
