package com.familytv.player;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.TextUtils;
import android.text.format.DateUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class KidsHome extends LinearLayout {
    interface Actions {
        void cover(ImageView image, ServerApi.PlaylistItem item);
        boolean cached(String id);
        void select(String id);
        void feedback(String id);
        void browse(boolean favorites);
        void channels();
        void topic(String name);
        void passport();
        void cacheSettings();
        void menu();
    }

    private static final int GOLD = 0xFFFFD665;
    private static final int MINT = 0xFF80E3C2;
    private static final int GREEN_BADGE = 0xD9197A56;
    private static final int TIME_BADGE = 0xCC0D1015;

    private final Actions actions;
    private final Map<String, HorizontalScrollView> shelves = new LinkedHashMap<>();
    private final Map<String, List<String>> tags = new LinkedHashMap<>();
    private final Map<String, ServerApi.PlaylistItem> topicSamples = new LinkedHashMap<>();
    private final Map<String, Integer> topicCached = new LinkedHashMap<>();
    private final HomeRows.Position state;
    private final ScrollView scroll;
    private final boolean modern;
    private final TextView cachePill;
    private final List<View> headerButtons = new ArrayList<>();
    private int firstHeaderButtonId = View.NO_ID;
    private View firstTopShelfCard;

    KidsHome(Context context, List<ServerApi.PlaylistItem> items, String time, String cacheStatus,
            String previous, HomeRows.Position state, boolean modern, boolean emptyLibrary, Actions actions) {
        super(context);
        this.state = state;
        this.modern = modern;
        this.actions = actions;
        setOrientation(VERTICAL);
        setBackgroundColor(0xFF14161B);
        setPadding(dp(20), dp(6), dp(20), 0);

        LinearLayout bar = new LinearLayout(context);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setMinimumHeight(dp(42));
        bar.addView(label("小小放映室", 19, GOLD), new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));

        boolean channels = false;
        Set<String> topFeaturedIds = new HashSet<>();
        int featSeen = 0;
        for (ServerApi.PlaylistItem item : items) {
            if (item.featured && !item.played && item.position == 0 && featSeen < 6) {
                topFeaturedIds.add(item.id);
                featSeen++;
            }
        }
        for (ServerApi.PlaylistItem item : items) {
            if (!item.channelKey.isEmpty()) channels = true;
            ServerApi.PlaylistItem curSample = topicSamples.get(item.topic);
            if (curSample == null || (topFeaturedIds.contains(curSample.id) && !topFeaturedIds.contains(item.id))) {
                topicSamples.put(item.topic, item);
            }
            if (actions.cached(item.id)) {
                Integer c = topicCached.get(item.topic);
                topicCached.put(item.topic, c == null ? 1 : c + 1);
            }
        }

        String[] navNames = modern && channels
            ? new String[]{"频道", "专题", "收藏", "护照"}
            : new String[]{"专题", "收藏", "护照"};
        for (String name : navNames) {
            TextView tab = label(name, 14, name.equals("护照") ? GOLD : 0xFFFFFFFF);
            tab.setId(View.generateViewId());
            tab.setGravity(Gravity.CENTER);
            tab.setPadding(dp(12), dp(4), dp(12), dp(4));
            tab.setMinimumHeight(dp(36));
            focusable(tab);
            tab.setTag(name);
            tab.setOnClickListener(v -> {
                if (name.equals("频道")) actions.channels();
                else if (name.equals("护照")) actions.passport();
                else actions.browse(name.equals("收藏"));
            });
            LayoutParams tabLp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
            tabLp.leftMargin = dp(6);
            bar.addView(tab, tabLp);
            registerHeaderButton(tab);
        }

        cachePill = label(cacheStatus == null ? "" : cacheStatus, 13, MINT);
        cachePill.setId(View.generateViewId());
        cachePill.setGravity(Gravity.CENTER);
        cachePill.setPadding(dp(12), dp(4), dp(12), dp(4));
        cachePill.setMinimumHeight(dp(36));
        cachePill.setBackground(background(0xFF1D2A29, false));
        focusable(cachePill);
        cachePill.setTag("缓存状态");
        cachePill.setOnClickListener(v -> actions.cacheSettings());
        cachePill.setVisibility(cacheStatus != null && !cacheStatus.isEmpty() ? VISIBLE : GONE);
        LayoutParams cacheLp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        cacheLp.leftMargin = dp(10);
        bar.addView(cachePill, cacheLp);
        registerHeaderButton(cachePill);

        TextView timeView = label(time, 13, MINT);
        LayoutParams timeLp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        timeLp.leftMargin = dp(12);
        bar.addView(timeView, timeLp);

        TextView menu = label("菜单", 14, 0xFFFFFFFF);
        menu.setId(View.generateViewId());
        menu.setGravity(Gravity.CENTER);
        menu.setPadding(dp(14), dp(4), dp(14), dp(4));
        menu.setMinimumHeight(dp(36));
        focusable(menu);
        menu.setTag("菜单");
        menu.setOnClickListener(v -> actions.menu());
        LayoutParams buttonLp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        buttonLp.leftMargin = dp(10);
        bar.addView(menu, buttonLp);
        registerHeaderButton(menu);

        addView(bar, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        scroll = new ScrollView(context);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout content = new LinearLayout(context);
        content.setOrientation(VERTICAL);
        content.setPadding(0, dp(4), 0, dp(18));
        scroll.addView(content);
        addView(scroll, new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f));

        if (items.isEmpty()) {
            TextView emptyLabel = label(
                emptyLibrary ? "家庭片库还没有节目" : "暂时没有适合观看的节目", 18, 0xFFD2D6DD);
            emptyLabel.setPadding(dp(4), dp(24), dp(4), dp(12));
            content.addView(emptyLabel);
            menu.requestFocus();
            return;
        }

        int width = Math.max(dp(176), Math.min(dp(260),
            (getResources().getDisplayMetrics().widthPixels - dp(56)) / 4));

        if (modern) {
            HomeRows rows = new HomeRows();
            Map<String, ServerApi.PlaylistItem> byId = new LinkedHashMap<>();
            for (ServerApi.PlaylistItem item : items) {
                rows.add(item.id, item.topic, item.played, item.position, item.updatedAt, item.featured);
                byId.put(item.id, item);
            }
            rows.finish();
            addShelf(content, "继续观看", rows.recent, byId, rows, width);
            addShelf(content, "今日精选", rows.picks, byId, rows, width);
            addShelf(content, "探索专题", new ArrayList<>(rows.topics.keySet()), null, rows, width);
            wireHeaderDownFocus();

            View header = state.tag == null ? null : bar.findViewWithTag(state.tag);
            String resolvedTag = state.target(tags);
            View target = header != null ? header : (resolvedTag == null ? null : content.findViewWithTag(resolvedTag));
            final View initialFocus = target != null ? target : (firstTopShelfCard != null ? firstTopShelfCard : menu);
            post(() -> {
                if (!isAttachedToWindow()) return;
                for (String name : shelves.keySet()) {
                    Integer offset = state.offsets.get(name);
                    if (offset != null) shelves.get(name).scrollTo(offset, 0);
                }
                scroll.scrollTo(0, state.y);
                if (initialFocus != null) {
                    initialFocus.requestFocus();
                    initialFocus.requestRectangleOnScreen(
                        new Rect(0, 0, initialFocus.getWidth(), initialFocus.getHeight()), true);
                }
            });
            return;
        }

        Map<String, List<ServerApi.PlaylistItem>> rows = new LinkedHashMap<>();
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
        boolean firstShelf = true;
        for (Map.Entry<String, List<ServerApi.PlaylistItem>> entry : rows.entrySet()) {
            List<ServerApi.PlaylistItem> group = entry.getValue();
            if (group.isEmpty()) continue;
            TextView heading = label(entry.getKey() + "   " + group.size(), 16, 0xFFFFFFFF);
            heading.setPadding(dp(4), dp(8), 0, dp(4));
            content.addView(heading);
            HorizontalScrollView shelf = new HorizontalScrollView(context);
            shelf.setHorizontalScrollBarEnabled(false);
            shelf.setFocusable(false);
            LinearLayout row = new LinearLayout(context);
            shelf.addView(row);
            content.addView(shelf, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
            for (int i = 0; i < Math.min(20, group.size()); i++) {
                ServerApi.PlaylistItem item = group.get(i);
                FrameLayout tile = tile(item);
                tile.setId(View.generateViewId());
                if (firstShelf && firstHeaderButtonId != View.NO_ID) {
                    tile.setNextFocusUpId(firstHeaderButtonId);
                }
                if (firstTopShelfCard == null) {
                    firstTopShelfCard = tile;
                }
                tile.setTag(entry.getKey() + ":" + item.id);
                LayoutParams size = new LayoutParams(width - dp(8), width * 9 / 16);
                size.setMargins(dp(4), dp(3), dp(4), dp(3));
                row.addView(tile, size);
                if (firstTile == null) firstTile = tile;
                if (tile.getTag().equals(previous) || (target == null && item.id.equals(previous))) {
                    target = tile;
                }
            }
            firstShelf = false;
        }
        wireHeaderDownFocus();
        View first = target == null ? firstTile : target;
        if (first != null) {
            first.post(first::requestFocus);
        }
    }

    private void registerHeaderButton(View btn) {
        headerButtons.add(btn);
        if (firstHeaderButtonId == View.NO_ID) {
            firstHeaderButtonId = btn.getId();
        }
    }

    private void wireHeaderDownFocus() {
        if (firstTopShelfCard == null) return;
        int downId = firstTopShelfCard.getId();
        if (downId == View.NO_ID) return;
        for (View btn : headerButtons) {
            btn.setNextFocusDownId(downId);
        }
    }

    void updateCacheStatus(String text) {
        if (cachePill == null) return;
        if (text == null || text.isEmpty()) {
            cachePill.setVisibility(GONE);
        } else {
            cachePill.setText(text);
            cachePill.setVisibility(VISIBLE);
        }
    }

    void remember() {
        if (!modern) return;
        View focus = findFocus();
        if (focus != null && focus.getTag() instanceof String) {
            remember((String) focus.getTag());
        }
        state.y = scroll.getScrollY();
        for (String name : shelves.keySet()) {
            state.offsets.put(name, shelves.get(name).getScrollX());
        }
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
            Map<String, ServerApi.PlaylistItem> items, HomeRows rows, int width) {
        if (keys == null || keys.isEmpty()) return;
        boolean isFirstShelf = shelves.isEmpty();

        TextView heading = label(name, 16, 0xFFFFFFFF);
        heading.setPadding(dp(4), dp(6), 0, dp(3));
        content.addView(heading);

        HorizontalScrollView shelf = new HorizontalScrollView(getContext());
        shelf.setHorizontalScrollBarEnabled(false);
        shelf.setFocusable(false);
        shelves.put(name, shelf);

        LinearLayout line = new LinearLayout(getContext());
        shelf.addView(line);
        content.addView(shelf, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        List<String> entries = new ArrayList<>();
        tags.put(name, entries);

        for (String key : keys) {
            if (items != null && items.get(key) == null) continue;
            String tag = items == null ? "topic:" + key : key;
            entries.add(tag);
            View card;
            if (items == null) {
                card = topicCard(key, rows.topics.get(key), entries.size() - 1, tag);
            } else {
                ServerApi.PlaylistItem item = items.get(key);
                LinearLayout box = new LinearLayout(getContext());
                box.setOrientation(VERTICAL);
                focusable(box);
                box.setPadding(dp(5), dp(5), dp(5), dp(8));
                box.setOnClickListener(v -> {
                    remember(tag);
                    actions.select(key);
                });
                box.setOnLongClickListener(v -> {
                    actions.feedback(key);
                    return true;
                });

                FrameLayout art = new FrameLayout(getContext());
                art.setBackground(background(0xFF243740, false));
                art.setClipToOutline(true);
                TextView fallback = label(item.topic, 14, MINT);
                fallback.setGravity(Gravity.CENTER);
                art.addView(fallback, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

                ImageView image = new ImageView(getContext());
                image.setScaleType(ImageView.ScaleType.CENTER_CROP);
                art.addView(image, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
                actions.cover(image, item);

                if (actions.cached(item.id)) {
                    TextView cachedBadge = pillBadge("秒播", GREEN_BADGE, 0xFFFFFFFF);
                    FrameLayout.LayoutParams bLp = new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.TOP | Gravity.START);
                    bLp.setMargins(dp(6), dp(6), 0, 0);
                    art.addView(cachedBadge, bLp);
                }
                if ("like".equals(item.feedback)) {
                    TextView favBadge = pillBadge("♥", 0xCCF05454, 0xFFFFFFFF);
                    FrameLayout.LayoutParams fLp = new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.TOP | Gravity.END);
                    fLp.setMargins(0, dp(6), dp(6), 0);
                    art.addView(favBadge, fLp);
                }
                if (item.seriesTotal >= 2) {
                    TextView seriesBadge = pillBadge("共" + item.seriesTotal + "集", 0xD99A6B16, 0xFFFFFFFF);
                    FrameLayout.LayoutParams sLp = new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.BOTTOM | Gravity.START);
                    sLp.setMargins(dp(6), 0, 0, dp(6));
                    art.addView(seriesBadge, sLp);
                }
                if (item.duration > 0) {
                    TextView durBadge = pillBadge(clock(item.duration * 1000L), TIME_BADGE, 0xFFF5F7FA);
                    FrameLayout.LayoutParams dLp = new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.BOTTOM | Gravity.END);
                    dLp.setMargins(0, 0, dp(6), dp(6));
                    art.addView(durBadge, dLp);
                }
                if (item.position > 0 && item.duration > 0) {
                    ProgressBar progress = new ProgressBar(getContext(), null,
                        android.R.attr.progressBarStyleHorizontal);
                    progress.setProgressTintList(ColorStateList.valueOf(MINT));
                    progress.setProgressBackgroundTintList(ColorStateList.valueOf(0x66000000));
                    progress.setProgress((int) Math.max(2, Math.min(100, item.position / (10L * item.duration))));
                    art.addView(progress, new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT, dp(4), Gravity.BOTTOM));
                }
                box.addView(art, new LayoutParams(LayoutParams.MATCH_PARENT, (width - dp(16)) * 9 / 16));

                TextView title = label(shortTitle(item.title), 14, 0xFFFFFFFF);
                title.setSingleLine(false);
                title.setMaxLines(2);
                title.setMinLines(2);
                title.setPadding(dp(4), dp(5), dp(4), 0);
                box.addView(title);

                String meta = item.position > 0 && item.duration > 0
                    ? "看到 " + clock(item.position)
                    : item.topic;
                TextView detail = label(item.withProvider(meta), 13,
                    actions.cached(item.id) ? MINT : 0xFFB0BCCB);
                detail.setPadding(dp(4), dp(2), dp(4), 0);
                box.addView(detail);
                card = box;
            }
            card.setId(View.generateViewId());
            if (isFirstShelf && firstHeaderButtonId != View.NO_ID) {
                // Guarantee leftmost top-shelf cards reach the header action bar on D-pad Up!
                card.setNextFocusUpId(firstHeaderButtonId);
            }
            if (firstTopShelfCard == null) {
                firstTopShelfCard = card;
            }
            card.setTag(tag);
            LayoutParams size = new LayoutParams(
                width - dp(8), items == null ? dp(96) : LayoutParams.WRAP_CONTENT);
            size.setMargins(dp(4), dp(2), dp(4), dp(2));
            line.addView(card, size);
        }
    }

    private FrameLayout topicCard(String topicName, Integer totalCount, int index, String tag) {
        Context ctx = getContext();
        FrameLayout card = new FrameLayout(ctx);
        focusable(card);
        card.setPadding(dp(3), dp(3), dp(3), dp(3));
        card.setOnClickListener(v -> {
            remember(tag);
            actions.topic(topicName);
        });

        FrameLayout inner = new FrameLayout(ctx);
        int[] colors = {0xFF23575B, 0xFF553E67, 0xFF754737, 0xFF294E72, 0xFF425638};
        inner.setBackground(background(colors[index % colors.length], false));
        inner.setClipToOutline(true);

        ImageView cover = new ImageView(ctx);
        cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        inner.addView(cover, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        ServerApi.PlaylistItem sample = topicSamples.get(topicName);
        if (sample != null) {
            actions.cover(cover, sample);
        }

        View scrim = new View(ctx);
        scrim.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            new int[]{0x3310141C, 0x8810141C, 0xEA10141C}));
        inner.addView(scrim, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        Integer cached = topicCached.get(topicName);
        if (cached != null && cached > 0) {
            TextView cachedBadge = pillBadge(cached + " 秒播", GREEN_BADGE, 0xFFFFFFFF);
            FrameLayout.LayoutParams cLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
            cLp.setMargins(0, dp(6), dp(6), 0);
            inner.addView(cachedBadge, cLp);
        }

        LinearLayout info = new LinearLayout(ctx);
        info.setOrientation(VERTICAL);
        info.setPadding(dp(10), 0, dp(10), dp(8));
        info.addView(label(topicName, 16, 0xFFFFFFFF));
        info.addView(label((totalCount == null ? 0 : totalCount) + " 个节目", 13, GOLD));
        inner.addView(info, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        card.addView(inner, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        return card;
    }

    private FrameLayout tile(ServerApi.PlaylistItem item) {
        Context ctx = getContext();
        FrameLayout tile = new FrameLayout(ctx);
        focusable(tile);
        tile.setPadding(dp(3), dp(3), dp(3), dp(3));
        tile.setOnClickListener(v -> actions.select(item.id));
        tile.setOnLongClickListener(v -> {
            actions.feedback(item.id);
            return true;
        });
        ImageView image = new ImageView(ctx);
        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        int[] colors = {0xFF285F63, 0xFF784347, 0xFF434971, 0xFF725D32};
        image.setBackgroundColor(colors[item.id.hashCode() & 3]);
        tile.addView(image, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        actions.cover(image, item);

        LinearLayout caption = new LinearLayout(ctx);
        caption.setOrientation(VERTICAL);
        caption.setGravity(Gravity.BOTTOM);
        int pad = dp(9);
        caption.setPadding(pad, 0, pad, dp(7));
        caption.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            new int[]{0x00111418, 0x44111418, 0xF5101116}));
        caption.addView(label(shortTitle(item.title), 14, 0xFFFFFFFF));
        String meta = item.position > 0 ? "继续观看   " + clock(item.position)
            : item.series.isEmpty() ? item.topic : "系列选集";
        if ("like".equals(item.feedback)) meta = "已收藏   " + meta;
        if (actions.cached(item.id)) meta = "秒播 · " + meta;
        if (item.duration > 0) meta += "    ·    " + clock(item.duration * 1000L);
        caption.addView(label(item.withProvider(meta), 13, item.position > 0 ? MINT : GOLD));
        tile.addView(caption, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        if (item.position > 0 && item.duration > 0) {
            ProgressBar progress = new ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal);
            progress.setProgressTintList(ColorStateList.valueOf(MINT));
            progress.setProgress((int) (item.position / (10L * item.duration)));
            tile.addView(progress, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(4), Gravity.BOTTOM));
        }
        return tile;
    }

    private TextView pillBadge(String text, int bgColor, int textColor) {
        TextView view = label(text, 13, textColor);
        view.setPadding(dp(7), dp(2), dp(7), dp(2));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(6));
        bg.setColor(bgColor);
        view.setBackground(bg);
        return view;
    }

    static String shortTitle(String title) {
        if (title == null) return "";
        String clean = title.replaceFirst("^\\d{1,3}[-_. ]+", "")
            .replaceFirst("(#|[-（](全\\d+集|国语中字|完整版|\\d+分钟)).*$", "").trim();
        return clean.isEmpty() ? title : clean;
    }

    private static String clock(long ms) {
        return DateUtils.formatElapsedTime(ms / 1000);
    }

    private GradientDrawable background(int color, boolean focused) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(8));
        bg.setColor(color);
        if (focused) bg.setStroke(dp(3), GOLD);
        return bg;
    }

    private void focusable(View view) {
        view.setFocusable(true);
        if (modern) {
            StateListDrawable bg = new StateListDrawable();
            bg.addState(new int[]{android.R.attr.state_focused}, background(0xFF333B43, true));
            bg.addState(new int[]{android.R.attr.state_pressed}, background(0xFF333B43, true));
            bg.addState(new int[0], view.getBackground() != null ? view.getBackground()
                : background(view instanceof TextView ? 0xFF1F242D : 0xFF20252E, false));
            view.setBackground(bg);
            return;
        }
        view.setOnFocusChangeListener((v, focused) -> {
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(6));
            bg.setColor(focused ? GOLD : 0xFF282B31);
            v.setBackground(bg);
            if (v instanceof TextView) {
                ((TextView) v).setTextColor(focused ? 0xFF14161B : 0xFFFFFFFF);
            }
            float scale = focused ? 1.01f : 1f;
            v.animate().scaleX(scale).scaleY(scale).setDuration(110).start();
        });
    }

    private TextView label(String text, int sizeSp, int color) {
        TextView view = new TextView(getContext());
        view.setText(text);
        view.setTextSize(sizeSp);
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
