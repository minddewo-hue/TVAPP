package com.familytv.player;

import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONObject;

final class ChallengeDialog {
    interface Listener {
        void onSubmit(int selectedIndex, ResultCallback callback);
        void onDone();
    }

    interface ResultCallback {
        void onResult(boolean correct, int starsAwarded, String explanation, String actionTip);
    }

    private static final int BG = 0xFF151922;
    private static final int CARD = 0xFF232B3A;
    private static final int CARD_FOCUSED = 0xFF2E4B63;
    private static final int GOLD = 0xFFFFD665;
    private static final int MINT = 0xFF80E3C2;

    static AlertDialog build(Context ctx, JSONObject challenge, Listener listener) {
        return build(ctx, challenge, true, listener);
    }

    static AlertDialog build(Context ctx, JSONObject challenge, boolean autoNext, Listener listener) {
        ScrollView scroll = new ScrollView(ctx);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setBackgroundColor(BG);

        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setPadding(dp(ctx, 26), dp(ctx, 20), dp(ctx, 26), dp(ctx, 20));
        scroll.addView(root, new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView badge = text(ctx, "★ 观后 10 秒探索小挑战（答完点亮探索星）", 14, GOLD, true);
        root.addView(badge);

        String qText = challenge.optString("question", "这集里你觉得最有趣的是什么？");
        TextView question = text(ctx, qText, 19, 0xFFFFFFFF, true);
        question.setPadding(0, dp(ctx, 10), 0, dp(ctx, 14));
        root.addView(question);

        LinearLayout optionsBox = new LinearLayout(ctx);
        optionsBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(optionsBox);

        TextView feedback = text(ctx, "", 15, MINT, false);
        feedback.setVisibility(View.GONE);
        feedback.setPadding(0, dp(ctx, 12), 0, dp(ctx, 6));
        root.addView(feedback);

        TextView actionTipView = text(ctx, "", 14, GOLD, false);
        actionTipView.setVisibility(View.GONE);
        actionTipView.setPadding(0, dp(ctx, 2), 0, dp(ctx, 12));
        root.addView(actionTipView);

        final String skipPrefix = autoNext ? "跳过，继续播放 (" : "跳过，返回首页 (";
        final String donePrefix = autoNext ? "继续下一集 (" : "完成，返回首页 (";

        Button skipOrFinish = new Button(ctx);
        skipOrFinish.setAllCaps(false);
        skipOrFinish.setText(skipPrefix + "60s)");
        skipOrFinish.setTextSize(15);
        tvFocus(skipOrFinish, 0xFF343E52);
        LinearLayout.LayoutParams finishLp = new LinearLayout.LayoutParams(
            dp(ctx, 232), ViewGroup.LayoutParams.WRAP_CONTENT);
        finishLp.gravity = Gravity.END;
        finishLp.topMargin = dp(ctx, 10);
        skipOrFinish.setMinimumHeight(dp(ctx, 46));
        skipOrFinish.setPadding(dp(ctx, 16), dp(ctx, 10), dp(ctx, 16), dp(ctx, 10));
        root.addView(skipOrFinish, finishLp);

        AlertDialog dialog = new AlertDialog.Builder(ctx).setView(scroll).create();
        final Handler handler = new Handler(Looper.getMainLooper());
        final boolean[] completed = {false};
        final boolean[] answered = {false};
        final int[] countdown = {60};
        final Runnable finishOnce = () -> {
            if (completed[0]) return;
            completed[0] = true;
            handler.removeCallbacksAndMessages(null);
            if (dialog.isShowing()) dialog.dismiss();
            if (listener != null) listener.onDone();
        };
        final Runnable tick = new Runnable() {
            @Override
            public void run() {
                if (completed[0] || !dialog.isShowing()) return;
                countdown[0]--;
                if (countdown[0] <= 0) {
                    finishOnce.run();
                    return;
                }
                skipOrFinish.setText((answered[0] ? donePrefix : skipPrefix) + countdown[0] + "s)");
                handler.postDelayed(this, 1000);
            }
        };

        root.setFocusableInTouchMode(true);
        root.setFocusable(true);
        root.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
        dialog.setOnKeyListener((d, keyCode, event) -> {
            if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER
                    || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                View focused = scroll.findFocus();
                if (focused instanceof Button && focused.isClickable() && focused.isEnabled()) {
                    focused.performClick();
                    return true;
                }
            }
            return false;
        });
        skipOrFinish.setOnClickListener(v -> finishOnce.run());
        dialog.setOnCancelListener(d -> finishOnce.run());
        dialog.setOnDismissListener(d -> handler.removeCallbacksAndMessages(null));

        JSONArray options = challenge.optJSONArray("options");
        Button firstOption = null;
        if (options != null) {
            for (int i = 0; i < options.length(); i++) {
                final int index = i;
                Button btn = new Button(ctx);
                btn.setAllCaps(false);
                btn.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                btn.setPadding(dp(ctx, 16), dp(ctx, 12), dp(ctx, 16), dp(ctx, 12));
                btn.setText((char) ('A' + i) + ".  " + options.optString(i, ""));
                btn.setTextSize(16);
                tvFocus(btn, CARD);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.bottomMargin = dp(ctx, 10);
                optionsBox.addView(btn, lp);
                if (firstOption == null) firstOption = btn;

                btn.setOnClickListener(v -> {
                    if (answered[0]) return;
                    answered[0] = true;
                    handler.removeCallbacks(tick);
                    for (int j = 0; j < optionsBox.getChildCount(); j++) {
                        View child = optionsBox.getChildAt(j);
                        child.setEnabled(false);
                        child.setFocusable(false);
                    }
                    if (listener != null) {
                        listener.onSubmit(index, (correct, stars, explanation, tip) -> {
                            if (completed[0]) return;
                            GradientDrawable resultBg = roundRect(ctx, correct ? 0xFF1F6E54 : 0xFF6B4E2E, 10, false);
                            resultBg.setStroke(dp(ctx, 2), correct ? MINT : GOLD);
                            btn.setBackground(resultBg);
                            btn.setTextColor(0xFFFFFFFF);
                            String prefix = correct
                                ? "答对了！" + (stars > 0 ? " +" + stars + " 颗探索星  " : "")
                                : "很棒的思考！" + (stars > 0 ? " +" + stars + " 颗参与星  " : "");
                            feedback.setText(prefix + (explanation == null ? "" : explanation));
                            feedback.setVisibility(View.VISIBLE);
                            if (tip != null && !tip.isEmpty()) {
                                actionTipView.setText("现实小灵感：" + tip);
                                actionTipView.setVisibility(View.VISIBLE);
                            }
                            countdown[0] = 6;
                            skipOrFinish.setText(donePrefix + countdown[0] + "s)");
                            tvFocusPrimaryCta(skipOrFinish);
                            skipOrFinish.requestFocus();
                            scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
                            handler.postDelayed(tick, 1000);
                        });
                    }
                });
            }
        }

        final Button focusTarget = firstOption != null ? firstOption : skipOrFinish;
        dialog.setOnShowListener(d -> {
            focusTarget.requestFocus();
            handler.postDelayed(tick, 1000);
        });
        return dialog;
    }

