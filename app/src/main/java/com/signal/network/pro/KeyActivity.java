package com.signal.network.pro;

import com.signal.network.pro.MainActivity.Immersive;
import com.signal.network.pro.MainActivity.NeonUi;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.BroadcastReceiver;
import android.content.IntentFilter;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;


public class KeyActivity extends Activity {

    private static final int CLR_BG       = 0xFF030001;
    private static final int CLR_SURFACE  = 0xFF150405;
    private static final int CLR_SURFACE2 = 0xFF1E0608;
    private static final int CLR_RED      = 0xFFE1020F;
    private static final int CLR_RED_DIM  = 0xFF8A0008;
    private static final int CLR_TEXT     = 0xFFF4F0F0;
    private static final int CLR_TEXT_DIM = 0xFF9A8A8A;
    private static final int CLR_BORDER   = 0xFFE1020F;
    private static final int CLR_GREEN    = 0xFF00CC44;
    private static final int CLR_ERROR    = 0xFFFF4444;

    private EditText  etKey;
    private Button    btnActivate;
    private TextView  tvStatus;
    private ProgressBar loadingBar;
    private boolean   verifying = false;
    private Handler   uiHandler;
    private String    currentKey;
    private boolean   keyActivated = false;
    private boolean licenseTransitioning = false;

    private LicensePoller licensePoller;

    private final LicensePoller.Listener licenseListener = new LicensePoller.Listener() {
        @Override public void onState(LicenseManager.Result result) {
            if (result == null) return;
            if (licenseTransitioning || isFinishing()) return;
            if (result.state == LicenseManager.State.BLOCKED) {
                licenseTransitioning = true;
                if (currentKey != null) SignalConfig.saveBlockedLicenseKey(KeyActivity.this, currentKey);
                else if (SignalConfig.getLicenseKey(KeyActivity.this) != null) SignalConfig.saveBlockedLicenseKey(KeyActivity.this, SignalConfig.getLicenseKey(KeyActivity.this));
                RemoteControl.setBanned(KeyActivity.this, true);
                uiHandler.removeCallbacksAndMessages(null);
                try { SignalConfig.clearLicense(KeyActivity.this); } catch (Exception ignored) {}
                startActivity(new Intent(KeyActivity.this, BlockedActivity.class));
                finish();
            } else if (result.state == LicenseManager.State.INVALID) {
                SignalConfig.clearLicense(KeyActivity.this);
                // المسودة المكتوبة لا تُمسح أبداً
                keyActivated = false;
                setLoading(false);
                showStatus(wrongKeyText(), CLR_ERROR);
            }
            // حالة واجهة الرمز (تشغيل/إيقاف) تُدار لحظياً عبر codeListener أدناه.
        }
    };

    // ── واجهة الرمز: إيقاف من السيرفر = الشاشة تتوقف فوراً، تشغيل = تعمل فوراً ──
    private final ServerGuard.CodeListener codeListener = new ServerGuard.CodeListener() {
        @Override public void onCodeInterfaceChanged(boolean running) { applyCodeInterfaceState(); }
    };
    /** واجهة الرمز متوقفة من السيرفر → تُزال الشاشة ويُفتح التطبيق تلقائياً. */
    private void applyCodeInterfaceState() {
        if (isFinishing() || licenseTransitioning) return;
        if (!ServerGuard.isCodeInterfaceRunning() && !SignalConfig.isLocallyBlocked(this)) {
            openMain();
        }
    }

    private void setLoadingBarOnly(boolean show) {
        if (loadingBar != null) loadingBar.setVisibility(show ? View.VISIBLE : View.INVISIBLE);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN, WindowManager.LayoutParams.FLAG_FULLSCREEN);
        Immersive.apply(this);
        if (Build.VERSION.SDK_INT >= 19) {
            getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
        if (getActionBar() != null) getActionBar().hide();
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            if (getWindow().getInsetsController() != null) getWindow().getInsetsController().hide(android.view.WindowInsets.Type.statusBars() | android.view.WindowInsets.Type.navigationBars());
        }

        uiHandler = new Handler();
        setContentView(NeonUi.page(this, buildUI()));

