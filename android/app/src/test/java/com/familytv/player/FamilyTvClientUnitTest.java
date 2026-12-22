package com.familytv.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.content.SharedPreferences;
import java.io.BufferedReader;
import java.io.File;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;
import org.junit.Test;

public class FamilyTvClientUnitTest {

    @Test
    public void testHomeRowsAndEmptyGuard() {
        HomeRows rows = new HomeRows();
        for (int n = 0; n < 24; n++) {
            rows.add("v" + n, "topic", false, 0, 0, true);
        }
        rows.add("v1", "topic", false, 0, 0, true);
        rows.add("old", "topic", false, 50, 12, true);
        rows.add("new", "topic", false, 40, 36, true);
        rows.add("done", "topic", true, 80, 40, true);
        rows.finish();

        assertEquals(Arrays.asList("new", "old"), rows.recent);
        assertEquals(16, rows.picks.size());
        assertEquals(Integer.valueOf(27), rows.topics.get("topic"));

        Map<String, List<String>> shelves = new LinkedHashMap<>();
        shelves.put("resume", rows.recent);
        shelves.put("featured", rows.picks);

        HomeRows.Position pos = new HomeRows.Position();
        assertEquals("new", pos.target(shelves));

        pos.row = "featured";
        pos.tag = "v9";
        pos.column = 9;
        assertEquals("v9", pos.target(shelves));

        rows.picks.remove("v9");
        assertEquals("v10", pos.target(shelves));

        shelves.remove("featured");
        assertEquals("new", pos.target(shelves));

        // Guard against null / empty maps / empty row lists / negative column
        assertNull(pos.target(null));
        assertNull(pos.target(Collections.emptyMap()));
        Map<String, List<String>> emptyLists = new LinkedHashMap<>();
        emptyLists.put("featured", Collections.emptyList());
        assertNull(pos.target(emptyLists));

        pos.column = -5;
        pos.tag = "nonexistent";
        pos.row = "resume";
        assertEquals("new", pos.target(shelves));
    }

    @Test
    public void testServerApiNormalizeLanIpv6AndPublicHttps() {
        // LAN IPv4, loopback, IPv6 ULA/link-local, and local hostnames allow HTTP
        assertEquals("http://192.168.1.100:8787", ServerApi.normalize("192.168.1.100:8787", ""));
        assertEquals("http://10.0.0.12:8787/tv", ServerApi.normalize("http://10.0.0.12:8787/tv/", ""));
        assertEquals("http://172.16.5.4:8787", ServerApi.normalize("172.16.5.4:8787", ""));
        assertEquals("http://172.31.255.250:8787", ServerApi.normalize("http://172.31.255.250:8787", ""));
        assertEquals("http://127.0.0.1:18787", ServerApi.normalize("http://127.0.0.1:18787", ""));
        assertEquals("http://localhost:8787", ServerApi.normalize("localhost:8787", ""));
        assertEquals("http://[::1]:8787", ServerApi.normalize("http://[::1]:8787", ""));
        assertEquals("http://[fe80::1]:8787", ServerApi.normalize("[fe80::1]:8787", ""));
        assertEquals("http://[fd00::1234]:8787", ServerApi.normalize("http://[fd00::1234]:8787", ""));
        assertEquals("http://nas:8787", ServerApi.normalize("nas:8787", ""));
        assertEquals("http://familytv.local:8787", ServerApi.normalize("http://familytv.local:8787", ""));
        assertEquals("http://box.lan:8787", ServerApi.normalize("box.lan:8787", ""));

        // Public IPv4 and public domains default to HTTPS when implicit, and reject plain HTTP
        assertEquals("https://203.0.113.10:8080", ServerApi.normalize("203.0.113.10:8080", ""));
        assertEquals("https://172.32.0.1:8787", ServerApi.normalize("172.32.0.1:8787", ""));
        assertEquals("https://tv.example.com", ServerApi.normalize("tv.example.com/", ""));
        assertEquals("https://tv.example.com/relay", ServerApi.normalize("https://tv.example.com:443/relay/", ""));

        expectNormalizeFailure("http://8.8.8.8:8787", "");
        expectNormalizeFailure("http://172.15.0.1:8787", "");
        expectNormalizeFailure("http://tv.example.com", "");
        expectNormalizeFailure("http://999.999.999.999:8787", "");
        expectNormalizeFailure("http://user:pass@192.168.1.1:8787", "");
        expectNormalizeFailure("ftp://192.168.1.1:8787", "");

        // Pre-configured build-time HTTP relay origin remains permitted for that exact origin only
        assertEquals("http://203.0.113.55:8000/tv",
            ServerApi.normalize("http://203.0.113.55:8000/tv/", "http://203.0.113.55:8000/tv"));
        expectNormalizeFailure("http://203.0.113.99:8000/tv", "http://203.0.113.55:8000/tv");
    }