    private static TextView text(Context ctx, String s, int sp, int color, boolean bold) {
        TextView tv = new TextView(ctx);
        tv.setText(s);
        tv.setTextSize(sp);
        tv.setTextColor(color);
        if (bold) tv.setTypeface(null, Typeface.BOLD);
        return tv;
    }

    private static GradientDrawable roundRect(Context ctx, int color, int radiusDp, boolean subtleStroke) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(ctx, radiusDp));
        if (subtleStroke) {
            d.setStroke(dp(ctx, 1), 0x44FFD665);
        }
        return d;
    }

    /**
     * High-contrast (>= 8.8:1) TV focus state: bright white text on deep slate-blue fill
     * with a crisp 3dp gold focus border.
     */
    private static void tvFocus(Button btn, int baseColor) {
        Context ctx = btn.getContext();
        GradientDrawable normal = roundRect(ctx, baseColor, 10, true);
        GradientDrawable focused = roundRect(ctx, CARD_FOCUSED, 10, false);
        focused.setStroke(dp(ctx, 3), GOLD);
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused}, focused);
        states.addState(new int[]{android.R.attr.state_pressed}, focused);
        states.addState(new int[0], normal);
        btn.setBackground(states);
        btn.setTextColor(0xFFFFFFFF);
        btn.setFocusable(true);
        btn.setFocusableInTouchMode(true);
    }

    /**
     * High-contrast (>= 12:1 when focused, >= 8.8:1 when unfocused) primary CTA button style
     * that preserves a visible focus ring after answering.
     */
    private static void tvFocusPrimaryCta(Button btn) {
        Context ctx = btn.getContext();
        GradientDrawable focused = roundRect(ctx, GOLD, 10, false);
        focused.setStroke(dp(ctx, 3), 0xFFFFFFFF);
        GradientDrawable normal = roundRect(ctx, CARD_FOCUSED, 10, false);
        normal.setStroke(dp(ctx, 2), GOLD);

        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused}, focused);
        states.addState(new int[]{android.R.attr.state_pressed}, focused);
        states.addState(new int[0], normal);
        btn.setBackground(states);

        ColorStateList textColors = new ColorStateList(
            new int[][]{
                new int[]{android.R.attr.state_focused},
                new int[]{android.R.attr.state_pressed},
                new int[0]
            },
            new int[]{0xFF141820, 0xFF141820, 0xFFFFFFFF}
        );
        btn.setTextColor(textColors);
    }

    private static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }
}
