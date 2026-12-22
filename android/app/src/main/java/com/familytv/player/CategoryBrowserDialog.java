package com.familytv.player;

import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.TextUtils;
import android.text.format.DateUtils;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;

final class CategoryBrowserDialog {
    private static final int BG_DIALOG = 0xFF14161B;
    private static final int BG_CARD = 0xFF1E232C;
    private static final int BG_CARD_FOCUS = 0xFF2B3240;
    private static final int BG_PILL = 0xFF252B36;
    private static final int GOLD = 0xFFFFD665;
    private static final int MINT = 0xFF80E3C2;
    private static final int GREEN_BADGE = 0xD9197A56;
    private static final int AMBER_BADGE = 0xD99A6B16;
    private static final int TIME_BADGE = 0xCC0D1015;
    private static final int TEXT_PRIMARY = 0xFFF5F7FA;
    private static final int TEXT_MUTED = 0xFFA2AEBE;

    interface ItemCallbacks {
        void loadCover(ImageView view, ServerApi.PlaylistItem item);
        boolean isCached(String id);
        void onSelect(ServerApi.PlaylistItem item);
        void onLongPress(ServerApi.PlaylistItem item, Runnable notifyChanged);
    }

    interface GroupCallbacks {
        void loadCover(ImageView view, ServerApi.PlaylistItem sample);
        void onSelect(GroupEntry group);
    }

    static final class GroupEntry {
        final String key;
        final String title;
        final String subtitle;
        final int count;
        final int cachedCount;
        final ServerApi.PlaylistItem sample;

        GroupEntry(String key, String title, String subtitle, int count, int cachedCount,
                ServerApi.PlaylistItem sample) {
            this.key = key;
            this.title = title;
            this.subtitle = subtitle;
            this.count = count;
            this.cachedCount = cachedCount;
            this.sample = sample;
        }
    }

