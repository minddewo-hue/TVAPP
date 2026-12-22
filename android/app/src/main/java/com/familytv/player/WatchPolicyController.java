package com.familytv.player;

import android.content.SharedPreferences;
import java.util.Calendar;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Enforces healthy viewing policies without any daily total watch-time cap:
 * 1) 30-minute continuous viewing {@link EyeBreakDialog} (90s rest), resetting after >= 10 minutes
 *    of pause or idle on {@link KidsHome}.
 * 2) Accurate watch-time delta accounting (advancing {@code lastWatchAt} only when video playback
 *    position actually advances, capped at 2000ms per tick so stalls/pauses are never counted).
 * 3) Allowed viewing schedule windows ({@code schedule} from {@code GET /api/playlist}), persisted
 *    locally so schedule windows and bedtime blocks are enforced even when offline.
 */
final class WatchPolicyController {
    static final long EYE_BREAK_INTERVAL_MS = 30L * 60L * 1000L;
    static final long IDLE_RESET_THRESHOLD_MS = 10L * 60L * 1000L;
    static final long MAX_SINGLE_TICK_DELTA_MS = 2000L;

    private static final String PREF_SCHEDULE_JSON = "cached_schedule_json";
    private static final String PREF_LAST_BLOCKED = "cached_schedule_blocked";
    private static final String PREF_LAST_REASON = "cached_schedule_reason";
    private static final String PREF_LAST_NEXT_AT = "cached_schedule_next_at";

    static final class ScheduleDecision {
        final boolean blocked;
        final String reason;
        final long nextAllowedAt;

        ScheduleDecision(boolean blocked, String reason, long nextAllowedAt) {
            this.blocked = blocked;
            this.reason = reason == null ? "" : reason;
            this.nextAllowedAt = nextAllowedAt;
        }
    }

    static final class TickResult {
        final long addedWatchMs;
        final boolean triggerEyeBreak;

        TickResult(long addedWatchMs, boolean triggerEyeBreak) {
            this.addedWatchMs = addedWatchMs;
            this.triggerEyeBreak = triggerEyeBreak;
        }
    }

    private final SharedPreferences prefs;
    private long continuousWatchMs;
    private long lastWatchAtElapsed;
    private int lastPositionMs = -1;
    private long idleSinceElapsed;
    private volatile boolean eyeBreakActive;
    private volatile boolean scheduleBlocked;
    private String scheduleBlockReason = "";
    private long scheduleNextAllowedAt;

    WatchPolicyController(SharedPreferences prefs) {
        this.prefs = prefs;
    }

    long continuousWatchMs() {
        return continuousWatchMs;
    }

    void restoreContinuousWatchMs(long value) {
        this.continuousWatchMs = Math.max(0L, value);
    }

    boolean isEyeBreakActive() {
        return eyeBreakActive;
    }

    void setEyeBreakActive(boolean active) {
        this.eyeBreakActive = active;
        if (active) {
            lastWatchAtElapsed = 0;
        }
    }

    boolean isScheduleBlocked() {
        return scheduleBlocked;
    }

    String scheduleBlockReason() {
        return scheduleBlockReason;
    }

    long scheduleNextAllowedAt() {
        return scheduleNextAllowedAt;
    }

    boolean isPlaybackBlocked() {
        return eyeBreakActive || scheduleBlocked;
    }

    void onPausedOrIdle(long nowElapsed) {
        lastWatchAtElapsed = 0;
        lastPositionMs = -1;
        if (idleSinceElapsed <= 0 && nowElapsed > 0) {
            idleSinceElapsed = nowElapsed;
        }
    }

    void onPlaybackResumed(long nowElapsed) {
        if (idleSinceElapsed > 0 && nowElapsed - idleSinceElapsed >= IDLE_RESET_THRESHOLD_MS) {
            continuousWatchMs = 0L;
        }
        idleSinceElapsed = 0;
        lastWatchAtElapsed = 0;
        lastPositionMs = -1;
    }

