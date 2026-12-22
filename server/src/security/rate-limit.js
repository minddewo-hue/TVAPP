'use strict';

class Semaphore {
  constructor(limit) {
    this.limit = Math.max(1, Number(limit) || 1);
    this.active = 0;
    this.queue = [];
  }

  async acquire() {
    if (this.active < this.limit) {
      this.active += 1;
      return;
    }
    await new Promise(resolve => this.queue.push(resolve));
    this.active += 1;
  }

  release() {
    this.active = Math.max(0, this.active - 1);
    const next = this.queue.shift();
    if (next) next();
  }

  async run(fn) {
    await this.acquire();
    try {
      return await fn();
    } finally {
      this.release();
    }
  }
}

class RateLimiter {
  constructor({ windowMs = 60000, max = 10, maxBuckets = 2000 } = {}) {
    this.windowMs = windowMs;
    this.max = max;
    this.maxBuckets = maxBuckets;
    this.buckets = new Map();
  }

  allow(key, now = Date.now()) {
    const id = String(key || 'unknown');
    let entry = this.buckets.get(id);
    if (!entry || now >= entry.resetAt) {
      if (!entry && this.buckets.size >= this.maxBuckets) {
        this.prune(now);
        if (this.buckets.size >= this.maxBuckets) {
          const oldest = this.buckets.keys().next().value;
          if (oldest !== undefined) this.buckets.delete(oldest);
        }
      }
      entry = { count: 0, resetAt: now + this.windowMs };
      this.buckets.set(id, entry);
    }
    entry.count += 1;
    return entry.count <= this.max;
  }

  prune(now = Date.now()) {
    for (const [key, entry] of this.buckets) {
      if (now >= entry.resetAt) this.buckets.delete(key);
    }
  }
}

function clientIp(request, { trustProxy = false } = {}) {
  if (trustProxy) {
    const xff = request.headers['x-forwarded-for'];
    if (typeof xff === 'string' && xff.trim()) {
      const first = xff.split(',')[0].trim();
      if (first) return first.slice(0, 64);
    }
    const realIp = request.headers['x-real-ip'];
    if (typeof realIp === 'string' && realIp.trim()) {
      return realIp.trim().slice(0, 64);
    }
  }
  return String(request.socket?.remoteAddress || 'unknown').slice(0, 64);
}

module.exports = {
  Semaphore,
  RateLimiter,
  clientIp
};
