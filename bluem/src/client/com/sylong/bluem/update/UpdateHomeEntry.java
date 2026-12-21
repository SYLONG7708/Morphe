package com.sylong.bluem.update;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;

/** Small in-app entry attached to the home header when the app is idle. */
final class UpdateHomeEntry {
    private Button button;
    private boolean highlighted;

    void update(Activity activity, String text, boolean ready) {
        View content = activity.getWindow().getDecorView();
        if (!(content instanceof FrameLayout) || PlaybackRecovery.isPlaybackActive()) {
            clear();
            return;
        }
        FrameLayout frame = (FrameLayout) content;
        int iconId = activity.getResources().getIdentifier("youtube_logo", "id", activity.getPackageName());
        View logo = iconId == 0 ? null : frame.findViewById(iconId);
        if (logo == null || !logo.isShown()) {
            int backup = activity.getResources().getIdentifier("logo", "id", activity.getPackageName());
            logo = backup == 0 ? null : frame.findViewById(backup);
        }
        int toolbarId = activity.getResources().getIdentifier("toolbar", "id", activity.getPackageName());
        View toolbar = toolbarId == 0 ? null : frame.findViewById(toolbarId);
        if (logo == null || !logo.isShown() || toolbar == null || !toolbar.isShown()) {
            clear();
            return;
        }
        int[] origin = new int[2];
        int[] logoPosition = new int[2];
        int[] toolbarPosition = new int[2];
        frame.getLocationOnScreen(origin);
        logo.getLocationOnScreen(logoPosition);
        toolbar.getLocationOnScreen(toolbarPosition);
        int width = dp(activity, 106), height = dp(activity, 48);
        int inset = dp(activity, 12);
        boolean rtl = toolbar.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        int x = logoPosition[0] - origin[0] + (rtl ? -width - inset : logo.getWidth() + inset);
        int toolbarLeft = toolbarPosition[0] - origin[0];
        int toolbarRight = toolbarLeft + toolbar.getWidth();
        int y = toolbarPosition[1] - origin[1] + Math.max(0, (toolbar.getHeight() - height) / 2);
        if (logo.getWidth() == 0 || toolbar.getHeight() == 0 || y < 0
                || x < toolbarLeft + (rtl ? dp(activity, 112) : 0)
                || x + width > toolbarRight - (rtl ? 0 : dp(activity, 112))) {
            clear();
            return;
        }
        if (button == null || button.getParent() != frame) {
            clear();
            button = new Button(activity);
            button.setTextSize(14);
            button.setAllCaps(false);
            button.setPadding(dp(activity, 7), 0, dp(activity, 7), 0);
            button.setElevation(dp(activity, 2));
            button.setOnClickListener(v -> StandaloneUpdates.openCenter(activity));
            FrameLayout.LayoutParams layout = new FrameLayout.LayoutParams(width, height, Gravity.TOP | Gravity.LEFT);
            layout.leftMargin = x;
            layout.topMargin = y;
            frame.addView(button, layout);
            highlighted = !ready;
        }
        FrameLayout.LayoutParams layout = (FrameLayout.LayoutParams) button.getLayoutParams();
        if (layout.leftMargin != x || layout.topMargin != y) {
            layout.leftMargin = x;
            layout.topMargin = y;
            button.setLayoutParams(layout);
        }
        if (!text.contentEquals(button.getText())) button.setText(text);
        if (highlighted != ready) {
            highlighted = ready;
            button.setTextColor(ready ? SetupActivity.INK : SetupActivity.TEXT);
            GradientDrawable shape = new GradientDrawable();
            shape.setColor(ready ? SetupActivity.ACCENT : 0xff203247);
            shape.setCornerRadius(dp(activity, 24));
            button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x405398bb), shape, null));
        }
    }

    void clear() {
        if (button != null && button.getParent() instanceof ViewGroup) {
            ((ViewGroup) button.getParent()).removeView(button);
        }
        button = null;
    }

    private static int dp(Activity activity, int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }
}
