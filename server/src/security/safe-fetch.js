'use strict';

const dns = require('node:dns').promises;
const net = require('node:net');
const path = require('node:path');

const MEDIA_ID_RE = /^(?:local|link)-[a-f0-9]{16}$/;
const ITEM_ID_RE = /^(?:\d{8,25}|local-[a-f0-9]{16}|link-[a-f0-9]{16})$/;

class SsrfError extends Error {
  constructor(message = '目标地址受安全策略限制') {
    super(message);
    this.status = 403;
    this.code = 'ssrf_blocked';
  }
}

function parseIpv4Octets(ip) {
  const parts = String(ip).split('.');
  if (parts.length !== 4) return null;
  const nums = parts.map(part => (/^\d{1,3}$/.test(part) ? Number(part) : NaN));
  if (nums.some(n => !Number.isInteger(n) || n < 0 || n > 255)) return null;
  return nums;
}

function isMetadataOrLinkLocalIpv4(octets) {
  // 169.254.0.0/16 link-local & cloud metadata (169.254.169.254)
  return octets[0] === 169 && octets[1] === 254;
}

function isPrivateOrLoopbackIpv4(octets) {
  const [a, b] = octets;
  if (a === 0) return true; // 0.0.0.0/8
  if (a === 127) return true; // 127.0.0.0/8 loopback
  if (a === 10) return true; // 10.0.0.0/8 RFC1918
  if (a === 172 && b >= 16 && b <= 31) return true; // 172.16.0.0/12 RFC1918
  if (a === 192 && b === 168) return true; // 192.168.0.0/16 RFC1918
  if (a === 100 && b >= 64 && b <= 127) return true; // 100.64.0.0/10 CGNAT
  if (a === 169 && b === 254) return true; // 169.254.0.0/16 link-local
  if (a >= 224) return true; // multicast & reserved
  return false;
}

function extractMappedIpv4(ipv6) {
  const lower = ipv6.toLowerCase();
  const dotted = /^::ffff:(\d{1,3}(?:\.\d{1,3}){3})$/.exec(lower);
  if (dotted) return parseIpv4Octets(dotted[1]);
  const hex = /^::ffff:([0-9a-f]{1,4}):([0-9a-f]{1,4})$/.exec(lower);
  if (hex) {
    const hi = parseInt(hex[1], 16);
    const lo = parseInt(hex[2], 16);
    return [(hi >> 8) & 0xff, hi & 0xff, (lo >> 8) & 0xff, lo & 0xff];
  }
  return null;
}

/**
 * Checks whether an IP literal must be blocked.
 * Metadata / link-local ranges (169.254.0.0/16, fe80::/10) are ALWAYS blocked,
 * even when allowPrivate is true.
 */
function classifyIp(rawIp) {
  const ip = String(rawIp || '').trim().replace(/^\[|\]$/g, '').split('%')[0];
  const version = net.isIP(ip);
  if (version === 4) {
    const octets = parseIpv4Octets(ip);
    if (!octets) return { valid: false, metadata: false, private: true };
    const metadata = isMetadataOrLinkLocalIpv4(octets);
    return {
      valid: true,
      metadata,
      private: metadata || isPrivateOrLoopbackIpv4(octets)
    };
  }
  if (version === 6) {
    const mapped = extractMappedIpv4(ip);
    if (mapped) {
      const metadata = isMetadataOrLinkLocalIpv4(mapped);
      return {
        valid: true,
        metadata,
        private: metadata || isPrivateOrLoopbackIpv4(mapped)
      };
    }
    const lower = ip.toLowerCase();
    if (lower === '::' || lower === '::1') {
      return { valid: true, metadata: false, private: true };
    }
    // Expand first hextet
    const firstPart = lower.split(':')[0];
    const firstWord = firstPart ? parseInt(firstPart, 16) : 0;
    // fe80::/10 link-local
    const isLinkLocal = (firstWord & 0xffc0) === 0xfe80;
    // fc00::/7 ULA private
    const isUla = (firstWord & 0xfe00) === 0xfc00;
    // ff00::/8 multicast
    const isMulticast = (firstWord & 0xff00) === 0xff00;
    return {
      valid: true,
      metadata: isLinkLocal,
      private: isLinkLocal || isUla || isMulticast
    };
  }
  return { valid: false, metadata: false, private: false };
}

