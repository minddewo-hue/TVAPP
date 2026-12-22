package com.familytv.player;

import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONObject;

final class PassportDialog {
    private static final int BG = 0xFF141820;
    private static final int CARD = 0xFF1E2430;
    private static final int CARD_FOCUSED = 0xFF2B3548;
    private static final int GOLD = 0xFFFFD665;
    private static final int MINT = 0xFF80E3C2;
    private static final int MUTED = 0xFFB5BECC;

    static AlertDialog build(Context ctx, JSONObject passport, Runnable onClose) {
        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setPadding(dp(ctx, 24), dp(ctx, 20), dp(ctx, 24), dp(ctx, 20));

        int totalStars = passport != null ? passport.optInt("totalStars", 0) : 0;
        int level = passport != null ? passport.optInt("explorerLevel", 1) : 1;
        int nextStars = passport != null ? passport.optInt("nextLevelStars", 10) : 10;

        TextView header = text(ctx, "我的探索护照  ·  Lv." + level + " 探索家", 20, GOLD, true);
        root.addView(header);
        TextView sub = text(ctx, "已点亮 " + totalStars + " 颗探索星（距离 Lv." + (level + 1)
            + " 还差 " + Math.max(0, nextStars - totalStars) + " 颗）", 14, MINT, false);
        sub.setPadding(0, dp(ctx, 4), 0, dp(ctx, 12));
        root.addView(sub);

        ScrollView scroll = new ScrollView(ctx);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout list = new LinearLayout(ctx);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(0, 0, 0, dp(ctx, 8));
        scroll.addView(list);
        root.addView(scroll, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        View firstFocusableCard = null;

        JSONArray topics = passport != null ? passport.optJSONArray("topics") : null;
        if (topics != null && topics.length() > 0) {
            list.addView(sectionTitle(ctx, "主题探索等级"));
            for (int i = 0; i < topics.length(); i++) {
                JSONObject t = topics.optJSONObject(i);
                if (t == null) continue;
                LinearLayout card = focusableCardBox(ctx);
                String name = t.optString("topic", "探索");
                int stars = t.optInt("stars", 0);
                int lv = t.optInt("level", 1);
                card.addView(text(ctx, name + "   Lv." + lv + "  (" + stars + " 星)", 15, 0xFFFFFFFF, true));
                ProgressBar bar = new ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal);
                bar.setMax(5);
                bar.setProgress(stars % 5 == 0 && stars > 0 ? 5 : stars % 5);
                bar.setProgressTintList(ColorStateList.valueOf(MINT));
                LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(ctx, 8));
                bp.topMargin = dp(ctx, 6);
                card.addView(bar, bp);
                list.addView(card, cardMargin(ctx));
                if (firstFocusableCard == null) firstFocusableCard = card;
            }
        } else {
            LinearLayout emptyCard = focusableCardBox(ctx);
            emptyCard.addView(text(ctx,
                "看完一集节目或完成片尾小挑战，就能点亮你的第一颗探索星！", 15, MUTED, false));
            list.addView(emptyCard, cardMargin(ctx));
            firstFocusableCard = emptyCard;
        }

        JSONArray badges = passport != null ? passport.optJSONArray("completedSeries") : null;
        if (badges != null && badges.length() > 0) {
            list.addView(sectionTitle(ctx, "已解锁系列完结勋章"));
            for (int i = 0; i < badges.length(); i++) {
                JSONObject b = badges.optJSONObject(i);
                if (b == null) continue;
                LinearLayout card = focusableCardBox(ctx);
                card.addView(text(ctx, "★ " + b.optString("label", "系列完结"), 15, GOLD, true));
                list.addView(card, cardMargin(ctx));
                if (firstFocusableCard == null) firstFocusableCard = card;
            }
        }

        JSONArray recent = passport != null ? passport.optJSONArray("recent") : null;
        if (recent != null && recent.length() > 0) {
            list.addView(sectionTitle(ctx, "最近成长足迹"));
            int limit = Math.min(6, recent.length());
            for (int i = 0; i < limit; i++) {
                JSONObject r = recent.optJSONObject(i);
                if (r == null) continue;
                int pts = r.optInt("points", 0);
                String prefix = pts > 0 ? "+" + pts + "★  " : "•  ";
                LinearLayout itemCard = focusableCardBox(ctx);
                itemCard.addView(text(ctx, prefix + r.optString("label", ""), 14, MUTED, false));
                list.addView(itemCard, cardMargin(ctx));
                if (firstFocusableCard == null) firstFocusableCard = itemCard;
            }
        }

        Button close = new Button(ctx);
        close.setAllCaps(false);
        close.setText("返回首页");
        close.setTextSize(15);
        styleCloseButton(ctx, close);
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(dp(ctx, 168), dp(ctx, 46));
        btnLp.gravity = Gravity.END;
        btnLp.topMargin = dp(ctx, 14);
        root.addView(close, btnLp);

        AlertDialog dialog = new AlertDialog.Builder(ctx).setView(root).create();
        close.setOnClickListener(v -> {
            dialog.dismiss();
            if (onClose != null) onClose.run();
        });
        final View initialFocus = firstFocusableCard != null ? firstFocusableCard : close;
        dialog.setOnShowListener(d -> initialFocus.requestFocus());
        return dialog;
    }

    private static TextView sectionTitle(Context ctx, String title) {
        TextView tv = text(ctx, title, 15, GOLD, true);
        tv.setPadding(0, dp(ctx, 12), 0, dp(ctx, 6));
        return tv;
    }

    private static LinearLayout focusableCardBox(Context ctx) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setFocusable(true);
        box.setFocusableInTouchMode(true);
        box.setClickable(true);
        GradientDrawable normal = roundRect(ctx, CARD, 10);
        normal.setStroke(dp(ctx, 1), 0x22FFFFFF);
        GradientDrawable focused = roundRect(ctx, CARD_FOCUSED, 10);
        focused.setStroke(dp(ctx, 3), GOLD);
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused}, focused);
        states.addState(new int[]{android.R.attr.state_pressed}, focused);
        states.addState(new int[0], normal);
        box.setBackground(states);
        box.setPadding(dp(ctx, 14), dp(ctx, 10), dp(ctx, 14), dp(ctx, 10));
        return box;
    }

    private static void styleCloseButton(Context ctx, Button button) {
        button.setFocusable(true);
        button.setFocusableInTouchMode(true);
        GradientDrawable focused = roundRect(ctx, GOLD, 10);
        focused.setStroke(dp(ctx, 3), 0xFFFFFFFF);
        GradientDrawable normal = roundRect(ctx, CARD_FOCUSED, 10);
        normal.setStroke(dp(ctx, 2), GOLD);

        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[]{android.R.attr.state_focused}, focused);
        bg.addState(new int[]{android.R.attr.state_pressed}, focused);
        bg.addState(new int[0], normal);
        button.setBackground(bg);

        ColorStateList textColors = new ColorStateList(
            new int[][]{
                new int[]{android.R.attr.state_focused},
                new int[]{android.R.attr.state_pressed},
                new int[0]
            },
            new int[]{0xFF141820, 0xFF141820, 0xFFFFFFFF}
        );
        button.setTextColor(textColors);
    }

    private static LinearLayout.LayoutParams cardMargin(Context ctx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(ctx, 8);
        return lp;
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
