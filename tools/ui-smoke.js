const fs = require('fs');

const port = process.env.CDP_PORT || '9224';
const baseUrl = process.env.BASE_URL || 'http://192.168.2.53:8787';
const deviceId = process.env.DEVICE_ID || '6492cef838ac475f9ee384aa494007d2';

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
    width, height, deviceScaleFactor: 2, mobile: width < 700
  });
  await send('Page.navigate', { url });
  await sleep(2200);

  const evaluate = async expression => {
    const result = await send('Runtime.evaluate', {
      expression,
      awaitPromise: true,
      returnByValue: true
    });
    if (result.exceptionDetails) {
      throw new Error(result.exceptionDetails.text);
    }
    return result.result.value;
  };
  const screenshot = async output => {
    const metrics = await send('Page.getLayoutMetrics');
    const size = metrics.cssContentSize;
    const shot = await send('Page.captureScreenshot', {
      format: 'png',
      captureBeyondViewport: true,
      clip: {
        x: 0,
        y: 0,
        width: Math.ceil(size.width),
        height: Math.ceil(Math.min(size.height, 3000)),
        scale: 1
      }
    });
    fs.writeFileSync(output, Buffer.from(shot.data, 'base64'));
  };
  const close = async () => {
    await send('Page.close').catch(() => {});
    socket.close();
  };
  return { evaluate, screenshot, close, errors };
}

async function main() {
  const admin = await openPage(baseUrl + '/advanced', 1440, 1100);
  const summary = await admin.evaluate(`(() => ({
    title: document.title,
    devices: document.querySelectorAll('#deviceList .device-card').length,
    queue: document.querySelectorAll('#playlist .queue-item').length,
    subtitleButtons: document.querySelectorAll('#playlist [data-subtitle]').length,
    reportToday: document.querySelector('#reportToday').textContent.trim(),
    autoPlayNext: document.querySelector('#playbackAutoPlayNext').checked,
    postWatchQuiz: document.querySelector('#playbackPostWatchQuiz').checked
  }))()`);
  console.log('admin summary:', JSON.stringify(summary));
  console.log('admin errors:', JSON.stringify(admin.errors));
  if (summary.devices !== 1 || summary.queue < 1 || summary.subtitleButtons !== summary.queue) {
    throw new Error('admin page did not render devices or queue');
  }

  await admin.evaluate(`document.querySelector('#playlist [data-subtitle]').click()`);
  await sleep(1200);
  console.log('admin errors after subtitle click:', JSON.stringify(admin.errors));
  const subtitle = await admin.evaluate(`(() => ({
    visible: document.querySelector('#subtitleModal').classList.contains('show'),
    textLength: document.querySelector('#subtitleText').value.length,
    hint: document.querySelector('#subtitleHint').textContent.trim()
  }))()`);
  console.log('subtitle modal:', JSON.stringify(subtitle));
  if (!subtitle.visible || subtitle.textLength < 1) {
    throw new Error('subtitle modal did not load the test subtitle');
  }
  await admin.screenshot('admin_subtitle.png');
  await admin.evaluate(`document.querySelector('#saveSubtitleBtn').click()`);
  await sleep(900);
  const saved = await admin.evaluate(`({
    closed: !document.querySelector('#subtitleModal').classList.contains('show'),
    toast: document.querySelector('#toast').textContent.trim()
  })`);
  console.log('subtitle save:', JSON.stringify(saved));
  if (!saved.closed || !saved.toast.includes('已保存')) {
    throw new Error('subtitle save did not complete');
  }

  await admin.evaluate(`(() => {
    document.querySelector('#playbackAutoPlayNext').checked = true;
    document.querySelector('#playbackPostWatchQuiz').checked = true;
    document.querySelector('#savePlaybackBtn').click();
  })()`);
  await sleep(700);
  const goalToast = await admin.evaluate(`document.querySelector('#toast').textContent.trim()`);
  console.log('playback save:', goalToast);
  if (!goalToast.includes('已保存')) throw new Error('playback save failed');
  await admin.screenshot('admin_final.png');
  if (admin.errors.length) throw new Error('admin console errors: ' + admin.errors.join(' | '));
  await admin.close();

  const mobile = await openPage(baseUrl + '/advanced', 390, 844);
  const mobileLayout = await mobile.evaluate(`(() => {
    const actions = [...document.querySelectorAll('#playlist .queue-actions')];
    const last = actions[actions.length - 1];
    const rect = last ? last.getBoundingClientRect() : null;
    return {
      innerWidth: window.innerWidth,
      scrollWidth: document.documentElement.scrollWidth,
      deviceCard: Boolean(document.querySelector('#deviceList .device-card')),
      queueCount: actions.length,
      actionsLeft: rect ? Math.round(rect.left) : null,
      actionsRight: rect ? Math.round(rect.right) : null
    };
  })()`);
  console.log('mobile layout:', JSON.stringify(mobileLayout));
  if (mobileLayout.scrollWidth > mobileLayout.innerWidth + 2
      || !mobileLayout.deviceCard
      || mobileLayout.actionsRight > mobileLayout.innerWidth + 1
      || mobileLayout.actionsLeft < -1) {
    throw new Error('mobile admin layout overflows horizontally');
  }
  await mobile.evaluate(`document.querySelector('#playlist [data-subtitle]').click()`);
  await sleep(900);
  const mobileModal = await mobile.evaluate(`(() => {
    const rect = document.querySelector('#subtitleModal .modal-card').getBoundingClientRect();
    return {
      left: Math.round(rect.left),
      right: Math.round(rect.right),
      width: Math.round(rect.width),
      innerWidth: window.innerWidth
    };
  })()`);
  console.log('mobile modal:', JSON.stringify(mobileModal));
  if (mobileModal.left < 0 || mobileModal.right > mobileModal.innerWidth + 1) {
    throw new Error('mobile subtitle modal overflows horizontally');
  }
  if (mobile.errors.length) throw new Error('mobile console errors: ' + mobile.errors.join(' | '));
  await mobile.close();

  const remote = await openPage(baseUrl + '/remote?deviceId=' + deviceId, 390, 844);
  const remoteSummary = await remote.evaluate(`(() => ({
    title: document.title,
    target: document.querySelector('#targetDevice').value,
    state: document.querySelector('#nowState').textContent.trim(),
    queue: document.querySelectorAll('[data-play]').length
  }))()`);
  console.log('remote summary:', JSON.stringify(remoteSummary));
  if (remoteSummary.target !== deviceId || remoteSummary.queue < 1) {
    throw new Error('remote page did not select the target device');
  }
  await remote.evaluate(`document.querySelector('#playBtn').click()`);
  await sleep(1800);
  const paused = await remote.evaluate(`document.querySelector('#nowState').textContent.trim()`);
  console.log('remote pause state:', paused);
  await remote.screenshot('remote_paused.png');
  await remote.evaluate(`document.querySelector('#playBtn').click()`);
  await sleep(1800);
  const playing = await remote.evaluate(`document.querySelector('#nowState').textContent.trim()`);
  console.log('remote resume state:', playing);
  if (!paused.includes('暂停') || !playing.includes('播放')) {
    throw new Error('remote command state did not update');
  }
  if (remote.errors.length) throw new Error('remote console errors: ' + remote.errors.join(' | '));
  await remote.close();
}

main().catch(error => {
  console.error(error.message);
  process.exit(1);
});
