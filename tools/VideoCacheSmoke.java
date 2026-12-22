package com.familytv.player;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public class VideoCacheSmoke {
    private static ServerApi.PlaylistItem item(String id, boolean favorite) throws Exception {
        var constructor = ServerApi.PlaylistItem.class.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        var item = (ServerApi.PlaylistItem) constructor.newInstance(id, "", "", "", 60, 0L,
            0L, "", "", "", "", true, false, 0L);
        item.feedback = favorite ? "like" : "";
        item.completedAt = System.currentTimeMillis() - VideoCache.WATCHED_MS - 1000;
        return item;
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("family-video-cache");
        var cache = new VideoCache(dir.toFile(), 5 * VideoCache.GB, "http://localhost:8787", "", "");
        var watched = item("12345678", false);
        var liked = item("12345679", true);
        var fresh = item("12345680", false);
        fresh.played = false;
        var all = List.of(watched, liked, fresh);
        for (var entry : all) Files.write(dir.resolve(entry.id + ".mp4"), new byte[16]);
        cache.sync(all);
        cache.pin(watched.id);
        cache.removeIncomplete();
        if (cache.stats().entries != 3) throw new AssertionError("pinned video evicted");
        cache.pin(null);
        cache.removeIncomplete();
        if (cache.contains(watched.id) || cache.stats().entries != 2) throw new AssertionError("expiry");
        cache.limit = 16;
        cache.removeIncomplete();
        if (!cache.contains(liked.id) || cache.contains(fresh.id)) throw new AssertionError("quota");
        liked.feedback = "";
        cache.sync(all);
        cache.removeIncomplete();
        File[] remaining = dir.toFile().listFiles();
        if (remaining != null) {
            for (File f : remaining) f.delete();
        }
        Files.delete(dir);
        System.out.println("VideoCacheSmoke: ok");
    }
}
