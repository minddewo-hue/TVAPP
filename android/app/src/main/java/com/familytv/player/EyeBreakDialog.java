package com.familytv.player;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

final class EyeBreakDialog {
    static AlertDialog build(Context ctx, int seconds, Runnable onFinish) {
        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(0xFF142A24);
        root.setPadding(dp(ctx, 32), dp(ctx, 28), dp(ctx, 32), dp(ctx, 28));

        TextView title = new TextView(ctx);
        title.setText("护眼小休息");
        title.setTextSize(24);
        title.setTextColor(0xFF80E3C2);
        title.setTypeface(null, Typeface.BOLD);
        title.setGravity(Gravity.CENTER);
        root.addView(title);

        TextView tip = new TextView(ctx);
        tip.setText("已经连续看 30 分钟啦！\n站起来看看窗外远处，伸个大懒腰吧。");
        tip.setTextSize(16);
        tip.setTextColor(0xFFE5F4EE);
        tip.setGravity(Gravity.CENTER);
        tip.setPadding(0, dp(ctx, 14), 0, dp(ctx, 18));
        root.addView(tip);

        TextView countdown = new TextView(ctx);
        countdown.setText(seconds + " 秒后继续播放");
        countdown.setTextSize(20);
        countdown.setTextColor(0xFFFFD665);
        countdown.setTypeface(null, Typeface.BOLD);
        countdown.setGravity(Gravity.CENTER);
        root.addView(countdown);

        Button resumeBtn = new Button(ctx);
        resumeBtn.setAllCaps(false);
        resumeBtn.setText("休息好了，继续看");
        resumeBtn.setTextSize(15);
        resumeBtn.setEnabled(false);
        resumeBtn.setAlpha(0.45f);
        resumeBtn.setTextColor(0xFF142A24);
        resumeBtn.setFocusable(true);
        resumeBtn.setFocusableInTouchMode(true);

        GradientDrawable normal = new GradientDrawable();
        normal.setColor(0xFF80E3C2);
        normal.setCornerRadius(dp(ctx, 10));
        GradientDrawable focused = new GradientDrawable();
        focused.setColor(0xFFFFD665);
        focused.setCornerRadius(dp(ctx, 10));
        focused.setStroke(dp(ctx, 3), 0xFFFFFFFF);
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused}, focused);
        states.addState(new int[]{android.R.attr.state_pressed}, focused);
        states.addState(new int[0], normal);
        resumeBtn.setBackground(states);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(ctx, 220), dp(ctx, 48));
        lp.topMargin = dp(ctx, 20);
        root.addView(resumeBtn, lp);

        AlertDialog dialog = new AlertDialog.Builder(ctx)
            .setView(root)
            .setCancelable(false)
            .create();

        Handler handler = new Handler(Looper.getMainLooper());
        final int[] left = {Math.max(10, seconds)};
        Runnable tick = new Runnable() {
            @Override
            public void run() {
                if (!dialog.isShowing()) return;
                left[0]--;
                if (left[0] <= 0) {
                    countdown.setText("眼睛充好电啦！");
                    resumeBtn.setEnabled(true);
                    resumeBtn.setAlpha(1f);
                    resumeBtn.requestFocus();
                } else {
                    countdown.setText(left[0] + " 秒后继续播放");
                    handler.postDelayed(this, 1000);
                }
            }
        };

        resumeBtn.setOnClickListener(v -> {
            handler.removeCallbacks(tick);
            dialog.dismiss();
            if (onFinish != null) onFinish.run();
        });
        dialog.setOnShowListener(d -> handler.postDelayed(tick, 1000));
        dialog.setOnDismissListener(d -> handler.removeCallbacks(tick));
        return dialog;
    }

    private static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }
}
