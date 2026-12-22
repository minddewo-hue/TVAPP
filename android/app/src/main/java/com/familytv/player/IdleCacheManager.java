package com.familytv.player;

import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;

/**
 * Smart idle-aware background video downloader.
 * Automatically prefetches approved videos into local storage when the TV is idle
 * (on Home screen, paused, or playing a local cached file) and immediately cancels
 * both in-flight {@code prepare()} and active downloads when foreground playback needs bandwidth.
 */
final class IdleCacheManager {
    private static final String TAG = "IdleCacheManager";
    private static final long BACKGROUND_HEADROOM_BYTES = 200L * 1024 * 1024;

    interface Host {
        boolean isIdleForCaching();
        boolean isUnmetered();
        boolean isForeground();
        boolean isScheduleBlocked();
        VideoCache cache();
        ServerApi api();
        List<ServerApi.PlaylistItem> playlistSnapshot();
        String currentPlayingId();
        void onStatusChanged();
        void onItemCached(String id);
    }

    private final ExecutorService worker;
    private final Handler mainHandler;
    private final Host host;
    private final Map<String, Long> retryAt = new HashMap<>();
    private volatile boolean running;
    private volatile String activeId;
    private volatile ServerApi.PrepareCall activePrepareCall;
    private volatile boolean preemptRequested;

    IdleCacheManager(ExecutorService worker, Handler mainHandler, Host host) {
        this.worker = worker;
        this.mainHandler = mainHandler;
        this.host = host;
    }

    boolean isRunning() {
        return running && activeId != null;
    }

    void clearRetries() {
        synchronized (retryAt) {
            retryAt.clear();
        }
    }

    /** Immediately cancels any in-flight background prepare() or download for foreground playback. */
    synchronized void preempt() {
        preemptRequested = true;
        ServerApi.PrepareCall prep = activePrepareCall;
        if (prep != null) {
            prep.cancel();
        }
    }

    String statusText(List<ServerApi.PlaylistItem> items) {
        VideoCache cache = host.cache();
        if (cache == null || items == null || items.isEmpty()) return "";
        int cached = cache.countCached(items);
        if (running && activeId != null) {
            return "闲时缓存中 · " + cached + "/" + items.size();
        }
        return cached > 0 ? "已缓存秒播 " + cached + "/" + items.size() : "闲时自动缓存";
    }

    synchronized void trigger() {
        if (running || !host.isIdleForCaching()) return;
        final VideoCache store = host.cache();
        final ServerApi service = host.api();
        if (store == null || service == null) return;
        final List<ServerApi.PlaylistItem> items = host.playlistSnapshot();
        if (items.isEmpty()) return;
        final String playing = host.currentPlayingId();
        running = true;
        preemptRequested = false;
        mainHandler.post(host::onStatusChanged);

        worker.execute(() -> {
            String selected = null;
            boolean success = false;
            boolean yielded = false;
            ServerApi.PrepareCall prepCall = new ServerApi.PrepareCall();
            activePrepareCall = prepCall;
            try {
                if (!store.prepareSpaceForBackground(BACKGROUND_HEADROOM_BYTES)) {
                    return;
                }
                List<ServerApi.PlaylistItem> queue = buildPriorityQueue(items);
                long now = SystemClock.elapsedRealtime();
                for (ServerApi.PlaylistItem item : queue) {
                    Long retry;
                    synchronized (retryAt) {
                        retry = retryAt.get(item.id);
                    }
                    if (store.contains(item.id)
                            || (item.id.equals(playing) && !"like".equals(item.feedback))
                            || (retry != null && retry > now)) {
                        continue;
                    }
                    selected = item.id;
                    break;
                }
                if (selected == null) return;
                activeId = selected;
                mainHandler.post(host::onStatusChanged);

                VideoCache.Cancellation stop = new VideoCache.Cancellation() {
                    long checkAt;
                    boolean metered;

                    @Override
                    public boolean requested() {
                        if (preemptRequested || prepCall.isCancelled()
                                || Thread.currentThread().isInterrupted()) {
                            return true;
                        }
                        long t = SystemClock.elapsedRealtime();
                        if (t >= checkAt) {
                            metered = !host.isUnmetered();
                            checkAt = t + 1000;
                        }
                        return metered || !host.isIdleForCaching() || host.cache() != store;
                    }
                };
                if (stop.requested()) {
                    yielded = true;
                    return;
                }
                String url = service.prepare(selected, prepCall, true, true);
                if (stop.requested()) {
                    yielded = true;
                    return;
                }
                File file = store.download(selected, url, stop, null);
                if (file == null && !url.equals(service.videoUrl(selected)) && !stop.requested()) {
                    file = store.download(selected, service.videoUrl(selected), stop, null);
                }
                yielded = stop.requested();
                success = file != null;
                if (success) {
                    Log.i(TAG, "Idle cached " + selected + " bytes=" + file.length());
                }
            } catch (IOException | RuntimeException error) {
                yielded = preemptRequested || prepCall.isCancelled();
                if (!yielded) {
                    Log.w(TAG, "Cache unavailable for " + selected + ": " + error.getMessage());
                }
            } finally {
                if (activePrepareCall == prepCall) {
                    activePrepareCall = null;
                }
                boolean more = selected != null;
                if (more && !success && !yielded && host.isForeground()
                        && !host.isScheduleBlocked() && store == host.cache() && host.isUnmetered()) {
                    synchronized (retryAt) {
                        retryAt.put(selected, SystemClock.elapsedRealtime() + 600000L);
                    }
                }
                final String finishedId = selected;
                final boolean didSuccess = success;
                final boolean didYield = yielded;
                activeId = null;
                synchronized (IdleCacheManager.this) {
                    running = false;
                }
                mainHandler.post(() -> {
                    host.onStatusChanged();
                    if (didSuccess && finishedId != null) {
                        host.onItemCached(finishedId);
                    }
                    if (more && !didYield && host.isIdleForCaching()) {
                        mainHandler.postDelayed(this::trigger, 800);
                    }
                });
            }
        });
    }

