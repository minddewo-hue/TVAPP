'use strict';

const crypto = require('node:crypto');

const SESSION_COOKIE_NAME = 'familytv_session';
const DEFAULT_SESSION_TTL_MS = 30 * 24 * 3600 * 1000;

function parseCookies(cookieHeader) {
  const result = {};
  if (typeof cookieHeader !== 'string' || !cookieHeader) return result;
  for (const part of cookieHeader.split(';')) {
    const idx = part.indexOf('=');
    if (idx <= 0) continue;
    const name = part.slice(0, idx).trim();
    const rawVal = part.slice(idx + 1).trim();
    if (!name) continue;
    try {
      result[name] = decodeURIComponent(rawVal);
    } catch {
      result[name] = rawVal;
    }
  }
  return result;
}

function deriveSessionKey(tokenHash) {
  if (!tokenHash) return null;
  return crypto.createHmac('sha256', tokenHash).update('familytv-session-v1').digest();
}

function createSessionToken(tokenHash, ttlMs = DEFAULT_SESSION_TTL_MS, now = Date.now()) {
  const key = deriveSessionKey(tokenHash);
  if (!key) return '';
  const exp = now + Math.max(1000, Number(ttlMs) || DEFAULT_SESSION_TTL_MS);
  const nonce = crypto.randomBytes(8).toString('hex');
  const payload = Buffer.from(JSON.stringify({ exp, n: nonce }), 'utf8').toString('base64url');
  const sig = crypto.createHmac('sha256', key).update(payload).digest('base64url');
  return `${payload}.${sig}`;
}

function verifySessionToken(cookieValue, tokenHash, now = Date.now()) {
  if (!tokenHash || typeof cookieValue !== 'string') return false;
  const dot = cookieValue.indexOf('.');
  if (dot <= 0 || dot === cookieValue.length - 1) return false;
  const payload = cookieValue.slice(0, dot);
  const sig = cookieValue.slice(dot + 1);
  const key = deriveSessionKey(tokenHash);
  if (!key) return false;
  const expectedSig = crypto.createHmac('sha256', key).update(payload).digest();
  let actualSig;
  try {
    actualSig = Buffer.from(sig, 'base64url');
  } catch {
    return false;
  }
  if (actualSig.length !== expectedSig.length || !crypto.timingSafeEqual(actualSig, expectedSig)) {
    return false;
  }
  try {
    const parsed = JSON.parse(Buffer.from(payload, 'base64url').toString('utf8'));
    return Number.isFinite(parsed.exp) && parsed.exp > now;
  } catch {
    return false;
  }
}

function serializeSessionCookie(value, { maxAgeSec = 2592000, secure = false } = {}) {
  const parts = [
    `${SESSION_COOKIE_NAME}=${encodeURIComponent(value)}`,
    'Path=/',
    'HttpOnly',
    'SameSite=Lax',
    `Max-Age=${Math.max(0, Math.floor(maxAgeSec))}`
  ];
  if (secure) parts.push('Secure');
  return parts.join('; ');
}

function clearSessionCookie({ secure = false } = {}) {
  return serializeSessionCookie('', { maxAgeSec: 0, secure });
}

function parseCorsAllowlist(raw) {
  return new Set(
    String(raw || '')
      .split(',')
      .map(s => s.trim())
      .filter(Boolean)
  );
}

function corsHeadersFor(request, allowlist) {
  const origin = request?.headers?.origin;
  if (!origin || !(allowlist instanceof Set) || !allowlist.size) return {};
  if (!allowlist.has(origin)) return {};
  return {
    'Access-Control-Allow-Origin': origin,
    Vary: 'Origin',
    'Access-Control-Allow-Credentials': 'true',
    'Access-Control-Allow-Headers': 'Content-Type, X-Device-Id, X-Device-Key, X-Admin-Token, Authorization',
    'Access-Control-Allow-Methods': 'GET, HEAD, POST, PUT, DELETE, OPTIONS'
  };
}

module.exports = {
  SESSION_COOKIE_NAME,
  DEFAULT_SESSION_TTL_MS,
  parseCookies,
  createSessionToken,
  verifySessionToken,
  serializeSessionCookie,
  clearSessionCookie,
  parseCorsAllowlist,
  corsHeadersFor
};
