'use strict';

const assert = require('node:assert/strict');
const {
  defaultSchedule,
  normalizeSchedule,
  scheduleState,
  scheduleInfo,
  nextAllowedAt
} = require('../server/src/schedule');

const defaults = normalizeSchedule(defaultSchedule());
assert.equal(defaults.enabled, false);
assert.equal(defaults.weekdayStart, '17:00');
assert.equal(defaults.weekdayEnd, '20:30');
assert.equal(defaults.bedtime, '21:00');

const weekday = {
  enabled: true,
  hardStop: true,
  weekdayStart: '17:00',
  weekdayEnd: '20:30',
  weekendStart: '08:00',
  weekendEnd: '20:30',
  bedtime: '21:00'
};
const tuesdayEvening = new Date(2026, 11, 15, 18, 0);
assert.equal(scheduleState(weekday, tuesdayEvening).allowed, true);
assert.equal(scheduleState(weekday, tuesdayEvening).reason, 'within');

const tuesdayAfternoon = new Date(2026, 11, 15, 15, 0);
assert.equal(scheduleState(weekday, tuesdayAfternoon).blocked, true);
assert.equal(scheduleState(weekday, tuesdayAfternoon).reason, 'outside_schedule');

const tuesdayNight = new Date(2026, 11, 15, 21, 30);
assert.equal(scheduleState(weekday, tuesdayNight).blocked, true);
assert.equal(scheduleState(weekday, tuesdayNight).reason, 'bedtime');

const saturdayMorning = new Date(2026, 11, 19, 9, 0);
assert.equal(scheduleState(weekday, saturdayMorning).allowed, true);

const advisory = { ...weekday, hardStop: false };
const advisoryState = scheduleState(advisory, tuesdayAfternoon);
assert.equal(advisoryState.allowed, true);
assert.equal(advisoryState.blocked, false);
assert.equal(advisoryState.advisory, true);

const unlocked = {
  ...weekday,
  unlockedUntil: tuesdayAfternoon.getTime() + 10 * 60000
};
assert.equal(scheduleState(unlocked, tuesdayAfternoon).allowed, true);
assert.equal(scheduleState(unlocked, tuesdayAfternoon).reason, 'unlocked');

const next = nextAllowedAt(weekday, tuesdayAfternoon);
assert.equal(new Date(next).getHours(), 17);
assert.equal(new Date(next).getMinutes(), 0);

const info = scheduleInfo(weekday, tuesdayNight);
assert.equal(info.blocked, true);
assert.equal(info.reason, 'bedtime');
assert.ok(info.nextAllowedAt > tuesdayNight.getTime());

const broken = normalizeSchedule({
  enabled: true,
  weekdayStart: '20:00',
  weekdayEnd: '19:00',
  bedtime: '18:00',
  hardStop: true
});
assert.equal(broken.weekdayEnd, '21:00');
assert.equal(broken.bedtime, '21:00');

console.log('schedule-smoke: ok');
