'use strict';

const DEFAULT_SCHEDULE = {
  enabled: false,
  weekdayStart: '17:00',
  weekdayEnd: '20:30',
  weekendStart: '08:00',
  weekendEnd: '20:30',
  bedtime: '21:00',
  hardStop: true,
  unlockedUntil: 0
};

const CLOCK_RE = /^([01]\d|2[0-3]):([0-5]\d)$/;

function parseClock(value, fallback) {
  const match = CLOCK_RE.exec(String(value == null ? '' : value).trim());
  if (!match) return fallback;
  return Number(match[1]) * 60 + Number(match[2]);
}

function formatClock(minutes) {
  const value = Math.max(0, Math.min(24 * 60 - 1, Math.round(minutes)));
  return `${String(Math.floor(value / 60)).padStart(2, '0')}:`
    + `${String(value % 60).padStart(2, '0')}`;
}

function defaultSchedule() {
  return { ...DEFAULT_SCHEDULE };
}

function normalizeSchedule(raw) {
  const source = raw && typeof raw === 'object' ? raw : {};
  let weekdayStart = parseClock(source.weekdayStart, 17 * 60);
  let weekdayEnd = parseClock(source.weekdayEnd, 20 * 60 + 30);
  let weekendStart = parseClock(source.weekendStart, 8 * 60);
  let weekendEnd = parseClock(source.weekendEnd, 20 * 60 + 30);
  let bedtime = parseClock(source.bedtime, 21 * 60);
  if (weekdayEnd <= weekdayStart) {
    weekdayEnd = Math.min(24 * 60 - 1, weekdayStart + 60);
  }
  if (weekendEnd <= weekendStart) {
    weekendEnd = Math.min(24 * 60 - 1, weekendStart + 60);
  }
  if (bedtime <= Math.max(weekdayStart, weekendStart)) {
    bedtime = 21 * 60;
  }
  return {
    enabled: source.enabled === undefined
      ? DEFAULT_SCHEDULE.enabled : Boolean(source.enabled),
    weekdayStart: formatClock(weekdayStart),
    weekdayEnd: formatClock(weekdayEnd),
    weekendStart: formatClock(weekendStart),
    weekendEnd: formatClock(weekendEnd),
    bedtime: formatClock(bedtime),
    hardStop: source.hardStop === undefined
      ? DEFAULT_SCHEDULE.hardStop : Boolean(source.hardStop),
    unlockedUntil: Math.max(0, Math.round(Number(source.unlockedUntil) || 0))
  };
}

function toDate(now) {
  if (now instanceof Date) return now;
  const value = Number(now);
  return new Date(Number.isFinite(value) ? value : Date.now());
}

function scheduleState(schedule, now = new Date()) {
  const normalized = normalizeSchedule(schedule);
  const at = toDate(now);
  const unlockedUntil = Number(normalized.unlockedUntil) || 0;
  if (unlockedUntil > at.getTime()) {
    return {
      allowed: true,
      blocked: false,
      advisory: false,
      reason: 'unlocked',
      unlockedUntil
    };
  }
  if (!normalized.enabled) {
    return {
      allowed: true,
      blocked: false,
      advisory: false,
      reason: 'disabled',
      unlockedUntil: 0
    };
  }
  const weekend = at.getDay() === 0 || at.getDay() === 6;
  const start = parseClock(
    weekend ? normalized.weekendStart : normalized.weekdayStart, 0);
  const end = parseClock(
    weekend ? normalized.weekendEnd : normalized.weekdayEnd, 0);
  const bedtime = parseClock(normalized.bedtime, 24 * 60);
  const minutes = at.getHours() * 60 + at.getMinutes();
  const effectiveEnd = Math.min(end, bedtime);
  if (minutes >= start && minutes < effectiveEnd) {
    return {
      allowed: true,
      blocked: false,
      advisory: false,
      reason: 'within',
      unlockedUntil: 0
    };
  }
  const blocked = Boolean(normalized.hardStop);
  return {
    allowed: !blocked,
    blocked,
    advisory: !blocked,
    reason: minutes >= bedtime ? 'bedtime' : 'outside_schedule',
    unlockedUntil: 0
  };
}

function nextAllowedAt(schedule, now = new Date()) {
  const normalized = normalizeSchedule(schedule);
  if (!normalized.enabled) return 0;
  const at = toDate(now);
  for (let offset = 0; offset < 8; offset += 1) {
    const day = new Date(at);
    day.setDate(day.getDate() + offset);
    day.setSeconds(0, 0);
    const weekend = day.getDay() === 0 || day.getDay() === 6;
    const start = parseClock(
      weekend ? normalized.weekendStart : normalized.weekdayStart, 0);
    const end = parseClock(
      weekend ? normalized.weekendEnd : normalized.weekdayEnd, 0);
    const bedtime = parseClock(normalized.bedtime, 24 * 60);
    if (Math.min(end, bedtime) <= start) continue;
    day.setHours(Math.floor(start / 60), start % 60, 0, 0);
    if (day.getTime() > at.getTime()) return day.getTime();
  }
  return 0;
}

function scheduleInfo(schedule, now = new Date()) {
  const normalized = normalizeSchedule(schedule);
  const state = scheduleState(normalized, now);
  return {
    ...normalized,
    allowed: state.allowed,
    blocked: state.blocked,
    advisory: Boolean(state.advisory),
    reason: state.reason,
    nextAllowedAt: state.allowed ? 0 : nextAllowedAt(normalized, now)
  };
}

module.exports = {
  defaultSchedule,
  normalizeSchedule,
  scheduleState,
  scheduleInfo,
  nextAllowedAt,
  parseClock,
  formatClock
};