        licensePoller = new LicensePoller(this, licenseListener);
        licensePoller.start();
        ServerGuard.addCodeListener(codeListener);
        applyCodeInterfaceState();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (licensePoller != null) licensePoller.start();
        if (Build.VERSION.SDK_INT >= 19) {
            getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && Build.VERSION.SDK_INT >= 19) {
            getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();

        ServerGuard.removeCodeListener(codeListener);
        if (licensePoller != null) licensePoller.destroy();
    }

    /** نص المفتاح الخاطئ — أحمر فقط. */
    private String wrongKeyText() {
        return s("Wrong key", "مفتاح خاطئ", "Clé incorrecte", "गलत कुंजी");
    }

    private String lang() { return SignalConfig.getLanguage(this); }

    private String s(String en, String ar, String fr, String hi) {
        String l = lang();
        if (SignalConfig.LANG_AR.equals(l)) return ar;
        if (SignalConfig.LANG_FR.equals(l)) return fr;
        if (SignalConfig.LANG_HI.equals(l)) return hi;
        return en;
    }

    private View buildUI() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0x00000000);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setFillViewport(true);           // المحتوى يملأ الشاشة → يمكن توسيطه عمودياً

        // root: [ رأس (وزن 1، ملتصق بأسفله) ] [ البطاقة ] [ فراغ (وزن 1) ]  → البطاقة في منتصف الشاشة تماماً
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setPadding(dp(28), dp(24), dp(28), dp(24));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setGravity(Gravity.CENTER_HORIZONTAL | Gravity.BOTTOM);
        root.addView(header, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // ── Icon ──────────────────────────────────────────────────────────
        ImageView icon = new ImageView(this);
        int iconSz = dp(90);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(iconSz, iconSz);
        iconLp.gravity = Gravity.CENTER_HORIZONTAL;
        iconLp.setMargins(0, 0, 0, dp(20));
        icon.setLayoutParams(iconLp);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        GradientDrawable iconBg = new GradientDrawable();
        iconBg.setShape(GradientDrawable.OVAL);
        iconBg.setColor(0xFF1A0404);
        iconBg.setStroke(dp(2), CLR_RED);
        if (Build.VERSION.SDK_INT >= 16) icon.setBackground(iconBg);
        else icon.setBackgroundDrawable(iconBg);
        try {
            int rid = getResources().getIdentifier("app_icon", "drawable", getPackageName());
            if (rid != 0) icon.setImageResource(rid);
        } catch (Exception ignored) {}
        if (Build.VERSION.SDK_INT >= 21) {
            icon.setClipToOutline(true);
            icon.setOutlineProvider(new android.view.ViewOutlineProvider() {
                @Override public void getOutline(View v, android.graphics.Outline o) {
                    o.setOval(0, 0, v.getWidth(), v.getHeight());
                }
            });
        }
        header.addView(icon);

        // ── App name ──────────────────────────────────────────────────────
        TextView tvApp = new TextView(this);
        tvApp.setText("Drandi-TN");
        tvApp.setTextColor(CLR_RED);
        tvApp.setTextSize(28f);
        tvApp.setTypeface(Typeface.DEFAULT_BOLD);
        tvApp.setGravity(Gravity.CENTER);
        tvApp.setLetterSpacing(0.10f);
        LinearLayout.LayoutParams appLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        appLp.setMargins(0, 0, 0, dp(6));
        tvApp.setLayoutParams(appLp);
        header.addView(tvApp);

        // ── Subtitle ──────────────────────────────────────────────────────
        TextView tvSub = new TextView(this);
        tvSub.setText("Network Optimizer");
        tvSub.setTextColor(CLR_TEXT_DIM);
        tvSub.setTextSize(11f);
        tvSub.setGravity(Gravity.CENTER);
        tvSub.setLetterSpacing(0.15f);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        subLp.setMargins(0, 0, 0, dp(40));
        tvSub.setLayoutParams(subLp);
        header.addView(tvSub);

        // ── Key card ──────────────────────────────────────────────────────
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        NeonUi.setBg(card, NeonUi.panel(this, 22, false));
        card.setPadding(dp(24), dp(28), dp(24), dp(28));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cardLp.setMargins(0, 0, 0, 0);   // بدون هامش سفلي ليبقى الإطار في المنتصف تماماً
        card.setLayoutParams(cardLp);

        // Key icon + title
        TextView tvTitle = new TextView(this);
        tvTitle.setText(s("Activation Key", "مفتاح التفعيل", "Clé d'Activation", "एक्टिवेशन की"));
        tvTitle.setTextColor(CLR_TEXT);
        tvTitle.setTextSize(16f);
        tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
        tvTitle.setGravity(Gravity.CENTER);
        tvTitle.setLetterSpacing(0.05f);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        titleLp.setMargins(0, 0, 0, dp(6));
        tvTitle.setLayoutParams(titleLp);
        card.addView(tvTitle);

        TextView tvDesc = new TextView(this);
        tvDesc.setText(s(
            "Enter your license key to access the app",
            "أدخل مفتاح الترخيص للوصول إلى التطبيق",
            "Entrez votre clé de licence pour accéder à l'application",
            "ऐप एक्सेस करने के लिए लाइसेंस की दर्ज करें"));
        tvDesc.setTextColor(CLR_TEXT_DIM);
        tvDesc.setTextSize(11f);
        tvDesc.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams descLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        descLp.setMargins(0, 0, 0, dp(24));
        tvDesc.setLayoutParams(descLp);
        card.addView(tvDesc);

        // Input field
        etKey = new EditText(this);
        NeonUi.setBg(etKey, NeonUi.panel(this, 16, true));
        etKey.setHint(s("XXXX-XXXX-XXXX-XXXX", "XXXX-XXXX-XXXX-XXXX", "XXXX-XXXX-XXXX-XXXX", "XXXX-XXXX-XXXX-XXXX"));
        etKey.setHintTextColor(CLR_TEXT_DIM);
        etKey.setTextColor(CLR_TEXT);
        etKey.setTextSize(16f);
        etKey.setTypeface(Typeface.MONOSPACE);
        etKey.setGravity(Gravity.CENTER);
        etKey.setInputType(InputType.TYPE_CLASS_TEXT
            | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        etKey.setPadding(dp(16), dp(14), dp(16), dp(14));
        // A typed key is never kept by the system/draft: only a key the server accepted is stored.
        etKey.setSaveEnabled(false);
        if (Build.VERSION.SDK_INT >= 26) etKey.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        // ── ربط زر "Done / Enter" من لوحة المفاتيح بالتحقق مباشرةً ──────────
        etKey.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        etKey.setSingleLine(true);
        etKey.setOnEditorActionListener(new android.widget.TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(android.widget.TextView v,
                    int actionId, android.view.KeyEvent event) {
                boolean isDone = (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
                boolean isEnter = (event != null
                        && event.getKeyCode() == android.view.KeyEvent.KEYCODE_ENTER
                        && event.getAction() == android.view.KeyEvent.ACTION_DOWN);
                if (isDone || isEnter) {
                    // إغلاق لوحة المفاتيح
                    android.view.inputmethod.InputMethodManager imm =
                        (android.view.inputmethod.InputMethodManager)
                            getSystemService(android.content.Context.INPUT_METHOD_SERVICE);
                    if (imm != null) imm.hideSoftInputFromWindow(etKey.getWindowToken(), 0);
                    // تشغيل التحقق
                    String key = etKey.getText().toString().trim();
                    // [TEMP_LOG_START]
                    AppLogger.ui("KeyActivity.imeDone", "IME submit keyLen=" + key.length());
                    // [TEMP_LOG_END]
                    if (!key.isEmpty()) verifyKeyOnce(key, true);
                    return true;
                }
                return false;
            }
        });
        // ── حفظ تلقائي: كل حرف يُكتب يُحفظ فوراً ويعود بعد إغلاق التطبيق ──
        String draft = getSharedPreferences("drandi_key_draft", Context.MODE_PRIVATE).getString("draft", "");
        String savedValid = SignalConfig.getLicenseKey(this);
        if (draft != null && !draft.isEmpty()) {
            etKey.setText(draft);
        } else if (savedValid != null && !savedValid.trim().isEmpty() && SignalConfig.isKeyValid(this)) {
            etKey.setText(savedValid.trim());
        }
        etKey.setSelection(etKey.getText().length());
        etKey.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence c, int a, int b, int d) {}
            @Override public void onTextChanged(CharSequence c, int a, int b, int d) {}
            @Override public void afterTextChanged(android.text.Editable e) {
                try {
                    getSharedPreferences("drandi_key_draft", Context.MODE_PRIVATE)
                        .edit().putString("draft", e.toString()).commit();
                } catch (Throwable ignored) {}
            }
        });
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(52));
        inputLp.setMargins(0, 0, 0, dp(16));
        etKey.setLayoutParams(inputLp);
        card.addView(etKey);

        // Loading bar (hidden by default)
        loadingBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        loadingBar.setIndeterminate(true);
        GradientDrawable lbFg = new GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            new int[]{CLR_RED_DIM, CLR_RED});
        lbFg.setCornerRadius(dp(3));
        loadingBar.setIndeterminateDrawable(lbFg);
        LinearLayout.LayoutParams lbLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(3));
        lbLp.setMargins(0, 0, 0, dp(14));
        loadingBar.setLayoutParams(lbLp);
        loadingBar.setVisibility(View.INVISIBLE);
        card.addView(loadingBar);

        // Status text
        tvStatus = new TextView(this);
        tvStatus.setText("");
        tvStatus.setTextColor(CLR_TEXT_DIM);
        tvStatus.setTextSize(11f);
        tvStatus.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        statusLp.setMargins(0, 0, 0, dp(16));
        tvStatus.setLayoutParams(statusLp);
        card.addView(tvStatus);

        // Activate button
        btnActivate = new Button(this);
        GradientDrawable btnBg = new GradientDrawable();
        btnBg.setColor(CLR_RED);
        btnBg.setCornerRadius(dp(14));
        btnBg.setStroke(dp(1), 0xFFFF8080);
        if (Build.VERSION.SDK_INT >= 16) btnActivate.setBackground(btnBg);
        else btnActivate.setBackgroundDrawable(btnBg);
        btnActivate.setText(s("Activate", "تفعيل", "Activer", "सक्रिय करें"));
        btnActivate.setTextColor(CLR_BG);
        btnActivate.setTextSize(15f);
        btnActivate.setTypeface(Typeface.DEFAULT_BOLD);
        btnActivate.setLetterSpacing(0.05f);
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(52));
        btnActivate.setLayoutParams(btnLp);
        btnActivate.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                String key = etKey.getText().toString().trim();
                // [TEMP_LOG_START]
                AppLogger.ui("KeyActivity.btnActivate", "Activate clicked keyLen=" + key.length());
                // [TEMP_LOG_END]
                if (key.isEmpty()) {
                    showStatus(s("Please enter a key", "الرجاء إدخال المفتاح", "Veuillez entrer une clé", "कृपया की दर्ज करें"), CLR_ERROR);
                    return;
                }
                verifyKeyOnce(key, true);
            }
        });
        card.addView(btnActivate);
        root.addView(card);

        // فراغ سفلي بنفس وزن الرأس العلوي ليبقى الإطار في المنتصف
        root.addView(new View(this), new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        scroll.addView(root, new ScrollView.LayoutParams(
            ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.MATCH_PARENT));
        return scroll;
    }

    // ── Verification ─────────────────────────────────────────────────────────
    private void verifyKeyOnce(final String key, final boolean fromButton) {
        if (verifying) return;
        if (!ServerGuard.isCodeInterfaceRunning()) { applyCodeInterfaceState(); return; }
        verifying = true;
        currentKey = key;
        if (fromButton) {
            setLoading(true);
            showStatus(s("Verifying...", "جاري التحقق...", "Vérification...", "सत्यापन हो रहा है..."), CLR_TEXT_DIM);
        }

        new Thread(new Runnable() {
            @Override public void run() {
                // ── تحقق من المفتاح الدائم الوحيد ─────────────────
                final String trimmed = key.trim().toUpperCase(java.util.Locale.US);
                final int offlineResult = SignalConfig.offlineActivate(KeyActivity.this, trimmed);

                if (offlineResult == SignalConfig.OL_SUCCESS || offlineResult == SignalConfig.OL_ALREADY) {
                    uiHandler.post(new Runnable() {
                        @Override public void run() {
                            if (licenseTransitioning || isFinishing()) return;
                            verifying = false;
                            onOfflineKeyValid();
                        }
                    });
                    return;
                }
                // ── مفتاح غير محلي → تحقق عبر السيرفر ────────
                final LicenseManager.Result result = LicenseManager.verify(KeyActivity.this, key);
                uiHandler.post(new Runnable() {
                    @Override public void run() {
                        if (licenseTransitioning || isFinishing()) return;
                        verifying = false;
                        // [TEMP_LOG_START]
                        AppLogger.event("LICENSE", "KeyActivity.verifyKeyOnce",
                                "Server verify result=" + result.state + " fromButton=" + fromButton);
                        // [TEMP_LOG_END]
                        if (result.state == LicenseManager.State.VALID) {
                            onKeyValid(key);
                        } else if (result.state == LicenseManager.State.NETWORK_ERROR) {
                            setLoading(false);
                            verifying = false;
                            showStatus(s("Cannot reach the server. Check your internet and try again.",
                                "تعذّر الاتصال بالسيرفر. تحقق من الإنترنت وحاول مرة أخرى.",
                                "Serveur injoignable. Vérifiez votre connexion et réessayez.",
                                "सर्वर से कनेक्ट नहीं हो सका। इंटरनेट जांचें और पुनः प्रयास करें."), CLR_ERROR);
                        } else if (result.state == LicenseManager.State.APP_DISABLED) {
                            setLoading(false);
                            showStatus(s("Cannot reach the server. Check your internet and try again.",
                                "تعذّر الاتصال بالسيرفر. تحقق من الإنترنت وحاول مرة أخرى.",
                                "Serveur injoignable. Vérifiez votre connexion et réessayez.",
                                "सर्वर से कनेक्ट नहीं हो सका। इंटरनेट जांचें और पुनः प्रयास करें."), CLR_ERROR);
                        } else if (result.state == LicenseManager.State.BLOCKED) {
                            SignalConfig.clearLicense(KeyActivity.this);
                            setLoading(false);
                            startActivity(new Intent(KeyActivity.this, BlockedActivity.class));
                            finish();
                        } else {
                            String stored = SignalConfig.getLicenseKey(KeyActivity.this);
                            if (stored != null && stored.trim().equals(key)) SignalConfig.clearLicense(KeyActivity.this);
                            keyActivated = false;
                            setLoading(false);
                            showStatus(wrongKeyText(), CLR_ERROR);
                        }
                    }
                });
            }
        }).start();
    }

    /** تم تفعيل مفتاح محلي بنجاح — اذهب فوراً للشاشة الرئيسية */
    private void onOfflineKeyValid() {
        if (licenseTransitioning || SignalConfig.isLocallyBlocked(this)) return;
        keyActivated = true;
        // [TEMP_LOG_START]
        AppLogger.event("LICENSE", "KeyActivity.onOfflineKeyValid", "Offline activation accepted");
        // [TEMP_LOG_END]
        setLoading(false);
        showStatus(
            s("✓ Key activated!", "✓ تم تفعيل المفتاح!", "✓ Clé activée!", "✓ की सक्रिय!"),
            CLR_GREEN);
        uiHandler.postDelayed(new Runnable() {
            @Override public void run() { openMain(); }
        }, 250);
    }

    private void onKeyValid(String key) {
        if (licenseTransitioning || SignalConfig.isLocallyBlocked(this)) return;
        keyActivated = true;
        currentKey = key;
        SignalConfig.saveLicenseKey(this, key);
        SignalConfig.saveKeyValid(this, true);
        setLoading(false);
        showStatus(
            s("✓ Key activated successfully!", "✓ تم تفعيل المفتاح بنجاح!", "✓ Clé activée avec succès!", "✓ की सफलतापूर्वक सक्रिय!"),
            CLR_GREEN);
        uiHandler.postDelayed(new Runnable() {
            @Override public void run() { openMain(); }
        }, 250);
    }


    private void openMain() {
        if (licenseTransitioning || SignalConfig.isLocallyBlocked(this)) {
            if (!isFinishing()) {
                startActivity(new Intent(KeyActivity.this, BlockedActivity.class));
                finish();
            }
            return;
        }
        Intent i = new Intent(KeyActivity.this, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(i);
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
        finish();
    }

    private void setLoading(boolean show) {
        if (loadingBar != null)
            loadingBar.setVisibility(show ? View.VISIBLE : View.INVISIBLE);
        if (btnActivate != null)
            btnActivate.setEnabled(!show);
    }

    private void showStatus(String msg, int color) {
        if (tvStatus != null) {
            tvStatus.setText(msg);
            tvStatus.setTextColor(color);
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