    TickResult onPlaybackTick(long nowElapsed, int positionMs, boolean activelyPlaying) {
        if (!activelyPlaying || eyeBreakActive || scheduleBlocked || positionMs < 0) {
            onPausedOrIdle(nowElapsed);
            return new TickResult(0L, false);
        }
        if (idleSinceElapsed > 0) {
            if (nowElapsed - idleSinceElapsed >= IDLE_RESET_THRESHOLD_MS) {
                continuousWatchMs = 0L;
            }
            idleSinceElapsed = 0;
        }
        if (lastWatchAtElapsed <= 0 || lastPositionMs < 0) {
            lastWatchAtElapsed = nowElapsed;
            lastPositionMs = positionMs;
            return new TickResult(0L, false);
        }
        if (positionMs == lastPositionMs) {
            // Do not advance lastWatchAtElapsed yet so intermediate 250ms polls between
            // 500ms decoder position updates never undercount watch time. If stalled for
            // a long time (> 4s), clamp lastWatchAtElapsed so a buffering stall isn't counted.
            if (nowElapsed - lastWatchAtElapsed > 4000L) {
                lastWatchAtElapsed = nowElapsed;
            }
            return new TickResult(0L, false);
        }
        long rawDelta = nowElapsed - lastWatchAtElapsed;
        lastWatchAtElapsed = nowElapsed;
        lastPositionMs = positionMs;
        if (rawDelta <= 0) {
            return new TickResult(0L, false);
        }
        long counted = Math.min(MAX_SINGLE_TICK_DELTA_MS, rawDelta);
        continuousWatchMs += counted;
        boolean fireEyeBreak = false;
        if (continuousWatchMs >= EYE_BREAK_INTERVAL_MS) {
            continuousWatchMs = 0L;
            fireEyeBreak = true;
        }
        return new TickResult(counted, fireEyeBreak);
    }

    void applyServerPlaylistPolicy(ServerApi.PlaylistData data) {
        if (data == null) return;
        boolean nonDailyBlock = data.blocked && !"daily_limit".equals(data.blockReason);
        this.scheduleBlocked = nonDailyBlock;
        this.scheduleBlockReason = nonDailyBlock ? data.blockReason : "";
        this.scheduleNextAllowedAt = nonDailyBlock ? data.scheduleNextAllowedAt : 0L;

        if (prefs != null) {
            SharedPreferences.Editor editor = prefs.edit();
            if (data.scheduleJson != null) {
                editor.putString(PREF_SCHEDULE_JSON, data.scheduleJson.toString());
            }
            if (!"pairing".equals(data.blockReason)) {
                editor.putBoolean(PREF_LAST_BLOCKED, nonDailyBlock);
                editor.putString(PREF_LAST_REASON, this.scheduleBlockReason);
                editor.putLong(PREF_LAST_NEXT_AT, this.scheduleNextAllowedAt);
            }
            editor.apply();
        }
    }

    ScheduleDecision evaluateOfflineSchedule(long nowEpochMs) {
        JSONObject schedule = null;
        if (prefs != null) {
            String raw = prefs.getString(PREF_SCHEDULE_JSON, "");
            if (raw != null && !raw.isEmpty()) {
                try {
                    schedule = new JSONObject(raw);
                } catch (JSONException ignored) {
                }
            }
        }
        ScheduleDecision evaluated = evaluateScheduleJson(schedule, nowEpochMs);
        if (evaluated != null) {
            this.scheduleBlocked = evaluated.blocked;
            this.scheduleBlockReason = evaluated.reason;
            this.scheduleNextAllowedAt = evaluated.nextAllowedAt;
            return evaluated;
        }
        if (prefs != null && prefs.getBoolean(PREF_LAST_BLOCKED, false)) {
            long nextAt = prefs.getLong(PREF_LAST_NEXT_AT, 0L);
            String reason = prefs.getString(PREF_LAST_REASON, "schedule");
            if (nextAt <= 0 || nowEpochMs < nextAt) {
                this.scheduleBlocked = true;
                this.scheduleBlockReason = reason == null ? "schedule" : reason;
                this.scheduleNextAllowedAt = nextAt;
                return new ScheduleDecision(true, this.scheduleBlockReason, nextAt);
            }
            // Cached block window has expired!
            prefs.edit().putBoolean(PREF_LAST_BLOCKED, false).apply();
        }
        this.scheduleBlocked = false;
        this.scheduleBlockReason = "";
        this.scheduleNextAllowedAt = 0L;
        return new ScheduleDecision(false, "", 0L);
    }

    static ScheduleDecision evaluateScheduleJson(JSONObject schedule, long nowEpochMs) {
        if (schedule == null) return null;
        if (schedule.has("enabled") && !schedule.optBoolean("enabled", true)) {
            return new ScheduleDecision(false, "", 0L);
        }
        if (schedule.optBoolean("advisory", false)) {
            return new ScheduleDecision(false, "", 0L);
        }
        long unlockUntil = Math.max(
            schedule.optLong("unlockedUntil", 0L),
            Math.max(schedule.optLong("overrideUntil", 0L), schedule.optLong("allowUntil", 0L)));
        if (unlockUntil > nowEpochMs) {
            return new ScheduleDecision(false, "", 0L);
        }

        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(nowEpochMs);
        int minuteOfDay = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE);
        int calDow = cal.get(Calendar.DAY_OF_WEEK);
        boolean isWeekend = (calDow == Calendar.SATURDAY || calDow == Calendar.SUNDAY);
        // ISO-style 1=Mon..7=Sun and JS-style 0=Sun..6=Sat
        int jsDow = calDow - 1; // 0=Sun..6=Sat
        int isoDow = jsDow == 0 ? 7 : jsDow; // 1=Mon..7=Sun

