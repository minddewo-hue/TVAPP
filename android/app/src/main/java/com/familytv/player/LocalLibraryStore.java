package com.familytv.player;

import android.os.Build;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Persists the latest server-approved playlist snapshot and ETag on local disk
 * with {@code fsync} + atomic rename so the TV launches instantly and plays cached
 * videos offline without risking snapshot truncation or data loss on power cut.
 */
final class LocalLibraryStore {
    static final class Snapshot {
        final ServerApi.PlaylistData data;
        final String etag;
        final long savedAt;

        Snapshot(ServerApi.PlaylistData data, String etag, long savedAt) {
            this.data = data;
            this.etag = etag == null ? "" : etag;
            this.savedAt = savedAt;
        }
    }

    private final File file;

    LocalLibraryStore(File directory) {
        this.file = new File(directory, "playlist_snapshot.json");
    }

    synchronized Snapshot load() {
        if (!file.isFile() || file.length() == 0 || file.length() > 6 * 1024 * 1024) {
            return null;
        }
        try (FileInputStream in = new FileInputStream(file);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            JSONObject wrapper = new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
            JSONObject payload = wrapper.optJSONObject("payload");
            if (payload == null) return null;
            ServerApi.PlaylistData data = ServerApi.parsePlaylistJson(payload);
            return new Snapshot(data, wrapper.optString("etag", ""), wrapper.optLong("savedAt", 0L));
        } catch (IOException | JSONException ignored) {
            return null;
        }
    }

    synchronized void save(JSONObject payload, String etag) {
        if (payload == null) return;
        // Never overwrite cached offline library with an empty blocked payload!
        if (payload.optBoolean("blocked", false)) return;
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) return;
        File temp = new File(file.getParentFile(), file.getName() + ".tmp");
        try {
            JSONObject wrapper = new JSONObject();
            wrapper.put("etag", etag == null ? "" : etag);
            wrapper.put("savedAt", System.currentTimeMillis());
            wrapper.put("payload", payload);
            byte[] bytes = wrapper.toString().getBytes(StandardCharsets.UTF_8);
            try (FileOutputStream out = new FileOutputStream(temp)) {
                out.write(bytes);
                out.flush();
                out.getFD().sync();
            }
            if (Build.VERSION.SDK_INT >= 26) {
                try {
                    Files.move(
                        temp.toPath(),
                        file.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException fallback) {
                    Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
            } else {
                // POSIX rename(2) on Android ext4/f2fs atomically replaces destination without pre-deleting.
                if (!temp.renameTo(file)) {
                    throw new IOException("Atomic rename failed");
                }
            }
        } catch (IOException | JSONException ignored) {
            temp.delete();
        }
    }

    synchronized void clear() {
        if (file.isFile()) file.delete();
    }
}
