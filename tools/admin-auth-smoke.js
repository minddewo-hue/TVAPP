const fs = require('fs');

const port = process.env.CDP_PORT || '9224';
const baseUrl = process.env.BASE_URL || 'http://127.0.0.1:8787';
const token = process.env.ADMIN_TOKEN || '';
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));

async function openPage(url, width, height) {
  const target = await (await fetch(
    `http://127.0.0.1:${port}/json/new?${encodeURIComponent(url)}`,
    { method: 'PUT' }
  )).json();
  const socket = new WebSocket(target.webSocketDebuggerUrl);
  await new Promise((resolve, reject) => {
    socket.onopen = resolve;
    socket.onerror = reject;
  });
  let nextId = 0;
  const pending = new Map();
  const errors = [];
  socket.onmessage = event => {
    const message = JSON.parse(event.data);
    if (message.method === 'Runtime.exceptionThrown') {
      const details = message.params.exceptionDetails;
      errors.push(details.exception && details.exception.description
        ? details.exception.description
        : details.text);
    }
    if (message.method === 'Runtime.consoleAPICalled' && message.params.type === 'error') {
      errors.push(message.params.args.map(arg => arg.value || arg.description).join(' '));
    }
    if (!message.id || !pending.has(message.id)) return;
    const entry = pending.get(message.id);
    pending.delete(message.id);
    if (message.error) entry.reject(new Error(message.error.message));
    else entry.resolve(message.result);
  };
  const send = (method, params = {}) => new Promise((resolve, reject) => {
    const id = ++nextId;
    pending.set(id, { resolve, reject });
    socket.send(JSON.stringify({ id, method, params }));
  });
  await send('Page.enable');
  await send('Runtime.enable');
  await send('Emulation.setDeviceMetricsOverride', {
    width, height, deviceScaleFactor: 1, mobile: false
  });
  await send('Page.navigate', { url });
  await sleep(2500);

  const evaluate = async expression => {
    let lastError = '';
    for (let attempt = 0; attempt < 12; attempt++) {
      const result = await send('Runtime.evaluate', {
        expression,
        awaitPromise: true,
        returnByValue: true
      });
      if (!result.exceptionDetails) {
        return result.result.value;
      }
      const details = result.exceptionDetails;
      lastError = details.exception && details.exception.description
        ? details.exception.description
        : details.text;
      await sleep(500);
    }
    throw new Error(lastError);
  };
  const screenshot = async output => {
    const shot = await send('Page.captureScreenshot', { format: 'png' });
    fs.writeFileSync(output, Buffer.from(shot.data, 'base64'));
  };
  const close = async () => {
    await send('Page.close').catch(() => {});
    socket.close();
  };
  const reload = async () => {
    await send('Page.reload');
    await sleep(2500);
  };
  return { evaluate, screenshot, close, reload, errors };
}

