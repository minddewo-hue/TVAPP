package com.familytv.player;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Handler;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Builds the 10-foot TV main menu dialog with clear separation between child-safe discovery
 * actions ("节目与发现") and parent-PIN-protected settings & maintenance ("设置与维护（需家长密码）").
 */
final class PlaybackMenuBuilder {
    private PlaybackMenuBuilder() {
    }

    static AlertDialog build(
            Context ctx,
            Handler handler,
            String appVersion,
            String[] discoveryLabels,
            Runnable[] discoveryActions,
            String[] settingsLabels,
            Runnable[] settingsActions,
            String exitLabel,
            Runnable exitAction) {
        ScrollView scroll = new ScrollView(ctx);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);

        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(ctx, 24), dp(ctx, 20), dp(ctx, 24), dp(ctx, 20));
        GradientDrawable rootBg = new GradientDrawable();
        rootBg.setColor(0xFF101924);
        rootBg.setCornerRadius(dp(ctx, 18));
        rootBg.setStroke(dp(ctx, 1), 0x33FFFFFF);
        root.setBackground(rootBg);

        LinearLayout header = new LinearLayout(ctx);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(ctx, 4), 0, dp(ctx, 4), dp(ctx, 14));

        TextView heading = new TextView(ctx);
        heading.setText(R.string.menu_title);
        heading.setTextColor(0xFFF3F7F5);
        heading.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(heading, new LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        if (appVersion != null && !appVersion.isEmpty()) {
            TextView verText = new TextView(ctx);
            verText.setText("v" + appVersion);
            verText.setTextColor(0xFF8EA5A0);
            verText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            header.addView(verText);
        }
        root.addView(header);

        final View[] firstFocusable = {null};
        final Runnable[] dismissRef = {null};

        addSectionTitle(ctx, root, "节目与发现");
        addGrid(ctx, handler, root, discoveryLabels, discoveryActions, firstFocusable, dismissRef);

        addSectionTitle(ctx, root, "设置与维护");
        addGrid(ctx, handler, root, settingsLabels, settingsActions, firstFocusable, dismissRef);

        TextView exitButton = createCard(ctx, exitLabel, true, () -> {
            if (dismissRef[0] != null) dismissRef[0].run();
            handler.post(exitAction);
        });
        LinearLayout.LayoutParams exitLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(ctx, 48));
        exitLp.topMargin = dp(ctx, 16);
        root.addView(exitButton, exitLp);

        scroll.addView(root, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));

        final AlertDialog dialog = new AlertDialog.Builder(ctx)
            .setView(scroll)
            .create();
        dismissRef[0] = dialog::dismiss;
        dialog.setOnShowListener(d -> {
            if (dialog.getWindow() != null) {
                dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
                int maxWidth = Math.min(dp(ctx, 660),
                    (int) (ctx.getResources().getDisplayMetrics().widthPixels * 0.88f));
                dialog.getWindow().setLayout(maxWidth, WindowManager.LayoutParams.WRAP_CONTENT);
            }
            if (firstFocusable[0] != null) {
                firstFocusable[0].requestFocus();
            }
        });
        return dialog;
    }

    private static void addSectionTitle(Context ctx, LinearLayout parent, String text) {
        TextView label = new TextView(ctx);
        label.setText(text);
        label.setTextColor(0xFF7FD9B8);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        label.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(ctx, 10);
        lp.bottomMargin = dp(ctx, 8);
        lp.leftMargin = dp(ctx, 4);
        parent.addView(label, lp);
    }

    private static void addGrid(Context ctx, Handler handler, LinearLayout parent,
            String[] labels, Runnable[] actions, View[] firstFocusable, Runnable[] dismissRef) {
        int columns = 3;
        for (int i = 0; i < labels.length; i += columns) {
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rowLp.bottomMargin = dp(ctx, 8);
            for (int c = 0; c < columns; c++) {
                int index = i + c;
                LinearLayout.LayoutParams cellLp = new LinearLayout.LayoutParams(
                    0, dp(ctx, 48), 1f);
                if (c > 0) cellLp.leftMargin = dp(ctx, 8);
                if (index < labels.length) {
                    Runnable action = actions[index];
                    TextView card = createCard(ctx, labels[index], false, () -> {
                        if (dismissRef[0] != null) dismissRef[0].run();
                        handler.post(action);
                    });
                    if (firstFocusable[0] == null) firstFocusable[0] = card;
                    row.addView(card, cellLp);
                } else {
                    View spacer = new View(ctx);
                    spacer.setFocusable(false);
                    row.addView(spacer, cellLp);
                }
            }
            parent.addView(row, rowLp);
        }
    }

    private static TextView createCard(Context ctx, String label, boolean danger, Runnable onClick) {
        TextView card = new TextView(ctx);
        card.setText(label);
        card.setGravity(Gravity.CENTER);
        card.setSingleLine(true);
        card.setEllipsize(TextUtils.TruncateAt.END);
        card.setPadding(dp(ctx, 10), 0, dp(ctx, 10), 0);
        card.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        card.setTypeface(Typeface.DEFAULT_BOLD);
        card.setTextColor(danger ? 0xFFFFD6D6 : 0xFFE8F1EE);
        card.setFocusable(true);
        card.setFocusableInTouchMode(true);
        card.setClickable(true);
        card.setBackground(cardBackground(ctx, danger));
        card.setOnClickListener(v -> onClick.run());
        return card;
    }

    private static StateListDrawable cardBackground(Context ctx, boolean danger) {
        GradientDrawable focused = new GradientDrawable();
        focused.setColor(danger ? 0xFF7A2424 : 0xFF1F6A55);
        focused.setCornerRadius(dp(ctx, 12));
        focused.setStroke(dp(ctx, 3), danger ? 0xFFFF8A8A : 0xFFFFD665);

        GradientDrawable normal = new GradientDrawable();
        normal.setColor(danger ? 0xFF3A1A1D : 0xFF1A2838);
        normal.setCornerRadius(dp(ctx, 12));
        normal.setStroke(dp(ctx, 1), danger ? 0x55FF8A8A : 0x22FFFFFF);

        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused}, focused);
        states.addState(new int[]{android.R.attr.state_pressed}, focused);
        states.addState(new int[0], normal);
        return states;
    }

    private static int dp(Context ctx, int value) {
        return Math.round(TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, value, ctx.getResources().getDisplayMetrics()));
    }
}
