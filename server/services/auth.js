'use strict';

const crypto = require('node:crypto');
const {
  SESSION_COOKIE_NAME,
  parseCookies,
  createSessionToken,
  verifySessionToken,
  serializeSessionCookie,
  clearSessionCookie
} = require('../src/security/session');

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

  function hasValidSessionCookie(request) {
    if (!tokenHash) return false;
    const cookies = parseCookies(request?.headers?.cookie);
    const sessionVal = cookies[SESSION_COOKIE_NAME];
    return Boolean(sessionVal && verifySessionToken(sessionVal, tokenHash));
  }

  function isAdminAuthorized(request) {
    if (!tokenHash) return true;
    const header = request.headers['x-admin-token'];
    const auth = request.headers.authorization;
    const bearer = typeof auth === 'string' && auth.startsWith('Bearer ')
      ? auth.slice(7).trim() : '';
    return adminTokenMatches(header)
      || adminTokenMatches(bearer)
      || hasValidSessionCookie(request);
  }

  function issueSessionCookie(options = {}) {
    if (!tokenHash) return '';
    const sessionToken = createSessionToken(tokenHash, options.ttlMs);
    return serializeSessionCookie(sessionToken, {
      maxAgeSec: options.maxAgeSec || 2592000,
      secure: Boolean(options.secure)
    });
  }

  function revokeSessionCookie(options = {}) {
    return clearSessionCookie({ secure: Boolean(options.secure) });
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
    const route = `${method} ${pathname}`;
    const open = new Set([
      'GET /api/auth/status',
      'POST /api/auth/login',
      'POST /api/auth/logout',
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

    if ((method === 'GET' || method === 'HEAD') && pathname.startsWith('/api/video/')) {
      return 'open';
    }
    if (method === 'GET' && (
      pathname.startsWith('/api/prepare/')
      || pathname.startsWith('/api/cover/')
      || pathname.startsWith('/api/subtitle/')
    )) return 'open';

    const adminExplicit = new Set([
      'GET /api/db/health',
      'GET /api/seeds',
      'GET /api/growth/digest',
      'POST /api/growth/reward'
    ]);
    if (adminExplicit.has(route)) return 'admin';

    if (method === 'GET' && (
      pathname === '/api/smart/status'
      || pathname === '/api/report'
      || pathname === '/api/growth/passport'
      || pathname === '/api/series'
      || pathname.startsWith('/api/series/')
      || pathname.startsWith('/api/challenges/')
    )) return 'tv';

    if (method === 'POST' && (
      pathname === '/api/feedback'
      || pathname === '/api/impressions'
      || pathname === '/api/smart/recommend'
      || pathname === '/api/viewing/request'
      || pathname.startsWith('/api/challenges/')
    )) return 'tv';

    return 'admin';
  }

  return {
    adminToken: token,
    publicMode: Boolean(publicMode),
    tokenHash,
    adminTokenMatches,
    hasValidSessionCookie,
    isAdminAuthorized,
    issueSessionCookie,
    revokeSessionCookie,
    hasTvDevice,
    deviceDigest,
    routeProtection
  };
}

module.exports = { createAuth };
