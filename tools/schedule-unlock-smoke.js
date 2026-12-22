'use strict';

const assert = require('node:assert/strict');
const { spawn } = require('node:child_process');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');

const SERVER = path.join(__dirname, '..', 'server', 'server.js');
const TOKEN = `smoke-token-${Date.now()}`;
const PORT = 20000 + Math.floor(Math.random() * 20000);
const BASE = `http://127.0.0.1:${PORT}`;
const DEVICE_ID = 'smoke-device-0001';

const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'familytv-unlock-'));
const dirs = {
  DATA_DIR: path.join(tmp, 'data'),
  CACHE_DIR: path.join(tmp, 'cache'),
  MEDIA_DIR: path.join(tmp, 'media'),
  CHROME_PROFILE_DIR: path.join(tmp, 'chrome-profile')
};

// Keep the startup auto-search quiet: a recent lastRun skips the Douyin call.
fs.mkdirSync(dirs.DATA_DIR, { recursive: true });
fs.writeFileSync(path.join(dirs.DATA_DIR, 'config.json'), JSON.stringify({
  autoSearch: [{
    keyword: 'smoke',
    intervalMinutes: 120,
    maxItems: 1,
    lastRun: Date.now()
  }]
}));

async function post(pathname, headers, body) {
  const response = await fetch(BASE + pathname, {
    method: 'POST',
    headers: { 'content-type': 'application/json', ...headers },
    body: JSON.stringify(body || {})
  });
  return { status: response.status, json: await response.json() };
}

async function waitForServer(child) {
  const deadline = Date.now() + 15000;
  while (Date.now() < deadline) {
    if (child.exitCode !== null) {
      throw new Error(`server exited early with code ${child.exitCode}`);
    }
    try {
      const response = await fetch(`${BASE}/api/health`);
      if (response.ok) return;
    } catch (error) {
      // Still starting up.
    }
    await new Promise(resolve => setTimeout(resolve, 200));
  }
  throw new Error('server did not start within 15s');
}

function stopServer(child) {
  return new Promise(resolve => {
    if (child.exitCode !== null) {
      resolve();
      return;
    }
    child.once('exit', resolve);
    child.kill();
  });
}

(async () => {
  const child = spawn(process.execPath, [SERVER], {
    env: {
      ...process.env,
      ...dirs,
      NO_DOTENV: '1',
      PUBLIC_MODE: '0',
      PORT: String(PORT),
      CHROME_PORT: String(PORT + 1),
      ADMIN_TOKEN: TOKEN
    },
    stdio: ['ignore', 'pipe', 'pipe']
  });
  let output = '';
  child.stdout.on('data', chunk => { output += chunk; });
  child.stderr.on('data', chunk => { output += chunk; });

  try {
    await waitForServer(child);
    const before = Date.now();

    const anonymous = await post('/api/schedule/unlock');
    assert.equal(anonymous.status, 401);
    assert.equal(anonymous.json.error, 'unauthorized');

    const malformed = await post('/api/schedule/unlock', { 'x-device-id': 'short' });
    assert.equal(malformed.status, 401);

    // A device ID alone must never unlock the family schedule.
    const device = await post(
      '/api/schedule/unlock', { 'x-device-id': DEVICE_ID }, { minutes: 180 });
    assert.equal(device.status, 401);

    // Admins choose the duration, clamped to 5..180 minutes.
    const admin = await post(
      '/api/schedule/unlock', { 'x-admin-token': TOKEN }, { minutes: 45 });
    assert.equal(admin.status, 200);
    assert.equal(admin.json.minutes, 45);
    assert.ok(admin.json.schedule.unlockedUntil >= before + 45*60000);

    const clamped = await post(
      '/api/schedule/unlock', { 'x-admin-token': TOKEN }, { minutes: 999 });
    assert.equal(clamped.status, 200);
    assert.equal(clamped.json.minutes, 180);

    // The unlock is persisted, so a restart keeps the extended window.
    const configResponse = await fetch(`${BASE}/api/config`, {
      headers: { 'x-admin-token': TOKEN }
    });
    const config = await configResponse.json();
    assert.equal(config.schedule.unlockedUntil, clamped.json.schedule.unlockedUntil);

    console.log('schedule-unlock-smoke: ok');
  } catch (error) {
    console.error(output);
    throw error;
  } finally {
    await stopServer(child);
    fs.rmSync(tmp, { recursive: true, force: true });
  }
})().catch(error => {
  console.error(error);
  process.exit(1);
});
