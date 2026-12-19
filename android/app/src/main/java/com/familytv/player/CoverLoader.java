package com.familytv.player;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.os.Handler;
import android.util.LruCache;
import android.widget.ImageView;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Self-contained thumbnail and video first-frame loader with memory LRU cache,
 * disk cache, server cover proxy fallback, and local MP4 first-frame extraction.
 */
final class CoverLoader {
    interface Provider {
        ServerApi api();
        VideoCache cache();
        String deviceId();
    }

    private final File cacheDir;
    private final Handler mainHandler;
    private final Provider provider;
    private final ExecutorService worker = Executors.newFixedThreadPool(4);
    private final LruCache<String, Bitmap> memory = new LruCache<String, Bitmap>(16 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return Math.max(1, value.getByteCount() / 1024);
        }
    };

    CoverLoader(File cacheDir, Handler mainHandler, Provider provider) {
        this.cacheDir = cacheDir;
        this.mainHandler = mainHandler;
        this.provider = provider;
    }

    void load(ImageView view, ServerApi.PlaylistItem item) {
        if (item == null) {
            view.setTag(null);
            view.setImageDrawable(null);
            return;
        }
        final String key = item.id;
        Bitmap hit = memory.get(key);
        if (hit != null) {
            view.setTag(null);
            view.setImageBitmap(hit);
            return;
        }
        if (key.equals(view.getTag())) {
            return;
        }
        view.setTag(key);
        view.setImageDrawable(null);
        final String primaryCover = item.cover == null ? "" : item.cover;
        final ServerApi api = provider.api();
        final String serverCover = api == null ? "" : (api.base() + "/api/cover/" + item.id);
        final VideoCache cache = provider.cache();
        try {
            worker.execute(() -> {
                Bitmap bitmap = resolveBitmap(key, primaryCover, serverCover, cache);
                mainHandler.post(() -> {
                    if (bitmap != null) {
                        memory.put(key, bitmap);
                    }
                    if (key.equals(view.getTag())) {
                        view.setTag(null);
                        if (bitmap != null) {
                            view.setImageBitmap(bitmap);
                        }
                    }
                });
            });
        } catch (RuntimeException ignored) {
        }
    }

    void loadUrl(ImageView view, String address) {
        ServerApi api = provider.api();
        if (address != null && address.startsWith("/api/cover/") && api != null) {
            loadUrl(view, api.base() + address);
            return;
        }
        if (address == null || address.isEmpty()) {
            view.setTag(null);
            view.setImageDrawable(null);
            return;
        }
        Bitmap hit = memory.get(address);
        if (hit != null) {
            view.setTag(null);
            view.setImageBitmap(hit);
            return;
        }
        if (address.equals(view.getTag())) {
            return;
        }
        view.setTag(address);
        view.setImageDrawable(null);
        try {
            worker.execute(() -> {
                byte[] bytes = downloadBytes(address);
                Bitmap bitmap = bytes == null ? null : decodeScaledBytes(bytes);
                mainHandler.post(() -> {
                    if (bitmap != null) {
                        memory.put(address, bitmap);
                    }
                    if (address.equals(view.getTag())) {
                        view.setTag(null);
                        if (bitmap != null) {
                            view.setImageBitmap(bitmap);
                        }
                    }
                });
            });
        } catch (RuntimeException ignored) {
        }
    }

    void shutdown() {
        worker.shutdownNow();
    }

    private File diskFile(String key) {
        if (!cacheDir.isDirectory()) cacheDir.mkdirs();
        String safe = key.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (safe.length() > 80) safe = Integer.toHexString(key.hashCode());
        return new File(cacheDir, safe + ".jpg");
    }

    private Bitmap resolveBitmap(String id, String primaryCover, String serverCover, VideoCache cache) {
        File disk = diskFile(id);
        if (disk.isFile() && disk.length() > 128) {
            Bitmap fromDisk = decodeScaledFile(disk);
            if (fromDisk != null) return fromDisk;
        }
        boolean preferProxy = primaryCover.contains("ytimg.com")
            || primaryCover.contains("ggpht.com")
            || primaryCover.contains("googleusercontent.com")
            || primaryCover.startsWith("/api/cover/");
        byte[] bytes = null;
        if (!preferProxy && primaryCover.startsWith("http")) {
            bytes = downloadBytes(primaryCover);
        }
        if ((bytes == null || bytes.length == 0) && !serverCover.isEmpty()) {
            bytes = downloadBytes(serverCover);
        }
        if ((bytes == null || bytes.length == 0) && preferProxy && primaryCover.startsWith("http")) {
            bytes = downloadBytes(primaryCover);
        }
        if (bytes != null && bytes.length > 128) {
            Bitmap decoded = decodeScaledBytes(bytes);
            if (decoded != null) {
                try (FileOutputStream out = new FileOutputStream(disk)) {
                    out.write(bytes);
                } catch (IOException ignored) {
                }
                return decoded;
            }
        }
        if (cache != null) {
            File localVideo = cache.find(id);
            if (localVideo != null && localVideo.isFile()) {
                Bitmap frame = extractVideoFirstFrame(localVideo);
                if (frame != null) {
                    try (FileOutputStream out = new FileOutputStream(disk)) {
                        frame.compress(Bitmap.CompressFormat.JPEG, 82, out);
                    } catch (IOException ignored) {
                    }
                    return frame;
                }
            }
        }
        return null;
    }

    private Bitmap extractVideoFirstFrame(File videoFile) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(videoFile.getAbsolutePath());
            Bitmap frame = retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (frame == null) {
                frame = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            }
            if (frame == null) return null;
            int maxW = 480;
            if (frame.getWidth() > maxW) {
                int targetH = Math.max(1, frame.getHeight() * maxW / frame.getWidth());
                Bitmap scaled = Bitmap.createScaledBitmap(frame, maxW, targetH, true);
                if (scaled != frame) frame.recycle();
                return scaled;
            }
            return frame;
        } catch (RuntimeException error) {
            return null;
        } finally {
            try {
                retriever.release();
            } catch (RuntimeException | IOException ignored) {
            }
        }
    }

    private static Bitmap decodeScaledBytes(byte[] bytes) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
        int sample = 1;
        while (bounds.outWidth / sample > 480 || bounds.outHeight / sample > 270) {
            sample *= 2;
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        options.inPreferredConfig = Bitmap.Config.RGB_565;
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
    }

    private static Bitmap decodeScaledFile(File file) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
        int sample = 1;
        while (bounds.outWidth / sample > 480 || bounds.outHeight / sample > 270) {
            sample *= 2;
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        options.inPreferredConfig = Bitmap.Config.RGB_565;
        return BitmapFactory.decodeFile(file.getAbsolutePath(), options);
    }

    private byte[] downloadBytes(String address) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(address).openConnection();
            connection.setConnectTimeout(4500);
            connection.setReadTimeout(8000);
            ServerApi api = provider.api();
            boolean ownCover = api != null && address.startsWith(api.base() + "/api/cover/");
            connection.setInstanceFollowRedirects(!ownCover);
            connection.setRequestProperty("User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/126.0 Safari/537.36");
            if (ownCover) {
                connection.setRequestProperty("X-Device-Id", provider.deviceId());
                connection.setRequestProperty("X-Device-Key", api.deviceKey);
            } else if (address.contains("hdslb.com") || address.contains("bilibili.com")) {
                connection.setRequestProperty("Referer", "https://www.bilibili.com/");
            } else if (address.contains("douyinpic.com") || address.contains("douyin.com")) {
                connection.setRequestProperty("Referer", "https://www.douyin.com/");
            }
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                return null;
            }
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            try (InputStream input = connection.getInputStream()) {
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
        } catch (IOException error) {
            return null;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }
}
