package com.familytv.player;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

final class VideoCache {
    static final long GB = 1024L * 1024 * 1024;
    static final long AUTO_LIMIT = 0L;
    static final long WATCHED_MS = 24L * 60 * 60 * 1000;
    private static final long RESERVE_BYTES = 1536L * 1024 * 1024;
    private static final long MAX_RESERVE_BYTES = 4L * GB;
    private static final String WATCHED_META_FILE = "watched_timestamps.properties";

    private static final Object DISK_LOCK = new Object();
    private static final Set<File> ACTIVE_PARTIALS = new HashSet<>();
    private static final int MAX_ATTEMPTS = 3;
    private static final int READ_TIMEOUT_MS = 300000;

    interface Cancellation {
        boolean requested();
    }

    interface Progress {
        void update(long done, long total);
    }

    private final File directory;
    volatile long limit;
    private final Set<String> cachedIds = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, Object> downloadLocks = new ConcurrentHashMap<>();
    private final Set<String> knownFiles = new HashSet<>();
    private final Set<String> favorites = new HashSet<>();
    private final Set<String> skippedOrHard = new HashSet<>();
    private final Set<String> resuming = new HashSet<>();
    private final Map<String, Long> watched = new HashMap<>();
    private final Map<String, Long> firstSeenWatched = new HashMap<>();
    private boolean watchedMetaLoaded;
    private boolean synced;
    private final String base;
    private String pinned;
    private final OkHttpClient downloadClient;

    VideoCache(File directory, long limit, String serverBase, String deviceId, String deviceKey) {
        this.directory = directory;
        this.limit = limit;
        this.base = ServerApi.normalize(serverBase);
        this.downloadClient = HttpClients.mediaClient(this.base, deviceId, deviceKey).newBuilder()
            .readTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build();
        refreshCachedIndex();
    }

    void refreshCachedIndex() {
        synchronized (DISK_LOCK) {
            cachedIds.clear();
            File[] entries = directory.listFiles(VideoCache::isComplete);
            if (entries != null) {
                for (File file : entries) {
                    if (file.isFile() && file.length() > 0) {
                        String name = file.getName();
                        cachedIds.add(name.substring(0, name.length() - 4));
                    }
                }
            }
        }
    }

    void pin(String id) {
        synchronized (DISK_LOCK) {
            pinned = id == null ? null : id + ".mp4";
        }
    }

    File find(String id) {
        File file = fileFor(id);
        if (file.isFile() && file.length() > 0) {
            cachedIds.add(id);
            long now = System.currentTimeMillis();
            if (now - file.lastModified() > 60000L) {
                try {
                    file.setLastModified(now);
                } catch (RuntimeException ignored) {
                }
            }
            return file;
        }
        cachedIds.remove(id);
        return null;
    }

    Stats stats() {
        synchronized (DISK_LOCK) {
            File[] entries = directory.listFiles(VideoCache::isComplete);
            File[] partials = directory.listFiles(VideoCache::isPartial);
            long completeBytes = 0;
            int completeCount = 0;
            long oldest = Long.MAX_VALUE;
            if (entries != null) {
                for (File file : entries) {
                    long len = file.length();
                    if (len > 0) {
                        completeBytes += len;
                        completeCount++;
                        oldest = Math.min(oldest, file.lastModified());
                    }
                }
            }
            long partialBytes = 0;
            if (partials != null) {
                for (File part : partials) {
                    partialBytes += part.length();
                }
            }
            return new Stats(
                completeBytes + partialBytes,
                partialBytes,
                completeCount,
                completeCount > 0 ? oldest : 0);
        }
    }

    void remove(String id) {
        synchronized (DISK_LOCK) {
            cachedIds.remove(id);
            File partial = partialFor(id);
            File complete = fileFor(id);
            if (partial.isFile()) {
                partial.delete();
            }
            if (complete.isFile()) {
                complete.delete();
            }
        }
    }