    private static void expectNormalizeFailure(String raw, String allowedDefault) {
        try {
            ServerApi.normalize(raw, allowedDefault);
            fail("Expected IllegalArgumentException for: " + raw);
        } catch (IllegalArgumentException expected) {
            // Expected
        }
    }

    @Test
    public void testWireContractSeriesKeyPlaybackSwitchesAndMultilineSse() throws Exception {
        // seriesKey preserved even when channelKey is empty
        JSONObject itemJson = new JSONObject()
            .put("id", "1234567890")
            .put("title", "01 蓝色星球")
            .put("channelKey", "")
            .put("seriesKey", "series-blue-planet")
            .put("episode", 1);
        ServerApi.PlaylistItem parsedItem = ServerApi.PlaylistItem.fromJson(itemJson);
        assertNotNull(parsedItem);
        assertEquals("", parsedItem.channelKey);
        assertEquals("series-blue-planet", parsedItem.seriesKey);

        // playback.autoPlayNext & playback.postWatchQuiz parsed independently
        JSONObject playlistJson = new JSONObject()
            .put("items", new org.json.JSONArray().put(itemJson))
            .put("todayWatchMs", 120000L)
            .put("blocked", false)
            .put("playback", new JSONObject()
                .put("autoPlayNext", false)
                .put("postWatchQuiz", true));
        ServerApi.PlaylistData data = ServerApi.parsePlaylistJson(playlistJson);
        assertEquals(Boolean.FALSE, data.serverAutoPlayNext);
        assertEquals(Boolean.TRUE, data.serverPostWatchQuiz);
        assertEquals(1, data.items.size());

        // Multi-line SSE parser buffers data lines and dispatches on blank frame boundary
        String ssePayload =
            ": heartbeat\n"
            + "event: playlist\n"
            + "data: {}\n"
            + "\n"
            + "event: command\n"
            + "data: {\n"
            + "data:   \"action\": \"seekTo\",\n"
            + "data:   \"id\": \"1234567890\",\n"
            + "data:   \"value\": 42000\n"
            + "data: }\n"
            + "\n";
        AtomicInteger playlistEvents = new AtomicInteger();
        AtomicReference<String> cmdAction = new AtomicReference<>();
        AtomicReference<Long> cmdValue = new AtomicReference<>();
        ServerApi.parseSseStream(
            new BufferedReader(new StringReader(ssePayload)),
            new ServerApi.EventListener() {
                @Override public void onPlaylist() { playlistEvents.incrementAndGet(); }
                @Override public void onStatus() {}
                @Override public void onCommand(String action, String id, long value, String deviceId) {
                    cmdAction.set(action);
                    cmdValue.set(value);
                }
            },
            () -> true);
        assertEquals(1, playlistEvents.get());
        assertEquals("seekTo", cmdAction.get());
        assertEquals(Long.valueOf(42000L), cmdValue.get());

        // Credential origin isolation check
        assertTrue(HttpClients.isSameServerApiUrl(
            "http://192.168.1.100:8787/tv", "http://192.168.1.100:8787/tv/api/video/12345678"));
        assertFalse(HttpClients.isSameServerApiUrl(
            "http://192.168.1.100:8787/tv", "https://upos-sz-mirrorcos.bilivideo.com/upgcxcode/123.mp4"));
        assertFalse(HttpClients.isSameServerApiUrl(
            "http://192.168.1.100:8787/tv", "http://192.168.1.100:9999/tv/api/video/12345678"));
    }

