'use strict';

const crypto = require('node:crypto');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { spawn } = require('node:child_process');
const { once } = require('node:events');

const SERVER_PATH = path.resolve(__dirname, '..', 'server.js');

async function startTestServer(options = {}) {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'familytv-test-'));
  const dataDir = path.join(tmpDir, 'data');
  const cacheDir = path.join(tmpDir, 'cache');
  const mediaDir = path.join(tmpDir, 'media');
  const chromeDir = path.join(tmpDir, 'chrome');
  for (const dir of [dataDir, cacheDir, mediaDir, chromeDir]) {
    fs.mkdirSync(dir, { recursive: true });
  }

  if (options.seedFiles && typeof options.seedFiles === 'object') {
    for (const [name, content] of Object.entries(options.seedFiles)) {
      const target = path.join(dataDir, name);
      fs.mkdirSync(path.dirname(target), { recursive: true });
      fs.writeFileSync(
        target,
        typeof content === 'string' ? content : JSON.stringify(content, null, 2),
        'utf8'
      );
    }
  } else {
    fs.writeFileSync(path.join(dataDir, 'config.json'), JSON.stringify({
      mediaAutoSync: false,
      autoSearch: [{ keyword: 'test', intervalMinutes: 360, maxItems: 1, lastRun: Date.now() }],
      ...(options.initialConfig || {})
    }));
    fs.writeFileSync(path.join(dataDir, 'smart.json'), JSON.stringify({
      autoRecommend: false,
      ...(options.initialSmart || {})
    }));
    if (options.initialPlaylist) {
      fs.writeFileSync(path.join(dataDir, 'playlist.json'), JSON.stringify(options.initialPlaylist));
    }
  }

  if (options.mediaFiles && typeof options.mediaFiles === 'object') {
    for (const [rel, buf] of Object.entries(options.mediaFiles)) {
      const full = path.join(mediaDir, rel);
      fs.mkdirSync(path.dirname(full), { recursive: true });
      fs.writeFileSync(full, buf);
    }
  }

  const port = options.port || crypto.randomInt(19100, 29900);
  const chromePort = port + 10000;
  const adminToken = options.adminToken !== undefined
    ? options.adminToken
    : `test-admin-token-${crypto.randomUUID()}`;

  const env = {
    ...process.env,
    NO_DOTENV: '1',
    PORT: String(port),
    CHROME_PORT: String(chromePort),
    DATA_DIR: dataDir,
    CACHE_DIR: cacheDir,
    MEDIA_DIR: mediaDir,
    CHROME_PROFILE_DIR: chromeDir,
    ADMIN_TOKEN: adminToken,
    PUBLIC_MODE: options.publicMode ? '1' : '0',
    LLM_API_KEY: options.llmApiKey || '',
    FAST_LLM_API_KEY: '',
    STRONG_LLM_API_KEY: '',
    ALLOW_PRIVATE_MEDIA_URLS: options.allowPrivateMedia ? '1' : '0',
    ALLOW_LOCAL_LLM: options.allowLocalLlm ? '1' : '0',
    CORS_ORIGINS: options.corsOrigins || '',
    ...(options.env || {})
  };

  const child = spawn(process.execPath, [SERVER_PATH], {
    env,
    stdio: ['ignore', 'pipe', 'pipe']
  });

  let logs = '';
  child.stdout.on('data', chunk => { logs += chunk.toString(); });
  child.stderr.on('data', chunk => { logs += chunk.toString(); });

  const baseUrl = `http://127.0.0.1:${port}`;
  const healthHeaders = options.publicMode ? { 'x-forwarded-proto': 'https' } : {};
  const deadline = Date.now() + 15000;
  let started = false;
  while (Date.now() < deadline) {
    if (child.exitCode !== null) {
      throw new Error(`Server exited early (${child.exitCode}):\n${logs}`);
    }
    try {
      const res = await fetch(`${baseUrl}/api/health`, { headers: healthHeaders });
      if (res.ok) {
        started = true;
        break;
      }
    } catch {}
    await new Promise(r => setTimeout(r, 120));
  }
  if (!started) {
    child.kill();
    throw new Error(`Server failed to start within 15s:\n${logs}`);
  }

  async function stop() {
    if (child.exitCode === null) {
      const exited = once(child, 'exit');
      child.kill('SIGTERM');
      await Promise.race([exited, new Promise(r => setTimeout(r, 3000))]);
      if (child.exitCode === null) child.kill('SIGKILL');
    }
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }

  return {
    port,
    baseUrl,
    adminToken,
    tmpDir,
    dataDir,
    cacheDir,
    mediaDir,
    child,
    getLogs: () => logs,
    stop
  };
}

module.exports = { startTestServer };
