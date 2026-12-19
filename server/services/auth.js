'use strict';

const crypto = require('node:crypto');

function createAuth({ adminToken = '', publicMode = false } = {}) {
  const token = String(adminToken || '').trim();
  if (publicMode && token.length < 32) {
    throw new Error('PUBLIC_MODE requires a random ADMIN_TOKEN of at least 32 characters');
  }
  const tokenHash = token ? crypto.createHash('sha256').update(token).digest() : null;

  function adminTokenMatches(value) {
    if (!tokenHash) return false;
    const text = String(value || '');
    if (!text) return false;
    const hash = crypto.createHash('sha256').update(text).digest();
    return crypto.timingSafeEqual(hash, tokenHash);
  }

  function isAdminAuthorized(request) {
    if (!tokenHash) return true;
    const header = request.headers['x-admin-token'];
    const auth = request.headers.authorization;
    const bearer = typeof auth === 'string' && auth.startsWith('Bearer ')
      ? auth.slice(7).trim() : '';
    return adminTokenMatches(header) || adminTokenMatches(bearer);
  }

  function hasTvDevice(request) {
    return /^[A-Za-z0-9_-]{8,64}$/.test(String(request.headers['x-device-id'] || ''));
  }

  function deviceDigest(request) {
    const key = request.headers['x-device-key'] || '';
    return /^[a-f0-9-]{36}$/.test(key)
      ? crypto.createHash('sha256').update(key).digest('hex') : '';
  }

  function routeProtection(method, pathname) {
    if (!pathname.startsWith('/api/')) return 'open';
    if (pathname === '/api/auth/status') return 'open';
    const route = `${method} ${pathname}`;
    const open = new Set([
      'GET /api/health',
      'GET /api/status',
      'GET /api/events',
      'GET /api/playlist',
      'GET /api/tv-state',
      'POST /api/tv-state',
      'POST /api/progress',
      'POST /api/playback/event',
      'POST /api/crash-report'
    ]);
    if (open.has(route)) return 'open';
    if (method === 'GET' && (
      pathname.startsWith('/api/prepare/')
      || pathname.startsWith('/api/cover/')
      || pathname.startsWith('/api/video/')
      || pathname.startsWith('/api/subtitle/')
    )) return 'open';
    if (method === 'GET' && (
      pathname === '/api/smart/status'
      || pathname === '/api/report'
      || pathname === '/api/growth/passport'
      || pathname.startsWith('/api/challenges/')
      || pathname.startsWith('/api/series/')
    )) return 'tv';
    if (method === 'POST' && (
      pathname === '/api/feedback'
      || pathname === '/api/smart/recommend'
      || pathname === '/api/viewing/request'
      || pathname === '/api/growth/wish'
      || pathname.startsWith('/api/challenges/')
    )) return 'tv';
    return 'admin';
  }

  return {
    adminToken: token,
    publicMode: Boolean(publicMode),
    tokenHash,
    adminTokenMatches,
    isAdminAuthorized,
    hasTvDevice,
    deviceDigest,
    routeProtection
  };
}

module.exports = { createAuth };
