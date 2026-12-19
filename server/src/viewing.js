'use strict';

function allowance(config, watch, profile, child, date) {
  let todayMs = 0;
  for (const [device, history] of Object.entries(watch)) {
    if (profile(device) === child) todayMs += Number(history.days?.[date]?.ms) || 0;
  }
  const bonus = config.extraTime?.[child];
  const minutes = config.dailyGoalMinutes > 0
    ? config.dailyGoalMinutes + (bonus?.date === date ? bonus.minutes : 0) : 0;
  return {
    todayWatchMs: todayMs,
    dailyGoalMinutes: minutes,
    dailyGoalPause: Boolean(config.dailyGoalPause),
    exhausted: Boolean(config.dailyGoalPause && minutes && todayMs >= minutes * 60000)
  };
}

module.exports = { allowance };
