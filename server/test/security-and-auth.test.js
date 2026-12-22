'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const http = require('node:http');
const { once } = require('node:events');
const { isIpBlocked, assertSafeUrl } = require('../src/security/safe-fetch');
const { sanitizeItem, SmartService } = require('../src/smart');
const seeds = require('../services/content/seeds');
const catalog = require('../src/catalog');
const { startTestServer } = require('./helpers');

test('SSRF validator blocks private/loopback IPs by default and ALWAYS blocks 169.254.169.254', async () => {
  assert.equal(isIpBlocked('127.0.0.1', { allowPrivate: false }), true);
  assert.equal(isIpBlocked('127.0.0.1', { allowPrivate: true }), false);
  assert.equal(isIpBlocked('10.0.0.1', { allowPrivate: false }), true);
  assert.equal(isIpBlocked('172.16.5.4', { allowPrivate: false }), true);
  assert.equal(isIpBlocked('192.168.1.50', { allowPrivate: false }), true);
  assert.equal(isIpBlocked('::1', { allowPrivate: false }), true);
  assert.equal(isIpBlocked('fc00::1', { allowPrivate: false }), true);

  // Cloud metadata & link-local MUST be blocked even when allowPrivate=true!
  assert.equal(isIpBlocked('169.254.169.254', { allowPrivate: false }), true);
  assert.equal(isIpBlocked('169.254.169.254', { allowPrivate: true }), true);
  assert.equal(isIpBlocked('::ffff:169.254.169.254', { allowPrivate: true }), true);
  assert.equal(isIpBlocked('fe80::1', { allowPrivate: true }), true);

  await assert.rejects(() => assertSafeUrl('http://127.0.0.1:8080/video.mp4', { allowPrivate: false }));
  await assert.rejects(() => assertSafeUrl('http://localhost:8080/video.mp4', { allowPrivate: false }));
  await assert.rejects(() => assertSafeUrl('http://169.254.169.254/latest/meta-data/', { allowPrivate: true }));
  await assert.rejects(() => assertSafeUrl('http://metadata.google.internal/computeMetadata/v1/', { allowPrivate: true }));
});

test('Seeds taxonomy aligns 100% with catalog.topics and ITEM_ID_RE blocks path traversal IDs', () => {
  const validTopics = new Set(catalog.topics);
  for (const s of [...seeds.YOUTUBE_SEEDS, ...seeds.BILIBILI_SEEDS]) {
    assert.ok(validTopics.has(s.topic), `Seed ${s.name} has unmapped topic ${s.topic}`);
  }

  assert.equal(sanitizeItem({ id: '../../etc/passwd', title: 'evil' }).id, '');
  assert.equal(sanitizeItem({ id: 'local-0123456789abcdef', title: 'ok' }).id, 'local-0123456789abcdef');
});

test('SmartService blocks env:* secret exfiltration and redacts upstream HTTP error bodies', async () => {
  process.env.SUPER_SECRET_TOKEN = 'top-secret-do-not-leak';
  const mockLlm = http.createServer((req, res) => {
    res.writeHead(500, { 'Content-Type': 'text/plain' });
    res.end('SENSITIVE_UPSTREAM_BODY_LEAK_12345');
  });
  mockLlm.listen(0, '127.0.0.1');
  await once(mockLlm, 'listening');

  const prevAllowLocal = process.env.ALLOW_LOCAL_LLM;
  process.env.ALLOW_LOCAL_LLM = '1';
  try {
    const smart = new SmartService({});
    assert.equal(smart.resolveApiKey('env:SUPER_SECRET_TOKEN'), '');
    assert.equal(smart.resolveApiKey('env:ADMIN_TOKEN'), '');

    process.env.FAST_LLM_API_KEY = 'allowed-fast-key';
    assert.equal(smart.resolveApiKey('env:FAST_LLM_API_KEY'), 'allowed-fast-key');

    smart.config.llm.levels.fast.baseUrl = `http://127.0.0.1:${mockLlm.address().port}/v1`;
    smart.config.llm.levels.fast.apiKey = 'env:FAST_LLM_API_KEY';
    const testRes = await smart.testLlm('fast');
    assert.equal(testRes.ok, false);
    assert.ok(!testRes.message.includes('SENSITIVE_UPSTREAM_BODY_LEAK_12345'));
  } finally {
    delete process.env.SUPER_SECRET_TOKEN;
    delete process.env.FAST_LLM_API_KEY;
    if (prevAllowLocal === undefined) delete process.env.ALLOW_LOCAL_LLM;
    else process.env.ALLOW_LOCAL_LLM = prevAllowLocal;
    mockLlm.close();
  }
});