        // 1. Check explicit bedtime range if present
        String bedStartStr = schedule.optString("bedtimeStart", "");
        String bedEndStr = schedule.optString("bedtimeEnd", "");
        int bedStart = parseHm(bedStartStr);
        int bedEnd = parseHm(bedEndStr);
        if (bedStart >= 0 && bedEnd >= 0 && bedStart != bedEnd) {
            if (inWindow(minuteOfDay, bedStart, bedEnd)) {
                return new ScheduleDecision(true, "bedtime", computeNextTimestamp(cal, bedEnd));
            }
        }

        // 2. Check windows arrays (windows / allowedWindows / weekdayWindows + weekendWindows)
        JSONArray windows = schedule.optJSONArray("windows");
        if (windows == null) {
            windows = schedule.optJSONArray("allowedWindows");
        }
        if (windows == null) {
            windows = isWeekend
                ? schedule.optJSONArray("weekendWindows")
                : schedule.optJSONArray("weekdayWindows");
        }
        if (windows != null && windows.length() > 0) {
            boolean hasValidWindow = false;
            int nearestStartDiff = Integer.MAX_VALUE;
            int nearestStartMin = -1;
            for (int i = 0; i < windows.length(); i++) {
                JSONObject w = windows.optJSONObject(i);
                if (w == null) continue;
                if (w.has("enabled") && !w.optBoolean("enabled", true)) continue;
                if (!matchesDayFilter(w.optJSONArray("days"), jsDow, isoDow)) continue;
                int start = parseHm(w.optString("start", ""));
                int end = parseHm(w.optString("end", ""));
                if (start < 0 || end < 0 || start == end) continue;
                hasValidWindow = true;
                if (inWindow(minuteOfDay, start, end)) {
                    return new ScheduleDecision(false, "", 0L);
                }
                int diff = (start - minuteOfDay + 1440) % 1440;
                if (diff > 0 && diff < nearestStartDiff) {
                    nearestStartDiff = diff;
                    nearestStartMin = start;
                }
            }
            if (hasValidWindow) {
                long nextAt = nearestStartMin >= 0
                    ? nowEpochMs + nearestStartDiff * 60_000L
                    : schedule.optLong("nextAllowedAt", 0L);
                return new ScheduleDecision(true, "schedule", nextAt);
            }
        }

        // 3. Check simple single start/end window ("start"/"end" or "allowedStart"/"allowedEnd")
        int singleStart = parseHm(schedule.optString("start", schedule.optString("allowedStart", "")));
        int singleEnd = parseHm(schedule.optString("end", schedule.optString("allowedEnd", "")));
        if (singleStart >= 0 && singleEnd >= 0 && singleStart != singleEnd) {
            if (inWindow(minuteOfDay, singleStart, singleEnd)) {
                return new ScheduleDecision(false, "", 0L);
            }
            return new ScheduleDecision(true, "schedule", computeNextTimestamp(cal, singleStart));
        }

        return null;
    }

    private static boolean matchesDayFilter(JSONArray days, int jsDow, int isoDow) {
        if (days == null || days.length() == 0) return true;
        for (int i = 0; i < days.length(); i++) {
            int d = days.optInt(i, -1);
            if (d == jsDow || (d == 7 && isoDow == 7)) {
                return true;
            }
        }
        return false;
    }

    private static boolean inWindow(int minuteOfDay, int startMin, int endMin) {
        if (startMin < endMin) {
            return minuteOfDay >= startMin && minuteOfDay < endMin;
        }
        // Overnight window (e.g. 21:00 -> 07:00)
        return minuteOfDay >= startMin || minuteOfDay < endMin;
    }

    private static long computeNextTimestamp(Calendar nowCal, int targetMinuteOfDay) {
        Calendar target = (Calendar) nowCal.clone();
        target.set(Calendar.HOUR_OF_DAY, targetMinuteOfDay / 60);
        target.set(Calendar.MINUTE, targetMinuteOfDay % 60);
        target.set(Calendar.SECOND, 0);
        target.set(Calendar.MILLISECOND, 0);
        if (target.getTimeInMillis() <= nowCal.getTimeInMillis()) {
            target.add(Calendar.DAY_OF_YEAR, 1);
        }
        return target.getTimeInMillis();
    }

    static int parseHm(String value) {
        if (value == null) return -1;
        String trimmed = value.trim();
        int colon = trimmed.indexOf(':');
        if (colon <= 0 || colon >= trimmed.length() - 1) return -1;
        try {
            int h = Integer.parseInt(trimmed.substring(0, colon).trim());
            int m = Integer.parseInt(trimmed.substring(colon + 1).trim());
            if (h == 24 && m == 0) return 1440;
            if (h < 0 || h > 23 || m < 0 || m > 59) return -1;
            return h * 60 + m;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }
}
