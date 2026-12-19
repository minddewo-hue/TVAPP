package com.familytv.player;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

final class VideoCache {
    static final long GB = 1024L * 1024 * 1024;
    static final long AUTO_LIMIT = 0L;
    static final long WATCHED_MS = 24L * 60 * 60 * 1000;
    private static final long RESERVE_BYTES = 1536L * 1024 * 1024;
    private static final long MAX_RESERVE_BYTES = 4L * GB;

    private static final Object DISK_LOCK = new Object();
    private static final Set<File> ACTIVE_PARTIALS = new HashSet<>();
    private static final int MAX_ATTEMPTS = 3;
    private static final int CONNECT_TIMEOUT_MS = 8000;
    private static final int READ_TIMEOUT_MS = 300000;

    interface Cancellation {
        boolean requested();
    }

    interface Progress {
        void update(long done, long total);
    }

    private final File directory;
    volatile long limit;
    private final Set<String> knownFiles = new HashSet<>();
    private final Set<String> favorites = new HashSet<>();
    private final Set<String> skippedOrHard = new HashSet<>();
    private final Set<String> resuming = new HashSet<>();
    private final java.util.Map<String,Long> watched = new java.util.HashMap<>();
    private boolean synced;
    private final String base;
    private String pinned;

    private final String deviceId;
    private final String deviceKey;

    VideoCache(File directory, long limit, String serverBase, String deviceId, String deviceKey) {
        this.deviceKey = deviceKey;
        this.deviceId = deviceId;
        this.directory = directory;
        this.limit = limit;
        this.base = ServerApi.normalize(serverBase);
    }

    void pin(String id) {
        synchronized (DISK_LOCK) {
            pinned = id == null ? null : id + ".mp4";
        }
    }

    File find(String id) {
        File file = fileFor(id);
        if (file.isFile() && file.length() > 0) {
            long now = System.currentTimeMillis();
            if (now - file.lastModified() > 60000L) {
                try {
                    // Expire idle files based on last access.
                    file.setLastModified(now);
                } catch (RuntimeException ignored) {
                    // Best effort: playback still works if the mtime is stale.
                }
            }
            return file;
        }
        return null;
    }

    Stats stats() {
        synchronized (DISK_LOCK) {
            File[] entries = directory.listFiles(VideoCache::isComplete);
            long bytes = 0;
            long oldest = Long.MAX_VALUE;
            if (entries != null) {
                for (File file : entries) {
                    bytes += file.length();
                    oldest = Math.min(oldest, file.lastModified());
                }
            }
            return new Stats(bytes, entries == null ? 0 : entries.length,
                entries != null && entries.length > 0 ? oldest : 0);
        }
    }

