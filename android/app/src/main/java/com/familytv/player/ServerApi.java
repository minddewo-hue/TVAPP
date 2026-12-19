package com.familytv.player;

import android.os.Build;

import java.io.ByteArrayOutputStream;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class ServerApi {
    private static final String ITEM_ID_PATTERN =
        "[0-9]{8,25}|local-[0-9a-f]{16}|link-[0-9a-f]{16}";

    static boolean isItemId(String id) {
        return id != null && id.matches(ITEM_ID_PATTERN);
    }

    interface EventListener {
        void onPlaylist();

        void onStatus();

        void onCommand(String action, String id, long value, String deviceId);
    }

    static final class ApiException extends IOException {
        final int status;
        final String code;

        ApiException(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code == null ? "" : code;
        }
    }

    static final class PlaylistItem {
        final String id;
        final String title;
        final String cover;
        final String keyword;
        final int duration;
        final long addedAt;
        final long updatedAt;
        final String source;
        final String verdictDecision;
        final String verdictReason;
        final String verdictSource;
        boolean played;
        long completedAt;
        final boolean skipped;
        long position;
        String series, topic, feedback, provider;
        String seriesKey = "", channelKey = "", author = "";
        int episode;
        boolean featured;

        private PlaylistItem(String id, String title, String cover, String keyword,
                int duration, long addedAt, long updatedAt, String source,
                String verdictDecision, String verdictReason, String verdictSource,
                boolean played, boolean skipped, long position) {
            this.id = id;
            this.title = title;
            this.cover = cover;
            this.keyword = keyword;
            this.duration = duration;
            this.addedAt = addedAt;
            this.updatedAt = updatedAt;
            this.source = source;
            this.verdictDecision = verdictDecision;
            this.verdictReason = verdictReason;
            this.verdictSource = verdictSource;
            this.played = played;
            this.skipped = skipped;
            this.position = position;
        }

        static PlaylistItem fromJson(JSONObject json) {
            String id = json.optString("id", "");
            if (!isItemId(id)) return null;
            JSONObject verdict = json.optJSONObject("verdict");
            PlaylistItem item = new PlaylistItem(
                id,
                json.optString("title", ""),
                json.optString("cover", ""),
                json.optString("keyword", ""),
                json.optInt("duration", 0),
                json.optLong("addedAt", 0),
                json.optLong("updatedAt", 0),
                json.optString("source", ""),
                verdict == null ? "" : verdict.optString("decision", ""),
                verdict == null ? "" : verdict.optString("reason", ""),
                verdict == null ? "" : verdict.optString("source", ""),
                json.optBoolean("played", false),
                json.optBoolean("skipped", false),
                json.optLong("position", 0));
            item.series = json.optString("series", "");
            item.channelKey = json.optString("channelKey", "");
            item.seriesKey = item.channelKey.isEmpty() ? "" : json.optString("seriesKey", "");
            item.author = json.optString("author", "");
            item.completedAt = json.optLong("completedAt");
            item.provider = json.optString("provider", item.source);
            item.featured = json.optBoolean("featured");
            item.topic = json.optString("topic", "更多发现");
            item.feedback = json.optString("feedback", "");
            item.episode = json.optInt("episode");
            return item;
        }

        boolean recommended() {
            return "recommend".equals(source);
        }

        String withProvider(String text) {
            String name;
            switch (provider) {
                case "bilibili": name = "B站"; break;
                case "youtube": name = "YouTube"; break;
                case "douyin": name = "抖音"; break;
                case "local": name = "本地"; break;
                default: return text;
            }
            return name + " · " + text;
        }
    }

    static final class Status {
        final boolean loggedIn;
        final boolean chrome;
        final int playlistCount;
        final String serverUrl;

        Status(boolean loggedIn, boolean chrome, int playlistCount, String serverUrl) {
            this.loggedIn = loggedIn;
            this.chrome = chrome;
            this.playlistCount = playlistCount;
            this.serverUrl = serverUrl;
        }
    }

    static final class SearchResult {
        final int added;
        final int rejected;
        final int pending;
        final boolean degraded;
        final List<PlaylistItem> items;

        SearchResult(int added, int rejected, int pending, boolean degraded,
                List<PlaylistItem> items) {
            this.added = added;
            this.rejected = rejected;
            this.pending = pending;
            this.degraded = degraded;
            this.items = items;
        }
    }

    static final class SmartStatus {
        final boolean enabled;
        final boolean autoRecommend;
        final boolean degraded;
        final int pendingReviews;
        final int recommendationsToday;
        final String lastRecommendation;

        SmartStatus(boolean enabled, boolean autoRecommend, boolean degraded,
                int pendingReviews, int recommendationsToday, String lastRecommendation) {
            this.enabled = enabled;
            this.autoRecommend = autoRecommend;
            this.degraded = degraded;
            this.pendingReviews = pendingReviews;
            this.recommendationsToday = recommendationsToday;
            this.lastRecommendation = lastRecommendation;
        }
    }

    static final class RecommendResult {
        final boolean ok;
        final int added;
        final String reason;
        final String message;

        RecommendResult(boolean ok, int added, String reason, String message) {
            this.ok = ok;
            this.added = added;
            this.reason = reason == null ? "" : reason;
            this.message = message == null ? "" : message;
        }
    }

    static final class PlaylistData {
        final List<PlaylistItem> items;
        final List<String> defaultKeywords;
        final long todayWatchMs;
        final int dailyGoalMinutes;
        final boolean dailyGoalPause;
        final boolean blocked;
        final boolean emptyLibrary;
        final String blockReason;
        final boolean scheduleAdvisory;
        final long scheduleNextAllowedAt;

        PlaylistData(List<PlaylistItem> items, List<String> defaultKeywords, long todayWatchMs,
                int dailyGoalMinutes, boolean dailyGoalPause, boolean blocked, String blockReason,
                boolean scheduleAdvisory, long scheduleNextAllowedAt, boolean emptyLibrary) {
            this.emptyLibrary = emptyLibrary;
            this.items = items;
            this.defaultKeywords = defaultKeywords;
            this.todayWatchMs = todayWatchMs;
            this.dailyGoalMinutes = dailyGoalMinutes;
            this.dailyGoalPause = dailyGoalPause;
            this.blocked = blocked;
            this.blockReason = blockReason == null ? "" : blockReason;
            this.scheduleAdvisory = scheduleAdvisory;
            this.scheduleNextAllowedAt = scheduleNextAllowedAt;
        }
    }

    static final class ReportItem {
        final String id;
        final String title;
        final int duration;
        final long ms;
        final long lastAt;
        final long completedAt;

        ReportItem(String id, String title, int duration, long ms,
                long lastAt, long completedAt) {
            this.id = id;
            this.title = title;
            this.duration = duration;
            this.ms = ms;
            this.lastAt = lastAt;
            this.completedAt = completedAt;
        }
    }

    static final class WatchReport {
        final long todayMs;
        final long totalMs;
        final int goalMinutes;
        final boolean goalPause;
        final long[] days;
        final List<ReportItem> items;

        WatchReport(long todayMs, long totalMs, int goalMinutes, boolean goalPause,
                long[] days, List<ReportItem> items) {
            this.todayMs = todayMs;
            this.totalMs = totalMs;
            this.goalMinutes = goalMinutes;
            this.goalPause = goalPause;
            this.days = days;
            this.items = items;
        }
    }

    private final String base;
    private final String deviceId;
    final String deviceKey;
    static final class PrepareCall {
        private volatile HttpURLConnection connection;
        private volatile boolean cancelled;

        void cancel() {
            cancelled = true;
            HttpURLConnection current = connection;
            if (current != null) {
                current.disconnect();
            }
        }

        boolean isCancelled() {
            return cancelled;
        }
    }
    private volatile HttpURLConnection eventConnection;

    ServerApi(String address, String deviceId, String deviceKey) {
        this.deviceKey = deviceKey;
        this.base = normalize(address);
        this.deviceId = deviceId == null ? "" : deviceId.trim();
    }

    String base() {
        return base;
    }

    String videoUrl(String id) {
        if (!isItemId(id)) {
            throw new IllegalArgumentException("Invalid video ID");
        }
        return base + "/api/video/" + id;
    }

    Status status() throws IOException {
        JSONObject json = request("GET", "/api/status", null, 20000);
        return new Status(
            json.optBoolean("loggedIn", false),
            json.optBoolean("chrome", false),
            json.optInt("playlistCount", 0),
            json.optString("serverUrl", ""));
    }

    SmartStatus smartStatus() throws IOException {
        JSONObject json = request("GET", "/api/smart/status", null, 15000);
        return new SmartStatus(
            json.optBoolean("enabled", false),
            json.optBoolean("autoRecommend", false),
            json.optBoolean("degraded", false),
            json.optInt("pendingReviews", 0),
            json.optInt("recommendationsToday", 0),
            json.optString("lastRecommendation", ""));
    }

    static final class PlaylistSyncResult {
        final boolean notModified;
        final PlaylistData data;
        final JSONObject rawJson;
        final String etag;

        PlaylistSyncResult(boolean notModified, PlaylistData data, JSONObject rawJson, String etag) {
            this.notModified = notModified;
            this.data = data;
            this.rawJson = rawJson;
            this.etag = etag == null ? "" : etag;
        }
    }

    static PlaylistData parsePlaylistJson(JSONObject json) {
        JSONObject schedule = json.optJSONObject("schedule");
        return new PlaylistData(parseItems(json.optJSONArray("items")),
            parseStrings(json.optJSONArray("defaultKeywords")),
            json.optLong("todayWatchMs", 0),
            json.optInt("dailyGoalMinutes", 0),
            json.optBoolean("dailyGoalPause", false),
            json.optBoolean("blocked", false),
            json.optString("blockReason", ""),
            schedule != null && schedule.optBoolean("advisory", false),
            schedule != null ? schedule.optLong("nextAllowedAt", 0) : 0,
            json.optBoolean("emptyLibrary", false));
    }

    PlaylistData playlist() throws IOException {
        JSONObject json = request("GET", "/api/playlist", null, 15000);
        return parsePlaylistJson(json);
    }

    PlaylistSyncResult syncPlaylist(String ifNoneMatch) throws IOException {
        HttpURLConnection connection = open("GET", "/api/playlist", 15000);
        if (ifNoneMatch != null && !ifNoneMatch.isEmpty()) {
            connection.setRequestProperty("If-None-Match", ifNoneMatch);
        }
        try {
            int status = connection.getResponseCode();
            String etag = connection.getHeaderField("ETag");
            if (status == 304) {
                return new PlaylistSyncResult(true, null, null, etag != null ? etag : ifNoneMatch);
            }
            JSONObject json = readJsonAfterStatus(connection, status);
            return new PlaylistSyncResult(false, parsePlaylistJson(json), json, etag);
        } finally {
            connection.disconnect();
        }
    }

    WatchReport report() throws IOException {
        JSONObject json = request("GET", "/api/report", null, 15000);
        JSONArray dayArray = json.optJSONArray("days");
        long[] days = new long[7];
        if (dayArray != null) {
            for (int i = 0; i < dayArray.length() && i < days.length; i++) {
                JSONObject entry = dayArray.optJSONObject(i);
                if (entry != null) days[i] = entry.optLong("ms", 0);
            }
        }
        List<ReportItem> items = new ArrayList<>();
        JSONArray itemArray = json.optJSONArray("items");
        if (itemArray != null) {
            for (int i = 0; i < itemArray.length(); i++) {
                JSONObject entry = itemArray.optJSONObject(i);
                if (entry == null) continue;
                items.add(new ReportItem(
                    entry.optString("id", ""),
                    entry.optString("title", ""),
                    entry.optInt("duration", 0),
                    entry.optLong("ms", 0),
                    entry.optLong("lastAt", 0),
                    entry.optLong("completedAt", 0)));
            }
        }
        return new WatchReport(json.optLong("todayMs", 0),
            json.optLong("totalMs", 0), json.optInt("goalMinutes", 0),
            json.optBoolean("goalPause", false), days, items);
    }

    String subtitle(String id) throws IOException {
        requireVideoId(id);
        JSONObject json = request("GET", "/api/subtitle/" + id, null, 15000);
        return json.optString("text", "");
    }

    String prepare(String id, PrepareCall call, boolean direct) throws IOException {
        return prepare(id, call, direct, false);
    }

    String prepare(String id, PrepareCall call, boolean direct, boolean cache) throws IOException {
        requireVideoId(id);
        if (call != null && call.isCancelled()) {
            throw new IOException("Prepare cancelled");
        }
        int timeout = direct ? 75000 : 8000;
        HttpURLConnection connection = open("GET", "/api/prepare/" + id +
            (direct ? (cache ? "?direct=1&cache=1" : "?direct=1") : ""), timeout);
        if (call != null) call.connection = connection;
        try {
            if (call != null && call.isCancelled()) {
                throw new IOException("Prepare cancelled");
            }
            String address = readJson(connection).optString("directUrl", "");
            if (address.isEmpty()) return videoUrl(id);
            URL url = new URL(address);
            if (!direct || !"https".equals(url.getProtocol()) || url.getHost().isEmpty()
                    || url.getUserInfo() != null) throw new IOException("Invalid media address");
            return address;
        } finally {
            if (call != null) call.connection = null;
            connection.disconnect();
        }
    }

    void reportProgress(String id, long position, long duration, long watchMs)
            throws IOException {
        reportProgress(id, position, duration, watchMs, false, java.util.UUID.randomUUID().toString());
    }

    void reportProgress(String id, long position, long duration, long watchMs,
            boolean limitStop, String eventId) throws IOException {
        requireVideoId(id);
        JSONObject body = new JSONObject();
        try {
            body.put("id", id);
            body.put("position", position);
            body.put("duration", duration);
            body.put("watchMs", watchMs);
            body.put("eventId", eventId);
            body.put("limitStop", limitStop);
        } catch (JSONException error) {
            throw new IOException("Could not build progress request", error);
        }
        request("POST", "/api/progress", body, 8000);
    }

    void feedback(String id, String value) throws IOException {
        JSONObject body = new JSONObject();
        try {
            body.put("id", id);
            body.put("value", value);
        } catch (JSONException error) {
            throw new IOException(error);
        }
        request("POST", "/api/feedback", body, 8000);
    }

    void playbackEvent(String id, String event) throws IOException {
        requireVideoId(id);
        JSONObject body = new JSONObject();
        try {
            body.put("id", id);
            body.put("event", event == null ? "" : event);
        } catch (JSONException error) {
            throw new IOException("Could not build playback event", error);
        }
        request("POST", "/api/playback/event", body, 8000);
    }

    RecommendResult recommend(String reason, boolean force) throws IOException {
        JSONObject body = new JSONObject();
        try {
            body.put("reason", reason == null ? "app" : reason);
            body.put("force", force);
        } catch (JSONException error) {
            throw new IOException("Could not build recommendation request", error);
        }
        JSONObject json = request("POST", "/api/smart/recommend", body, 150000);
        JSONObject result = json.optJSONObject("result");
        return new RecommendResult(
            json.optBoolean("ok", false),
            result == null ? 0 : result.optInt("added", 0),
            result == null ? "" : result.optString("reason", ""),
            result == null ? "" : result.optString("message", ""));
    }

    void reportCrash(String report) throws IOException {
        if (report == null || report.trim().isEmpty()) {
            throw new IOException("Missing crash report");
        }
        JSONObject body = new JSONObject();
        try {
            body.put("report", report);
            body.put("androidVersion",
                Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")");
        } catch (JSONException error) {
            throw new IOException("Could not build crash report request", error);
        }
        request("POST", "/api/crash-report", body, 15000);
    }

    void reportTvState(String id, long position, long duration, boolean playing, String title,
            long sleepRemaining, String deviceName, String deviceModel,
            String appVersion) throws IOException {
        JSONObject body = new JSONObject();
        try {
            body.put("id", id == null ? "" : id);
            body.put("position", position);
            body.put("duration", duration);
            body.put("playing", playing);
            body.put("title", title == null ? "" : title);
            body.put("sleepRemaining", sleepRemaining);
            body.put("deviceName", deviceName == null ? "" : deviceName);
            body.put("deviceModel", deviceModel == null ? "" : deviceModel);
            body.put("appVersion", appVersion == null ? "" : appVersion);
        } catch (JSONException error) {
            throw new IOException("Could not build TV state request", error);
        }
        request("POST", "/api/tv-state", body, 8000);
    }

    void listenEvents(EventListener listener, BooleanSupplier running) throws IOException {
        HttpURLConnection connection = open("GET", "/api/events", 30000);
        connection.setRequestProperty("Accept", "text/event-stream");
        connection.setRequestProperty("Cache-Control", "no-cache");
        eventConnection = connection;
        try {
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                throw new IOException("Event stream HTTP " + status);
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    connection.getInputStream(), StandardCharsets.UTF_8))) {
                String event = null;
                String line;
                while (running.getAsBoolean() && (line = reader.readLine()) != null) {
                    if (line.isEmpty()) {
                        event = null;
                        continue;
                    }
                    if (line.startsWith(":")) continue;
                    if (line.startsWith("event:")) {
                        event = line.substring(6).trim();
                    } else if (line.startsWith("data:")) {
                        String data = line.substring(5).trim();
                        if ("command".equals(event)) {
                            try {
                                JSONObject command = new JSONObject(data);
                                listener.onCommand(command.optString("action", ""),
                                    command.optString("id", ""),
                                    command.optLong("value", 0),
                                    command.optString("deviceId", ""));
                            } catch (JSONException ignored) {
                                // Ignore malformed commands from the server.
                            }
                        } else if ("playlist".equals(event)) {
                            listener.onPlaylist();
                        } else if ("status".equals(event)) {
                            listener.onStatus();
                        }
                    }
                }
            }
        } finally {
            if (eventConnection == connection) {
                eventConnection = null;
            }
            connection.disconnect();
        }
    }

    void closeEvents() {
        HttpURLConnection connection = eventConnection;
        if (connection != null) {
            connection.disconnect();
        }
    }

    SearchResult search(String keyword, boolean add) throws IOException {
        JSONObject body = new JSONObject();
        try {
            body.put("keyword", keyword);
            body.put("add", add);
        } catch (JSONException error) {
            throw new IOException("Could not build search request", error);
        }
        JSONObject json = request("POST", "/api/search", body, 180000);
        JSONObject summary = json.optJSONObject("summary");
        return new SearchResult(json.optInt("added", 0),
            summary == null ? 0 : summary.optInt("rejected", 0),
            summary == null ? 0 : summary.optInt("pending", 0),
            summary != null && summary.optBoolean("degraded", false),
            parseItems(json.optJSONArray("results")));
    }

    void add(String id) throws IOException {
        JSONObject body = new JSONObject();
        try {
            body.put("id", id);
        } catch (JSONException error) {
            throw new IOException("Could not build add request", error);
        }
        request("POST", "/api/playlist/add", body);
    }

    void remove(String id) throws IOException {
        if (!isItemId(id)) {
            throw new IOException("Invalid video ID");
        }
        request("DELETE", "/api/playlist/" + id, null);
    }

    boolean requestTime() throws IOException {
        JSONObject json = request("POST", "/api/viewing/request", new JSONObject());
        return json.optBoolean("ok", false);
    }

    private static List<String> parseStrings(JSONArray array) {
        List<String> items = new ArrayList<>();
        if (array == null) return items;
        for (int index = 0; index < array.length(); index++) {
            String value = array.optString(index, "").trim();
            if (!value.isEmpty()) items.add(value);
        }
        return items;
    }

    private static List<PlaylistItem> parseItems(JSONArray array) {
        List<PlaylistItem> items = new ArrayList<>();
        if (array == null) return items;
        for (int index = 0; index < array.length(); index++) {
            JSONObject entry = array.optJSONObject(index);
            if (entry == null) continue;
            PlaylistItem item = PlaylistItem.fromJson(entry);
            if (item != null) items.add(item);
        }
        return items;
    }

    JSONObject fetchPassport() throws IOException {
        JSONObject result = request("GET", "/api/growth/passport", null, 10000);
        return result.optJSONObject("passport");
    }

    JSONObject fetchChallenge(String id) throws IOException {
        requireVideoId(id);
        JSONObject result = request("GET", "/api/challenges/" + android.net.Uri.encode(id), null, 15000);
        return result.optJSONObject("challenge");
    }

    JSONObject answerChallenge(String id, int selectedIndex) throws IOException {
        requireVideoId(id);
        JSONObject body = new JSONObject();
        try {
            body.put("selectedIndex", selectedIndex);
        } catch (JSONException ignored) {
        }
        return request("POST", "/api/challenges/" + android.net.Uri.encode(id) + "/answer", body, 10000);
    }

    private JSONObject request(String method, String path, JSONObject body) throws IOException {
        return request(method, path, body, 30000);
    }

    private JSONObject request(String method, String path, JSONObject body, int readTimeout)
            throws IOException {
        HttpURLConnection connection = open(method, path, readTimeout);
        try {
            if (body != null) {
                byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                connection.setFixedLengthStreamingMode(payload.length);
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(payload);
                }
            }
            return readJson(connection);
        } finally {
            connection.disconnect();
        }
    }

    private HttpURLConnection open(String method, String path, int readTimeout)
            throws IOException {
        HttpURLConnection connection = (HttpURLConnection)
            new URL(base + path).openConnection();
        connection.setRequestMethod(method);
        connection.setConnectTimeout(6000);
        connection.setReadTimeout(readTimeout);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("Accept", "application/json");
        connection.setRequestProperty("X-Device-Id", deviceId);
        connection.setRequestProperty("X-Device-Key", deviceKey);
        return connection;
    }

    private static JSONObject readJson(HttpURLConnection connection) throws IOException {
        return readJsonAfterStatus(connection, connection.getResponseCode());
    }

    private static JSONObject readJsonAfterStatus(HttpURLConnection connection, int status) throws IOException {
        InputStream stream = status >= 200 && status < 300
            ? connection.getInputStream() : connection.getErrorStream();
        String text = readText(stream);
        if (status < 200 || status >= 300) {
            String message = text;
            String code = "";
            try {
                JSONObject error = new JSONObject(text);
                message = error.optString("message", text);
                code = error.optString("error", "");
            } catch (JSONException ignored) {
                // Keep the raw response as the error message.
            }
            throw new ApiException(status, code, message);
        }
        try {
            return new JSONObject(text);
        } catch (JSONException error) {
            throw new IOException("服务端返回了无效数据");
        }
    }

    private static void requireVideoId(String id) throws IOException {
        if (!isItemId(id)) {
            throw new IOException("Invalid video ID");
        }
    }

    private static String readText(InputStream stream) throws IOException {
        if (stream == null) return "";
        try (InputStream input = stream;
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            for (int count; (count = input.read(buffer)) != -1;) {
                if (output.size() + count > 1024 * 1024) {
                    throw new IOException("服务端响应过大");
                }
                output.write(buffer, 0, count);
            }
            return new String(output.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    static String normalize(String value) {
        String address = value == null ? "" : value.trim();
        if (address.isEmpty()) throw new IllegalArgumentException("请输入服务端地址");
        boolean implicit = !address.startsWith("http://") && !address.startsWith("https://");
        if (implicit) {
            address = "http://" + address;
        }
        final URI uri;
        try {
            uri = URI.create(address);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("服务端地址格式不正确");
        }
        if (uri.getScheme() == null || uri.getHost() == null || uri.getUserInfo() != null) {
            throw new IllegalArgumentException("服务端地址格式不正确");
        }
        String host = uri.getHost();
        boolean ipv4 = host.matches("\\d{1,3}(?:\\.\\d{1,3}){3}");
        boolean local = "localhost".equalsIgnoreCase(host) || "[::1]".equals(host)
            || host.matches("(?:127|10)\\.\\d+\\.\\d+\\.\\d+")
            || host.matches("(?:192\\.168|172\\.(?:1[6-9]|2\\d|3[01]))\\.\\d+\\.\\d+");
        if (!local && !ipv4 && !implicit && "http".equals(uri.getScheme())) {
            throw new IllegalArgumentException("公网域名服务器请使用 HTTPS 地址");
        }
        String scheme = implicit ? ((local || ipv4) ? "http" : "https") : uri.getScheme();
        String normalized = scheme + "://" + host
            + (uri.getPort() > 0 ? ":" + uri.getPort() : "");
        String path = uri.getPath();
        if (path != null && !path.isEmpty() && !"/".equals(path)) {
            normalized += path;
        }
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }
}
