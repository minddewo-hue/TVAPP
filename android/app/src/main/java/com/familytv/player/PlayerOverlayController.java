package com.familytv.player;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Handler;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.TextView;

/**
 * Owns the 10-foot TV playback HUD overlay, center spinner/status card, top seek badge,
 * subtitle caption view, and D-pad focusable {@code quickBar} control strip.
 */
final class PlayerOverlayController {
    static final int PASSIVE_OVERLAY_DURATION_MS = 4000;
    static final int INTERACTIVE_OVERLAY_DURATION_MS = 8000;
    private static final int GOLD = 0xFFFFD665;

    interface Callbacks {
        void onBackToHome();
        void onSeekRelative(int deltaMs);
        void onSeekTo(int positionMs);
        void onTogglePlayPause();
        void onOpenSwitcher();
        void onPlayNextEpisode();
        void onMarkNotInterested();
        void onOpenMenu();
        int getVideoDuration();
        boolean isVideoPrepared();
        boolean isActivelyPlaying();
        String formatTime(int ms);
    }

    private final Context context;
    private final Handler handler;
    private final Callbacks callbacks;

    final ImageView loadingBackdrop;
    final LinearLayout overlay;
    final TextView status;
    final TextView title;
    final TextView detail;
    final SeekBar progress;
    final TextView hint;
    final LinearLayout quickBar;
    final TextView playPauseBtn;
    final LinearLayout center;
    final ProgressBar centerProgress;
    final TextView centerText;
    final TextView seekBadge;
    final TextView subtitleView;

    private final TextView[] quickButtons;
    private boolean userSeeking;
    private boolean interactiveMode;

    private final Runnable hideOverlayTask = this::hideOverlay;
    private final Runnable hideSeekBadgeTask = this::hideSeekBadge;