    void remove(String id) {
        synchronized (DISK_LOCK) {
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

    void sync(java.util.List<ServerApi.PlaylistItem> items) {
        synchronized (DISK_LOCK) {
            knownFiles.clear();
            favorites.clear();
            skippedOrHard.clear();
            resuming.clear();
            watched.clear();
            for (ServerApi.PlaylistItem item : items) {
                String name = item.id + ".mp4";
                knownFiles.add(name);
                if ("like".equals(item.feedback)) favorites.add(name);
                if (item.skipped || "skip".equals(item.feedback) || "hard".equals(item.feedback)) {
                    skippedOrHard.add(name);
                }
                if (item.played) {
                    watched.put(name, item.completedAt > 0 ? item.completedAt : System.currentTimeMillis());
                } else if (item.position > 0) {
                    resuming.add(name);
                }
            }
            synced = true;
        }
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
                        if (file.delete()) removed++;
                    }
                }
            }
            return removed;
        }
    }

    boolean contains(String id) {
        return fileFor(id).length() > 0;
    }

    int countCached(java.util.List<ServerApi.PlaylistItem> items) {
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
                        file.delete();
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
        boolean relay = isAddressAllowed(id, address);
        if (!relay && !address.startsWith("https://")) {
            throw new IllegalArgumentException("Unexpected video address");
        }
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            return null;
        }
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
        HttpURLConnection connection = open(address, offset, isAddressAllowed(id, address));
        int status;
        try {
            status = connection.getResponseCode();
        } catch (IOException error) {
            connection.disconnect();
            throw error;
        }
        try {
            if (status == 416) {
                partial.delete();
                throw new IOException("Server rejected the resume offset");
            }
            if (status != 200 && status != 206) {
                throw new IOException("Video endpoint returned HTTP " + status);
            }
            String type = connection.getContentType();
            if (type == null || !(type.startsWith("video/")
                    || type.startsWith("application/octet-stream"))) {
                throw new IOException("Video endpoint returned " + type);
            }

            boolean append = status == 206 && offset > 0;
            long total = -1;
            if (status == 206) {
                long start = contentRangeStart(connection);
                if (start != offset) {
                    throw new IOException("Unexpected content range start " + start);
                }
                total = contentRangeTotal(connection);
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
            long remaining = contentLength(connection);
            if (total >= 0 && remaining >= 0 && remaining != total - offset) {
                throw new IOException("Content length does not match the content range");
            }
            long maxAllowed = effectiveLimit(stats().bytes);
            if (total > maxAllowed || offset + Math.max(0, remaining) > maxAllowed) {
                throw new IOException("Video exceeds the cache limit");
            }
            if (remaining > 0) {
                reserve(offset + remaining);
            }
            try (InputStream input = connection.getInputStream()) {
                return store(id, partial, input, offset, total, remaining, append,
                    cancelled, progress);
            }
        } finally {
            connection.disconnect();
        }
    }

    private File store(String id, File partial, InputStream input, long offset, long total,
            long remaining, boolean append, Cancellation cancelled, Progress progress)
            throws IOException {
        synchronized (DISK_LOCK) {
            ACTIVE_PARTIALS.add(partial);
        }
        boolean completed = false;
        try {
            long maxAllowed = effectiveLimit(stats().bytes);
            if (offset > maxAllowed || total > maxAllowed || cancelled.requested()) {
                throw new IOException("Download is oversized or cancelled");
            }
            try (FileOutputStream output = new FileOutputStream(partial, append)) {
                byte[] buffer = new byte[64 * 1024];
                long written = offset;
                long reserved = remaining >= 0 ? offset + remaining : 0;
                long lastProgress = 0;
                for (int count; (count = input.read(buffer)) != -1; ) {
                    if (cancelled.requested()) {
                        throw new IOException("Download cancelled");
                    }
                    if (written + count > maxAllowed || (total >= 0 && written + count > total)) {
                        throw new IOException("Download exceeded the expected size");
                    }
                    if (written + count > reserved) {
                        reserved = Math.min(maxAllowed, written + 4L * 1024 * 1024);
                        reserve(reserved);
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
            }
            if (partial.length() < 8 || !hasValidHeader(partial)) {
                partial.delete();
                throw new IOException("Invalid MP4 header");
            }
            File target = fileFor(id);
            synchronized (DISK_LOCK) {
                if (target.isFile() && target.length() > 0) {
                    partial.delete();
                    return target;
                }
                if (target.isFile()) {
                    target.delete();
                }
                if (!partial.renameTo(target)) {
                    throw new IOException("Could not finish the download");
                }
            }
            completed = true;
            return target;
        } finally {
            synchronized (DISK_LOCK) {
                ACTIVE_PARTIALS.remove(partial);
            }
            if (!completed && partial.isFile() && (partial.length() == 0 || !hasValidHeader(partial))) {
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
            File[] entries = directory.listFiles(VideoCache::isComplete);
            if (entries == null) {
                throw new IOException("Cache is unavailable");
            }
            long size = 0;
            for (File file : entries) {
                size += file.length();
            }
            long target = effectiveLimit(size);
            long reserveFloor = safetyReserveBytes();
            if (incoming > target) {
                throw new IOException("Video exceeds the cache limit");
            }

            // P0 & P2: Always evict orphans (removed from server library) and skipped/hard items first.
            if (synced) {
                for (File file : entries) {
                    if (!file.isFile()) continue;
                    String name = file.getName();
                    if (name.equals(pinned) || favorites.contains(name)) continue;
                    boolean orphan = !knownFiles.isEmpty() && !knownFiles.contains(name);
                    if (orphan || skippedOrHard.contains(name)) {
                        long length = file.length();
                        if (file.delete()) {
                            size -= length;
                        }
                    }
                }
            }

            if (size + incoming <= target && directory.getUsableSpace() >= reserveFloor + incoming) {
                return;
            }

            // P1: Evict watched videos (oldest completed first).
            java.util.List<File> watchedFiles = new java.util.ArrayList<>();
            for (File file : entries) {
                if (!file.isFile()) continue;
                String name = file.getName();
                if (!name.equals(pinned) && !favorites.contains(name) && watched.containsKey(name)) {
                    watchedFiles.add(file);
                }
            }
            java.util.Collections.sort(watchedFiles, (a, b) -> {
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
                if (file.delete()) {
                    size -= length;
                }
            }

            if (size + incoming <= target && directory.getUsableSpace() >= reserveFloor + incoming) {
                return;
            }

            // P3: Evict oldest LRU unwatched videos when enforcing quota shrink (incoming == 0),
            // system disk safety floor breach, or explicit LRU eviction.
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
                    if (file.delete()) {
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
            if (complete != null && synced) {
                long cutoff = System.currentTimeMillis() - WATCHED_MS;
                for (File file : complete) {
                    Long completed = watched.get(file.getName());
                    if ((file.length() == 0 || (completed != null && completed <= cutoff))
                            && !favorites.contains(file.getName())
                            && !file.getName().equals(pinned)) {
                        file.delete();
                    }
                }
                try { reserve(0); } catch (IOException ignored) { /* No evictable files left. */ }
            }
        }
    }

    static final class Stats {
        final long bytes;
        final int entries;
        final long oldestAt;

        Stats(long bytes, int entries, long oldestAt) {
            this.bytes = bytes;
            this.entries = entries;
            this.oldestAt = oldestAt;
        }
    }

    private HttpURLConnection open(String address, long offset, boolean relay) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(READ_TIMEOUT_MS);
        connection.setRequestProperty("Accept", "video/mp4, application/octet-stream");
        connection.setRequestProperty("Accept-Encoding", "identity");
        if (relay) {
            connection.setRequestProperty("X-Device-Id", deviceId);
            connection.setRequestProperty("X-Device-Key", deviceKey);
        } else if (connection.getURL().getHost().endsWith(".bilivideo.com")) {
            connection.setRequestProperty("Referer", "https://www.bilibili.com/");
        }
        connection.setRequestProperty("Range", "bytes=" + offset + "-");
        return connection;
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

    private static long contentRangeStart(HttpURLConnection connection) throws IOException {
        String range = connection.getHeaderField("Content-Range");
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

    private static long contentRangeTotal(HttpURLConnection connection) throws IOException {
        String range = connection.getHeaderField("Content-Range");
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

    private static long contentLength(HttpURLConnection connection) throws IOException {
        String value = connection.getHeaderField("Content-Length");
        if (value == null) {
            return -1;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException error) {
            throw new IOException("Malformed content length", error);
        }
    }

    private static boolean hasValidHeader(File file) {
        if (file.length() < 8) {
            return true;
        }
        try (InputStream input = new FileInputStream(file)) {
            byte[] header = new byte[12];
            int count = 0;
            while (count < header.length) {
                int read = input.read(header, count, header.length - count);
                if (read < 0) {
                    break;
                }
                count += read;
            }
            if (count >= 8 && header[4] == 'f' && header[5] == 't'
                    && header[6] == 'y' && header[7] == 'p') {
                return true; // MP4 / MOV
            }
            if (count >= 4 && (header[0] & 0xFF) == 0x1A && (header[1] & 0xFF) == 0x45
                    && (header[2] & 0xFF) == 0xDF && (header[3] & 0xFF) == 0xA3) {
                return true; // WebM / MKV
            }
            if (count >= 4 && header[0] == 'R' && header[1] == 'I'
                    && header[2] == 'F' && header[3] == 'F') {
                return true; // AVI
            }
            if (count >= 4 && header[0] == 'F' && header[1] == 'L'
                    && header[2] == 'V' && header[3] == 'X') {
                return true; // FLV
            }
            if (count >= 4 && (header[0] & 0xFF) == 0x00 && (header[1] & 0xFF) == 0x00
                    && (header[2] & 0xFF) == 0x01) {
                return true; // MPEG-PS
            }
            return count >= 1 && (header[0] & 0xFF) == 0x47; // MPEG-TS
        } catch (IOException error) {
            return false;
        }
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