test('HttpOnly session cookie login/logout, rate limit, auth matrix, device redaction, SSRF, and targeted SSE', async () => {
  const srv = await startTestServer({
    corsOrigins: 'https://trusted.example.com',
    initialPlaylist: [
      {
        id: '12345678901',
        title: '太空探索 第1集',
        duration: 360,
        provider: 'bilibili',
        author: '科普UP',
        authorId: 'up100',
        cover: 'http://127.0.0.1:9/evil.txt',
        verdict: { decision: 'allow', ageMin: 7, ageMax: 12, confidence: 0.95 }
      }
    ]
  });

  try {
    // 1. Wildcard CORS is gone; only allowlisted Origin gets CORS header
    const untrustedRes = await fetch(`${srv.baseUrl}/api/health`, {
      headers: { Origin: 'https://evil.example.com' }
    });
    assert.equal(untrustedRes.headers.get('access-control-allow-origin'), null);

    const trustedRes = await fetch(`${srv.baseUrl}/api/health`, {
      headers: { Origin: 'https://trusted.example.com' }
    });
    assert.equal(trustedRes.headers.get('access-control-allow-origin'), 'https://trusted.example.com');

    // 2. Wrong password returns 401 without cookie
    const badLogin = await fetch(`${srv.baseUrl}/api/auth/login`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ token: 'wrong-password' })
    });
    assert.equal(badLogin.status, 401);

    // 3. Valid password sets HttpOnly SameSite=Lax cookie
    const goodLogin = await fetch(`${srv.baseUrl}/api/auth/login`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ token: srv.adminToken })
    });
    assert.equal(goodLogin.status, 200);
    const setCookie = goodLogin.headers.get('set-cookie') || '';
    assert.match(setCookie, /familytv_session=/);
    assert.match(setCookie, /HttpOnly/i);
    assert.match(setCookie, /SameSite=Lax/i);
    const cookiePair = setCookie.split(';')[0];

    // 4. Cookie authenticates admin endpoints (/api/db/health, /api/seeds, /api/smart/classify)
    const dbHealth = await fetch(`${srv.baseUrl}/api/db/health`, {
      headers: { Cookie: cookiePair }
    });
    assert.equal(dbHealth.status, 200);

    // Unauthenticated /api/db/health & /api/seeds must return 401
    assert.equal((await fetch(`${srv.baseUrl}/api/db/health`)).status, 401);
    assert.equal((await fetch(`${srv.baseUrl}/api/seeds`)).status, 401);

    // /api/series works for TV device ('tv' protection), 401 for anonymous
    assert.equal((await fetch(`${srv.baseUrl}/api/series`)).status, 401);
    assert.equal((await fetch(`${srv.baseUrl}/api/series`, {
      headers: { 'X-Device-Id': 'tv-device-0001' }
    })).status, 200);

    // 5. ITEM_ID_RE enforced on POST /api/smart/classify
    const badClassify = await fetch(`${srv.baseUrl}/api/smart/classify`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookiePair },
      body: JSON.stringify({ items: [{ id: '../traversal', title: 'bad' }] })
    });
    assert.equal(badClassify.status, 400);

    // 6. SSRF blocked on POST /api/media/links and GET /api/cover/:id
    for (const evilUrl of ['http://127.0.0.1:8787/api/config', 'http://169.254.169.254/latest/meta-data/']) {
      const linkRes = await fetch(`${srv.baseUrl}/api/media/links`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Cookie: cookiePair },
        body: JSON.stringify({ url: evilUrl, title: 'evil' })
      });
      assert.equal(linkRes.status, 403);
    }
    const coverSsrf = await fetch(`${srv.baseUrl}/api/cover/12345678901`, {
      headers: { Cookie: cookiePair }
    });
    assert.equal(coverSsrf.status, 403);

    // 7. Register a TV state, then check GET /api/tv-state omits devices when !parentAuth
    await fetch(`${srv.baseUrl}/api/tv-state`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-Device-Id': 'tv-secret-id-99' },
      body: JSON.stringify({ id: '12345678901', title: '太空探索 第1集', playing: true, position: 5000, duration: 360000 })
    });
    const anonTvState = await (await fetch(`${srv.baseUrl}/api/tv-state`)).json();
    assert.equal(anonTvState.devices, undefined);
    const adminTvState = await (await fetch(`${srv.baseUrl}/api/tv-state`, {
      headers: { Cookie: cookiePair }
    })).json();
    assert.ok(Array.isArray(adminTvState.devices) && adminTvState.devices.length === 1);

    // 8. Targeted SSE: command for tv-1 must NOT arrive on tv-2's SSE stream
    const ac1 = new AbortController();
    const ac2 = new AbortController();
    const sse1 = await fetch(`${srv.baseUrl}/api/events`, {
      headers: { 'X-Device-Id': 'tv-room-0001' },
      signal: ac1.signal
    });
    const sse2 = await fetch(`${srv.baseUrl}/api/events`, {
      headers: { 'X-Device-Id': 'tv-room-0002' },
      signal: ac2.signal
    });
    const reader1 = sse1.body.getReader();
    const reader2 = sse2.body.getReader();
    const decoder = new TextDecoder();
    // Read initial hello chunk
    await reader1.read();
    await reader2.read();

    await fetch(`${srv.baseUrl}/api/command`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookiePair },
      body: JSON.stringify({ action: 'pause', deviceId: 'tv-room-0001' })
    });

    const got1 = decoder.decode((await reader1.read()).value);
    assert.match(got1, /event: command/);
    const race2 = await Promise.race([
      reader2.read().then(r => decoder.decode(r.value)),
      new Promise(r => setTimeout(() => r('TIMEOUT_NO_LEAK'), 250))
    ]);
    assert.equal(race2, 'TIMEOUT_NO_LEAK');
    ac1.abort();
    ac2.abort();

    // 9. Pairing required gates /api/cover/:id, /api/status, /api/crash-report
    await fetch(`${srv.baseUrl}/api/pairing`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookiePair },
      body: JSON.stringify({ required: true })
    });
    assert.equal((await fetch(`${srv.baseUrl}/api/cover/12345678901`)).status, 403);
    assert.equal((await fetch(`${srv.baseUrl}/api/status`)).status, 403);
    assert.equal((await fetch(`${srv.baseUrl}/api/crash-report`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ report: 'crash' })
    })).status, 403);

    // 10. Logout clears session cookie
    const logoutRes = await fetch(`${srv.baseUrl}/api/auth/logout`, {
      method: 'POST',
      headers: { Cookie: cookiePair }
    });
    assert.equal(logoutRes.status, 200);
    assert.match(logoutRes.headers.get('set-cookie') || '', /Max-Age=0/i);

    // 11. Login rate limiter triggers 429 after 10 attempts from the same IP
    let hit429 = false;
    for (let i = 0; i < 12; i++) {
      const r = await fetch(`${srv.baseUrl}/api/auth/login`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ token: 'bad' })
      });
      if (r.status === 429) {
        hit429 = true;
        break;
      }
    }
    assert.equal(hit429, true);
  } finally {
    await srv.stop();
  }
});

