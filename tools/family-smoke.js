'use strict';
const fs = require('node:fs');
const path = require('node:path');
const { spawn, execFileSync } = require('node:child_process');
const { once } = require('node:events');
const assert = require('node:assert/strict');
const sleep = require('node:timers/promises').setTimeout;

fs.mkdirSync(path.resolve('build'), { recursive: true });
const data = fs.mkdtempSync(path.resolve('build/family-test-'));
const token = require('node:crypto').randomUUID();
const port = Number(process.env.SMOKE_PORT) || 18787;
const base = 'http://127.0.0.1:' + port;
const device = process.argv[2];
const adb = (...args) => execFileSync('adb', ['-s', device, ...args], { maxBuffer: 16000000 });
const pkg = 'com.familytv.player.test';
const put = (name, value) => fs.writeFileSync(path.join(data, name + '.json'), JSON.stringify(value));
put('config', {
  mediaAutoSync: false,
  autoSearch: [{ keyword: 'test', lastRun: Date.now() }]
});
put('smart', { autoRecommend: false });
const media = path.join(data, 'media');
fs.mkdirSync(media);
execFileSync('ffmpeg', [
  '-loglevel', 'error', '-f', 'lavfi', '-i', 'testsrc2=size=320x180:rate=5',
  '-t', '6', '-c:v', 'libx264', '-preset', 'ultrafast', path.join(media, 'sample.mp4')
]);
const items = [{
  id: 'local-0123456789abcdef',
  mediaKind: 'local',
  path: 'sample.mp4',
  title: '科学实验',
  duration: 180,
  ext: 'mp4',
  mimeType: 'video/mp4'
}];
put('playlist', items);
const candidate = { id: '12345678910', title: '太空探索 第3集', duration: 600, author: '测试作者', authorId: '42' };
put('reviews', {
  [candidate.id]: {
    id: candidate.id,
    status: 'unavailable',
    updatedAt: Date.now(),
    item: candidate,
    verdict: { decision: 'review', reason: '待家长复核' }
  }
});

const server = spawn(process.execPath, ['server/server.js'], {
  stdio: 'inherit',
  env: {
    ...process.env,
    NO_DOTENV: '1',
    PORT: String(port),
    DATA_DIR: data,
    MEDIA_DIR: media,
    CACHE_DIR: path.join(data, 'cache'),
    ADMIN_TOKEN: token,
    PUBLIC_MODE: '0',
    LLM_API_KEY: '',
    CHROME_PORT: '19253',
    CHROME_PROFILE_DIR: path.join(data, 'chrome')
  }
});

const tv = { 'X-Device-Id': 'preview-1234' };
const admin = { 'X-Admin-Token': token };

async function api(route, body, headers = tv) {
  const response = await fetch(base + '/api/' + route, {
    headers: { 'Content-Type': 'application/json', ...headers },
    method: body ? 'POST' : 'GET',
    body: body ? JSON.stringify(body) : undefined
  });
  const result = await response.json();
  assert.ok(response.ok, JSON.stringify(result));
  return result;
}

function shot(name) {
  const png = adb('exec-out', 'screencap', '-p');
  execFileSync('ffmpeg', ['-loglevel', 'error', '-y', '-i', '-', '-vf', 'scale=960:-2', `build/${name}.png`], { input: png });
}
const keys = code => adb('shell', 'input', 'keyevent', String(code));
const launch = () => adb('shell', 'am', 'start', '-S', '-n', pkg + '/com.familytv.player.PlayerActivity', '--ez', 'smoke', 'true', '--es', 'run', path.basename(data));
const ui = () => adb('exec-out', 'uiautomator', 'dump', '/dev/tty').toString();

async function waitForHome(step) {
  for (let i = 0; i < 5; i++) {
    await sleep(900);
    if (ui().includes('小小放映室')) return console.log(step, 'ok');
  }
  shot('failed');
  assert.fail(step);
}

