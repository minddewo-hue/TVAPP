'use strict';

function allowance(config, watch, profile, child, date) {
  let todayMs = 0;
  for (const [device, history] of Object.entries(watch || {})) {
    if (typeof profile === 'function' && profile(device) === child) {
      todayMs += Number(history?.days?.[date]?.ms) || 0;
    }
  }
  return {
    todayWatchMs: todayMs,
    dailyGoalMinutes: 0,
    dailyGoalPause: false,
    exhausted: false
  };
}

module.exports = { allowance };