    void sync(List<ServerApi.PlaylistItem> items) {
        synchronized (DISK_LOCK) {
            loadWatchedMetaLocked();
            refreshCachedIndex();
            knownFiles.clear();
            favorites.clear();
            skippedOrHard.clear();
            resuming.clear();
            watched.clear();
            boolean metaDirty = false;
            long now = System.currentTimeMillis();
            for (ServerApi.PlaylistItem item : items) {
                if (item == null || !ServerApi.isItemId(item.id)) continue;
                String name = item.id + ".mp4";
                knownFiles.add(name);
                if ("like".equals(item.feedback)) favorites.add(name);
                if (item.skipped || "skip".equals(item.feedback) || "hard".equals(item.feedback)) {
                    skippedOrHard.add(name);
                }
                if (item.played) {
                    long completedAt;
                    if (item.completedAt > 0) {
                        completedAt = item.completedAt;
                        Long prev = firstSeenWatched.put(name, completedAt);
                        if (prev == null || prev != completedAt) {
                            metaDirty = true;
                        }
                    } else {
                        Long recorded = firstSeenWatched.get(name);
                        if (recorded != null && recorded > 0) {
                            completedAt = recorded;
                        } else {
                            completedAt = now;
                            firstSeenWatched.put(name, completedAt);
                            metaDirty = true;
                        }
                    }
                    watched.put(name, completedAt);
                } else {
                    if (firstSeenWatched.remove(name) != null) {
                        metaDirty = true;
                    }
                    if (item.position > 0) {
                        resuming.add(name);
                    }
                }
            }
            if (metaDirty) {
                saveWatchedMetaLocked();
            }
            synced = true;
        }
    }

