const fs = require('fs');

const port = process.env.CDP_PORT || '9224';
const url = process.argv[2];
const output = process.argv[3] || 'capture.png';
const width = Number(process.argv[4] || 390);
const height = Number(process.argv[5] || 844);

async function main() {
  if (!url) throw new Error('Usage: node capture-page.js <url> [output] [width] [height]');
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
  socket.onmessage = event => {
    const message = JSON.parse(event.data);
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
  await send('Emulation.setDeviceMetricsOverride', {
    width, height, deviceScaleFactor: 2, mobile: true
  });
  await send('Page.navigate', { url });
  await new Promise(resolve => setTimeout(resolve, 2500));
  const screenshot = await send('Page.captureScreenshot', { format: 'png' });
  fs.writeFileSync(output, Buffer.from(screenshot.data, 'base64'));
  await send('Page.close').catch(() => {});
  socket.close();
}

main().catch(error => {
  console.error(error.message);
  process.exit(1);
});
