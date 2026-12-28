package com.sylong.bluem.update;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.content.Intent;
import android.os.Bundle;
import android.os.PowerManager;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.*;

/** The private update center also guides first-time MicroG setup. */
public final class SetupActivity extends Activity {
    static final int INK = 0xff09111e;
    static final int SURFACE = 0xff142237;
    static final int TEXT = 0xfff1f6ff;
    static final int MUTED = 0xffadc0d2;
    static final int ACCENT = 0xff7ad9ff;
    private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
    private boolean active, entering, firstRun, backgroundStep;
    private TextView title, detail, counter;
    private ProgressBar progress;
    private Button primary, secondary, runtimeAction;
    private TextView runtimeInfo;
    private final Runnable watchInstall = new Runnable() {
        @Override public void run() {
            if (!active || isFinishing() || isDestroyed()) return;
            openWhenReady();
            if (firstRun && !entering) main.postDelayed(this, 700);
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        boolean missing = !StartupSupport.hasService(this);
        firstRun = state == null ? missing : state.getBoolean("first_run");
        getWindow().setStatusBarColor(INK);
        getWindow().setNavigationBarColor(INK);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR,
            new int[]{0xff102b48, INK, 0xff0b1728}));
        scroll.setClipToPadding(false);
        if (android.os.Build.VERSION.SDK_INT >= 35) {
            scroll.setOnApplyWindowInsetsListener((view, insets) -> {
                android.graphics.Insets bars = insets.getInsets(android.view.WindowInsets.Type.systemBars()
                    | android.view.WindowInsets.Type.displayCutout());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return insets;
            });
        }
        LinearLayout stage = new LinearLayout(this);
        stage.setOrientation(LinearLayout.VERTICAL);
        stage.setGravity(Gravity.CENTER);
        stage.setPadding(dp(16), dp(20), dp(16), dp(20));
        scroll.addView(stage);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(24), dp(22), dp(24), dp(22));
        GradientDrawable panel = shape(SURFACE, 20);
        panel.setStroke(Math.max(1, dp(1)), 0xff29435e);
        card.setBackground(panel);
        card.setElevation(dp(5));
        int maxWidth = Math.min(getResources().getDisplayMetrics().widthPixels - dp(32), dp(600));
        stage.addView(card, new LinearLayout.LayoutParams(maxWidth, -2));
        LinearLayout brand = new LinearLayout(this);
        brand.setGravity(Gravity.CENTER_VERTICAL);
        TextView mark = label("M", 20, INK, true);
        mark.setGravity(Gravity.CENTER);
        mark.setBackground(shape(ACCENT, 10));
        mark.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        brand.addView(mark, new LinearLayout.LayoutParams(dp(36), dp(36)));
        TextView caption = label(firstRun ? "藍色 M 初次設定" : "藍色 M 更新中心", 16, ACCENT, true);
        caption.setPadding(dp(12), 0, 0, 0);
        brand.addView(caption);
        card.addView(brand);

        title = label("", 26, TEXT, true);
        title.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        append(card, title, 13);
        detail = label("", 16, MUTED, false);
        detail.setLineSpacing(dp(3), 1);
        append(card, detail, 8);

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setProgressTintList(ColorStateList.valueOf(ACCENT));
        progress.setProgressBackgroundTintList(ColorStateList.valueOf(0xff304659));
        progress.setMax(100);
        progress.setContentDescription("更新下載進度");
        append(card, progress, 14);
        counter = label("", 15, ACCENT, true);
        counter.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        append(card, counter, 5);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        append(card, actions, 16);
        primary = button(true);
        actions.addView(primary, new LinearLayout.LayoutParams(0, dp(54), 1));
        secondary = button(false);
        LinearLayout.LayoutParams trailing = new LinearLayout.LayoutParams(-2, dp(54));
        trailing.leftMargin = dp(10);
        actions.addView(secondary, trailing);

        runtimeInfo = label("", 15, MUTED, false);
        runtimeInfo.setLineSpacing(dp(3), 1);
        runtimeInfo.setVisibility(View.GONE);
        append(card, runtimeInfo, 14);
        runtimeAction = button(false);
        runtimeAction.setVisibility(View.GONE);
        runtimeAction.setMinHeight(dp(50));
        append(card, runtimeAction, 10);

        setContentView(scroll);
        render(firstRun ? "準備 MicroG" : "檢查藍色 M 版本",
            firstRun ? "安裝 MicroG 後就能開啟 YouTube。" : "會在背景檢查已簽署的穩定版本。",
            -1, 0, 0, 0, "", null, firstRun ? "先關閉" : "返回", this::finish);
        StandaloneUpdates.attach(this);
    }

    private boolean runtimeAllowed;
    private int remainingChecks;
    private final Runnable refreshRuntime = () -> showRuntime(false);
    void setRuntimeVisible(boolean allowed) {
        runtimeAllowed = allowed && !firstRun && !backgroundStep;
        remainingChecks = 12;
        showRuntime(false);
    }
    private void showRuntime(boolean tapped) {
        main.removeCallbacks(refreshRuntime);
        if (runtimeInfo == null) return;
        runtimeInfo.setVisibility(View.GONE);
        runtimeAction.setVisibility(View.GONE);
        if (!runtimeAllowed || !active || isFinishing() || isDestroyed()) return;
        WebViewAdvice.State state = StreamRuntime.advice();
        if (state == WebViewAdvice.State.CHECKING && remainingChecks-- > 0) {
            main.postDelayed(refreshRuntime, 900);
        }
        String note;
        String action = null;
        android.content.pm.PackageInfo info;
        try { info = android.webkit.WebView.getCurrentWebViewPackage(); }
        catch (RuntimeException | LinkageError missing) { info = null; }
        if (info == null || info.packageName == null) {
            note = "找不到可用的 WebView。請在車機系統設定檢查，或洽車機原廠。";
        } else {
            String pkg = info.packageName;
            String current = pkg + "/" + info.getLongVersionCode();
            String name = "WebView " + (info.versionName == null ? "" : info.versionName) + "　";
            String tested = StreamRuntime.inspectedId();
            boolean playing = PlaybackRecovery.isPlaybackActive();
            WebViewAdvice.Route route = WebViewAdvice.route(state, runtimeAllowed, playing,
                tested, current, pkg);
            if (tested.isEmpty()) note = name + "尚未確認支援程度，請重新開啟藍色 M。";
            else if (!tested.equals(current)) note = name + "已變更，請重新開啟藍色 M 再檢查。";
            else if (state == WebViewAdvice.State.READY) note = name + "已支援長片所需的指令碼功能。";
            else if (state == WebViewAdvice.State.CHECKING) note = name + "正在檢查播放支援。";
            else if (state != WebViewAdvice.State.LIMITED) note = name + "這次未能完成檢查，下次開啟時再試。";
            else if (playing) note = name + "請先停止播放，再回來檢查更新。";
            else if (route == WebViewAdvice.Route.PLAY) {
                note = name + "播放支援受限。請在商店按「更新」，可在右上角啟用自動更新。更新後請重新開啟藍色 M。";
                action = "到 Google Play 檢查更新";
            } else if (route == WebViewAdvice.Route.SYSTEM) {
                note = name + "請透過車機原廠更新目前的 WebView，請勿自行更換提供者。";
                action = "檢視系統元件";
            } else note = name + "請重新開啟藍色 M 確認播放支援。";
            if (tapped && route != WebViewAdvice.Route.NONE && !PlaybackRecovery.isPlaybackActive()) {
                if (route == WebViewAdvice.Route.PLAY) {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW,
                            android.net.Uri.parse("https://play.google.com/store/apps/details?id=" + pkg))
                            .setPackage("com.android.vending"));
                        return;
                    } catch (RuntimeException unavailable) {
                        // No Play Store. Never download a replacement provider from a mirror or a browser.
                        runtimeInfo.setText(name + "Google Play 無法開啟。請透過車機原廠更新。");
                        runtimeInfo.setVisibility(View.VISIBLE);
                        runtimeAction.setText("檢視系統元件");
                        runtimeAction.setOnClickListener(v -> showProviderDetails(pkg, current));
                        runtimeAction.setVisibility(View.VISIBLE);
                        return;
                    }
                }
                showProviderDetails(pkg, current);
                return;
            }
        }
        runtimeInfo.setText(note);
        runtimeInfo.setVisibility(View.VISIBLE);
        if (action != null) {
            runtimeAction.setText(action);
            runtimeAction.setOnClickListener(v -> showRuntime(true));
            runtimeAction.setVisibility(View.VISIBLE);
        }
    }
    private void showProviderDetails(String pkg, String expected) {
        if (!active || !runtimeAllowed || isFinishing() || isDestroyed()) return;
        try {
            android.content.pm.PackageInfo info = android.webkit.WebView.getCurrentWebViewPackage();
            if (info == null || !expected.equals(info.packageName + "/" + info.getLongVersionCode())
                    || WebViewAdvice.route(StreamRuntime.advice(), runtimeAllowed,
                        PlaybackRecovery.isPlaybackActive(), StreamRuntime.inspectedId(), expected, pkg)
                       == WebViewAdvice.Route.NONE) {
                showRuntime(false); return;
            }
            startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.fromParts("package", pkg, null)).setPackage("com.android.settings"));
        } catch (RuntimeException | LinkageError unavailable) {
            runtimeInfo.setText("此車機無法開啟元件資訊，請洽原廠檢查 WebView。");
        }
        runtimeInfo.setVisibility(View.VISIBLE);
    }

    boolean isFirstRun() { return firstRun; }

    void render(String heading, String description, int percent, long bytes, long total,
                double rate, String firstLabel, Runnable firstAction, String secondLabel, Runnable secondAction) {
        if (backgroundStep || isFinishing() || isDestroyed()) return;
        renderContents(heading, description, percent, bytes, total, rate, firstLabel, firstAction, secondLabel, secondAction);
    }

    private void renderContents(String heading, String description, int percent, long bytes, long total,
                                double rate, String firstLabel, Runnable firstAction, String secondLabel, Runnable secondAction) {
        if (!heading.contentEquals(title.getText())) title.setText(heading);
        detail.setText(description);
        int visibility = percent < 0 ? View.GONE : View.VISIBLE;
        progress.setVisibility(visibility);
        counter.setVisibility(visibility);
        if (percent >= 0) {
            progress.setProgress(percent);
            String speed = rate > 0 && bytes < total
                ? String.format(java.util.Locale.TAIWAN, "   ·   %.1f MB/s", rate / 1000000.0) : "";
            counter.setText(String.format(java.util.Locale.TAIWAN, "%d%%    %.1f / %.1f MB%s",
                percent, bytes / 1000000.0, total / 1000000.0, speed));
        }
        primary.setVisibility(firstAction == null ? View.GONE : View.VISIBLE);
        primary.setText(firstLabel);
        primary.setOnClickListener(firstAction == null ? null : v -> firstAction.run());
        secondary.setText(secondLabel);
        secondary.setOnClickListener(v -> secondAction.run());
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private TextView label(String value, int size, int color, boolean bold) {
        TextView result = new TextView(this);
        result.setText(value);
        result.setTextSize(size);
        result.setTextColor(color);
        if (bold) result.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return result;
    }

    private void append(LinearLayout parent, View view, int spacing) {
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, -2);
        size.topMargin = dp(spacing);
        parent.addView(view, size);
    }

    private GradientDrawable shape(int color, int radius) {
        GradientDrawable result = new GradientDrawable();
        result.setColor(color);
        result.setCornerRadius(dp(radius));
        return result;
    }

    private Button button(boolean filled) {
        Button value = new Button(this);
        value.setAllCaps(false);
        value.setMaxLines(1);
        value.setAutoSizeTextTypeUniformWithConfiguration(13, 17, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
        value.setTextSize(16);
        value.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        value.setTextColor(filled ? INK : TEXT);
        value.setPadding(dp(14), 0, dp(14), 0);
        value.setBackground(new RippleDrawable(ColorStateList.valueOf(0x405398bb),
            shape(filled ? ACCENT : 0xff24394c, 11), null));
        return value;
    }

    @Override public void onResume() {
        super.onResume();
        active = true;
        if (firstRun) main.post(watchInstall);
        // The lifecycle callback may render the center inside super.onResume().
        else if (runtimeAllowed) showRuntime(false);
    }
    @Override public void onPause() {
        active = false; main.removeCallbacks(refreshRuntime); main.removeCallbacks(watchInstall); super.onPause();
    }
    private void openWhenReady() {
        // PackageManager can expose the APK before PackageInstaller has completed its transaction.
        if (getSharedPreferences("bluem_updates", MODE_PRIVATE).getInt("install_session", -1) >= 0) return;
        if (!firstRun || entering || !StartupSupport.hasService(this)) return;
        PowerManager power = getSystemService(PowerManager.class);
        boolean needsPermission = false;
        try { needsPermission = power != null && !power.isIgnoringBatteryOptimizations(StartupSupport.companion()); }
        catch (RuntimeException unsupported) { android.util.Log.i("BlueMUpdates", "POWER_SETTINGS_UNAVAILABLE"); }
        if (needsPermission) {
            if (!backgroundStep) {
                backgroundStep = true;
                renderContents("允許 MicroG 在背景執行", "請在 Android 確認，讓 MicroG 在切換畫面後繼續連線。",
                    -1, 0, 0, 0, "前往確認", () -> StartupSupport.openBatterySettings(this), "稍後", this::launchPlayer);
            }
            return;
        }
        launchPlayer();
    }

    private void launchPlayer() {
        entering = true;
        try {
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .setClassName(getPackageName(),"com.google.android.apps.youtube.app.watchwhile.MainActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            startActivity(home);
            finish();
        } catch (RuntimeException ignored) {
            entering = false;
        }
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        out.putBoolean("first_run", firstRun);
        super.onSaveInstanceState(out);
    }
}
