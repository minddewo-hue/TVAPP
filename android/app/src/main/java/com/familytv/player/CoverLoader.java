package com.familytv.player;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.os.Build;
import android.os.Handler;
import android.util.LruCache;
import android.widget.ImageView;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Self-contained thumbnail and video first-frame loader:
 * - Dynamic heap-proportional memory LruCache.
 * - 64 MB disk LRU cache with temp-file + fsync + atomic rename.
 * - Cache keys incorporate cover URL hash so updated covers refresh automatically.
 * - Deduplicates concurrent in-flight cover requests.
 * - Uses {@code getScaledFrameAtTime(..., 480, 270)} on API 27+ (with OOM-safe fallback on API 23-26).
 * - Uses credential-isolated {@link HttpClients#mediaClient} for HTTP cover fetches.
 */
final class CoverLoader {
    private static final int TARGET_W = 480;
    private static final int TARGET_H = 270;
    private static final long MAX_DISK_CACHE_BYTES = 64L * 1024 * 1024;

    interface Provider {
        ServerApi api();
        VideoCache cache();
        String deviceId();
    }

    private interface BitmapCallback {
        void onBitmap(Bitmap bitmap);
    }

    private final File cacheDir;
    private final Handler mainHandler;
    private final Provider provider;
    private final ExecutorService worker = Executors.newFixedThreadPool(3);
    private final LruCache<String, Bitmap> memory;
    private final Map<String, List<BitmapCallback>> inFlight = new HashMap<>();
    private final AtomicInteger diskWritesSincePrune = new AtomicInteger();

    private volatile String clientKey = "";
    private volatile OkHttpClient cachedHttpClient;

    CoverLoader(File cacheDir, Handler mainHandler, int memoryClassMb, Provider provider) {
        this.cacheDir = cacheDir;
        this.mainHandler = mainHandler;
        this.provider = provider;
        int memKb = Math.max(8 * 1024, Math.min(48 * 1024, (Math.max(32, memoryClassMb) * 1024) / 8));
        this.memory = new LruCache<String, Bitmap>(memKb) {
            @Override
            protected int sizeOf(String key, Bitmap value) {
                return Math.max(1, value.getByteCount() / 1024);
            }
        };
        try {
            worker.execute(this::pruneDiskCache);
        } catch (RuntimeException ignored) {
        }
    }

    void load(ImageView view, ServerApi.PlaylistItem item) {
        if (view == null) return;
        if (item == null) {
            view.setTag(null);
            view.setImageDrawable(null);
            return;
        }
        final String primaryCover = item.cover == null ? "" : item.cover.trim();
        final String key = itemCoverCacheKey(item.id, primaryCover);
        Bitmap hit = memory.get(key);
        if (hit != null && !hit.isRecycled()) {
            view.setTag(null);
            view.setImageBitmap(hit);
            return;
        }
        if (key.equals(view.getTag())) {
            return;
        }
        view.setTag(key);
        view.setImageDrawable(null);

        final ServerApi api = provider.api();
        final String serverCover = api == null ? "" : (api.base() + "/api/cover/" + item.id);
        final VideoCache cache = provider.cache();
        final String itemId = item.id;

        enqueueDeduplicated(key, () -> resolveItemBitmap(key, itemId, primaryCover, serverCover, cache),
            bitmap -> {
                if (key.equals(view.getTag())) {
                    view.setTag(null);
                    if (bitmap != null) {
                        view.setImageBitmap(bitmap);
                    }
                }
            });
    }

    void loadUrl(ImageView view, String rawAddress) {
        if (view == null) return;
        ServerApi api = provider.api();
        final String address = (rawAddress != null && rawAddress.startsWith("/api/cover/") && api != null)
            ? (api.base() + rawAddress)
            : rawAddress;
        if (address == null || address.isEmpty()) {
            view.setTag(null);
            view.setImageDrawable(null);
            return;
        }
        final String key = "url_" + shortHash(address);
        Bitmap hit = memory.get(key);
        if (hit != null && !hit.isRecycled()) {
            view.setTag(null);
            view.setImageBitmap(hit);
            return;
        }
        if (key.equals(view.getTag())) {
            return;
        }
        view.setTag(key);
        view.setImageDrawable(null);

        enqueueDeduplicated(key, () -> resolveUrlBitmap(key, address),
            bitmap -> {
                if (key.equals(view.getTag())) {
                    view.setTag(null);
                    if (bitmap != null) {
                        view.setImageBitmap(bitmap);
                    }
                }
            });
    }

    void shutdown() {
        worker.shutdownNow();
    }

    private interface BitmapSupplier {
        Bitmap get();
    }

    private void enqueueDeduplicated(String key, BitmapSupplier supplier, BitmapCallback callback) {
        synchronized (inFlight) {
            List<BitmapCallback> waiters = inFlight.get(key);
            if (waiters != null) {
                waiters.add(callback);
                return;
            }
            List<BitmapCallback> initial = new ArrayList<>(2);
            initial.add(callback);
            inFlight.put(key, initial);
        }
        try {
            worker.execute(() -> {
                Bitmap resolved = null;
                try {
                    resolved = supplier.get();
                } catch (RuntimeException | OutOfMemoryError ignored) {
                }
                final Bitmap bitmap = resolved;
                mainHandler.post(() -> {
                    if (bitmap != null) {
                        memory.put(key, bitmap);
                    }
                    List<BitmapCallback> listeners;
                    synchronized (inFlight) {
                        listeners = inFlight.remove(key);
                    }
                    if (listeners != null) {
                        for (BitmapCallback cb : listeners) {
                            cb.onBitmap(bitmap);
                        }
                    }
                });
            });
        } catch (RuntimeException rejected) {
            synchronized (inFlight) {
                inFlight.remove(key);
            }
        }
    }

    static String itemCoverCacheKey(String id, String coverUrl) {
        String safeCover = coverUrl == null ? "" : coverUrl.trim();
        if (safeCover.isEmpty()) {
            return id;
        }
        return id + "_" + shortHash(safeCover);
    }

    private static String shortHash(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                sb.append(String.format(Locale.US, "%02x", digest[i] & 0xFF));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException error) {
            return Integer.toHexString(text.hashCode());
        }
    }

    private File diskFile(String key) {
        if (!cacheDir.isDirectory()) {
            cacheDir.mkdirs();
        }
        String safe = key.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (safe.length() > 88) {
            safe = shortHash(key);
        }
        return new File(cacheDir, safe + ".jpg");
    }

    private Bitmap resolveUrlBitmap(String cacheKey, String address) {
        File disk = diskFile(cacheKey);
        Bitmap fromDisk = readDiskBitmap(disk);
        if (fromDisk != null) return fromDisk;

        byte[] bytes = downloadBytes(address);
        if (bytes != null && bytes.length > 128) {
            Bitmap decoded = decodeScaledBytes(bytes);
            if (decoded != null) {
                writeBytesAtomically(disk, bytes);
                return decoded;
            }
        }
        return null;
    }

    private Bitmap resolveItemBitmap(String cacheKey, String id, String primaryCover,
            String serverCover, VideoCache cache) {
        File disk = diskFile(cacheKey);
        Bitmap fromDisk = readDiskBitmap(disk);
        if (fromDisk != null) return fromDisk;

        String resolvedPrimary = primaryCover;
        ServerApi api = provider.api();
        if (resolvedPrimary.startsWith("/api/cover/") && api != null) {
            resolvedPrimary = api.base() + resolvedPrimary;
        }

        boolean preferProxy = resolvedPrimary.contains("ytimg.com")
            || resolvedPrimary.contains("ggpht.com")
            || resolvedPrimary.contains("googleusercontent.com")
            || primaryCover.startsWith("/api/cover/");
        byte[] bytes = null;
        if (!preferProxy && resolvedPrimary.startsWith("http")) {
            bytes = downloadBytes(resolvedPrimary);
        }
        if ((bytes == null || bytes.length == 0) && !serverCover.isEmpty()) {
            bytes = downloadBytes(serverCover);
        }
        if ((bytes == null || bytes.length == 0) && preferProxy && resolvedPrimary.startsWith("http")) {
            bytes = downloadBytes(resolvedPrimary);
        }
        if (bytes != null && bytes.length > 128) {
            Bitmap decoded = decodeScaledBytes(bytes);
            if (decoded != null) {
                writeBytesAtomically(disk, bytes);
                return decoded;
            }
        }
        if (cache != null) {
            File localVideo = cache.find(id);
            if (localVideo != null && localVideo.isFile()) {
                Bitmap frame = extractVideoFirstFrame(localVideo);
                if (frame != null) {
                    writeBitmapAtomically(disk, frame);
                    return frame;
                }
            }
        }
        return null;
    }

    private Bitmap readDiskBitmap(File disk) {
        if (!disk.isFile() || disk.length() <= 128) {
            return null;
        }
        Bitmap decoded = decodeScaledFile(disk);
        if (decoded != null) {
            long now = System.currentTimeMillis();
            if (now - disk.lastModified() > 120_000L) {
                try {
                    disk.setLastModified(now);
                } catch (RuntimeException ignored) {
                }
            }
        }
        return decoded;
    }

    private void writeBytesAtomically(File target, byte[] bytes) {
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) return;
        File temp = new File(parent, target.getName() + "." + Thread.currentThread().getId() + ".tmp");
        try {
            try (FileOutputStream out = new FileOutputStream(temp)) {
                out.write(bytes);
                out.flush();
                out.getFD().sync();
            }
            commitTempFile(temp, target);
            maybePruneDiskCache();
        } catch (IOException ignored) {
            temp.delete();
        }
    }

    private void writeBitmapAtomically(File target, Bitmap bitmap) {
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) return;
        File temp = new File(parent, target.getName() + "." + Thread.currentThread().getId() + ".tmp");
        try {
            try (FileOutputStream out = new FileOutputStream(temp)) {
                bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out);
                out.flush();
                out.getFD().sync();
            }
            commitTempFile(temp, target);
            maybePruneDiskCache();
        } catch (IOException ignored) {
            temp.delete();
        }
    }

    private static void commitTempFile(File temp, File target) throws IOException {
        if (Build.VERSION.SDK_INT >= 26) {
            java.nio.file.Files.move(
                temp.toPath(),
                target.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } else {
            if (!temp.renameTo(target)) {
                target.delete();
                if (!temp.renameTo(target)) {
                    temp.delete();
                }
            }
        }
    }

    private void maybePruneDiskCache() {
        if (diskWritesSincePrune.incrementAndGet() >= 25) {
            diskWritesSincePrune.set(0);
            pruneDiskCache();
        }
    }

    private void pruneDiskCache() {
        if (!cacheDir.isDirectory()) return;
        File[] files = cacheDir.listFiles();
        if (files == null || files.length == 0) return;
        long now = System.currentTimeMillis();
        List<File> entries = new ArrayList<>(files.length);
        long totalBytes = 0;
        for (File file : files) {
            if (!file.isFile()) continue;
            if (file.getName().endsWith(".tmp")) {
                if (now - file.lastModified() > 60_000L) {
                    file.delete();
                }
                continue;
            }
            totalBytes += file.length();
            entries.add(file);
        }
        if (totalBytes <= MAX_DISK_CACHE_BYTES) {
            return;
        }
        File[] sorted = entries.toArray(new File[0]);
        Arrays.sort(sorted, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        long targetBytes = MAX_DISK_CACHE_BYTES * 85L / 100L;
        for (File file : sorted) {
            if (totalBytes <= targetBytes) break;
            long len = file.length();
            if (file.delete()) {
                totalBytes -= len;
            }
        }
    }

    private Bitmap extractVideoFirstFrame(File videoFile) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(videoFile.getAbsolutePath());
            if (Build.VERSION.SDK_INT >= 27) {
                Bitmap scaled = retriever.getScaledFrameAtTime(
                    1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, TARGET_W, TARGET_H);
                if (scaled == null) {
                    scaled = retriever.getScaledFrameAtTime(
                        0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, TARGET_W, TARGET_H);
                }
                return scaled;
            }
            Bitmap frame = retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (frame == null) {
                frame = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            }
            if (frame == null) return null;
            if (frame.getWidth() > TARGET_W) {
                int targetH = Math.max(1, frame.getHeight() * TARGET_W / frame.getWidth());
                Bitmap scaled = Bitmap.createScaledBitmap(frame, TARGET_W, targetH, true);
                if (scaled != frame) frame.recycle();
                return scaled;
            }
            return frame;
        } catch (RuntimeException error) {
            return null;
        } catch (OutOfMemoryError oom) {
            memory.evictAll();
            return null;
        } finally {
            try {
                retriever.release();
            } catch (RuntimeException | IOException ignored) {
            }
        }
    }

    private static Bitmap decodeScaledBytes(byte[] bytes) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            int sample = 1;
            while (bounds.outWidth / sample > TARGET_W || bounds.outHeight / sample > TARGET_H) {
                sample *= 2;
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            options.inPreferredConfig = Bitmap.Config.RGB_565;
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        } catch (OutOfMemoryError oom) {
            return null;
        }
    }

    private static Bitmap decodeScaledFile(File file) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            int sample = 1;
            while (bounds.outWidth / sample > TARGET_W || bounds.outHeight / sample > TARGET_H) {
                sample *= 2;
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            options.inPreferredConfig = Bitmap.Config.RGB_565;
            return BitmapFactory.decodeFile(file.getAbsolutePath(), options);
        } catch (OutOfMemoryError oom) {
            return null;
        }
    }

    private OkHttpClient httpClient() {
        ServerApi api = provider.api();
        String base = api == null ? "" : api.base();
        String devId = provider.deviceId();
        String devKey = api == null ? "" : api.deviceKey;
        String composite = base + "|" + devId + "|" + devKey;
        if (cachedHttpClient != null && composite.equals(clientKey)) {
            return cachedHttpClient;
        }
        OkHttpClient created = HttpClients.mediaClient(base, devId, devKey).newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build();
        cachedHttpClient = created;
        clientKey = composite;
        return created;
    }

    private byte[] downloadBytes(String address) {
        try {
            Request req = new Request.Builder()
                .url(address)
                .header("User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/126.0 Safari/537.36")
                .get()
                .build();
            try (Response response = httpClient().newCall(req).execute()) {
                if (!response.isSuccessful()) {
                    return null;
                }
                ResponseBody body = response.body();
                if (body == null) return null;
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                try (InputStream input = body.byteStream()) {
                    byte[] buffer = new byte[8192];
                    int count;
                    while ((count = input.read(buffer)) != -1) {
                        if (output.size() + count > 3 * 1024 * 1024) {
                            return null;
                        }
                        output.write(buffer, 0, count);
                    }
                }
                return output.toByteArray();
            }
        } catch (IOException | IllegalArgumentException error) {
            return null;
        }
    }
}
