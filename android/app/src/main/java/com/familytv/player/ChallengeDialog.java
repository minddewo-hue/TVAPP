package com.familytv.player;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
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
        skipOrFinish.setText("跳过，回首页");
        skipOrFinish.setTextColor(0xFFFFFFFF);
        skipOrFinish.setBackground(roundRect(ctx, 0xFF343E52, 10));
        LinearLayout.LayoutParams finishLp = new LinearLayout.LayoutParams(dp(ctx, 180), dp(ctx, 44));
        finishLp.gravity = Gravity.END;
        finishLp.topMargin = dp(ctx, 10);
        root.addView(skipOrFinish, finishLp);

        AlertDialog dialog = new AlertDialog.Builder(ctx).setView(root).create();
        skipOrFinish.setOnClickListener(v -> {
            dialog.dismiss();
            if (listener != null) listener.onDone();
        });

        JSONArray options = challenge.optJSONArray("options");
        Button firstOption = null;
        if (options != null) {
            final boolean[] answered = {false};
            for (int i = 0; i < options.length(); i++) {
                final int index = i;
                Button btn = new Button(ctx);
                btn.setAllCaps(false);
                btn.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                btn.setPadding(dp(ctx, 16), dp(ctx, 12), dp(ctx, 16), dp(ctx, 12));
                btn.setText((char) ('A' + i) + ".  " + options.optString(i, ""));
                btn.setTextSize(16);
                btn.setTextColor(0xFFFFFFFF);
                btn.setBackground(roundRect(ctx, CARD, 10));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
                lp.bottomMargin = dp(ctx, 10);
                optionsBox.addView(btn, lp);
                if (firstOption == null) firstOption = btn;

                btn.setOnClickListener(v -> {
                    if (answered[0]) return;
                    answered[0] = true;
                    for (int j = 0; j < optionsBox.getChildCount(); j++) {
                        optionsBox.getChildAt(j).setEnabled(false);
                    }
                    if (listener != null) {
                        listener.onSubmit(index, (correct, stars, explanation, tip) -> {
                            btn.setBackground(roundRect(ctx, correct ? 0xFF1F6E54 : 0xFF6B4E2E, 10));
                            String prefix = correct
                                ? "答对了！" + (stars > 0 ? " +" + stars + " 颗探索星  " : "")
                                : "很棒的思考！" + (stars > 0 ? " +" + stars + " 颗参与星  " : "");
                            feedback.setText(prefix + (explanation == null ? "" : explanation));
                            feedback.setVisibility(View.VISIBLE);
                            if (tip != null && !tip.isEmpty()) {
                                actionTipView.setText("现实小灵感：" + tip);
                                actionTipView.setVisibility(View.VISIBLE);
                            }
                            skipOrFinish.setText("收下星星，回首页");
                            skipOrFinish.setTextColor(0xFF141820);
                            skipOrFinish.setBackground(roundRect(ctx, GOLD, 10));
                            skipOrFinish.requestFocus();
                        });
                    }
                });
            }
        }

        final Button focusTarget = firstOption != null ? firstOption : skipOrFinish;
        dialog.setOnShowListener(d -> focusTarget.requestFocus());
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
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(ctx, radiusDp));
        return d;
    }

    private static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }
}
