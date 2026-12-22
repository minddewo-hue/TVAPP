(function () {
  'use strict';

  const TOKEN_KEY = 'familytv_admin_token';
  const nativeFetch = window.fetch.bind(window);
  let overlay = null;

  const BASE_PREFIX = (window.location.pathname === '/tv' || window.location.pathname.startsWith('/tv/'))
    ? '/tv'
    : '';

  function withBasePrefix(url) {
    if (!BASE_PREFIX || typeof url !== 'string') return url;
    if (url.startsWith('/') && !url.startsWith('//') && url !== BASE_PREFIX && !url.startsWith(BASE_PREFIX + '/')) {
      return BASE_PREFIX + url;
    }
    return url;
  }

  function stripBasePrefix(url) {
    if (BASE_PREFIX && typeof url === 'string' && url.startsWith(BASE_PREFIX + '/')) {
      return url.slice(BASE_PREFIX.length);
    }
    return url;
  }

  function readToken() {
    try {
      return localStorage.getItem(TOKEN_KEY) || '';
    } catch {
      return '';
    }
  }

  function writeToken(value) {
    try {
      if (value) localStorage.setItem(TOKEN_KEY, value);
      else localStorage.removeItem(TOKEN_KEY);
    } catch {}
  }

  async function logoutSession() {
    writeToken('');
    try {
      await nativeFetch(withBasePrefix('/api/auth/logout'), {
        method: 'POST',
        credentials: 'same-origin',
        headers: { 'Content-Type': 'application/json' },
        body: '{}'
      });
    } catch {}
    window.location.reload();
  }

  window.familyTvLogout = logoutSession;

  function ensureOverlay() {
    if (overlay) return overlay;
    const style = document.createElement('style');
    style.textContent = `
      .auth-overlay[hidden] { display: none; }
      .auth-overlay {
        position: fixed;
        inset: 0;
        z-index: 2147483647;
        display: grid;
        place-items: center;
        padding: 24px;
        color: #f4edda;
        background:
          radial-gradient(760px 520px at 12% -10%, rgba(242, 198, 109, 0.18), transparent 62%),
          radial-gradient(620px 480px at 96% 4%, rgba(121, 201, 181, 0.16), transparent 60%),
          rgba(5, 10, 8, 0.92);
        backdrop-filter: blur(14px);
        font-family: "PingFang SC", "Microsoft YaHei", "Segoe UI", sans-serif;
      }
      .auth-card {
        width: min(420px, 100%);
        padding: 30px;
        border: 1px solid rgba(241, 232, 205, 0.2);
        border-radius: 24px;
        background: linear-gradient(160deg, rgba(20, 32, 27, 0.98), rgba(10, 17, 14, 0.98));
        box-shadow: 0 24px 80px rgba(0, 0, 0, 0.45);
      }
      .auth-kicker {
        margin: 0 0 8px;
        color: #79c9b5;
        font-size: 11px;
        letter-spacing: 0.22em;
        font-weight: 700;
      }
      .auth-card h1 {
        margin: 0;
        font-family: "Noto Serif SC", "Songti SC", "STSong", "SimSun", serif;
        font-size: 30px;
        font-weight: 600;
      }
      .auth-card p {
        margin: 10px 0 22px;
        color: #a7b7ac;
        font-size: 13px;
        line-height: 1.7;
      }
      .auth-card label {
        display: block;
        margin-bottom: 8px;
        color: #d2e0db;
        font-size: 12px;
      }
      .auth-card input {
        width: 100%;
        height: 48px;
        padding: 0 14px;
        border: 1px solid rgba(241, 232, 205, 0.2);
        border-radius: 12px;
        outline: none;
        color: #f4edda;
        background: rgba(255, 255, 255, 0.04);
        font-size: 15px;
        letter-spacing: 0.08em;
      }
      .auth-card input:focus {
        border-color: #79c9b5;
        box-shadow: 0 0 0 3px rgba(121, 201, 181, 0.12);
      }
      .auth-card button {
        width: 100%;
        height: 48px;
        margin-top: 14px;
        border: 0;
        border-radius: 12px;
        color: #0b1210;
        background: linear-gradient(135deg, #f2c66d, #e8734a);
        font-size: 14px;
        font-weight: 700;
        cursor: pointer;
      }
      .auth-card button:disabled { opacity: 0.6; cursor: wait; }
      .auth-card button:hover { filter: brightness(1.05); }
      .auth-error {
        min-height: 20px;
        margin: 10px 0 0;
        color: #e07a63;
        font-size: 12px;
      }
      .auth-foot {
        display: flex;
        justify-content: space-between;
        gap: 12px;
        margin-top: 14px;
        color: #718078;
        font-size: 11px;
      }
      .auth-foot button {
        width: auto;
        height: auto;
        margin: 0;
        padding: 0;
        color: #a7b7ac;
        background: none;
        font-size: 11px;
        font-weight: 400;
      }
      .auth-foot button:hover { color: #f2c66d; }
    `;
    document.head.appendChild(style);

    overlay = document.createElement('div');
    overlay.className = 'auth-overlay';
    overlay.hidden = true;
    overlay.innerHTML = `
      <form class="auth-card" autocomplete="on">
        <p class="auth-kicker">FAMILY TV / ADMIN</p>
        <h1>管理员登录</h1>
        <p>输入服务端 ADMIN_TOKEN 进入后台。验证通过后将以安全 HttpOnly 会话保存登录状态。</p>
        <label for="authTokenInput">管理口令</label>
        <input id="authTokenInput" type="password" autocomplete="current-password"
          placeholder="ADMIN_TOKEN" spellcheck="false">
        <button type="submit" data-auth-submit>进入后台</button>
        <p class="auth-error" data-auth-error></p>
        <div class="auth-foot">
          <span>家庭放映室 · 后台保护</span>
          <button type="button" data-auth-clear>退出并清除会话</button>
        </div>
      </form>
    `;
    document.body.appendChild(overlay);

    const form = overlay.querySelector('form');
    const input = overlay.querySelector('#authTokenInput');
    const submitBtn = overlay.querySelector('[data-auth-submit]');
    const error = overlay.querySelector('[data-auth-error]');
    form.addEventListener('submit', async event => {
      event.preventDefault();
      const value = input.value.trim();
      if (!value) {
        error.textContent = '请输入管理口令';
        input.focus();
        return;
      }
      submitBtn.disabled = true;
      error.textContent = '';
      try {
        const res = await nativeFetch(withBasePrefix('/api/auth/login'), {
          method: 'POST',
          credentials: 'same-origin',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ token: value })
        });
        let data = {};
        try { data = await res.json(); } catch {}
        if (!res.ok) {
          writeToken('');
          error.textContent = data.message || '管理口令不正确';
          input.select();
          input.focus();
          return;
        }
        writeToken('');
        hideLogin();
        window.location.reload();
      } catch {
        error.textContent = '无法连接服务器，请稍后重试';
      } finally {
        submitBtn.disabled = false;
      }
    });
    overlay.querySelector('[data-auth-clear]').addEventListener('click', () => {
      logoutSession();
    });
    return overlay;
  }

  function showLogin(message) {
    ensureOverlay();
    if (!overlay) return;
    const error = overlay.querySelector('[data-auth-error]');
    if (error && message !== undefined) error.textContent = message;
    overlay.hidden = false;
    const input = overlay.querySelector('#authTokenInput');
    if (input) {
      input.value = '';
      setTimeout(() => input.focus(), 60);
    }
  }

  function hideLogin() {
    if (overlay) overlay.hidden = true;
  }

  function requestUrl(input) {
    if (typeof input === 'string') return input;
    return input && input.url ? input.url : '';
  }

  function rewriteInput(input) {
    if (!BASE_PREFIX) return input;
    if (typeof input === 'string') return withBasePrefix(input);
    if (typeof Request !== 'undefined' && input instanceof Request) {
      try {
        const parsed = new URL(input.url, window.location.origin);
        if (parsed.origin === window.location.origin) {
          const rewritten = withBasePrefix(parsed.pathname) + parsed.search + parsed.hash;
          if (rewritten !== parsed.pathname + parsed.search + parsed.hash) {
            return new Request(rewritten, input);
          }
        }
      } catch {}
    }
    return input;
  }

  function withAdminToken(input, init) {
    const url = stripBasePrefix(requestUrl(input));
    const token = readToken();
    if (!url.startsWith('/api/')) {
      return { input, init };
    }
    if (typeof Request !== 'undefined' && input instanceof Request) {
      const headers = new Headers(input.headers);
      if (token) headers.set('X-Admin-Token', token);
      return { input: new Request(input, { headers, credentials: 'same-origin' }), init };
    }
    const options = init ? { ...init } : {};
    if (!options.credentials) options.credentials = 'same-origin';
    if (token) {
      const headers = new Headers(options.headers || {});
      headers.set('X-Admin-Token', token);
      options.headers = headers;
    }
    return { input, init: options };
  }

  window.fetch = async function (input, init) {
    const targetInput = rewriteInput(input);
    const url = stripBasePrefix(requestUrl(targetInput));
    const wrapped = withAdminToken(targetInput, init);
    const response = await nativeFetch(wrapped.input, wrapped.init);
    if (response.status === 401 && url.startsWith('/api/') && url !== '/api/auth/login') {
      showLogin('登录已失效或需要管理员口令');
    }
    return response;
  };

  if (BASE_PREFIX && typeof window.EventSource === 'function') {
    const NativeEventSource = window.EventSource;
    window.EventSource = function (url, config) {
      return new NativeEventSource(withBasePrefix(url), config);
    };
    window.EventSource.prototype = NativeEventSource.prototype;
  }

  if (BASE_PREFIX) {
    document.addEventListener('click', (event) => {
      const anchor = event.target && event.target.closest ? event.target.closest('a[href]') : null;
      if (!anchor) return;
      const href = anchor.getAttribute('href');
      if (href && href.startsWith('/') && !href.startsWith('//') && href !== BASE_PREFIX && !href.startsWith(BASE_PREFIX + '/')) {
        anchor.setAttribute('href', BASE_PREFIX + href);
      }
    }, true);
  }

  async function checkAuth() {
    try {
      const response = await window.fetch('/api/auth/status', { cache: 'no-store' });
      if (!response.ok) return;
      const data = await response.json();
      window.__authStatus = data;
      if (data.required && !data.authenticated) showLogin('');
      else hideLogin();
    } catch {
      // The page's own status panel reports an unreachable server.
    }
  }

  function start() {
    ensureOverlay();
    checkAuth();
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', start, { once: true });
  } else {
    start();
  }
})();