function isIpBlocked(ip, { allowPrivate = false } = {}) {
  const info = classifyIp(ip);
  if (!info.valid) return true;
  if (info.metadata) return true; // Always block 169.254.0.0/16 & fe80::/10!
  if (info.private && !allowPrivate) return true;
  return false;
}

const METADATA_HOSTS = new Set([
  'metadata.google.internal',
  'metadata',
  'instance-data',
  '169.254.169.254'
]);

async function assertSafeUrl(rawUrl, options = {}) {
  const allowPrivate = Boolean(options.allowPrivate);
  const allowEnotfound = Boolean(options.allowEnotfound);
  let parsed;
  try {
    parsed = rawUrl instanceof URL ? rawUrl : new URL(String(rawUrl || ''));
  } catch {
    throw new SsrfError('URL 格式无效');
  }
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
    throw new SsrfError('仅支持 HTTP/HTTPS 协议');
  }
  if (parsed.username || parsed.password) {
    throw new SsrfError('URL 不允许包含认证信息');
  }
  const host = parsed.hostname.replace(/^\[|\]$/g, '').toLowerCase();
  if (!host) throw new SsrfError('URL 缺少主机名');
  if (METADATA_HOSTS.has(host) || host.endsWith('.internal')) {
    throw new SsrfError('禁止访问内网元数据服务');
  }
  if (host === 'localhost' || host.endsWith('.localhost') || host.endsWith('.local')) {
    if (!allowPrivate) throw new SsrfError('禁止访问本地或内网地址');
    return parsed;
  }
  if (net.isIP(host)) {
    if (isIpBlocked(host, { allowPrivate })) {
      throw new SsrfError('禁止访问受限 IP 地址');
    }
    return parsed;
  }
  // Reject non-standard integer/octal/hex IPv4 forms like 2130706433 or 0x7f000001
  if (/^(?:0x[0-9a-f]+|\d+)$/i.test(host)) {
    throw new SsrfError('禁止使用数字编码主机名');
  }

  let records;
  try {
    records = await dns.lookup(host, { all: true, verbatim: true });
  } catch (error) {
    if (allowEnotfound && error && error.code === 'ENOTFOUND') {
      return parsed;
    }
    throw error;
  }
  if (!Array.isArray(records) || !records.length) {
    throw new SsrfError('无法解析目标主机');
  }
  for (const record of records) {
    if (isIpBlocked(record.address, { allowPrivate })) {
      throw new SsrfError('目标域名解析到受限内网或元数据地址');
    }
  }
  return parsed;
}

async function safeFetch(rawUrl, fetchOptions = {}, safetyOptions = {}) {
  const maxRedirects = Number.isInteger(safetyOptions.maxRedirects) ? safetyOptions.maxRedirects : 5;
  const onRedirect = typeof safetyOptions.onRedirect === 'function' ? safetyOptions.onRedirect : null;
  let currentUrl = String(rawUrl || '');
  let currentHeaders = fetchOptions.headers ? { ...fetchOptions.headers } : undefined;

  for (let hop = 0; hop <= maxRedirects; hop += 1) {
    await assertSafeUrl(currentUrl, safetyOptions);
    const response = await fetch(currentUrl, {
      ...fetchOptions,
      headers: currentHeaders,
      redirect: 'manual'
    });
    if ([301, 302, 303, 307, 308].includes(response.status)) {
      const location = response.headers.get('location');
      await response.body?.cancel().catch(() => {});
      if (!location) {
        throw new SsrfError('重定向缺少目标地址');
      }
      if (hop === maxRedirects) {
        throw new SsrfError('重定向次数过多');
      }
      const nextParsed = new URL(location, currentUrl);
      if (onRedirect && currentHeaders) {
        currentHeaders = onRedirect(nextParsed, { ...currentHeaders }) || currentHeaders;
      }
      currentUrl = nextParsed.toString();
      continue;
    }
    return response;
  }
  throw new SsrfError('重定向次数过多');
}

function safePathWithin(baseDir, ...segments) {
  const root = path.resolve(baseDir);
  const resolved = path.resolve(root, ...segments);
  if (resolved !== root && !resolved.startsWith(root + path.sep)) {
    const err = new Error('文件路径超出允许目录');
    err.status = 403;
    err.code = 'forbidden_path';
    throw err;
  }
  return resolved;
}

module.exports = {
  MEDIA_ID_RE,
  ITEM_ID_RE,
  SsrfError,
  classifyIp,
  isIpBlocked,
  assertSafeUrl,
  safeFetch,
  safePathWithin
};