    @Test
    public void testVideoCacheTtlPartAccountingAndHeaderValidation() throws Exception {
        Path dir = Files.createTempDirectory("family-video-cache-unit");
        try {
            VideoCache cache = new VideoCache(
                dir.toFile(), 5 * VideoCache.GB, "http://127.0.0.1:8787", "", "");
            ServerApi.PlaylistItem watched = new ServerApi.PlaylistItem(
                "12345678", "Watched", "", "", 60, 0L, 0L, "", "", "", "", true, false, 0L);
            watched.completedAt = System.currentTimeMillis() - VideoCache.WATCHED_MS - 1000L;

            ServerApi.PlaylistItem liked = new ServerApi.PlaylistItem(
                "12345679", "Liked", "", "", 60, 0L, 0L, "", "", "", "", true, false, 0L);
            liked.feedback = "like";
            liked.completedAt = watched.completedAt;

            ServerApi.PlaylistItem fresh = new ServerApi.PlaylistItem(
                "12345680", "Fresh", "", "", 60, 0L, 0L, "", "", "", "", false, false, 0L);

            List<ServerApi.PlaylistItem> all = Arrays.asList(watched, liked, fresh);
            for (ServerApi.PlaylistItem entry : all) {
                Files.write(dir.resolve(entry.id + ".mp4"), new byte[16]);
            }
            // Write an orphaned .part file and verify stats().partialBytes accounts for it
            Files.write(dir.resolve("12345681.part"), new byte[24]);

            cache.sync(all);
            assertTrue(cache.contains(watched.id));
            assertEquals(24L, cache.stats().partialBytes);
            assertEquals(16L * 3 + 24L, cache.stats().bytes);

            cache.pin(watched.id);
            cache.removeIncomplete();
            assertEquals(3, cache.stats().entries);

            cache.pin(null);
            cache.removeIncomplete();
            assertFalse(cache.contains(watched.id));
            assertEquals(2, cache.stats().entries);

            // Verify played item with completedAt == 0 preserves first-seen timestamp across sync() polls
            ServerApi.PlaylistItem zeroTsPlayed = new ServerApi.PlaylistItem(
                "12345682", "ZeroTs", "", "", 60, 0L, 0L, "", "", "", "", true, false, 0L);
            zeroTsPlayed.completedAt = 0L;
            Files.write(dir.resolve(zeroTsPlayed.id + ".mp4"), new byte[16]);
            cache.sync(Arrays.asList(liked, zeroTsPlayed));
            Thread.sleep(20);
            cache.sync(Arrays.asList(liked, zeroTsPlayed));
            assertTrue(Files.exists(dir.resolve("watched_timestamps.properties")));

            // Container magic header checks
            byte[] flvValid = new byte[]{'F', 'L', 'V', 0x01, 0, 0, 0, 9};
            byte[] flvInvalid = new byte[]{'F', 'L', 'V', 'X', 0, 0, 0, 9};
            assertTrue(VideoCache.hasValidHeaderBytes(flvValid, flvValid.length));
            assertFalse(VideoCache.hasValidHeaderBytes(flvInvalid, flvInvalid.length));

            byte[] fakeHttpGet = "GET /error.html HTTP/1.1\r\nHost: example.com\r\n\r\n"
                .getBytes(StandardCharsets.UTF_8);
            assertFalse(VideoCache.hasValidHeaderBytes(fakeHttpGet, fakeHttpGet.length));

            byte[] validTs = new byte[196];
            validTs[0] = 0x47;
            validTs[188] = 0x47;
            assertTrue(VideoCache.hasValidHeaderBytes(validTs, validTs.length));
        } finally {
            File[] files = dir.toFile().listFiles();
            if (files != null) {
                for (File f : files) f.delete();
            }
            Files.deleteIfExists(dir);
        }
    }