    PlayerOverlayController(Context context, FrameLayout root, Handler handler,
            int seekStepMs, Callbacks callbacks) {
        this.context = context;
        this.handler = handler;
        this.callbacks = callbacks;

        loadingBackdrop = new ImageView(context);
        loadingBackdrop.setScaleType(ImageView.ScaleType.CENTER_CROP);
        loadingBackdrop.setAlpha(0.38f);
        loadingBackdrop.setVisibility(View.GONE);
        root.addView(loadingBackdrop, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        overlay = new LinearLayout(context);
        overlay.setOrientation(LinearLayout.VERTICAL);
        overlay.setPadding(dp(26), dp(36), dp(26), dp(14));
        overlay.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            new int[]{0x00000000, 0xAA000000, 0xF0111216}));
        root.addView(overlay, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM));

        status = addOverlayText(14, 0xFFF8D583);
        status.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title = addOverlayText(19, 0xFFFFFFFF);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setMaxLines(1);
        title.setEllipsize(TextUtils.TruncateAt.END);
        detail = addOverlayText(14, 0xFFD2E0DB);
        detail.setVisibility(View.GONE);

        progress = new SeekBar(context);
        progress.setFocusable(false);
        progress.setProgressTintList(ColorStateList.valueOf(0xFFF8D583));
        progress.setProgressBackgroundTintList(ColorStateList.valueOf(0x55F5F2E8));
        progress.setThumbTintList(ColorStateList.valueOf(GOLD));
        progress.setPadding(0, dp(4), 0, dp(4));
        progress.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                if (fromUser && callbacks.isVideoPrepared()) {
                    showBadge(callbacks.formatTime(value) + " / "
                        + callbacks.formatTime(callbacks.getVideoDuration()));
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
                userSeeking = true;
                handler.removeCallbacks(hideOverlayTask);
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                userSeeking = false;
                if (callbacks.isVideoPrepared()) {
                    callbacks.onSeekTo(bar.getProgress());
                }
                showPassive();
            }
        });
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        barLp.setMargins(0, dp(8), 0, dp(6));
        overlay.addView(progress, barLp);

        hint = addOverlayText(13, 0xFFAFC2BA);
        hint.setVisibility(View.VISIBLE);

        quickBar = new LinearLayout(context);
        quickBar.setOrientation(LinearLayout.HORIZONTAL);
        quickBar.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams quickBarLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        quickBarLp.topMargin = dp(10);

        int sec = Math.max(1, seekStepMs / 1000);
        String[] quickLabels = {
            "返回选片",
            "快退" + sec + "秒",
            "暂停",
            "快进" + sec + "秒",
            "选集/队列",
            "下一集",
            "不感兴趣",
            "菜单"
        };
        quickButtons = new TextView[quickLabels.length];
        TextView createdPlayPause = null;
        for (int i = 0; i < quickLabels.length; i++) {
            final int actionIndex = i;
            boolean primary = (i == 2);
            TextView btn = buildQuickBarButton(quickLabels[i], primary);
            quickButtons[i] = btn;
            if (primary) {
                createdPlayPause = btn;
            }
            btn.setOnFocusChangeListener((v, hasFocus) -> {
                if (hasFocus && interactiveMode) {
                    scheduleAutoHide(INTERACTIVE_OVERLAY_DURATION_MS);
                }
            });
            btn.setOnClickListener(v -> {
                scheduleAutoHide(INTERACTIVE_OVERLAY_DURATION_MS);
                switch (actionIndex) {
                    case 0:
                        hideOverlay();
                        callbacks.onBackToHome();
                        break;
                    case 1:
                        callbacks.onSeekRelative(-seekStepMs);
                        break;
                    case 2:
                        callbacks.onTogglePlayPause();
                        break;
                    case 3:
                        callbacks.onSeekRelative(seekStepMs);
                        break;
                    case 4:
                        hideOverlay();
                        callbacks.onOpenSwitcher();
                        break;
                    case 5:
                        hideOverlay();
                        callbacks.onPlayNextEpisode();
                        break;
                    case 6:
                        hideOverlay();
                        callbacks.onMarkNotInterested();
                        break;
                    case 7:
                        hideOverlay();
                        callbacks.onOpenMenu();
                        break;
                    default:
                        break;
                }
            });
            LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            if (i > 0) btnLp.leftMargin = dp(8);
            quickBar.addView(btn, btnLp);
        }
        playPauseBtn = createdPlayPause;
        overlay.addView(quickBar, quickBarLp);

        center = new LinearLayout(context);
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(Gravity.CENTER);
        center.setPadding(dp(40), dp(32), dp(40), dp(32));
        GradientDrawable centerBg = new GradientDrawable();
        centerBg.setColor(0xCC0B191C);
        centerBg.setCornerRadius(dp(20));
        centerBg.setStroke(dp(1), 0x33F5F2E8);
        center.setBackground(centerBg);
        centerProgress = new ProgressBar(context);
        centerProgress.setIndeterminateTintList(ColorStateList.valueOf(0xFFF8D583));
        LinearLayout.LayoutParams spinnerLp = new LinearLayout.LayoutParams(dp(38), dp(38));
        spinnerLp.gravity = Gravity.CENTER_HORIZONTAL;
        center.addView(centerProgress, spinnerLp);
        centerText = new TextView(context);
        centerText.setTextSize(18);
        centerText.setTextColor(0xFFF5F2E8);
        centerText.setGravity(Gravity.CENTER);
        centerText.setPadding(0, dp(14), 0, 0);
        center.addView(centerText, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(center, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER));
        center.setVisibility(View.GONE);

        seekBadge = new TextView(context);
        seekBadge.setTextSize(18);
        seekBadge.setTextColor(0xFFF5F2E8);
        seekBadge.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        seekBadge.setGravity(Gravity.CENTER);
        seekBadge.setPadding(dp(24), dp(12), dp(24), dp(12));
        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setColor(0xCC0B191C);
        badgeBg.setCornerRadius(dp(14));
        badgeBg.setStroke(dp(1), 0x33F5F2E8);
        seekBadge.setBackground(badgeBg);
        FrameLayout.LayoutParams badgeParams = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        badgeParams.topMargin = dp(40);
        seekBadge.setVisibility(View.GONE);
        root.addView(seekBadge, badgeParams);

        subtitleView = new TextView(context);
        subtitleView.setTextSize(20);
        subtitleView.setTextColor(0xFFF5F2E8);
        subtitleView.setGravity(Gravity.CENTER);
        subtitleView.setMaxLines(3);
        subtitleView.setEllipsize(TextUtils.TruncateAt.END);
        subtitleView.setPadding(dp(18), dp(8), dp(18), dp(8));
        GradientDrawable subBg = new GradientDrawable();
        subBg.setColor(0xB30B1210);
        subBg.setCornerRadius(dp(10));
        subtitleView.setBackground(subBg);
        FrameLayout.LayoutParams subParams = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        subParams.bottomMargin = dp(195);
        subParams.leftMargin = dp(48);
        subParams.rightMargin = dp(48);
        subtitleView.setVisibility(View.GONE);
        root.addView(subtitleView, subParams);
    }

    boolean isUserSeeking() {
        return userSeeking;
    }

    boolean isInteractiveFocused() {
        return interactiveMode && overlay.getVisibility() == View.VISIBLE && quickBar.hasFocus();
    }

    void showPassive() {
        overlay.setVisibility(View.VISIBLE);
        if (!isInteractiveFocused()) {
            interactiveMode = false;
            scheduleAutoHide(PASSIVE_OVERLAY_DURATION_MS);
        } else {
            scheduleAutoHide(INTERACTIVE_OVERLAY_DURATION_MS);
        }
    }

    void summonInteractive() {
        interactiveMode = true;
        overlay.setVisibility(View.VISIBLE);
        if (playPauseBtn != null && !quickBar.hasFocus()) {
            playPauseBtn.requestFocus();
        }
        scheduleAutoHide(INTERACTIVE_OVERLAY_DURATION_MS);
    }

    void hideOverlay() {
        interactiveMode = false;
        handler.removeCallbacks(hideOverlayTask);
        if (quickBar.hasFocus()) {
            quickBar.clearFocus();
        }
        overlay.setVisibility(View.GONE);
    }

    boolean handleInteractiveKeyDown(int keyCode) {
        if (!isInteractiveFocused()) {
            return false;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
            hideOverlay();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
            scheduleAutoHide(INTERACTIVE_OVERLAY_DURATION_MS);
            return false; // Let standard ViewGroup horizontal focus move across quickBar buttons!
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER
                || keyCode == KeyEvent.KEYCODE_ENTER
                || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            View focused = quickBar.findFocus();
            if (focused != null) {
                focused.performClick();
                return true;
            }
        }
        return false;
    }

    void showBadge(CharSequence text) {
        seekBadge.setText(text);
        seekBadge.setVisibility(View.VISIBLE);
        handler.removeCallbacks(hideSeekBadgeTask);
        handler.postDelayed(hideSeekBadgeTask, 1400);
    }

    private void hideSeekBadge() {
        if (seekBadge != null) {
            seekBadge.setVisibility(View.GONE);
        }
    }

    void showCenter(CharSequence text, boolean spinner) {
        centerText.setText(text);
        centerProgress.setVisibility(spinner ? View.VISIBLE : View.GONE);
        center.setVisibility(View.VISIBLE);
    }

    void hideCenter() {
        center.setVisibility(View.GONE);
    }

    void hideLoadingBackdrop() {
        loadingBackdrop.setVisibility(View.GONE);
        loadingBackdrop.setImageDrawable(null);
        loadingBackdrop.setTag(null);
    }

    void cancelTimers() {
        handler.removeCallbacks(hideOverlayTask);
        handler.removeCallbacks(hideSeekBadgeTask);
    }

    private void scheduleAutoHide(long delayMs) {
        handler.removeCallbacks(hideOverlayTask);
        if (callbacks.isActivelyPlaying() || interactiveMode) {
            handler.postDelayed(hideOverlayTask, delayMs);
        }
    }

    private TextView buildQuickBarButton(String label, boolean primary) {
        TextView btn = new TextView(context);
        btn.setId(View.generateViewId());
        btn.setText(label);
        btn.setTextSize(14);
        btn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(dp(14), dp(7), dp(14), dp(7));
        btn.setFocusable(true);
        btn.setFocusableInTouchMode(true);
        btn.setClickable(true);

        GradientDrawable focused = new GradientDrawable();
        focused.setCornerRadius(dp(16));
        focused.setColor(GOLD);
        focused.setStroke(dp(3), Color.WHITE);

        GradientDrawable normal = new GradientDrawable();
        normal.setCornerRadius(dp(16));
        normal.setColor(primary ? 0x55FFD665 : 0x33FFFFFF);
        normal.setStroke(dp(1), primary ? GOLD : 0x44FFFFFF);

        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[]{android.R.attr.state_focused}, focused);
        bg.addState(new int[]{android.R.attr.state_pressed}, focused);
        bg.addState(new int[0], normal);
        btn.setBackground(bg);

        ColorStateList colors = new ColorStateList(
            new int[][]{
                new int[]{android.R.attr.state_focused},
                new int[]{android.R.attr.state_pressed},
                new int[0]
            },
            new int[]{0xFF14161B, 0xFF14161B, 0xFFF5F7FA}
        );
        btn.setTextColor(colors);
        return btn;
    }

    private TextView addOverlayText(int sizeSp, int color) {
        TextView tv = new TextView(context);
        tv.setTextSize(sizeSp);
        tv.setTextColor(color);
        overlay.addView(tv);
        return tv;
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, value, context.getResources().getDisplayMetrics()));
    }
}