async function main() {
  if (!token) throw new Error('ADMIN_TOKEN is required');

  const page = await openPage(baseUrl + '/advanced', 1440, 1100);
  await page.evaluate(`localStorage.removeItem('familytv_admin_token')`);
  await page.reload();
  const login = await page.evaluate(`(() => {
    const overlay = document.querySelector('.auth-overlay');
    return {
      title: document.title,
      visible: Boolean(overlay) && !overlay.hidden,
      hasInput: Boolean(document.querySelector('#authTokenInput')),
      heading: document.querySelector('.auth-card h1')
        ? document.querySelector('.auth-card h1').textContent.trim() : ''
    };
  })()`);
  console.log('login overlay:', JSON.stringify(login));
  if (!login.visible || !login.hasInput) {
    throw new Error('login overlay did not appear for an unauthenticated admin');
  }
  await page.screenshot('build/admin_login.png');

  await page.evaluate(`(() => {
    const input = document.querySelector('#authTokenInput');
    input.value = ${JSON.stringify(token)};
    document.querySelector('form.auth-card').requestSubmit();
    return true;
  })()`).catch(() => {});
  await sleep(4000);

  const admin = await page.evaluate(`(() => {
    const overlay = document.querySelector('.auth-overlay');
    return {
      overlayHidden: Boolean(overlay) && overlay.hidden,
      tokenPresent: Boolean(localStorage.getItem('familytv_admin_token')),
      authStatus: window.__authStatus || null,
      devices: document.querySelectorAll('#deviceList .device-card').length,
      queue: document.querySelectorAll('#playlist .queue-item').length,
      inventory: Boolean(document.querySelector('#smartLowWatermark')),
      trustedAuthors: document.querySelector('#smartTrustedAuthors')
        ? document.querySelector('#smartTrustedAuthors').value : null,
      bodyText: document.body.innerText.slice(0, 400)
    };
  })()`);
  console.log('admin summary:', JSON.stringify(admin));
  if (!admin.overlayHidden || admin.devices < 1 || admin.queue < 1
      || !admin.inventory) {
    const diagnostics = await page.evaluate(`(async () => {
      const overlay = document.querySelector('.auth-overlay');
      let status = null;
      try {
        const response = await fetch('/api/auth/status', { cache: 'no-store' });
        status = { ok: response.ok, status: response.status, body: await response.text() };
      } catch (error) {
        status = { error: String(error) };
      }
      return {
        overlayHidden: overlay ? overlay.hidden : null,
        overlayDisplay: overlay ? getComputedStyle(overlay).display : null,
        tokenPresent: Boolean(localStorage.getItem('familytv_admin_token')),
        status
      };
    })()`);
    console.log('diagnostics:', JSON.stringify(diagnostics));
    console.log('console errors:', JSON.stringify(page.errors));
    throw new Error('admin page did not unlock or render policy controls');
  }
  await page.screenshot('build/admin_dashboard.png');

  const controls = await page.evaluate(`(async () => {
    const config = await (await fetch('/api/config', { cache: 'no-store' })).json();
    const smart = await (await fetch('/api/smart/config', { cache: 'no-store' })).json();
    const field = id => document.querySelector('#' + id);
    const value = id => (field(id) ? field(id).value : null);
    return {
      scheduleEnabled: field('scheduleEnabled') ? field('scheduleEnabled').checked : null,
      weekdayStart: value('scheduleWeekdayStart'),
      bedtime: value('scheduleBedtime'),
      hardStop: field('scheduleHardStop') ? field('scheduleHardStop').checked : null,
      hint: field('scheduleHint') ? field('scheduleHint').textContent : '',
      unlockDisabled: field('scheduleUnlockBtn') ? field('scheduleUnlockBtn').disabled : null,
      stock: value('smartLowWatermark'),
      saveButton: Boolean(field('saveScheduleBtn')),
      expected: {
        enabled: Boolean(config.schedule.enabled),
        weekdayStart: config.schedule.weekdayStart,
        bedtime: config.schedule.bedtime,
        hardStop: config.schedule.hardStop !== false,
        stock: Number(smart.config.lowWatermark)
      }
    };
  })()`);
  console.log('schedule/smart controls:', JSON.stringify(controls));
  if (controls.scheduleEnabled !== controls.expected.enabled
      || controls.weekdayStart !== controls.expected.weekdayStart
      || controls.bedtime !== controls.expected.bedtime
      || controls.hardStop !== controls.expected.hardStop
      || controls.unlockDisabled !== !controls.expected.enabled
      || !controls.saveButton
      || Number(controls.stock) !== controls.expected.stock) {
    throw new Error('schedule form or inventory field did not render the saved config');
  }

  const action = process.env.SCHEDULE_ACTION || '';
  if (action === 'enable' || action === 'disable') {
    const later = new Date(Date.now() + 60 * 60000);
    later.setSeconds(0, 0);
    later.setMinutes(Math.ceil(later.getMinutes() / 5) * 5);
    const pad = value => String(value).padStart(2, '0');
    const blockedStart = `${pad(later.getHours())}:${pad(later.getMinutes())}`;
    const saved = await page.evaluate(`(async () => {
      const set = (id, value) => { document.querySelector('#' + id).value = value; };
      document.querySelector('#scheduleEnabled').checked = ${action === 'enable'};
      if (${action === 'enable'}) {
        set('scheduleWeekdayStart', ${JSON.stringify(blockedStart)});
        set('scheduleWeekdayEnd', '20:30');
        set('scheduleBedtime', '21:00');
      }
      document.querySelector('#scheduleEnabled').scrollIntoView({ block: 'center' });
      document.querySelector('#saveScheduleBtn').click();
      await new Promise(resolve => setTimeout(resolve, 1800));
      const status = await (await fetch('/api/status', { cache: 'no-store' })).json();
      return {
        toast: document.querySelector('#toast').textContent,
        hint: document.querySelector('#scheduleHint').textContent,
        enabled: Boolean(status.schedule.enabled),
        weekdayStart: status.schedule.weekdayStart,
        blocked: Boolean(status.schedule.blocked),
        reason: status.schedule.reason
      };
    })()`);
    console.log(`schedule ${action} via admin UI:`, JSON.stringify(saved));
    await page.screenshot('build/admin_schedule.png');
    const expectEnabled = action === 'enable';
    const expectHint = expectEnabled ? '时段外将停止播放' : '当前未启用观看时段';
    if (saved.enabled !== expectEnabled || saved.blocked !== expectEnabled
        || !saved.toast.includes('已保存') || saved.hint !== expectHint) {
      throw new Error('schedule save from the admin UI did not take effect');
    }
  }
  if (page.errors.length) {
    throw new Error('admin console errors: ' + page.errors.join(' | '));
  }
  await page.close();
}

main().catch(error => {
  console.error(error.message);
  process.exit(1);
});
