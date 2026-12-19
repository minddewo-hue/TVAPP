// Generate the small offline icon subset from the installed Lucide package.
const fs = require('node:fs');
const icons = require('../build/node_modules/lucide');
const license = fs.readFileSync('build/node_modules/lucide/LICENSE','utf8');
const names = 'House Clapperboard SlidersHorizontal UserRound TvMinimalPlay Pause TimerReset ChevronRight Play Check Ban X Settings RemoteControl LogOut Trash2'.split(' ');
const subset = Object.fromEntries(names.map(name=>[name,icons[name] || icons.Tv]));
fs.writeFileSync('server/public/icons.js',`/* ${license} */\nconst icons = ${JSON.stringify(subset)};\n`);