    @Test
    public void testWatchPolicyAccurateDeltasEyeBreakIdleDecayAndOfflineSchedule() throws Exception {
        FakeSharedPreferences prefs = new FakeSharedPreferences();
        WatchPolicyController policy = new WatchPolicyController(prefs);

        // Simulate 250ms polls where decoder position updates every 500ms: must count full 500ms!
        assertEquals(0L, policy.onPlaybackTick(1000L, 0, true).addedWatchMs);
        assertEquals(0L, policy.onPlaybackTick(1250L, 0, true).addedWatchMs);
        assertEquals(500L, policy.onPlaybackTick(1500L, 500, true).addedWatchMs);
        assertEquals(0L, policy.onPlaybackTick(1750L, 500, true).addedWatchMs);
        assertEquals(500L, policy.onPlaybackTick(2000L, 1000, true).addedWatchMs);
        assertEquals(1000L, policy.continuousWatchMs());

        // Long stall (>2s) between position changes is capped at 2000ms
        assertEquals(2000L, policy.onPlaybackTick(5500L, 1500, true).addedWatchMs);
        assertEquals(3000L, policy.continuousWatchMs());

        // 10+ minutes of pause/idle resets continuousWatchMs
        policy.onPausedOrIdle(6000L);
        policy.onPlaybackResumed(6000L + WatchPolicyController.IDLE_RESET_THRESHOLD_MS + 100L);
        assertEquals(0L, policy.continuousWatchMs());

        // Reaching 30 minutes triggers EyeBreak and resets continuousWatchMs
        policy.restoreContinuousWatchMs(WatchPolicyController.EYE_BREAK_INTERVAL_MS - 400L);
        policy.onPlaybackTick(700_000L, 10_000, true);
        WatchPolicyController.TickResult eyeTick = policy.onPlaybackTick(700_500L, 10_500, true);
        assertTrue(eyeTick.triggerEyeBreak);
        assertEquals(0L, policy.continuousWatchMs());

        // Offline schedule evaluation: allowed 08:00-20:00 window
        JSONObject schedule = new JSONObject()
            .put("enabled", true)
            .put("windows", new org.json.JSONArray()
                .put(new JSONObject().put("start", "08:00").put("end", "20:00")));

        Calendar noon = Calendar.getInstance();
        noon.set(Calendar.HOUR_OF_DAY, 12);
        noon.set(Calendar.MINUTE, 30);
        WatchPolicyController.ScheduleDecision allowed =
            WatchPolicyController.evaluateScheduleJson(schedule, noon.getTimeInMillis());
        assertNotNull(allowed);
        assertFalse(allowed.blocked);

        Calendar night = Calendar.getInstance();
        night.set(Calendar.HOUR_OF_DAY, 22);
        night.set(Calendar.MINUTE, 15);
        WatchPolicyController.ScheduleDecision blocked =
            WatchPolicyController.evaluateScheduleJson(schedule, night.getTimeInMillis());
        assertNotNull(blocked);
        assertTrue(blocked.blocked);
        assertTrue(blocked.nextAllowedAt > night.getTimeInMillis());

        // LocalLibraryStore never overwrites good snapshot when blocked == true
        Path storeDir = Files.createTempDirectory("family-library-store");
        try {
            LocalLibraryStore store = new LocalLibraryStore(storeDir.toFile());
            JSONObject validPayload = new JSONObject()
                .put("blocked", false)
                .put("items", new org.json.JSONArray().put(
                    new JSONObject().put("id", "12345678").put("title", "Saved Episode")));
            store.save(validPayload, "etag-1");

            JSONObject blockedPayload = new JSONObject()
                .put("blocked", true)
                .put("blockReason", "bedtime")
                .put("items", new org.json.JSONArray());
            store.save(blockedPayload, "etag-blocked");

            LocalLibraryStore.Snapshot loaded = store.load();
            assertNotNull(loaded);
            assertEquals("etag-1", loaded.etag);
            assertEquals(1, loaded.data.items.size());
            assertEquals("12345678", loaded.data.items.get(0).id);
        } finally {
            File[] files = storeDir.toFile().listFiles();
            if (files != null) {
                for (File f : files) f.delete();
            }
            Files.deleteIfExists(storeDir);
        }
    }

