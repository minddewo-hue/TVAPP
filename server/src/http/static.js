'use strict';

const fs = require('node:fs');
const fsp = require('node:fs/promises');
const path = require('node:path');
const { pipeline } = require('node:stream/promises');
const { safePathWithin } = require('../security/safe-fetch');

const publicFileCache = new Map();

const PUBLIC_MIME = {
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.html': 'text/html; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon'
};

async function servePublicFile(response, publicDir, name, method = 'GET') {
  let file;
  try {
    file = safePathWithin(publicDir, name);
  } catch {
    response.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
    response.end('Page is missing.');
    return;
  }
  try {
    const stat = await fsp.stat(file);
    if (!stat.isFile()) throw new Error('not_file');
    let cached = publicFileCache.get(file);
    if (!cached || cached.mtimeMs !== stat.mtimeMs || cached.size !== stat.size) {
      const body = await fsp.readFile(file);
      cached = { mtimeMs: stat.mtimeMs, size: stat.size, body };
      publicFileCache.set(file, cached);
    }
    const ext = path.extname(file).toLowerCase();
    const type = PUBLIC_MIME[ext] || 'application/octet-stream';
    response.writeHead(200, {
      'Content-Type': type,
      'Content-Length': cached.body.length,
      'Cache-Control': 'no-store'
    });
    if (method === 'HEAD') {
      response.end();
      return;
    }
    response.end(cached.body);
  } catch {
    response.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
    response.end('Page is missing.');
  }
}

async function serveMediaFile(request, response, file, mediaMime = {}) {
  const stat = await fsp.stat(file);
  const range = request.headers.range;
  const ext = path.extname(file).slice(1).toLowerCase();
  const contentType = mediaMime[ext] || 'video/mp4';
  const baseHeaders = {
    'Content-Type': contentType,
    'Accept-Ranges': 'bytes',
    'Cache-Control': 'private, no-store'
  };

  if (range) {
    const match = /bytes=(\d*)-(\d*)/.exec(range);
    const hasStart = Boolean(match && match[1]);
    const hasEnd = Boolean(match && match[2]);
    let start = 0;
    let end = stat.size - 1;
    if (!match || (!hasStart && !hasEnd)) {
      response.writeHead(416, { ...baseHeaders, 'Content-Range': `bytes */${stat.size}` });
      response.end();
      return;
    }
    if (!hasStart && hasEnd) {
      const suffixLen = Number(match[2]);
      if (!Number.isFinite(suffixLen) || suffixLen <= 0) {
        response.writeHead(416, { ...baseHeaders, 'Content-Range': `bytes */${stat.size}` });
        response.end();
        return;
      }
      start = Math.max(0, stat.size - suffixLen);
      end = stat.size - 1;
    } else {
      start = Number(match[1]);
      end = hasEnd ? Number(match[2]) : stat.size - 1;
    }
    if (!Number.isFinite(start) || !Number.isFinite(end) || start < 0 || start > end || start >= stat.size) {
      response.writeHead(416, { ...baseHeaders, 'Content-Range': `bytes */${stat.size}` });
      response.end();
      return;
    }
    end = Math.min(end, stat.size - 1);
    response.writeHead(206, {
      ...baseHeaders,
      'Content-Range': `bytes ${start}-${end}/${stat.size}`,
      'Content-Length': end - start + 1
    });
    if (request.method === 'HEAD') {
      response.end();
      return;
    }
    const stream = fs.createReadStream(file, { start, end });
    response.once('close', () => stream.destroy());
    await pipeline(stream, response).catch(() => {});
    return;
  }

  response.writeHead(200, {
    ...baseHeaders,
    'Content-Length': stat.size
  });
  if (request.method === 'HEAD') {
    response.end();
    return;
  }
  const stream = fs.createReadStream(file);
  response.once('close', () => stream.destroy());
  await pipeline(stream, response).catch(() => {});
}

function resolveRequestBasePath(request, url) {
  if (url.pathname === '/tv') {
    return { redirect: `/tv/${url.search || ''}`, basePrefix: '/tv', pathname: '/' };
  }
  if (url.pathname.startsWith('/tv/')) {
    const stripped = url.pathname.slice(3) || '/';
    return { redirect: '', basePrefix: '/tv', pathname: stripped };
  }
  const forwardedPrefix = String(request.headers['x-forwarded-prefix'] || '').trim().replace(/\/+$/, '');
  if (forwardedPrefix === '/tv') {
    return { redirect: '', basePrefix: '/tv', pathname: url.pathname };
  }
  return { redirect: '', basePrefix: '', pathname: url.pathname };
}

function prefixPath(basePrefix, urlPath) {
  if (!basePrefix || typeof urlPath !== 'string') return urlPath;
  if (urlPath.startsWith('/') && !urlPath.startsWith('//') && !urlPath.startsWith(basePrefix + '/')) {
    return `${basePrefix}${urlPath}`;
  }
  return urlPath;
}

module.exports = {
  servePublicFile,
  serveMediaFile,
  resolveRequestBasePath,
  prefixPath
};
