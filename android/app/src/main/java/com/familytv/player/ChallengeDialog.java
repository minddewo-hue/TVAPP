package com.familytv.player;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.StateListDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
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
        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setPadding(dp(ctx, 26), dp(ctx, 22), dp(ctx, 26), dp(ctx, 22));

        TextView badge = text(ctx, "★ 观后 10 秒探索小挑战（答完点亮探索星）", 14, GOLD, true);
        root.addView(badge);

        String qText = challenge.optString("question", "这集里你觉得最有趣的是什么？");
        TextView question = text(ctx, qText, 19, 0xFFFFFFFF, true);
        question.setPadding(0, dp(ctx, 10), 0, dp(ctx, 16));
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
        actionTipView.setPadding(0, dp(ctx, 2), 0, dp(ctx, 14));
        root.addView(actionTipView);

        Button skipOrFinish = new Button(ctx);
        skipOrFinish.setText("跳过，继续播放 (60s)");
        skipOrFinish.setTextColor(0xFFFFFFFF);
        tvFocus(skipOrFinish, 0xFF343E52);
        LinearLayout.LayoutParams finishLp = new LinearLayout.LayoutParams(dp(ctx, 210), dp(ctx, 44));
        finishLp.gravity = Gravity.END;
        finishLp.topMargin = dp(ctx, 10);
        root.addView(skipOrFinish, finishLp);

        AlertDialog dialog = new AlertDialog.Builder(ctx).setView(root).create();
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
                skipOrFinish.setText((answered[0] ? "继续下一集 (" : "跳过，继续播放 (") + countdown[0] + "s)");
                handler.postDelayed(this, 1000);
            }
        };
        // TV firmwares often ship dialogs without a visible focus ring, so the
        // content view must own the keys and every control paints its own focus.
        root.setFocusableInTouchMode(true);
        root.setFocusable(true);
        root.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
        dialog.setOnKeyListener((d, keyCode, event) -> {
            if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER
                    || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                View focused = root.findFocus();
                if (focused instanceof Button && focused.isClickable()) {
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
                btn.setTextColor(0xFFFFFFFF);
                tvFocus(btn, CARD);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
                lp.bottomMargin = dp(ctx, 10);
                optionsBox.addView(btn, lp);
                if (firstOption == null) firstOption = btn;

                btn.setOnClickListener(v -> {
                    if (answered[0]) return;
                    answered[0] = true;
                    handler.removeCallbacks(tick);
                    for (int j = 0; j < optionsBox.getChildCount(); j++) {
                        optionsBox.getChildAt(j).setEnabled(false);
                    }
                    if (listener != null) {
                        listener.onSubmit(index, (correct, stars, explanation, tip) -> {
                            if (completed[0]) return;
                            btn.setBackground(roundRect(ctx, correct ? 0xFF1F6E54 : 0xFF6B4E2E, 10, false));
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
                            skipOrFinish.setText("继续下一集 (" + countdown[0] + "s)");
                            skipOrFinish.setTextColor(0xFF141820);
                            skipOrFinish.setBackground(roundRect(ctx, GOLD, 10, false));
                            skipOrFinish.requestFocus();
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

    private static GradientDrawable roundRect(Context ctx, int color, int radiusDp) {
        return roundRect(ctx, color, radiusDp, true);
    }

    private static GradientDrawable roundRect(Context ctx, int color, int radiusDp, boolean stroke) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(ctx, radiusDp));
        if (stroke) {
            d.setStroke(dp(ctx, 2), 0x55FFD665);
        }
        return d;
    }

    /** Paints a visible focus state for TV remotes, which otherwise hide the default focus ring. */
    private static void tvFocus(Button btn, int baseColor) {
        GradientDrawable normal = roundRect(btn.getContext(), baseColor, 10);
        GradientDrawable focusedBase = roundRect(btn.getContext(), CARD_FOCUSED, 10);
        focusedBase.setStroke(dp(btn.getContext(), 3), GOLD);
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused}, focusedBase);
        states.addState(new int[]{-android.R.attr.state_enabled}, normal);
        states.addState(new int[]{}, normal);
        btn.setBackground(states);
        btn.setFocusable(true);
        btn.setFocusableInTouchMode(true);
        btn.setOnFocusChangeListener((v, hasFocus) -> {
            if (v instanceof TextView) {
                ((TextView) v).setTextColor(hasFocus ? 0xFF141820 : 0xFFFFFFFF);
            }
        });
    }

    private static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }
}