    private void loadWatchedMetaLocked() {
        if (watchedMetaLoaded) return;
        watchedMetaLoaded = true;
        File metaFile = new File(directory, WATCHED_META_FILE);
        if (!metaFile.isFile()) return;
        Properties props = new Properties();
        try (FileInputStream in = new FileInputStream(metaFile)) {
            props.load(in);
            for (String name : props.stringPropertyNames()) {
                try {
                    long ts = Long.parseLong(props.getProperty(name, "0").trim());
                    if (ts > 0) {
                        firstSeenWatched.put(name, ts);
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        } catch (IOException ignored) {
        }
    }

    private void saveWatchedMetaLocked() {
        if (!directory.isDirectory() && !directory.mkdirs()) return;
        File metaFile = new File(directory, WATCHED_META_FILE);
        if (firstSeenWatched.isEmpty()) {
            if (metaFile.isFile()) metaFile.delete();
            return;
        }
        Properties props = new Properties();
        for (Map.Entry<String, Long> entry : firstSeenWatched.entrySet()) {
            props.setProperty(entry.getKey(), Long.toString(entry.getValue()));
        }
        File tmp = new File(directory, WATCHED_META_FILE + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            props.store(out, null);
            out.flush();
            out.getFD().sync();
        } catch (IOException ignored) {
            tmp.delete();
            return;
        }
        tmp.renameTo(metaFile);
    }

    long safetyReserveBytes() {
        long total = directory.getTotalSpace();
        if (total <= 0) return RESERVE_BYTES;
        return Math.max(RESERVE_BYTES, Math.min(MAX_RESERVE_BYTES, total / 10L));
    }

    long effectiveLimit(long currentCacheBytes) {
        if (limit > 0) return limit;
        long usable = Math.max(0L, directory.getUsableSpace() - safetyReserveBytes());
        return Math.max(512L * 1024 * 1024, (currentCacheBytes + usable) * 70L / 100L);
    }

    boolean prepareSpaceForBackground(long estimatedIncoming) {
        synchronized (DISK_LOCK) {
            try {
                evictForSpace(estimatedIncoming, false);
                return true;
            } catch (IOException error) {
                return false;
            }
        }
    }

    int clearWatchedNow() {
        synchronized (DISK_LOCK) {
            int removed = 0;
            File[] entries = directory.listFiles(VideoCache::isComplete);
            if (entries != null) {
                for (File file : entries) {
                    String name = file.getName();
                    if (!name.equals(pinned) && !favorites.contains(name)
                            && (watched.containsKey(name) || skippedOrHard.contains(name)
                            || (synced && !knownFiles.isEmpty() && !knownFiles.contains(name)))) {
                        if (deleteCompleteLocked(file)) removed++;
                    }
                }
            }
            return removed;
        }
    }

    /** O(1) lock-free lookup backed by {@link #cachedIds} so UI rendering never touches disk. */
    boolean contains(String id) {
        return ServerApi.isItemId(id) && cachedIds.contains(id);
    }

    int countCached(List<ServerApi.PlaylistItem> items) {
        int count = 0;
        if (items != null) {
            for (ServerApi.PlaylistItem item : items) {
                if (item != null && contains(item.id)) count++;
            }
        }
        return count;
    }

    void clearNonFavorites() {
        synchronized (DISK_LOCK) {
            File[] entries = directory.listFiles(VideoCache::isComplete);
            if (entries != null) {
                for (File file : entries) {
                    if (!favorites.contains(file.getName()) && !file.getName().equals(pinned)) {
                        deleteCompleteLocked(file);
                    }
                }
            }
            File[] partials = directory.listFiles(VideoCache::isPartial);
            if (partials != null) {
                for (File partial : partials) {
                    if (!ACTIVE_PARTIALS.contains(partial)) {
                        partial.delete();
                    }
                }
            }
        }
    }

    File download(String id, String address, Cancellation cancelled, Progress progress) {
        if (cancelled == null) {
            throw new IllegalArgumentException("Missing download cancellation");
        }
        validateId(id);
        boolean relay = isAddressAllowed(id, address);
        if (!relay && (address == null || !address.startsWith("https://"))) {
            throw new IllegalArgumentException("Unexpected video address");
        }
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            return null;
        }
        Object idLock = downloadLocks.computeIfAbsent(id, k -> new Object());
        synchronized (idLock) {
            File hit = find(id);
            if (hit != null) {
                return hit;
            }
            for (int attempt = 0; attempt < (relay ? MAX_ATTEMPTS : 1); attempt++) {
                if (cancelled.requested()) {
                    return null;
                }
                try {
                    return downloadOne(id, address, cancelled, progress);
                } catch (Full error) {
                    partialFor(id).delete();
                    return null;
                } catch (IOException error) {
                    if (cancelled.requested()) {
                        return null;
                    }
                    partialFor(id).delete();
                }
                try {
                    Thread.sleep(250);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
            return null;
        }
    }

    private File downloadOne(String id, String address, Cancellation cancelled,
            Progress progress) throws IOException {
        File partial = partialFor(id);
        long offset = partial.isFile() ? partial.length() : 0;
        if (offset > 0 && !hasValidHeader(partial)) {
            if (!partial.delete()) {
                throw new IOException("Could not replace an invalid partial download");
            }
            offset = 0;
        }

        Request req = new Request.Builder()
            .url(address)
            .header("Accept", "video/mp4, video/*, application/octet-stream")
            .header("Accept-Encoding", "identity")
            .header("Range", "bytes=" + offset + "-")
            .get()
            .build();

        Call call = downloadClient.newCall(req);
        try (Response response = call.execute()) {
            int status = response.code();
            if (status == 416) {
                partial.delete();
                throw new IOException("Server rejected the resume offset");
            }
            if (status != 200 && status != 206) {
                throw new IOException("Video endpoint returned HTTP " + status);
            }
            String type = response.header("Content-Type");
            if (type == null || !(type.startsWith("video/")
                    || type.startsWith("application/octet-stream"))) {
                throw new IOException("Video endpoint returned " + type);
            }

            boolean append = status == 206 && offset > 0;
            long total = -1;
            if (status == 206) {
                String contentRange = response.header("Content-Range");
                long start = contentRangeStart(contentRange);
                if (start != offset) {
                    throw new IOException("Unexpected content range start " + start);
                }
                total = contentRangeTotal(contentRange);
                if (offset > 0 && !partial.isFile()) {
                    offset = 0;
                    append = false;
                }
            } else if (offset > 0) {
                if (!partial.delete()) {
                    throw new IOException("Could not restart an interrupted download");
                }
                offset = 0;
                append = false;
            }
            long remaining = contentLength(response.header("Content-Length"));
            if (total >= 0 && remaining >= 0 && remaining != total - offset) {
                throw new IOException("Content length does not match the content range");
            }
            long maxAllowed = effectiveLimit(stats().bytes);
            if (total > maxAllowed || offset + Math.max(0, remaining) > maxAllowed) {
                throw new IOException("Video exceeds the cache limit");
            }
            if (remaining > 0) {
                // Account for any new bytes beyond already-existing partial offset.
                reserve(remaining);
            }
            ResponseBody body = response.body();
            if (body == null) {
                throw new IOException("Empty video stream");
            }
            try (InputStream input = body.byteStream()) {
                return store(id, partial, call, input, offset, total, remaining, append,
                    cancelled, progress);
            }
        }
    }

    private File store(String id, File partial, Call activeCall, InputStream input, long offset,
            long total, long remaining, boolean append, Cancellation cancelled, Progress progress)
            throws IOException {
        synchronized (DISK_LOCK) {
            ACTIVE_PARTIALS.add(partial);
        }
        boolean completed = false;
        try {
            long maxAllowed = effectiveLimit(stats().bytes);
            if (offset > maxAllowed || total > maxAllowed || cancelled.requested()) {
                activeCall.cancel();
                throw new IOException("Download is oversized or cancelled");
            }
            try (FileOutputStream output = new FileOutputStream(partial, append)) {
                byte[] buffer = new byte[64 * 1024];
                long written = offset;
                long reserved = remaining >= 0 ? offset + remaining : offset;
                long lastProgress = 0;
                for (int count; (count = input.read(buffer)) != -1;) {
                    if (cancelled.requested()) {
                        activeCall.cancel();
                        throw new IOException("Download cancelled");
                    }
                    if (written + count > maxAllowed || (total >= 0 && written + count > total)) {
                        activeCall.cancel();
                        throw new IOException("Download exceeded the expected size");
                    }
                    if (written + count > reserved) {
                        long chunk = Math.min(maxAllowed - written, 4L * 1024 * 1024);
                        reserve(Math.max(count, chunk));
                        reserved = written + Math.max(count, chunk);
                    }
                    output.write(buffer, 0, count);
                    written += count;
                    if (progress != null) {
                        long now = System.currentTimeMillis();
                        if (now - lastProgress >= 250 || (total >= 0 && written == total)) {
                            progress.update(written, total);
                            lastProgress = now;
                        }
                    }
                }
                if (remaining >= 0 && written != offset + remaining) {
                    throw new IOException("Download ended before Content-Length");
                }
                if (total >= 0 && written != total) {
                    throw new IOException("Download ended before the expected size");
                }
                output.flush();
                output.getFD().sync();
            }
            if (partial.length() < 8 || !hasValidHeader(partial)) {
                partial.delete();
                throw new IOException("Invalid container header");
            }
            File target = fileFor(id);
            synchronized (DISK_LOCK) {
                if (target.isFile() && target.length() > 0) {
                    partial.delete();
                    cachedIds.add(id);
                    return target;
                }
                if (target.isFile()) {
                    target.delete();
                }
                if (!partial.renameTo(target)) {
                    throw new IOException("Could not finish the download");
                }
                cachedIds.add(id);
            }
            completed = true;
            return target;
        } finally {
            synchronized (DISK_LOCK) {
                ACTIVE_PARTIALS.remove(partial);
            }
            if (!completed && partial.isFile()
                    && (partial.length() == 0 || !hasValidHeader(partial))) {
                partial.delete();
            }
        }
    }

    private static class Full extends IOException {}

    private void reserve(long incoming) throws IOException {
        evictForSpace(incoming, false);
    }

    private void evictForSpace(long incoming, boolean allowUnwatchedLru) throws IOException {
        synchronized (DISK_LOCK) {
            if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
                throw new IOException("Cache is unavailable");
            }
            File[] entries = directory.listFiles(VideoCache::isComplete);
            if (entries == null) {
                throw new IOException("Cache is unavailable");
            }
            File[] partials = directory.listFiles(VideoCache::isPartial);
            long size = 0;
            for (File file : entries) {
                size += file.length();
            }
            if (partials != null) {
                for (File part : partials) {
                    if (!ACTIVE_PARTIALS.contains(part)) {
                        long partLen = part.length();
                        if (incoming > 0 && part.delete()) {
                            continue;
                        }
                        size += partLen;
                    } else {
                        size += part.length();
                    }
                }
            }
            long target = effectiveLimit(size);
            long reserveFloor = safetyReserveBytes();
            if (incoming > target) {
                throw new IOException("Video exceeds the cache limit");
            }

            // P0 & P2: Evict orphans (removed from server library) and skipped/hard items first.
            if (synced) {
                for (File file : entries) {
                    if (!file.isFile()) continue;
                    String name = file.getName();
                    if (name.equals(pinned) || favorites.contains(name)) continue;
                    boolean orphan = !knownFiles.isEmpty() && !knownFiles.contains(name);
                    if (orphan || skippedOrHard.contains(name)) {
                        long length = file.length();
                        if (deleteCompleteLocked(file)) {
                            size -= length;
                        }
                    }
                }
            }

            if (size + incoming <= target && directory.getUsableSpace() >= reserveFloor + incoming) {
                return;
            }

            // P1: Evict watched videos (oldest completed first).
            List<File> watchedFiles = new ArrayList<>();
            for (File file : entries) {
                if (!file.isFile()) continue;
                String name = file.getName();
                if (!name.equals(pinned) && !favorites.contains(name) && watched.containsKey(name)) {
                    watchedFiles.add(file);
                }
            }
            Collections.sort(watchedFiles, (a, b) -> {
                long ta = watched.get(a.getName());
                long tb = watched.get(b.getName());
                int cmp = Long.compare(ta, tb);
                return cmp != 0 ? cmp : a.getName().compareTo(b.getName());
            });
            for (File file : watchedFiles) {
                if (size + incoming <= target && directory.getUsableSpace() >= reserveFloor + incoming) {
                    return;
                }
                long length = file.length();
                if (deleteCompleteLocked(file)) {
                    size -= length;
                }
            }

            if (size + incoming <= target && directory.getUsableSpace() >= reserveFloor + incoming) {
                return;
            }

            // P3: Evict oldest LRU unwatched videos when enforcing quota shrink, low disk, or explicit LRU.
            boolean diskLow = directory.getUsableSpace() < reserveFloor + incoming;
            if (incoming == 0 || allowUnwatchedLru || diskLow) {
                Arrays.sort(entries, (first, second) -> {
                    int order = Long.compare(first.lastModified(), second.lastModified());
                    return order != 0 ? order : first.getName().compareTo(second.getName());
                });
                for (File file : entries) {
                    if (size + incoming <= target && directory.getUsableSpace() >= reserveFloor + incoming) {
                        return;
                    }
                    if (!file.isFile()) continue;
                    String name = file.getName();
                    if (name.equals(pinned) || favorites.contains(name)) continue;
                    if (incoming > 0 && resuming.contains(name)) continue;
                    long length = file.length();
                    if (deleteCompleteLocked(file)) {
                        size -= length;
                    }
                }
            }

            if (size + incoming > target || directory.getUsableSpace() < reserveFloor + incoming) {
                throw new Full();
            }
        }
    }

    void removeIncomplete() {
        synchronized (DISK_LOCK) {
            File[] partials = directory.listFiles(VideoCache::isPartial);
            if (partials != null) {
                long staleCutoff = System.currentTimeMillis() - 2L * 60 * 60 * 1000;
                for (File partial : partials) {
                    if (!ACTIVE_PARTIALS.contains(partial)
                            && (partial.length() == 0 || partial.lastModified() < staleCutoff)) {
                        partial.delete();
                    }
                }
            }
            File[] complete = directory.listFiles(VideoCache::isComplete);
            if (complete != null) {
                long cutoff = System.currentTimeMillis() - WATCHED_MS;
                for (File file : complete) {
                    String name = file.getName();
                    if (file.length() == 0) {
                        deleteCompleteLocked(file);
                        continue;
                    }
                    if (synced) {
                        Long completed = watched.get(name);
                        if (completed != null && completed <= cutoff
                                && !favorites.contains(name)
                                && !name.equals(pinned)) {
                            deleteCompleteLocked(file);
                        }
                    }
                }
                if (synced) {
                    try {
                        reserve(0);
                    } catch (IOException ignored) {
                    }
                }
            }
            refreshCachedIndex();
            File metaFile = new File(directory, WATCHED_META_FILE);
            if (metaFile.isFile() && complete != null && complete.length == 0 && firstSeenWatched.isEmpty()) {
                metaFile.delete();
            }
        }
    }

    void clearMetadataIfEmpty() {
        synchronized (DISK_LOCK) {
            File metaFile = new File(directory, WATCHED_META_FILE);
            File[] all = directory.listFiles();
            if (all != null && all.length == 1 && all[0].equals(metaFile)) {
                metaFile.delete();
            }
        }
    }

    private boolean deleteCompleteLocked(File file) {
        String name = file.getName();
        boolean deleted = file.delete();
        if (deleted && name.endsWith(".mp4")) {
            cachedIds.remove(name.substring(0, name.length() - 4));
        }
        return deleted;
    }

    static final class Stats {
        final long bytes;
        final long partialBytes;
        final int entries;
        final long oldestAt;

        Stats(long bytes, long partialBytes, int entries, long oldestAt) {
            this.bytes = bytes;
            this.partialBytes = partialBytes;
            this.entries = entries;
            this.oldestAt = oldestAt;
        }
    }

    private boolean isAddressAllowed(String id, String address) {
        if (!ServerApi.isItemId(id) || address == null) {
            return false;
        }
        try {
            URI uri = URI.create(address);
            URI baseUri = URI.create(base);
            String basePath = baseUri.getPath() == null ? "" : baseUri.getPath();
            String expected = basePath + "/api/video/" + id;
            int leftPort = baseUri.getPort();
            int rightPort = uri.getPort();
            if (leftPort == -1) {
                leftPort = "https".equalsIgnoreCase(baseUri.getScheme()) ? 443 : 80;
            }
            if (rightPort == -1) {
                rightPort = "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
            }
            return baseUri.getScheme() != null
                && baseUri.getScheme().equalsIgnoreCase(uri.getScheme())
                && baseUri.getHost() != null
                && baseUri.getHost().equalsIgnoreCase(uri.getHost())
                && leftPort == rightPort
                && uri.getUserInfo() == null
                && expected.equals(uri.getPath())
                && uri.getQuery() == null
                && uri.getFragment() == null;
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    private static long contentRangeStart(String range) throws IOException {
        if (range == null || !range.startsWith("bytes ")) {
            throw new IOException("Missing content range");
        }
        int dash = range.indexOf('-', 6);
        if (dash < 0) {
            throw new IOException("Malformed content range");
        }
        try {
            return Long.parseLong(range.substring(6, dash).trim());
        } catch (NumberFormatException error) {
            throw new IOException("Malformed content range", error);
        }
    }

    private static long contentRangeTotal(String range) throws IOException {
        int slash = range == null ? -1 : range.indexOf('/');
        if (slash < 0 || slash == range.length() - 1 || "*".equals(range.substring(slash + 1))) {
            return -1;
        }
        try {
            return Long.parseLong(range.substring(slash + 1).trim());
        } catch (NumberFormatException error) {
            throw new IOException("Malformed content range", error);
        }
    }

    private static long contentLength(String value) throws IOException {
        if (value == null) {
            return -1;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException error) {
            throw new IOException("Malformed content length", error);
        }
    }

    static boolean hasValidHeader(File file) {
        if (file.length() < 8) {
            return true;
        }
        try (InputStream input = new FileInputStream(file)) {
            byte[] header = new byte[196];
            int count = 0;
            while (count < header.length) {
                int read = input.read(header, count, header.length - count);
                if (read < 0) {
                    break;
                }
                count += read;
            }
            return hasValidHeaderBytes(header, count);
        } catch (IOException error) {
            return false;
        }
    }

    static boolean hasValidHeaderBytes(byte[] header, int count) {
        if (header == null || count < 8) {
            return true;
        }
        if (header[4] == 'f' && header[5] == 't'
                && header[6] == 'y' && header[7] == 'p') {
            return true; // MP4 / fMP4 / MOV
        }
        if ((header[0] & 0xFF) == 0x1A && (header[1] & 0xFF) == 0x45
                && (header[2] & 0xFF) == 0xDF && (header[3] & 0xFF) == 0xA3) {
            return true; // WebM / MKV (EBML)
        }
        if (header[0] == 'R' && header[1] == 'I'
                && header[2] == 'F' && header[3] == 'F') {
            return true; // AVI
        }
        if (header[0] == 'F' && header[1] == 'L'
                && header[2] == 'V' && header[3] == 0x01) {
            return true; // FLV v1
        }
        if ((header[0] & 0xFF) == 0x00 && (header[1] & 0xFF) == 0x00
                && (header[2] & 0xFF) == 0x01) {
            return true; // MPEG-PS
        }
        // MPEG-TS requires 188-byte packet sync byte 0x47 at both offset 0 and offset 188.
        return count > 188 && (header[0] & 0xFF) == 0x47 && (header[188] & 0xFF) == 0x47;
    }

    private static boolean isComplete(File file) {
        String name = file.getName();
        return name.endsWith(".mp4") && ServerApi.isItemId(
            name.substring(0, name.length() - 4));
    }

    private static boolean isPartial(File file) {
        String name = file.getName();
        return name.endsWith(".part") && ServerApi.isItemId(
            name.substring(0, name.length() - 5));
    }

    private File partialFor(String id) {
        validateId(id);
        return new File(directory, id + ".part");
    }

    private File fileFor(String id) {
        validateId(id);
        return new File(directory, id + ".mp4");
    }

    private static void validateId(String id) {
        if (!ServerApi.isItemId(id)) {
            throw new IllegalArgumentException("Invalid video ID");
        }
    }
}