    private static List<ServerApi.PlaylistItem> buildPriorityQueue(List<ServerApi.PlaylistItem> items) {
        List<ServerApi.PlaylistItem> queue = new ArrayList<>();
        Set<String> added = new HashSet<>();

        for (ServerApi.PlaylistItem item : items) {
            if ("like".equals(item.feedback) && added.add(item.id)) queue.add(item);
        }
        List<ServerApi.PlaylistItem> resuming = new ArrayList<>();
        for (ServerApi.PlaylistItem item : items) {
            if (item.position > 0 && !item.played && added.add(item.id)) resuming.add(item);
        }
        Collections.sort(resuming, (a, b) -> Long.compare(b.updatedAt, a.updatedAt));
        queue.addAll(resuming);

        List<ServerApi.PlaylistItem> featured = new ArrayList<>();
        for (ServerApi.PlaylistItem item : items) {
            if (item.featured && !item.played && !item.skipped
                    && !"skip".equals(item.feedback) && !"hard".equals(item.feedback)
                    && added.add(item.id)) {
                featured.add(item);
            }
        }
        sortShorterFirst(featured);
        queue.addAll(featured);

        Map<String, List<ServerApi.PlaylistItem>> byTopic = new LinkedHashMap<>();
        for (ServerApi.PlaylistItem item : items) {
            if (!item.played && !item.skipped && !"skip".equals(item.feedback)
                    && !"hard".equals(item.feedback) && added.add(item.id)) {
                String topic = item.topic == null ? "" : item.topic;
                List<ServerApi.PlaylistItem> bucket = byTopic.get(topic);
                if (bucket == null) {
                    bucket = new ArrayList<>();
                    byTopic.put(topic, bucket);
                }
                bucket.add(item);
            }
        }
        for (List<ServerApi.PlaylistItem> bucket : byTopic.values()) {
            sortShorterFirst(bucket);
        }
        int round = 0;
        while (true) {
            boolean any = false;
            for (List<ServerApi.PlaylistItem> bucket : byTopic.values()) {
                if (round < bucket.size()) {
                    queue.add(bucket.get(round));
                    any = true;
                }
            }
            if (!any) break;
            round++;
        }
        return queue;
    }

    private static void sortShorterFirst(List<ServerApi.PlaylistItem> list) {
        Collections.sort(list, (a, b) -> {
            int da = a.duration > 0 ? a.duration : 9999;
            int db = b.duration > 0 ? b.duration : 9999;
            return Integer.compare(da, db);
        });
    }
}