test('LAN no-token mode grants parentAuth for catalog approve while keeping TV playlist filtered', async () => {
  const pendingItem = {
    id: '12345678999',
    title: '趣味物理实验 第1集',
    duration: 480,
    author: '实验老师',
    authorId: 'teacher42'
  };
  const srv = await startTestServer({
    adminToken: '', // LAN mode without ADMIN_TOKEN!
    seedFiles: {
      'config.json': {
        mediaAutoSync: false,
        autoSearch: [{ keyword: 'test', intervalMinutes: 360, maxItems: 1, lastRun: Date.now() }]
      },
      'smart.json': { autoRecommend: false },
      'playlist.json': [],
      'reviews.json': {
        [pendingItem.id]: {
          id: pendingItem.id,
          status: 'unavailable',
          updatedAt: Date.now(),
          item: pendingItem,
          verdict: { decision: 'review', reason: '待家长复核' }
        }
      }
    }
  });

  try {
    // Before approval, TV device does not see unapproved item
    const tvBefore = await (await fetch(`${srv.baseUrl}/api/playlist`, {
      headers: { 'X-Device-Id': 'tv-lan-0001' }
    })).json();
    assert.equal(tvBefore.items.length, 0);

    // Parent on LAN without ADMIN_TOKEN can approve item without getting 403!
    const cat = await (await fetch(`${srv.baseUrl}/api/catalog`)).json();
    const cand = cat.items.find(i => i.id === pendingItem.id);
    assert.ok(cand && cand.pending);

    const approveRes = await fetch(`${srv.baseUrl}/api/catalog`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ id: pendingItem.id, action: 'approve', reviewKey: cand.reviewKey })
    });
    assert.equal(approveRes.status, 200);

    // Now TV device sees the approved item!
    const tvAfter = await (await fetch(`${srv.baseUrl}/api/playlist`, {
      headers: { 'X-Device-Id': 'tv-lan-0001' }
    })).json();
    assert.equal(tvAfter.items.length, 1);
    assert.equal(tvAfter.items[0].id, pendingItem.id);
  } finally {
    await srv.stop();
  }
});
