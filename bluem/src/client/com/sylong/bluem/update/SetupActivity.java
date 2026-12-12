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
    static final int INK = 0xff0d1522;
    static final int SURFACE = 0xff172434;
    static final int TEXT = 0xfff1f6ff;
    static final int MUTED = 0xffadc0d2;
    static final int ACCENT = 0xff72ddff;
    private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
    private boolean active, entering, firstRun, backgroundStep;
    private TextView title, detail, counter;
    private ProgressBar progress;
    private Button primary, secondary;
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
        scroll.setBackgroundColor(INK);
        LinearLayout stage = new LinearLayout(this);
        stage.setOrientation(LinearLayout.VERTICAL);
        stage.setGravity(Gravity.CENTER);
        stage.setPadding(dp(16), dp(20), dp(16), dp(20));
        scroll.addView(stage);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(24), dp(22), dp(24), dp(22));
        card.setBackground(shape(SURFACE, 18));
        int maxWidth = Math.min(getResources().getDisplayMetrics().widthPixels - dp(32), dp(600));
        stage.addView(card, new LinearLayout.LayoutParams(maxWidth, -2));
        card.addView(label(firstRun ? "藍色 M 初次設定" : "藍色 M 更新中心", 15, ACCENT, true));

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
        counter = label("", 14, MUTED, false);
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

        setContentView(scroll);
        render(firstRun ? "準備 MicroG" : "檢查藍色 M 版本",
            firstRun ? "安裝 MicroG 後就能開啟 YouTube。" : "會在背景檢查已簽署的穩定版本。",
            -1, 0, 0, "", null, firstRun ? "先關閉" : "返回", this::finish);
        StandaloneUpdates.attach(this);
    }

    boolean isFirstRun() { return firstRun; }

    void render(String heading, String description, int percent, long bytes, long total,
                String firstLabel, Runnable firstAction, String secondLabel, Runnable secondAction) {
        if (backgroundStep) return;
        renderContents(heading, description, percent, bytes, total, firstLabel, firstAction, secondLabel, secondAction);
    }

    private void renderContents(String heading, String description, int percent, long bytes, long total,
                                String firstLabel, Runnable firstAction, String secondLabel, Runnable secondAction) {
        title.setText(heading);
        detail.setText(description);
        int visibility = percent < 0 ? View.GONE : View.VISIBLE;
        progress.setVisibility(visibility);
        counter.setVisibility(visibility);
        if (percent >= 0) {
            progress.setProgress(percent);
            counter.setText(String.format(java.util.Locale.TAIWAN, "%d%%   %.1f / %.1f MB",
                percent, bytes / 1048576.0, total / 1048576.0));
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
    }
    @Override public void onPause() {
        active = false; main.removeCallbacks(watchInstall); super.onPause();
    }
    private void openWhenReady() {
        // PackageManager can expose the APK before PackageInstaller has completed its transaction.
        if (getSharedPreferences("bluem_updates", MODE_PRIVATE).getInt("install_session", -1) >= 0) return;
        if (!firstRun || entering || !StartupSupport.hasService(this)) return;
        PowerManager power = getSystemService(PowerManager.class);
        if (power != null && !power.isIgnoringBatteryOptimizations(UpdatePolicy.MICROG)) {
            if (!backgroundStep) {
                backgroundStep = true;
                renderContents("允許 MicroG 在背景執行", "請在 Android 確認，讓 MicroG 在切換畫面後繼續連線。",
                    -1, 0, 0, "前往確認", () -> StartupSupport.openBatterySettings(this), "稍後", this::launchPlayer);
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
