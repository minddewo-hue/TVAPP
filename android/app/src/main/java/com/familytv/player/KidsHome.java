package com.familytv.player;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class KidsHome extends LinearLayout {
    interface Actions {
        void cover(ImageView image, String address);
        void select(String id);
        void feedback(String id);
        void browse(boolean favorites);
        void channels();
        void topic(String name);
        void passport();
        void menu();
    }

    private static final int GOLD = 0xFFFFD665;
    private static final int MINT = 0xFF80E3C2;
    private final Actions actions;
    private final Map<String,HorizontalScrollView> shelves = new LinkedHashMap<>();
    private final Map<String,List<String>> tags = new LinkedHashMap<>();
    private final HomeRows.Position state;
    private final ScrollView scroll;
    private final boolean modern;

    KidsHome(Context context, List<ServerApi.PlaylistItem> items, String time,
            String previous, HomeRows.Position state, boolean modern, boolean emptyLibrary, Actions actions) {
        super(context);
        this.state = state;
        this.modern = modern;
        this.actions = actions;
        setOrientation(VERTICAL);
        setBackgroundColor(0xFF14161B);
        setPadding(dp(22), dp(7), dp(22), 0);
        LinearLayout bar = new LinearLayout(context);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.addView(label("小小放映室", 19, GOLD), new LayoutParams(0, -2, 1));
        boolean channels = false;
        for (ServerApi.PlaylistItem item : items) if (!item.channelKey.isEmpty()) channels = true;
        for (String name : modern && channels ? new String[]{"频道", "专题", "收藏", "护照"} : new String[]{"专题", "收藏", "护照"}) {
            TextView tab = label(name, 14, name.equals("护照") ? GOLD : 0xFFFFFFFF);
            tab.setGravity(Gravity.CENTER);
            focusable(tab);
            tab.setTag(name);
            tab.setOnClickListener(v -> {
                if (name.equals("频道")) actions.channels();
                else if (name.equals("护照")) actions.passport();
                else actions.browse(name.equals("收藏"));
            });
            bar.addView(tab, new LayoutParams(dp(60), dp(36)));
        }
        bar.addView(label("    " + time, 13, MINT));
        TextView menu = label("菜单", 14, 0xFFFFFFFF);
        menu.setGravity(Gravity.CENTER);
        focusable(menu);
        menu.setTag("菜单");
        menu.setOnClickListener(v -> actions.menu());
        LayoutParams button = new LayoutParams(dp(64), dp(36));
        button.leftMargin = dp(14);
        bar.addView(menu, button);
        addView(bar, new LayoutParams(-1, dp(44)));
        scroll = new ScrollView(context);
        LinearLayout content = new LinearLayout(context);
        content.setOrientation(VERTICAL);
        scroll.addView(content);
        addView(scroll, new LayoutParams(-1, 0, 1));
        if (items.isEmpty()) {
            content.addView(label(emptyLibrary ? "家庭片库还没有节目" : "暂时没有适合观看的节目", 18, 0xFFD2D6DD));
            menu.requestFocus();
            return;
        }
        int width = Math.max(dp(176), Math.min(dp(294),
            (getResources().getDisplayMetrics().widthPixels - dp(60)) / 4));
        if (modern) {
            HomeRows rows = new HomeRows();
            Map<String,ServerApi.PlaylistItem> byId = new LinkedHashMap<>();
            for (ServerApi.PlaylistItem item : items) {
                rows.add(item.id, item.topic, item.played, item.position, item.updatedAt, item.featured);
                byId.put(item.id, item);
            }
            rows.finish();
            addShelf(content, "继续观看", rows.recent, byId, rows, width);
            addShelf(content, "今日精选", rows.picks, byId, rows, width);
            addShelf(content, "探索专题", new ArrayList<>(rows.topics.keySet()), null, rows, width);
            View header = state.tag == null ? null : bar.findViewWithTag(state.tag);
            View target = header != null ? header : content.findViewWithTag(state.target(tags));
            post(() -> {
                if (!isAttachedToWindow()) return;
                for (String name : shelves.keySet()) {
                    Integer offset = state.offsets.get(name);
                    if (offset != null) shelves.get(name).scrollTo(offset, 0);
                }
                scroll.scrollTo(0, state.y);
                target.requestFocusFromTouch();
                target.requestRectangleOnScreen(new android.graphics.Rect(0,0,target.getWidth(),target.getHeight()), true);
            });
            return;
        }
        Map<String,List<ServerApi.PlaylistItem>> rows = new LinkedHashMap<>();
        List<ServerApi.PlaylistItem> picks = new ArrayList<>();
        List<ServerApi.PlaylistItem> recent = new ArrayList<>();
        rows.put("今天推荐", picks);
        rows.put("继续观看", recent);
        for (ServerApi.PlaylistItem item : items) {
            if (item.position > 0 && !item.played && recent.size() < 10) recent.add(item);
            else if (item.featured && !item.played && picks.size() < 16) picks.add(item);
            if (!rows.containsKey(item.topic)) rows.put(item.topic, new ArrayList<>());
            rows.get(item.topic).add(item);
        }
        View target = previous == null ? null : bar.findViewWithTag(previous);
        View firstTile = null;
        for (Map.Entry<String,List<ServerApi.PlaylistItem>> entry : rows.entrySet()) {
            List<ServerApi.PlaylistItem> group = entry.getValue();
            if (group.isEmpty()) continue;
            TextView heading = label(entry.getKey() + "   " + group.size(), 16, 0xFFFFFFFF);
            heading.setPadding(dp(4), dp(6), 0, dp(3));
            content.addView(heading);
            HorizontalScrollView shelf = new HorizontalScrollView(context);
            shelf.setHorizontalScrollBarEnabled(false);
            shelf.setFocusable(false);
            LinearLayout row = new LinearLayout(context);
            shelf.addView(row);
            content.addView(shelf, new LayoutParams(-1, -2));
            // Full topic lists remain available in the topic browser.
            for (int i = 0; i < Math.min(20, group.size()); i++) {
                ServerApi.PlaylistItem item = group.get(i);
                FrameLayout tile = tile(item);
                tile.setTag(entry.getKey() + ":" + item.id);
                LayoutParams size = new LayoutParams(width - dp(8), width * 9 / 16);
                size.setMargins(dp(4), dp(3), dp(4), dp(3));
                row.addView(tile, size);
                if (firstTile == null) firstTile = tile;
                if (tile.getTag().equals(previous) || (target == null && item.id.equals(previous))) target = tile;
            }
        }
        View first = target == null ? firstTile : target;
        if (first != null) first.post(() -> first.requestFocusFromTouch());
    }

    void remember() {
        if (!modern) return;
        View focus = findFocus();
        if (focus != null && focus.getTag() instanceof String) remember((String)focus.getTag());
        state.y = scroll.getScrollY();
        for (String name : shelves.keySet()) state.offsets.put(name, shelves.get(name).getScrollX());
    }

    private void remember(String tag) {
        state.tag = tag;
        for (String name : tags.keySet()) {
            int index = tags.get(name).indexOf(tag);
            if (index >= 0) {
                state.row = name;
                state.column = index;
                return;
            }
        }
    }

    private void addShelf(LinearLayout content, String name, List<String> keys,
            Map<String,ServerApi.PlaylistItem> items, HomeRows rows, int width) {
        if (keys.isEmpty()) return;
        TextView heading = label(name, 16, 0xFFFFFFFF);
        heading.setPadding(dp(4),dp(6),0,dp(5));
        content.addView(heading);
        HorizontalScrollView shelf = new HorizontalScrollView(getContext());
        shelf.setHorizontalScrollBarEnabled(false);
        shelf.setFocusable(false);
        shelves.put(name,shelf);
        LinearLayout line = new LinearLayout(getContext());
        shelf.addView(line);
        content.addView(shelf, new LayoutParams(-1,-2));
        List<String> entries = new ArrayList<>();
        tags.put(name, entries);
        for (String key : keys) {
            String tag = items == null ? "topic:"+key : key;
            entries.add(tag);
            View card;
            if (items == null) {
                TextView topic = label(key + "  " + rows.topics.get(key), 15, 0xFFFFFFFF);
                topic.setGravity(Gravity.CENTER);
                int[] colors = {0xFF23575B,0xFF553E67,0xFF754737,0xFF294E72,0xFF425638};
                topic.setBackground(background(colors[(entries.size()-1)%colors.length],false));
                focusable(topic);
                topic.setOnClickListener(v -> { remember(tag); actions.topic(key); });
                card = topic;
            } else {
                ServerApi.PlaylistItem item = items.get(key);
                LinearLayout box = new LinearLayout(getContext());
                box.setOrientation(VERTICAL);
                focusable(box);
                box.setPadding(dp(3),dp(3),dp(3),dp(6));
                box.setOnClickListener(v -> { remember(tag); actions.select(key); });
                box.setOnLongClickListener(v -> { actions.feedback(key); return true; });
                FrameLayout art = new FrameLayout(getContext());
                art.setBackgroundColor(0xFF284852);
                TextView fallback = label(item.topic,16,MINT);
                fallback.setGravity(Gravity.CENTER);
                art.addView(fallback);
                ImageView image = new ImageView(getContext());
                image.setScaleType(ImageView.ScaleType.CENTER_CROP);
                art.addView(image);
                actions.cover(image,item.cover);
                box.addView(art,new LayoutParams(-1,(width-dp(14))*9/16));
                if (item.position > 0 && item.duration > 0) {
                    ProgressBar progress = new ProgressBar(getContext(),null,android.R.attr.progressBarStyleHorizontal);
                    progress.setProgressTintList(android.content.res.ColorStateList.valueOf(MINT));
                    progress.setProgress((int)(item.position/(10L*item.duration)));
                    art.addView(progress,new FrameLayout.LayoutParams(-1,dp(5),Gravity.BOTTOM));
                }
                TextView title = label(shortTitle(item.title),14,0xFFFFFFFF);
                title.setPadding(dp(6),dp(4),dp(6),0);
                box.addView(title);
                String duration = item.duration > 0 ? clock(item.duration*1000L) : "";
                String meta = item.position > 0 ? clock(item.position)+" / "+duration : item.topic+"   "+duration;
                TextView detail = label(item.withProvider(meta),11,MINT);
                detail.setPadding(dp(6),0,dp(4),0);
                box.addView(detail);
                card = box;
            }
            card.setTag(tag);
            LayoutParams size = new LayoutParams(width-dp(8),items == null ? dp(51) : -2);
            size.setMargins(dp(4),dp(3),dp(4),dp(3));
            line.addView(card,size);
        }
    }

    private FrameLayout tile(ServerApi.PlaylistItem item) {
        Context ctx = getContext();
        FrameLayout tile = new FrameLayout(ctx);
        focusable(tile);
        tile.setPadding(dp(3), dp(3), dp(3), dp(3));
        tile.setOnClickListener(v -> actions.select(item.id));
        tile.setOnLongClickListener(v -> { actions.feedback(item.id); return true; });
        ImageView image = new ImageView(ctx);
        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        int[] colors = {0xFF285F63, 0xFF784347, 0xFF434971, 0xFF725D32};
        image.setBackgroundColor(colors[item.id.hashCode() & 3]);
        tile.addView(image, new FrameLayout.LayoutParams(-1, -1));
        actions.cover(image, item.cover);
        LinearLayout caption = new LinearLayout(ctx);
        caption.setOrientation(VERTICAL);
        caption.setGravity(Gravity.BOTTOM);
        int pad = dp(9);
        caption.setPadding(pad, 0, pad, dp(7));
        caption.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            new int[]{0x00111418, 0x44111418, 0xF5101116}));
        String title = shortTitle(item.title);
        caption.addView(label(title, 14, 0xFFFFFFFF));
        String meta = item.position > 0 ? "继续观看   " + clock(item.position)
            : item.series.isEmpty() ? item.topic : "系列选集";
        if ("like".equals(item.feedback)) meta = "已收藏   " + meta;
        if (item.duration > 0) meta += "    ·    " + clock(item.duration * 1000L);
        caption.addView(label(item.withProvider(meta), 11, item.position > 0 ? MINT : GOLD));
        tile.addView(caption, new FrameLayout.LayoutParams(-1, -1));
        if (item.position > 0 && item.duration > 0) {
            ProgressBar progress = new ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal);
            progress.setProgressTintList(android.content.res.ColorStateList.valueOf(MINT));
            progress.setProgress((int)(item.position / (10L * item.duration)));
            tile.addView(progress, new FrameLayout.LayoutParams(-1, dp(4), Gravity.BOTTOM));
        }
        return tile;
    }

    static String shortTitle(String title) {
        String clean = title.replaceFirst("^\\d{1,3}[-_. ]+", "")
            .replaceFirst("(#|[-（](全\\d+集|国语中字|完整版|\\d+分钟)).*$", "").trim();
        return clean.isEmpty() ? title : clean;
    }

    private static String clock(long ms) {
        return android.text.format.DateUtils.formatElapsedTime(ms / 1000);
    }

    private GradientDrawable background(int color, boolean focused) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(7));
        bg.setColor(color);
        if (focused) bg.setStroke(dp(3), GOLD);
        return bg;
    }

    private void focusable(View view) {
        view.setFocusable(true);
        if (modern) {
            android.graphics.drawable.StateListDrawable bg = new android.graphics.drawable.StateListDrawable();
            bg.addState(new int[]{android.R.attr.state_focused}, background(0xFF333B43,true));
            bg.addState(new int[0], view.getBackground() != null ? view.getBackground()
                : background(view instanceof TextView ? 0 : 0xFF242931,false));
            view.setBackground(bg);
            return;
        }
        view.setOnFocusChangeListener((v, focused) -> {
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(6));
            bg.setColor(focused ? GOLD : 0xFF282B31);
            v.setBackground(bg);
            if (v instanceof TextView) ((TextView)v).setTextColor(focused ? 0xFF14161B : 0xFFFFFFFF);
            float scale = focused ? 1.009f : 1;
            v.animate().scaleX(scale).scaleY(scale).setDuration(110).start();
        });
    }

    private TextView label(String text, int size, int color) {
        TextView view = new TextView(getContext());
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setSingleLine();
        view.setEllipsize(TextUtils.TruncateAt.END);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    private int dp(int value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }
}