    @Test
    public void testParentPinMigrationMaskingAndCooldown() {
        FakeSharedPreferences prefs = new FakeSharedPreferences();
        prefs.edit().putString(ParentPinManager.PREF_LEGACY_PIN, "24680").apply();

        ParentPinManager pinManager = new ParentPinManager(prefs);
        // Plaintext PIN removed and replaced with salted SHA-256 hash
        assertFalse(prefs.contains(ParentPinManager.PREF_LEGACY_PIN));
        assertFalse(prefs.getString(ParentPinManager.PREF_PIN_HASH, "").isEmpty());
        assertFalse(prefs.getString(ParentPinManager.PREF_PIN_SALT, "").isEmpty());

        // Fixed 6-slot masked display never leaks actual 5-digit PIN length
        assertEquals("○ ○ ○ ○ ○ ○", ParentPinManager.formatMaskedEntry(0));
        assertEquals("● ● ● ○ ○ ○", ParentPinManager.formatMaskedEntry(3));
        assertEquals("● ● ● ● ● ○", ParentPinManager.formatMaskedEntry(5));

        assertTrue(pinManager.verifyAttempt("24680", 1000L));
        assertTrue(pinManager.isSessionUnlocked(1000L + 60_000L));
        pinManager.clearSession();
        assertFalse(pinManager.isSessionUnlocked(1000L + 60_000L));

        // 5 consecutive wrong attempts trigger 30s cooldown
        long t = 10_000L;
        for (int i = 0; i < 5; i++) {
            assertFalse(pinManager.verifyAttempt("0000", t + i * 100L));
        }
        long failTime = t + 400L;
        assertTrue(pinManager.cooldownRemainingSeconds(failTime + 1000L) > 0);
        // Even the valid PIN is rejected while cooldown is active
        assertFalse(pinManager.verifyAttempt("24680", failTime + 5000L));
        // Valid PIN succeeds once 30s cooldown expires
        assertTrue(pinManager.verifyAttempt("24680", failTime + ParentPinManager.COOLDOWN_MS + 100L));
    }

    /** Minimal in-memory SharedPreferences implementation for fast JVM unit tests. */
    private static final class FakeSharedPreferences implements SharedPreferences {
        private final Map<String, Object> data = new HashMap<>();

        @Override public Map<String, ?> getAll() { return new HashMap<>(data); }
        @Override public String getString(String k, String def) {
            Object v = data.get(k);
            return v instanceof String ? (String) v : def;
        }
        @Override @SuppressWarnings("unchecked")
        public Set<String> getStringSet(String k, Set<String> def) {
            Object v = data.get(k);
            return v instanceof Set ? (Set<String>) v : def;
        }
        @Override public int getInt(String k, int def) {
            Object v = data.get(k);
            return v instanceof Integer ? (Integer) v : def;
        }
        @Override public long getLong(String k, long def) {
            Object v = data.get(k);
            return v instanceof Long ? (Long) v : def;
        }
        @Override public float getFloat(String k, float def) {
            Object v = data.get(k);
            return v instanceof Float ? (Float) v : def;
        }
        @Override public boolean getBoolean(String k, boolean def) {
            Object v = data.get(k);
            return v instanceof Boolean ? (Boolean) v : def;
        }
        @Override public boolean contains(String k) { return data.containsKey(k); }
        @Override public Editor edit() { return new FakeEditor(); }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}

        private final class FakeEditor implements Editor {
            private final Map<String, Object> staged = new HashMap<>();
            private boolean clearAll;

            @Override public Editor putString(String k, String v) { staged.put(k, v); return this; }
            @Override public Editor putStringSet(String k, Set<String> v) { staged.put(k, v); return this; }
            @Override public Editor putInt(String k, int v) { staged.put(k, v); return this; }
            @Override public Editor putLong(String k, long v) { staged.put(k, v); return this; }
            @Override public Editor putFloat(String k, float v) { staged.put(k, v); return this; }
            @Override public Editor putBoolean(String k, boolean v) { staged.put(k, v); return this; }
            @Override public Editor remove(String k) { staged.put(k, null); return this; }
            @Override public Editor clear() { clearAll = true; return this; }
            @Override public boolean commit() { apply(); return true; }
            @Override public void apply() {
                if (clearAll) data.clear();
                for (Map.Entry<String, Object> e : staged.entrySet()) {
                    if (e.getValue() == null) data.remove(e.getKey());
                    else data.put(e.getKey(), e.getValue());
                }
            }
        }
    }
}
