package com.familytv.player;

import android.os.Build;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class ServerApi {
    private static final String ITEM_ID_PATTERN =
        "[0-9]{8,25}|local-[0-9a-f]{16}|link-[0-9a-f]{16}";
    private static final MediaType JSON_MEDIA_TYPE =
        MediaType.get("application/json; charset=utf-8");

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
        int seriesTotal;
        int seriesWatched;
        boolean featured;

        PlaylistItem(String id, String title, String cover, String keyword,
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
            if (json == null) return null;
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
            item.seriesKey = json.optString("seriesKey", "");
            item.author = json.optString("author", "");
            item.completedAt = json.optLong("completedAt");
            item.provider = json.optString("provider", item.source);
            item.featured = json.optBoolean("featured");
            item.topic = json.optString("topic", "更多发现");
            item.feedback = json.optString("feedback", "");
            item.episode = json.optInt("episode");
            item.seriesTotal = json.optInt("seriesTotal");
            item.seriesWatched = json.optInt("seriesWatched");
            return item;
        }

        boolean recommended() {
            return "recommend".equals(source);
        }

        String withProvider(String text) {
            String name;
            switch (provider == null ? "" : provider) {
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
        final boolean blocked;
        final boolean emptyLibrary;
        final String blockReason;
        final boolean scheduleAdvisory;
        final long scheduleNextAllowedAt;
        final JSONObject scheduleJson;
        final Boolean serverAutoPlayNext;
        final Boolean serverPostWatchQuiz;
        final String batchId;

        PlaylistData(List<PlaylistItem> items, List<String> defaultKeywords, long todayWatchMs,
                boolean blocked, String blockReason, boolean scheduleAdvisory,
                long scheduleNextAllowedAt, boolean emptyLibrary, JSONObject scheduleJson,
                Boolean serverAutoPlayNext, Boolean serverPostWatchQuiz, String batchId) {
            this.items = items;
            this.defaultKeywords = defaultKeywords;
            this.todayWatchMs = todayWatchMs;
            this.blocked = blocked;
            this.blockReason = blockReason == null ? "" : blockReason;
            this.scheduleAdvisory = scheduleAdvisory;
            this.scheduleNextAllowedAt = scheduleNextAllowedAt;
            this.emptyLibrary = emptyLibrary;
            this.scheduleJson = scheduleJson;
            this.serverAutoPlayNext = serverAutoPlayNext;
            this.serverPostWatchQuiz = serverPostWatchQuiz;
            this.batchId = batchId == null ? "" : batchId;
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
        final long[] days;
        final List<ReportItem> items;

        WatchReport(long todayMs, long totalMs, long[] days, List<ReportItem> items) {
            this.todayMs = todayMs;
            this.totalMs = totalMs;
            this.days = days;
            this.items = items;
        }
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

    static final class PrepareCall {
        private volatile Call call;
        private volatile boolean cancelled;

        void attach(Call next) {
            this.call = next;
            if (cancelled && next != null) {
                next.cancel();
            }
        }

        void clear(Call expected) {
            if (this.call == expected) {
                this.call = null;
            }
        }

        void cancel() {
            cancelled = true;
            Call current = call;
            if (current != null) {
                current.cancel();
            }
        }

        boolean isCancelled() {
            return cancelled;
        }
    }

    private final String base;
    private final String deviceId;
    final String deviceKey;
    private final OkHttpClient client;
    private volatile Call eventCall;

    ServerApi(String address, String deviceId, String deviceKey) {
        this.base = normalize(address);
        this.deviceId = deviceId == null ? "" : deviceId.trim();
        this.deviceKey = deviceKey == null ? "" : deviceKey.trim();
        this.client = HttpClients.apiClient();
    }

    String base() {
        return base;
    }

    String deviceId() {
        return deviceId;
    }

    String videoUrl(String id) {
        if (!isItemId(id)) {
            throw new IllegalArgumentException("Invalid video ID");
        }
        return base + "/api/video/" + id;
    }

    Status status() throws IOException {
        JSONObject json = request("GET", "/api/status", null, 20000, null);
        return new Status(
            json.optBoolean("loggedIn", false),
            json.optBoolean("chrome", false),
            json.optInt("playlistCount", 0),
            json.optString("serverUrl", ""));
    }

    SmartStatus smartStatus() throws IOException {
        JSONObject json = request("GET", "/api/smart/status", null, 15000, null);
        return new SmartStatus(
            json.optBoolean("enabled", false),
            json.optBoolean("autoRecommend", false),
            json.optBoolean("degraded", false),
            json.optInt("pendingReviews", 0),
            json.optInt("recommendationsToday", 0),
            json.optString("lastRecommendation", ""));
    }

    static PlaylistData parsePlaylistJson(JSONObject json) {
        JSONObject schedule = json.optJSONObject("schedule");
        JSONObject playback = json.optJSONObject("playback");
        Boolean autoPlayNext = (playback != null && playback.has("autoPlayNext") && !playback.isNull("autoPlayNext"))
            ? playback.optBoolean("autoPlayNext")
            : null;
        Boolean postWatchQuiz = (playback != null && playback.has("postWatchQuiz") && !playback.isNull("postWatchQuiz"))
            ? playback.optBoolean("postWatchQuiz")
            : null;
        return new PlaylistData(
            parseItems(json.optJSONArray("items")),
            parseStrings(json.optJSONArray("defaultKeywords")),
            json.optLong("todayWatchMs", 0),
            json.optBoolean("blocked", false),
            json.optString("blockReason", ""),
            schedule != null && schedule.optBoolean("advisory", false),
            schedule != null ? schedule.optLong("nextAllowedAt", 0) : 0,
            json.optBoolean("emptyLibrary", false),
            schedule,
            autoPlayNext,
            postWatchQuiz,
            json.optString("batchId", ""));
    }

    PlaylistData playlist() throws IOException {
        JSONObject json = request("GET", "/api/playlist", null, 15000, null);
        return parsePlaylistJson(json);
    }

    PlaylistSyncResult syncPlaylist(String ifNoneMatch) throws IOException {
        Request.Builder req = baseRequest("/api/playlist").get();
        if (ifNoneMatch != null && !ifNoneMatch.isEmpty()) {
            req.header("If-None-Match", ifNoneMatch);
        }
        OkHttpClient callClient = clientWithReadTimeout(15000);
        try (Response response = callClient.newCall(req.build()).execute()) {
            int status = response.code();
            String etag = response.header("ETag");
            if (status == 304) {
                return new PlaylistSyncResult(true, null, null, etag != null ? etag : ifNoneMatch);
            }
            JSONObject json = readJsonResponse(response);
            return new PlaylistSyncResult(false, parsePlaylistJson(json), json, etag);
        }
    }

    WatchReport report() throws IOException {
        JSONObject json = request("GET", "/api/report", null, 15000, null);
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
        return new WatchReport(
            json.optLong("todayMs", 0),
            json.optLong("totalMs", 0),
            days,
            items);
    }

    String subtitle(String id) throws IOException {
        requireVideoId(id);
        JSONObject json = request("GET", "/api/subtitle/" + id, null, 15000, null);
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
        int timeout = direct ? 75000 : 10000;
        String path = "/api/prepare/" + id
            + (direct ? (cache ? "?direct=1&cache=1" : "?direct=1") : "");
        JSONObject json = request("GET", path, null, timeout, call);
        if (call != null && call.isCancelled()) {
            throw new IOException("Prepare cancelled");
        }
        String address = json.optString("directUrl", "");
        if (address.isEmpty()) return videoUrl(id);
        URL url = new URL(address);
        if (!direct || !"https".equalsIgnoreCase(url.getProtocol()) || url.getHost().isEmpty()
                || url.getUserInfo() != null) {
            throw new IOException("Invalid media address");
        }
        return address;
    }

    void reportProgress(String id, long position, long duration, long watchMs)
            throws IOException {
        reportProgress(id, position, duration, watchMs, false, UUID.randomUUID().toString());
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
        request("POST", "/api/progress", body, 8000, null);
    }

    void feedback(String id, String value) throws IOException {
        requireVideoId(id);
        JSONObject body = new JSONObject();
        try {
            body.put("id", id);
            body.put("value", value);
        } catch (JSONException error) {
            throw new IOException(error);
        }
        request("POST", "/api/feedback", body, 8000, null);
    }

    void reportImpressions(List<String> itemIds, String batchId) throws IOException {
        if (itemIds == null || itemIds.isEmpty()) return;
        JSONArray array = new JSONArray();
        for (String id : itemIds) {
            if (isItemId(id)) array.put(id);
        }
        if (array.length() == 0) return;
        JSONObject body = new JSONObject();
        try {
            body.put("itemIds", array);
            if (batchId != null && !batchId.isEmpty()) body.put("batchId", batchId);
        } catch (JSONException error) {
            throw new IOException(error);
        }
        request("POST", "/api/impressions", body, 6000, null);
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
        request("POST", "/api/playback/event", body, 8000, null);
    }

    RecommendResult recommend(String reason, boolean force) throws IOException {
        JSONObject body = new JSONObject();
        try {
            body.put("reason", reason == null ? "app" : reason);
            body.put("force", force);
        } catch (JSONException error) {
            throw new IOException("Could not build recommendation request", error);
        }
        JSONObject json = request("POST", "/api/smart/recommend", body, 150000, null);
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
        request("POST", "/api/crash-report", body, 15000, null);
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
        request("POST", "/api/tv-state", body, 8000, null);
    }

    void listenEvents(EventListener listener, BooleanSupplier running) throws IOException {
        Request req = baseRequest("/api/events")
            .header("Accept", "text/event-stream")
            .header("Cache-Control", "no-cache")
            .get()
            .build();
        OkHttpClient sseClient = clientWithReadTimeout(90000);
        Call call = sseClient.newCall(req);
        eventCall = call;
        try (Response response = call.execute()) {
            if (!response.isSuccessful()) {
                throw new IOException("Event stream HTTP " + response.code());
            }
            ResponseBody body = response.body();
            if (body == null) {
                throw new IOException("Empty event stream");
            }
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(body.byteStream(), StandardCharsets.UTF_8))) {
                parseSseStream(reader, listener, running);
            }
        } finally {
            if (eventCall == call) {
                eventCall = null;
            }
        }
    }

    static void parseSseStream(BufferedReader reader, EventListener listener,
            BooleanSupplier running) throws IOException {
        String eventType = null;
        StringBuilder dataBuffer = new StringBuilder();
        boolean hasData = false;
        String line;
        while (running.getAsBoolean() && (line = reader.readLine()) != null) {
            if (line.isEmpty()) {
                if (eventType != null || hasData) {
                    dispatchSseEvent(eventType, dataBuffer.toString(), listener);
                }
                eventType = null;
                dataBuffer.setLength(0);
                hasData = false;
                continue;
            }
            if (line.startsWith(":")) {
                continue;
            }
            if (line.startsWith("event:")) {
                eventType = line.substring(6).trim();
            } else if (line.startsWith("data:")) {
                String part = line.substring(5);
                if (part.startsWith(" ")) {
                    part = part.substring(1);
                }
                if (hasData) {
                    dataBuffer.append('\n');
                }
                dataBuffer.append(part);
                hasData = true;
            }
        }
    }

    private static void dispatchSseEvent(String event, String data, EventListener listener) {
        if (listener == null || event == null) return;
        if ("command".equals(event)) {
            if (data == null || data.trim().isEmpty()) return;
            try {
                JSONObject command = new JSONObject(data.trim());
                listener.onCommand(
                    command.optString("action", ""),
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

    void closeEvents() {
        Call call = eventCall;
        if (call != null) {
            call.cancel();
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
        JSONObject json = request("POST", "/api/search", body, 180000, null);
        JSONObject summary = json.optJSONObject("summary");
        return new SearchResult(
            json.optInt("added", 0),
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
        request("POST", "/api/playlist/add", body, 30000, null);
    }

    void remove(String id) throws IOException {
        requireVideoId(id);
        request("DELETE", "/api/playlist/" + id, null, 30000, null);
    }

    boolean requestTime() throws IOException {
        JSONObject json = request("POST", "/api/viewing/request", new JSONObject(), 15000, null);
        return json.optBoolean("ok", false);
    }

    JSONObject fetchPassport() throws IOException {
        JSONObject result = request("GET", "/api/growth/passport", null, 10000, null);
        return result.optJSONObject("passport");
    }

    JSONObject fetchChallenge(String id) throws IOException {
        requireVideoId(id);
        String encoded = URLEncoder.encode(id, "UTF-8");
        JSONObject result = request("GET", "/api/challenges/" + encoded, null, 15000, null);
        return result.optJSONObject("challenge");
    }

    JSONObject answerChallenge(String id, int selectedIndex) throws IOException {
        requireVideoId(id);
        JSONObject body = new JSONObject();
        try {
            body.put("selectedIndex", selectedIndex);
        } catch (JSONException ignored) {
        }
        String encoded = URLEncoder.encode(id, "UTF-8");
        return request("POST", "/api/challenges/" + encoded + "/answer", body, 10000, null);
    }

    private Request.Builder baseRequest(String path) {
        Request.Builder builder = new Request.Builder()
            .url(base + path)
            .header("Accept", "application/json");
        if (!deviceId.isEmpty()) {
            builder.header("X-Device-Id", deviceId);
        }
        if (!deviceKey.isEmpty()) {
            builder.header("X-Device-Key", deviceKey);
        }
        return builder;
    }

    private OkHttpClient clientWithReadTimeout(int readTimeoutMs) {
        if (readTimeoutMs == 30000) {
            return client;
        }
        return client.newBuilder()
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .build();
    }

    private JSONObject request(String method, String path, JSONObject body, int readTimeoutMs,
            PrepareCall prepareCall) throws IOException {
        Request.Builder req = baseRequest(path);
        if ("GET".equals(method)) {
            req.get();
        } else if ("DELETE".equals(method) && body == null) {
            req.delete();
        } else {
            byte[] payload = (body == null ? "{}" : body.toString()).getBytes(StandardCharsets.UTF_8);
            req.method(method, RequestBody.create(payload, JSON_MEDIA_TYPE));
        }
        Call call = clientWithReadTimeout(readTimeoutMs).newCall(req.build());
        if (prepareCall != null) {
            prepareCall.attach(call);
        }
        try (Response response = call.execute()) {
            return readJsonResponse(response);
        } finally {
            if (prepareCall != null) {
                prepareCall.clear(call);
            }
        }
    }

    private static JSONObject readJsonResponse(Response response) throws IOException {
        int status = response.code();
        ResponseBody responseBody = response.body();
        String text = responseBody == null ? "" : readText(responseBody.byteStream());
        if (status < 200 || status >= 300) {
            String message = text;
            String code = "";
            try {
                JSONObject error = new JSONObject(text);
                message = error.optString("message", text);
                code = error.optString("error", "");
            } catch (JSONException ignored) {
            }
            throw new ApiException(status, code, message);
        }
        try {
            return new JSONObject(text);
        } catch (JSONException error) {
            throw new IOException("服务端返回了无效数据");
        }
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
        return normalize(value, BuildConfig.DEFAULT_SERVER_URL);
    }

    static String normalize(String value, String allowedHttpDefault) {
        String address = value == null ? "" : value.trim();
        if (address.isEmpty()) {
            throw new IllegalArgumentException("请输入服务端地址");
        }
        int schemeSep = address.indexOf("://");
        boolean implicit = schemeSep < 0;
        if (!implicit) {
            String prefix = address.substring(0, schemeSep).toLowerCase(Locale.US);
            if (!"http".equals(prefix) && !"https".equals(prefix)) {
                throw new IllegalArgumentException("服务端地址格式不正确");
            }
        } else {
            address = "http://" + address;
        }
        final URI uri;
        try {
            uri = URI.create(address);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("服务端地址格式不正确");
        }
        if (uri.getScheme() == null || uri.getHost() == null || uri.getHost().isEmpty()
                || uri.getUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("服务端地址格式不正确");
        }
        String rawHost = uri.getHost();
        if (looksLikeDottedQuad(rawHost) && parseIpv4Octets(rawHost) == null) {
            throw new IllegalArgumentException("服务端 IP 地址格式不正确");
        }
        boolean lan = isLanOrLocalHost(rawHost);
        String explicitScheme = uri.getScheme().toLowerCase(Locale.US);
        String scheme = implicit ? (lan ? "http" : "https") : explicitScheme;
        if (!lan && "http".equals(scheme) && !matchesAllowedHttpOrigin(uri, allowedHttpDefault)) {
            throw new IllegalArgumentException("公网服务器请使用 HTTPS 地址");
        }
        String normalizedHost = rawHost.toLowerCase(Locale.US);
        StringBuilder normalized = new StringBuilder();
        normalized.append(scheme).append("://").append(normalizedHost);
        if (uri.getPort() > 0) {
            boolean defaultPort = ("http".equals(scheme) && uri.getPort() == 80)
                || ("https".equals(scheme) && uri.getPort() == 443);
            if (!defaultPort) {
                normalized.append(':').append(uri.getPort());
            }
        }
        String path = uri.getPath();
        if (path != null && !path.isEmpty() && !"/".equals(path)) {
            normalized.append(path);
        }
        while (normalized.length() > 0 && normalized.charAt(normalized.length() - 1) == '/') {
            normalized.setLength(normalized.length() - 1);
        }
        return normalized.toString();
    }

    private static boolean matchesAllowedHttpOrigin(URI candidate, String allowedHttpDefault) {
        if (allowedHttpDefault == null || allowedHttpDefault.trim().isEmpty()) {
            return false;
        }
        String trimmed = allowedHttpDefault.trim();
        if (!trimmed.regionMatches(true, 0, "http://", 0, 7)) {
            return false;
        }
        try {
            URI allowed = URI.create(trimmed);
            if (allowed.getHost() == null) return false;
            int leftPort = candidate.getPort() > 0 ? candidate.getPort() : 80;
            int rightPort = allowed.getPort() > 0 ? allowed.getPort() : 80;
            return allowed.getHost().equalsIgnoreCase(candidate.getHost()) && leftPort == rightPort;
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    static boolean isLanOrLocalHost(String rawHost) {
        if (rawHost == null || rawHost.isEmpty()) return false;
        String host = rawHost.toLowerCase(Locale.US);
        if (host.startsWith("[") && host.endsWith("]")) {
            String ipv6 = host.substring(1, host.length() - 1);
            int zone = ipv6.indexOf('%');
            if (zone >= 0) {
                ipv6 = ipv6.substring(0, zone);
            }
            if ("::1".equals(ipv6) || "0:0:0:0:0:0:0:1".equals(ipv6)) {
                return true;
            }
            // Link-local fe80::/10
            if (ipv6.startsWith("fe8") || ipv6.startsWith("fe9")
                    || ipv6.startsWith("fea") || ipv6.startsWith("feb")) {
                return true;
            }
            // Unique Local Address fc00::/7 (fc00..fdff)
            if (ipv6.startsWith("fc") || ipv6.startsWith("fd")) {
                return true;
            }
            return false;
        }
        if ("localhost".equals(host)) {
            return true;
        }
        int[] ipv4 = parseIpv4Octets(host);
        if (ipv4 != null) {
            int a = ipv4[0];
            int b = ipv4[1];
            if (a == 127 || a == 10) return true;
            if (a == 192 && b == 168) return true;
            if (a == 172 && b >= 16 && b <= 31) return true;
            if (a == 169 && b == 254) return true;
            return false;
        }
        if (looksLikeDottedQuad(host)) {
            return false;
        }
        // Single-label LAN hostnames (e.g. "nas", "tvserver") or local mDNS/LAN suffixes
        if (host.indexOf('.') < 0) {
            return true;
        }
        return host.endsWith(".local")
            || host.endsWith(".lan")
            || host.endsWith(".home")
            || host.endsWith(".internal")
            || host.endsWith(".home.arpa");
    }

    private static boolean looksLikeDottedQuad(String host) {
        return host != null && host.matches("\\d+(?:\\.\\d+){3}");
    }

    private static int[] parseIpv4Octets(String host) {
        if (host == null || !host.matches("\\d{1,3}(?:\\.\\d{1,3}){3}")) {
            return null;
        }
        String[] parts = host.split("\\.");
        if (parts.length != 4) return null;
        int[] octets = new int[4];
        for (int i = 0; i < 4; i++) {
            try {
                int v = Integer.parseInt(parts[i]);
                if (v < 0 || v > 255) return null;
                octets[i] = v;
            } catch (NumberFormatException error) {
                return null;
            }
        }
        return octets;
    }
}