    static AlertDialog buildItems(Context context, String title, List<ServerApi.PlaylistItem> allItems,
            boolean channelMode, boolean episodesMode, String selectedId, ItemCallbacks callbacks) {
        DisplayMetrics dm = context.getResources().getDisplayMetrics();
        int screenW = dm.widthPixels;
        int screenH = dm.heightPixels;
        int dialogW = (int) (screenW * 0.94f);
        int dialogH = (int) (screenH * 0.92f);
        int columns = screenW >= dp(context, 720) ? 4 : screenW >= dp(context, 520) ? 3 : 2;
        int spacing = dp(context, 10);
        int padH = dp(context, 16);
        int cardW = Math.max(dp(context, 130), (dialogW - padH * 2 - spacing * (columns - 1)) / columns);
        int thumbH = Math.max(dp(context, 76), Math.min(cardW * 9 / 16, (int) (screenH * 0.28f)));

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(rounded(context, BG_DIALOG, 14, 1, 0x33FFFFFF));
        root.setPadding(padH, dp(context, 14), padH, dp(context, 14));

        // Header bar
        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout titleBox = new LinearLayout(context);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        TextView titleView = text(context, title + " · " + allItems.size(), 18, TEXT_PRIMARY, true);
        titleBox.addView(titleView);

        int cachedTotal = 0;
        int unwatchedTotal = 0;
        for (ServerApi.PlaylistItem item : allItems) {
            if (callbacks.isCached(item.id)) cachedTotal++;
            if (!item.played) unwatchedTotal++;
        }
        String summary = cachedTotal > 0
            ? "已缓存 " + cachedTotal + " 个可本地秒播 · 长按卡片可收藏或跳过"
            : "点击观看 · 闲时自动缓存到本地秒播 · 长按卡片可收藏";
        TextView subView = text(context, summary, 13, cachedTotal > 0 ? MINT : TEXT_MUTED, false);
        subView.setPadding(0, dp(context, 2), 0, 0);
        titleBox.addView(subView);
        header.addView(titleBox, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final AlertDialog[] holder = new AlertDialog[1];
        TextView closeBtn = pillButton(context, "返回", false);
        final int closeBtnId = View.generateViewId();
        closeBtn.setId(closeBtnId);
        closeBtn.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
        });
        header.addView(closeBtn, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 36)));
        root.addView(header, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final List<ServerApi.PlaylistItem> visible = new ArrayList<>(allItems);
        final ItemAdapter adapter = new ItemAdapter(context, visible, thumbH, channelMode, episodesMode, callbacks);

        final GridView grid = new GridView(context);
        final int gridId = View.generateViewId();
        grid.setId(gridId);

        final TextView emptyView = text(context, "当前筛选下暂无节目", 16, TEXT_MUTED, false);
        emptyView.setSingleLine(false);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setVisibility(visible.isEmpty() ? View.VISIBLE : View.GONE);

        final TextView[] tabs = (!episodesMode && allItems.size() > 3) ? new TextView[3] : null;
        final int[] activeFilterMode = {0};

        final Runnable refreshView = () -> {
            visible.clear();
            int currentCached = 0;
            int currentUnwatched = 0;
            for (ServerApi.PlaylistItem item : allItems) {
                boolean isCached = callbacks.isCached(item.id);
                if (isCached) currentCached++;
                if (!item.played) currentUnwatched++;
                if (activeFilterMode[0] == 0) visible.add(item);
                else if (activeFilterMode[0] == 1 && isCached) visible.add(item);
                else if (activeFilterMode[0] == 2 && !item.played) visible.add(item);
            }
            if (tabs != null) {
                tabs[0].setText("全部 (" + allItems.size() + ")");
                tabs[1].setText("秒播已缓存 (" + currentCached + ")");
                tabs[2].setText("未观看 (" + currentUnwatched + ")");
                for (int t = 0; t < tabs.length; t++) {
                    stylePill(context, tabs[t], t == activeFilterMode[0]);
                }
            }
            adapter.notifyDataSetChanged();
            emptyView.setVisibility(visible.isEmpty() ? View.VISIBLE : View.GONE);
            grid.setVisibility(visible.isEmpty() ? View.GONE : View.VISIBLE);
        };

        // Filter bar (when useful)
        if (tabs != null) {
            LinearLayout filters = new LinearLayout(context);
            filters.setOrientation(LinearLayout.HORIZONTAL);
            filters.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams filterLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            filterLp.topMargin = dp(context, 10);
            filterLp.bottomMargin = dp(context, 4);

            String[] names = {
                "全部 (" + allItems.size() + ")",
                "秒播已缓存 (" + cachedTotal + ")",
                "未观看 (" + unwatchedTotal + ")"
            };
            for (int i = 0; i < 3; i++) {
                final int mode = i;
                TextView chip = pillButton(context, names[i], i == 0);
                chip.setId(View.generateViewId());
                chip.setNextFocusUpId(closeBtnId);
                chip.setNextFocusDownId(gridId);
                tabs[i] = chip;
                chip.setOnClickListener(v -> {
                    activeFilterMode[0] = mode;
                    refreshView.run();
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 34));
                if (i > 0) lp.leftMargin = dp(context, 8);
                filters.addView(chip, lp);
            }
            tabs[tabs.length - 1].setNextFocusRightId(closeBtnId);
            closeBtn.setNextFocusDownId(tabs[0].getId());
            closeBtn.setNextFocusLeftId(tabs[tabs.length - 1].getId());
            grid.setNextFocusUpId(tabs[0].getId());
            root.addView(filters, filterLp);
        } else {
            closeBtn.setNextFocusDownId(gridId);
            grid.setNextFocusUpId(closeBtnId);
        }

        FrameLayout contentFrame = new FrameLayout(context);
        grid.setNumColumns(columns);
        grid.setHorizontalSpacing(spacing);
        grid.setVerticalSpacing(spacing);
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setPadding(0, dp(context, 8), 0, dp(context, 6));
        grid.setClipToPadding(false);
        grid.setSelector(createGridSelector(context));
        grid.setDrawSelectorOnTop(true);
        grid.setAdapter(adapter);
        grid.setOnKeyListener((v, keyCode, event) -> {
            if (event.getAction() == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                int pos = grid.getSelectedItemPosition();
                if (pos >= 0 && pos < columns) {
                    View upTarget = tabs != null ? tabs[activeFilterMode[0]] : closeBtn;
                    upTarget.requestFocus();
                    return true;
                }
            }
            return false;
        });
        grid.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= visible.size()) return;
            ServerApi.PlaylistItem chosen = visible.get(position);
            if (holder[0] != null) holder[0].dismiss();
            callbacks.onSelect(chosen);
        });
        grid.setOnItemLongClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= visible.size()) return false;
            callbacks.onLongPress(visible.get(position), refreshView);
            return true;
        });
        contentFrame.addView(grid, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        contentFrame.addView(emptyView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout.LayoutParams frameLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        frameLp.topMargin = dp(context, 6);
        root.addView(contentFrame, frameLp);

        AlertDialog dialog = new AlertDialog.Builder(context)
            .setView(root)
            .create();
        holder[0] = dialog;
        dialog.setOnShowListener(d -> {
            Window window = dialog.getWindow();
            if (window != null) {
                window.setBackgroundDrawable(new ColorDrawable(0x00000000));
                window.setLayout(dialogW, dialogH);
            }
            if (visible.isEmpty()) {
                closeBtn.requestFocus();
                return;
            }
            if (selectedId != null) {
                for (int i = 0; i < visible.size(); i++) {
                    if (selectedId.equals(visible.get(i).id)) {
                        grid.setSelection(i);
                        break;
                    }
                }
            }
            grid.requestFocus();
        });
        return dialog;
    }

    static AlertDialog buildGroups(Context context, String title, String subtitle,
            List<GroupEntry> groups, GroupCallbacks callbacks) {
        DisplayMetrics dm = context.getResources().getDisplayMetrics();
        int screenW = dm.widthPixels;
        int screenH = dm.heightPixels;
        int dialogW = (int) (screenW * 0.92f);
        int dialogH = (int) (screenH * 0.88f);
        int columns = screenW >= dp(context, 720) ? 4 : screenW >= dp(context, 520) ? 3 : 2;
        int spacing = dp(context, 10);
        int padH = dp(context, 16);
        int cardW = Math.max(dp(context, 130), (dialogW - padH * 2 - spacing * (columns - 1)) / columns);
        int cardH = Math.max(dp(context, 88), Math.min(cardW * 9 / 16, (int) (screenH * 0.31f)));

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(rounded(context, BG_DIALOG, 14, 1, 0x33FFFFFF));
        root.setPadding(padH, dp(context, 14), padH, dp(context, 14));

        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout titleBox = new LinearLayout(context);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        titleBox.addView(text(context, title + " · " + groups.size(), 18, TEXT_PRIMARY, true));
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView sub = text(context, subtitle, 13, TEXT_MUTED, false);
            sub.setPadding(0, dp(context, 2), 0, 0);
            titleBox.addView(sub);
        }
        header.addView(titleBox, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final AlertDialog[] holder = new AlertDialog[1];
        TextView closeBtn = pillButton(context, "返回", false);
        int closeBtnId = View.generateViewId();
        closeBtn.setId(closeBtnId);
        closeBtn.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
        });
        header.addView(closeBtn, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 36)));
        root.addView(header, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        GridView grid = new GridView(context);
        int gridId = View.generateViewId();
        grid.setId(gridId);
        closeBtn.setNextFocusDownId(gridId);
        grid.setNextFocusUpId(closeBtnId);
        grid.setNumColumns(columns);
        grid.setHorizontalSpacing(spacing);
        grid.setVerticalSpacing(spacing);
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setPadding(0, dp(context, 10), 0, dp(context, 6));
        grid.setClipToPadding(false);
        grid.setSelector(createGridSelector(context));
        grid.setDrawSelectorOnTop(true);
        grid.setAdapter(new GroupAdapter(context, groups, cardH, callbacks));
        grid.setOnKeyListener((v, keyCode, event) -> {
            if (event.getAction() == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                int pos = grid.getSelectedItemPosition();
                if (pos >= 0 && pos < columns) {
                    closeBtn.requestFocus();
                    return true;
                }
            }
            return false;
        });
        grid.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= groups.size()) return;
            GroupEntry entry = groups.get(position);
            if (holder[0] != null) holder[0].dismiss();
            callbacks.onSelect(entry);
        });
        LinearLayout.LayoutParams gridLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        gridLp.topMargin = dp(context, 6);
        root.addView(grid, gridLp);

        AlertDialog dialog = new AlertDialog.Builder(context)
            .setView(root)
            .create();
        holder[0] = dialog;
        dialog.setOnShowListener(d -> {
            Window window = dialog.getWindow();
            if (window != null) {
                window.setBackgroundDrawable(new ColorDrawable(0x00000000));
                window.setLayout(dialogW, dialogH);
            }
            if (groups.isEmpty()) {
                closeBtn.requestFocus();
            } else {
                grid.requestFocus();
            }
        });
        return dialog;
    }

    private static final class ItemHolder {
        ImageView cover;
        TextView fallback;
        TextView badge;
        TextView favBadge;
        TextView duration;
        ProgressBar progress;
        TextView title;
        TextView meta;
    }

    private static final class ItemAdapter extends BaseAdapter {
        private final Context context;
        private final List<ServerApi.PlaylistItem> items;
        private final int thumbH;
        private final boolean channelMode;
        private final boolean episodesMode;
        private final ItemCallbacks callbacks;

        ItemAdapter(Context context, List<ServerApi.PlaylistItem> items, int thumbH,
                boolean channelMode, boolean episodesMode, ItemCallbacks callbacks) {
            this.context = context;
            this.items = items;
            this.thumbH = thumbH;
            this.channelMode = channelMode;
            this.episodesMode = episodesMode;
            this.callbacks = callbacks;
        }

        @Override public int getCount() { return items.size(); }
        @Override public Object getItem(int position) { return items.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout card;
            ItemHolder h;
            if (convertView instanceof LinearLayout && convertView.getTag() instanceof ItemHolder) {
                card = (LinearLayout) convertView;
                h = (ItemHolder) card.getTag();
            } else {
                card = new LinearLayout(context);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setPadding(dp(context, 6), dp(context, 6), dp(context, 6), dp(context, 8));
                card.setBackground(rounded(context, BG_CARD, 10, 1, 0x1AFFFFFF));
                h = new ItemHolder();

                FrameLayout art = new FrameLayout(context);
                art.setBackground(rounded(context, 0xFF23323B, 7, 0, 0));
                art.setClipToOutline(true);

                h.fallback = text(context, "", 13, MINT, false);
                h.fallback.setGravity(Gravity.CENTER);
                art.addView(h.fallback, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

                h.cover = new ImageView(context);
                h.cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
                art.addView(h.cover, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

                h.badge = badgeView(context, "", GREEN_BADGE, 0xFFFFFFFF);
                FrameLayout.LayoutParams badgeLp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.START);
                badgeLp.setMargins(dp(context, 6), dp(context, 6), 0, 0);
                art.addView(h.badge, badgeLp);

                h.favBadge = badgeView(context, "♥", 0xCCF05454, 0xFFFFFFFF);
                FrameLayout.LayoutParams favLp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.END);
                favLp.setMargins(0, dp(context, 6), dp(context, 6), 0);
                art.addView(h.favBadge, favLp);

                h.duration = badgeView(context, "", TIME_BADGE, 0xFFF5F7FA);
                FrameLayout.LayoutParams durLp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM | Gravity.END);
                durLp.setMargins(0, 0, dp(context, 6), dp(context, 6));
                art.addView(h.duration, durLp);

                h.progress = new ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal);
                h.progress.setMax(100);
                h.progress.setProgressTintList(ColorStateList.valueOf(MINT));
                h.progress.setProgressBackgroundTintList(ColorStateList.valueOf(0x66000000));
                art.addView(h.progress, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 4), Gravity.BOTTOM));

                card.addView(art, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, thumbH));

                h.title = text(context, "", 14, TEXT_PRIMARY, true);
                h.title.setSingleLine(false);
                h.title.setMaxLines(2);
                h.title.setMinLines(2);
                LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                titleLp.topMargin = dp(context, 6);
                card.addView(h.title, titleLp);

                h.meta = text(context, "", 13, TEXT_MUTED, false);
                LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                metaLp.topMargin = dp(context, 3);
                card.addView(h.meta, metaLp);

                card.setTag(h);
            }

            ServerApi.PlaylistItem item = items.get(position);
            boolean cached = callbacks.isCached(item.id);
            boolean isSeriesEntry = channelMode && !item.seriesKey.isEmpty();

            h.fallback.setText(item.topic == null || item.topic.isEmpty() ? "节目" : item.topic);
            callbacks.loadCover(h.cover, item);

            if (isSeriesEntry) {
                h.badge.setText("选集");
                h.badge.setBackground(rounded(context, AMBER_BADGE, 5, 0, 0));
                h.badge.setVisibility(View.VISIBLE);
            } else if (cached) {
                h.badge.setText("秒播");
                h.badge.setBackground(rounded(context, GREEN_BADGE, 5, 0, 0));
                h.badge.setVisibility(View.VISIBLE);
            } else {
                h.badge.setVisibility(View.GONE);
            }

            h.favBadge.setVisibility("like".equals(item.feedback) ? View.VISIBLE : View.GONE);

            if (item.duration > 0) {
                h.duration.setText(DateUtils.formatElapsedTime(item.duration));
                h.duration.setVisibility(View.VISIBLE);
            } else {
                h.duration.setVisibility(View.GONE);
            }

            if (item.position > 0 && item.duration > 0) {
                int pct = (int) Math.max(2, Math.min(100, item.position / (10L * item.duration)));
                h.progress.setProgress(pct);
                h.progress.setVisibility(View.VISIBLE);
            } else {
                h.progress.setVisibility(View.GONE);
            }

            String displayTitle = isSeriesEntry ? item.series
                : (episodesMode && item.episode > 0 ? "第 " + item.episode + " 集 · " + KidsHome.shortTitle(item.title)
                : KidsHome.shortTitle(item.title));
            h.title.setText(displayTitle);

            String sub;
            if (item.played) sub = "已看完";
            else if (item.position > 0) sub = "看到 " + DateUtils.formatElapsedTime(item.position / 1000L);
            else if (!item.topic.isEmpty()) sub = item.topic;
            else sub = "未观看";
            h.meta.setText(item.withProvider(sub));
            h.meta.setTextColor(cached ? MINT : item.position > 0 ? GOLD : TEXT_MUTED);
            return card;
        }
    }

    private static final class GroupHolder {
        ImageView cover;
        TextView title;
        TextView count;
        TextView cached;
    }

    private static final class GroupAdapter extends BaseAdapter {
        private final Context context;
        private final List<GroupEntry> groups;
        private final int cardH;
        private final GroupCallbacks callbacks;

        GroupAdapter(Context context, List<GroupEntry> groups, int cardH, GroupCallbacks callbacks) {
            this.context = context;
            this.groups = groups;
            this.cardH = cardH;
            this.callbacks = callbacks;
        }

        @Override public int getCount() { return groups.size(); }
        @Override public Object getItem(int position) { return groups.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            FrameLayout card;
            GroupHolder h;
            if (convertView instanceof FrameLayout && convertView.getTag() instanceof GroupHolder) {
                card = (FrameLayout) convertView;
                h = (GroupHolder) card.getTag();
            } else {
                card = new FrameLayout(context);
                card.setLayoutParams(new GridView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, cardH));
                card.setBackground(rounded(context, BG_CARD, 10, 1, 0x26FFFFFF));
                card.setClipToOutline(true);
                h = new GroupHolder();

                h.cover = new ImageView(context);
                h.cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
                card.addView(h.cover, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

                View scrim = new View(context);
                scrim.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    new int[]{0x220D1016, 0x660D1016, 0xEE0D1016}));
                card.addView(scrim, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

                h.cached = badgeView(context, "", GREEN_BADGE, 0xFFFFFFFF);
                FrameLayout.LayoutParams cLp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.END);
                cLp.setMargins(0, dp(context, 7), dp(context, 7), 0);
                card.addView(h.cached, cLp);

                LinearLayout info = new LinearLayout(context);
                info.setOrientation(LinearLayout.VERTICAL);
                info.setPadding(dp(context, 10), 0, dp(context, 10), dp(context, 8));
                h.title = text(context, "", 16, TEXT_PRIMARY, true);
                info.addView(h.title);
                h.count = text(context, "", 13, GOLD, false);
                h.count.setPadding(0, dp(context, 2), 0, 0);
                info.addView(h.count);
                card.addView(info, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM));

                card.setTag(h);
            }

            GroupEntry group = groups.get(position);
            int[] palette = {0xFF23575B, 0xFF553E67, 0xFF754737, 0xFF294E72, 0xFF425638};
            h.cover.setBackgroundColor(palette[position % palette.length]);
            if (group.sample != null) {
                callbacks.loadCover(h.cover, group.sample);
            } else {
                h.cover.setImageDrawable(null);
            }
            h.title.setText(group.title);
            h.count.setText(group.subtitle != null && !group.subtitle.isEmpty()
                ? group.subtitle + " · " + group.count + " 个视频"
                : group.count + " 个视频");
            if (group.cachedCount > 0) {
                h.cached.setText(group.cachedCount + " 秒播");
                h.cached.setVisibility(View.VISIBLE);
            } else {
                h.cached.setVisibility(View.GONE);
            }
            return card;
        }
    }

    private static TextView pillButton(Context context, String label, boolean active) {
        TextView view = text(context, label, 14, active ? BG_DIALOG : TEXT_PRIMARY, true);
        view.setGravity(Gravity.CENTER);
        view.setPadding(dp(context, 14), 0, dp(context, 14), 0);
        view.setFocusable(true);
        view.setFocusableInTouchMode(true);
        stylePill(context, view, active);
        return view;
    }

    private static void stylePill(Context context, TextView view, boolean active) {
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[]{android.R.attr.state_focused},
            rounded(context, active ? GOLD : BG_CARD_FOCUS, 17, 3, active ? 0xFFFFFFFF : GOLD));
        bg.addState(new int[]{android.R.attr.state_pressed},
            rounded(context, active ? GOLD : BG_CARD_FOCUS, 17, 2, GOLD));
        bg.addState(new int[0],
            rounded(context, active ? GOLD : BG_PILL, 17, 1, active ? GOLD : 0x26FFFFFF));
        view.setBackground(bg);
        view.setTextColor(active ? BG_DIALOG : TEXT_PRIMARY);
    }

    private static StateListDrawable createGridSelector(Context context) {
        StateListDrawable selector = new StateListDrawable();
        GradientDrawable focused = new GradientDrawable();
        focused.setColor(0x1AFFD665);
        focused.setCornerRadius(dp(context, 10));
        focused.setStroke(dp(context, 3), GOLD);
        selector.addState(new int[]{android.R.attr.state_focused}, focused);
        selector.addState(new int[]{android.R.attr.state_pressed}, focused);
        selector.addState(new int[0], new ColorDrawable(0x00000000));
        return selector;
    }

    private static TextView badgeView(Context context, String label, int bgColor, int textColor) {
        TextView view = text(context, label, 12, textColor, true);
        view.setPadding(dp(context, 6), dp(context, 2), dp(context, 6), dp(context, 2));
        view.setBackground(rounded(context, bgColor, 5, 0, 0));
        return view;
    }

    private static TextView text(Context context, String value, int sizeSp, int color, boolean medium) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextSize(sizeSp);
        view.setTextColor(color);
        view.setSingleLine(true);
        view.setEllipsize(TextUtils.TruncateAt.END);
        if (medium) {
            view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        }
        return view;
    }

    private static GradientDrawable rounded(Context context, int fill, int radiusDp, int strokeDp, int strokeColor) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(fill);
        bg.setCornerRadius(dp(context, radiusDp));
        if (strokeDp > 0) {
            bg.setStroke(dp(context, strokeDp), strokeColor);
        }
        return bg;
    }

    private static int dp(Context context, int value) {
        return Math.round(context.getResources().getDisplayMetrics().density * value);
    }
}