async function main() {
  for (let i = 0; i < 40; i++) {
    if (await fetch(base + '/api/health').catch(() => null)) break;
    await sleep(200);
  }
  const list = await api('playlist');
  assert.deepEqual(list.playback, { autoPlayNext: true, postWatchQuiz: true });
  assert.equal(list.dailyGoalMinutes, 0);
  assert.equal(list.exhausted, false);

  const other = await api('playlist', undefined, { 'X-Device-Id': 'second-tv-1234' });
  assert.deepEqual(other.items.map(i => i.id), list.items.map(i => i.id));
  assert.equal((await fetch(base + '/api/smart/review', { headers: admin })).status, 404);
  const id = list.items[0].id;
  const pending = async () => (await api('catalog', undefined, admin)).items.find(i => i.id === candidate.id);
  const approve = async () => api('catalog', { id: candidate.id, action: 'approve', reviewKey: (await pending()).reviewKey }, admin);
  assert.ok((await pending()).pending);
  await api('catalog', { id: candidate.id, action: 'block' }, admin);
  assert.equal((await pending()).choice, 'block');
  await api('catalog', { id: candidate.id, action: 'reset' }, admin);
  assert.ok((await pending()).pending);
  assert.equal((await fetch(base + '/api/catalog', { method: 'POST', headers: tv })).status, 401);
  assert.equal((await fetch(base + '/api/subscriptions', { method: 'POST', headers: tv })).status, 401);
  await approve();
  assert.ok((await api('playlist')).items.some(i => i.id === candidate.id));
  await api('catalog', { id: candidate.id, action: 'reset' }, admin);
  assert.ok((await pending()).pending);
  for (const route of ['prepare', 'video']) {
    assert.equal((await fetch(`${base}/api/${route}/${candidate.id}`, { headers: tv })).status, 403);
  }
  await approve();
  const profile = (await api('catalog', undefined, admin)).profile;
  await api('smart/config', { profile: { interests: ['新兴趣'] } }, admin);
  assert.ok((await pending()).pending);
  await api('smart/config', { profile: { interests: profile.interests } }, admin);
  await api('catalog', { id: candidate.id, action: 'reset' }, admin);
  await api('feedback', { id, value: 'like' });
  assert.equal((await api('playlist')).items.find(i => i.id === id).feedback, 'like');
  await api('feedback', { id, value: 'clear' });
  assert.equal((await api('playlist')).items.find(i => i.id === id).feedback, '');
  await api('catalog', { id, action: 'block' }, admin);
  assert.ok(!(await api('playlist')).items.some(i => i.id === id));
  assert.equal((await fetch(`${base}/api/prepare/${id}`, { headers: tv })).status, 403);
  await api('catalog', { id, action: 'reset' }, admin);
  assert.ok((await fetch(base + list.items[0].cover)).ok);

  if (device) {
    adb('install', '-r', '-t', 'build/family-tv-phone.apk');
    keys(224);
    adb('shell', 'wm', 'dismiss-keyguard');
    adb('reverse', `tcp:${port}`, `tcp:${port}`);
    launch();
    await sleep(3200);
    shot('home');
    assert.match(ui(), /小小放映室/);
    const bounds = ui().match(/bounds="\[\d+,0\]\[(\d+),(\d+)\]"/);
    assert.ok(bounds);
    if (bounds) {
      adb('shell', 'input', 'tap', String(Math.floor(bounds[1] / 2)), String(Math.floor(bounds[2] / 3)));
      await sleep(2200);
      keys(4);
      await sleep(600);
      await waitForHome('touch back');
    }
    keys(20);
    keys(19);
    await sleep(350);
    keys(23);
    await sleep(3600);
    keys(23);
    await sleep(600);
    shot('pause');
    assert.match(ui(), /已暂停/);
    keys(4);
    await sleep(700);
    assert.match(ui(), /小小放映室/);
  }

  // Record watch progress: daily watch limit is completely removed, so playback remains open
  const progress = {
    id,
    position: 61000,
    duration: 180000,
    watchMs: 60000,
    limitStop: true,
    eventId: require('node:crypto').randomUUID()
  };
  await api('progress', progress);
  await api('progress', progress);
  const report = await api('weekly', undefined, admin);
  assert.equal(report.days.length, 7);
  assert.equal(report.days.at(-1).stops, 1);
  assert.ok(report.days.at(-1).ms < 120000);

  const afterWatch = await api('playlist');
  assert.equal(afterWatch.blocked, false);
  assert.equal(afterWatch.exhausted, false);
  assert.equal(afterWatch.dailyGoalMinutes, 0);
  assert.equal(afterWatch.todayWatchMs, 60000);
  assert.ok(afterWatch.items.length >= 1);
  assert.equal((await fetch(`${base}/api/prepare/${id}`, { headers: tv })).status, 200);

  // Dinner digest reflects today's watched item
  const digestRes = await api('growth/digest?deviceId=preview-1234', undefined, admin);
  assert.ok(digestRes.digest.dinnerTopics.some(t => t.prompt.includes('科学实验')));

  // Positive habit reward awards +2 Explorer Stars
  const rewardRes = await api('growth/reward', { deviceId: 'preview-1234', label: '户外运动' }, admin);
  assert.equal(rewardRes.starsAwarded, 2);
  assert.equal(rewardRes.passport.totalStars, 2);

  // Partial playback config toggle
  await api('config', { playback: { autoPlayNext: false } }, admin);
  assert.deepEqual((await api('playlist')).playback, { autoPlayNext: false, postWatchQuiz: true });
  await api('config', { playback: { autoPlayNext: true, postWatchQuiz: true } }, admin);

  if (process.env.PARENT_TEST) await require('./parent-smoke')(base, token);

  const headers = { ...tv, 'X-Device-Key': require('node:crypto').randomUUID() };
  await api('pairing', { required: true }, admin);
  if (device) {
    await sleep(2500);
    const code = ui().match(/等待家长配对\s+([a-f0-9]{6})/);
    assert.ok(code);
    const actual = (await api('catalog', undefined, admin)).pairing.pending.find(p => p.code === code[1]);
    assert.ok(actual);
    await api('pairing', actual, admin);
    await waitForHome('pairing');
  }
  assert.equal((await api('playlist', undefined, headers)).blockReason, 'pairing');
  const pairingRequest = (await api('catalog', undefined, admin)).pairing.pending.find(p => p.id === tv['X-Device-Id']);
  await api('pairing', pairingRequest, admin);
  assert.equal((await api('playlist', undefined, headers)).blocked, false);
  assert.equal((await api('playlist')).blockReason, 'pairing');
  assert.equal((await fetch(`${base}/api/video/${id}`, { headers: tv })).status, 403);
  await api('pairing', { id: pairingRequest.id, remove: true }, admin);
  assert.equal((await api('playlist', undefined, headers)).blockReason, 'pairing');
  console.log('family-smoke: ok');
}

main().finally(async () => {
  if (device) adb('shell', 'am', 'force-stop', pkg);
  if (server.exitCode === null) {
    const exited = once(server, 'exit');
    server.kill();
    await exited;
  }
  fs.rmSync(data, { recursive: true, force: true });
});
