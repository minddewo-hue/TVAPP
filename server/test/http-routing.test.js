'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const http = require('node:http');
const crypto = require('node:crypto');
const { once } = require('node:events');
const { startTestServer } = require('./helpers');

test('Native /tv base path redirect, /tv/* routing, X-Forwarded-Prefix, and HEAD + Range /api/video/:id', async () => {
  // Start a mock upstream media + cover server
  const jpegHeader = Buffer.from([0xff, 0xd8, 0xff, 0xe0, 0x00, 0x10, 0x4a, 0x46, 0x49, 0x46, 0xff, 0xd9]);
  const videoBytes = Buffer.from('0123456789abcdefVIDEO_PAYLOAD_BYTES');
  const upstream = http.createServer((req, res) => {
    if (req.url === '/cover.jpg') {
      res.writeHead(200, { 'Content-Type': 'image/jpeg', 'Content-Length': jpegHeader.length });
      res.end(jpegHeader);
      return;
    }
    if (req.url === '/bad-cover.html') {
      res.writeHead(200, { 'Content-Type': 'text/html' });
      res.end('<html>not an image</html>');
      return;
    }
    if (req.url === '/remote.mp4') {
      if (req.headers.range === 'bytes=0-9') {
        res.writeHead(206, {
          'Content-Type': 'video/mp4',
          'Content-Range': `bytes 0-9/${videoBytes.length}`,
          'Content-Length': 10,
          'Accept-Ranges': 'bytes'
        });
        res.end(req.method === 'HEAD' ? undefined : videoBytes.subarray(0, 10));
        return;
      }
      res.writeHead(200, {
        'Content-Type': 'video/mp4',
        'Content-Length': videoBytes.length,
        'Accept-Ranges': 'bytes'
      });
      res.end(req.method === 'HEAD' ? undefined : videoBytes);
      return;
    }
    res.writeHead(404).end();
  });
  upstream.listen(0, '127.0.0.1');
  await once(upstream, 'listening');
  const uPort = upstream.address().port;

  const remoteUrl = `http://127.0.0.1:${uPort}/remote.mp4`;
  const remoteId = 'link-' + crypto.createHash('sha1').update(remoteUrl).digest('hex').slice(0, 16);
  const localBytes = Buffer.from('LOCAL_MP4_STREAM_0123456789');

  const srv = await startTestServer({
    allowPrivateMedia: true,
    initialConfig: {
      mediaLinks: [{ id: remoteId, url: remoteUrl, title: '太空纪录片', enabled: true, ext: 'mp4' }]
    },
    initialPlaylist: [
      {
        id: 'local-abcdef0123456789',
        mediaKind: 'local',
        source: 'local',
        path: 'local.mp4',
        title: '本地科普短片',
        duration: 180,
        ext: 'mp4',
        mimeType: 'video/mp4'
      },
      {
        id: remoteId,
        mediaKind: 'link',
        source: 'link',
        url: remoteUrl,
        title: '太空纪录片',
        cover: `http://127.0.0.1:${uPort}/cover.jpg`,
        duration: 300,
        ext: 'mp4',
        verdict: { decision: 'allow', ageMin: 6, ageMax: 14, confidence: 0.96 }
      },
      {
        id: '12345678902',
        title: '坏封面测试',
        duration: 240,
        cover: `http://127.0.0.1:${uPort}/bad-cover.html`,
        verdict: { decision: 'allow', ageMin: 6, ageMax: 14, confidence: 0.96 }
      }
    ],
    mediaFiles: {
      'local.mp4': localBytes
    }
  });

  try {
    const tvHeaders = { 'X-Device-Id': 'tv-routing-01' };
    const adminHeaders = { 'X-Admin-Token': srv.adminToken };

    // 1. GET /tv redirects 302 -> /tv/
    const redir = await fetch(`${srv.baseUrl}/tv`, { redirect: 'manual' });
    assert.equal(redir.status, 302);
    assert.equal(redir.headers.get('location'), '/tv/');

    // 2. GET /tv/ and /tv/advanced and /tv/family.js serve static assets
    const homeHtml = await fetch(`${srv.baseUrl}/tv/`);
    assert.equal(homeHtml.status, 200);
    assert.match(await homeHtml.text(), /小小放映室/);

    const advHtml = await fetch(`${srv.baseUrl}/tv/advanced`);
    assert.equal(advHtml.status, 200);

    // 3. GET /tv/api/playlist prefixes playUrl and local cover URLs with /tv
    const tvPl = await (await fetch(`${srv.baseUrl}/tv/api/playlist`, { headers: tvHeaders })).json();
    const localItem = tvPl.items.find(i => i.id === 'local-abcdef0123456789');
    assert.ok(localItem);
    assert.equal(localItem.playUrl, '/tv/api/video/local-abcdef0123456789');
    assert.equal(localItem.cover, '/tv/api/cover/local-abcdef0123456789');

    // 4. X-Forwarded-Prefix: /tv also prefixes URLs when proxy stripped /tv
    const fwdPl = await (await fetch(`${srv.baseUrl}/api/playlist`, {
      headers: { ...tvHeaders, 'X-Forwarded-Prefix': '/tv' }
    })).json();
    const fwdLocal = fwdPl.items.find(i => i.id === 'local-abcdef0123456789');
    assert.equal(fwdLocal.playUrl, '/tv/api/video/local-abcdef0123456789');

    // 5. Cover Content-Type enforcement: image/jpeg succeeds, text/html fails with 502
    const goodCover = await fetch(`${srv.baseUrl}/api/cover/${remoteId}`, { headers: adminHeaders });
    assert.equal(goodCover.status, 200);
    assert.match(goodCover.headers.get('content-type') || '', /^image\//);

    const badCover = await fetch(`${srv.baseUrl}/api/cover/12345678902`, { headers: adminHeaders });
    assert.equal(badCover.status, 502);

    // 6. HEAD /api/video/:id works for both local files and relayed streams
    const headLocal = await fetch(`${srv.baseUrl}/tv/api/video/local-abcdef0123456789`, {
      method: 'HEAD',
      headers: tvHeaders
    });
    assert.equal(headLocal.status, 200);
    assert.equal(headLocal.headers.get('content-length'), String(localBytes.length));
    assert.equal((await headLocal.text()).length, 0);

    const rangeLocal = await fetch(`${srv.baseUrl}/tv/api/video/local-abcdef0123456789`, {
      headers: { ...tvHeaders, Range: 'bytes=0-8' }
    });
    assert.equal(rangeLocal.status, 206);
    assert.equal(await rangeLocal.text(), 'LOCAL_MP4');

    const headRemote = await fetch(`${srv.baseUrl}/api/video/${remoteId}`, {
      method: 'HEAD',
      headers: tvHeaders
    });
    assert.equal(headRemote.status, 200);
    assert.equal(headRemote.headers.get('content-length'), String(videoBytes.length));
  } finally {
    await srv.stop();
    upstream.close();
  }
});
