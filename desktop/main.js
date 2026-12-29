const { app, BrowserWindow, clipboard, dialog, ipcMain, shell } = require('electron');
const { execFile, spawn } = require('node:child_process');
const { stat } = require('node:fs/promises');
const path = require('node:path');
const { StringDecoder } = require('node:string_decoder');
const { pathToFileURL } = require('node:url');
const { promisify } = require('node:util');
const QRCode = require('qrcode');
const { joinHotspot } = require('./wifi-join');
const { startResponder, discover } = require('./discovery');

const exec = promisify(execFile);
const pagePath = path.join(__dirname, 'index.html');
const pageUrl = pathToFileURL(pagePath).href;
const engineName = process.platform === 'win32' ? 'dropbox.exe' : 'dropbox';
const engine = app.isPackaged
  ? path.join(process.resourcesPath, 'bin', engineName)
  : path.join(__dirname, '..', 'target', 'release', engineName);
const invitePattern = /^dropbox-v1:\/\/[^\s/]{1,96}\/[\da-f]{64}\/[\da-f]{64}$/i;

let window;
let file;
let output;
let addresses = [];
let job;
let nextId = 0;
let cameraAllowed = false;

function handle(channel, fn) {
  ipcMain.handle(`pitlane:${channel}`, (event, ...args) => {
    const sender = event.senderFrame;
    if (!window || event.sender !== window.webContents
        || sender !== window.webContents.mainFrame || sender.url !== pageUrl) {
      throw new Error('The desktop window could not be verified.');
    }
    return fn(...args);
  });
}

function requireIdle() {
  if (job) throw new Error('Finish or stop the current transfer first.');
}

function cleanError(value) {
  return String(value)
    .replace(/dropbox-v1:\/\/\S+/gi, '[invitation hidden]')
    .replace(/[\x00-\x1f\x7f]/g, ' ')
    .trim()
    .slice(0, 500);
}

async function selectFile(selected) {
  requireIdle();
  if (typeof selected !== 'string' || !path.isAbsolute(selected)) {
    throw new Error('Choose a file on this computer.');
  }
  const metadata = await stat(selected);
  if (!metadata.isFile()) throw new Error('Choose one file to send.');
  requireIdle();
  file = selected;
  return { name: path.basename(selected), size: metadata.size };
}

async function localAddresses() {
  const { stdout } = await exec(engine, ['--events', 'addresses'], {
    timeout: 5000,
    maxBuffer: 128 * 1024,
    windowsHide: true,
  });
  addresses = stdout.trim().split('\n').filter(Boolean).map((line) => JSON.parse(line))
    .filter((item) => item.type === 'address'
      && typeof item.address === 'string'
      && typeof item.interface === 'string'
      && typeof item.listen === 'string');
  return addresses;
}

function sendEvent(current, event) {
  if (window && !window.isDestroyed() && job === current) {
    window.webContents.send('pitlane:event', { ...event, id: current.id });
  }
}

function engineEvent(current, event) {
  if (current.cancelled || !event || typeof event !== 'object') return;
  switch (event.type) {
    case 'phase':
      if (['preparing', 'connecting', 'waiting', 'retrying'].includes(event.phase)) {
        sendEvent(current, { type: 'phase', phase: event.phase });
      }
      break;
    case 'invitation':
      if (current.mode === 'receive' && typeof event.value === 'string'
          && invitePattern.test(event.value)) {
        current.invitation = event.value;
        QRCode.toDataURL(event.value, { errorCorrectionLevel: 'M', margin: 2, width: 320 })
          .then((qr) => sendEvent(current, { type: 'invitation', value: event.value, qr }))
          .catch(() => sendEvent(current, { type: 'invitation', value: event.value }));
      }
      break;
    case 'progress':
      if (Number.isSafeInteger(event.bytes) && Number.isSafeInteger(event.total)
          && event.bytes >= 0 && event.bytes <= event.total
          && Number.isFinite(event.elapsed_ms) && event.elapsed_ms >= 0) {
        sendEvent(current, {
          type: 'progress', bytes: event.bytes, total: event.total, elapsed_ms: event.elapsed_ms,
        });
      }
      break;
    case 'completed':
      if (Number.isSafeInteger(event.bytes) && event.bytes >= 0
          && Number.isSafeInteger(event.resumed_from)
          && event.resumed_from >= 0 && event.resumed_from <= event.bytes) {
        current.result = {
          type: 'completed',
          bytes: event.bytes,
          resumed_from: event.resumed_from,
          name: typeof event.path === 'string' ? path.basename(event.path) : current.name,
        };
      }
      break;
    case 'error':
      if (typeof event.message === 'string') current.error = cleanError(event.message);
      break;
  }
}

function startJob(mode, args, invitation) {
  requireIdle();
  const child = spawn(engine, ['--events', ...args], {
    stdio: ['pipe', 'pipe', 'pipe'],
    windowsHide: true,
  });
  const current = { id: ++nextId, mode, child, name: file ? path.basename(file) : '' };
  job = current;
  const decoder = new StringDecoder('utf8');
  let pending = '';
  const consume = (text) => {
    if (current.cancelled) return;
    pending += text;
    const lines = pending.split('\n');
    pending = lines.pop();
    try {
      if (pending.length > 16_384) throw new Error();
      for (const line of lines) {
        if (line.length > 16_384) throw new Error();
        if (line.trim()) engineEvent(current, JSON.parse(line));
      }
    } catch {
      current.error = 'The transfer engine returned an unreadable message.';
      child.kill();
    }
  };
  child.stdout.on('data', (bytes) => consume(decoder.write(bytes)));
  child.stdout.on('end', () => consume(decoder.end() + '\n'));
  child.stderr.resume();
  child.once('error', (error) => { current.error = cleanError(error.message); });
  child.stdin.on('error', (error) => {
    if (error.code !== 'EPIPE') current.error = cleanError(error.message);
  });
  child.once('close', (code) => {
    if (job !== current) return;
    if (current.cancelled) sendEvent(current, { type: 'cancelled' });
    else if (code === 0 && current.result && !current.error) sendEvent(current, current.result);
    else sendEvent(current, {
      type: 'error',
      message: current.error || 'The transfer stopped before receiving confirmation.',
    });
    job = null;
  });
  child.stdin.end(invitation ? `${invitation}\n` : undefined);
  return current.id;
}

handle('setup', async () => {
  try {
    return { folder: path.basename(output), addresses: await localAddresses() };
  } catch {
    throw new Error('Could not start the transfer engine. Make sure the app is fully extracted.');
  }
});
handle('refresh-addresses', async () => {
  requireIdle();
  return localAddresses();
});
handle('camera-permission', (allowed) => {
  cameraAllowed = allowed === true;
});
handle('open-wifi-settings', async () => {
  if (process.platform === 'win32') return shell.openExternal('ms-settings:network-wifi');
  if (process.platform === 'darwin') return shell.openExternal('x-apple.systempreferences:com.apple.preference.network');
  for (const [program, args] of [['gnome-control-center', ['wifi']], ['nm-connection-editor', []]]) {
    try {
      await new Promise((resolve, reject) => {
        const child = spawn(program, args, { stdio: 'ignore', detached: true });
        child.once('error', reject);
        child.once('spawn', () => { child.unref(); resolve(); });
      });
      return;
    } catch { /* Try the next settings app. */ }
  }
  throw new Error('Open your computer’s Wi-Fi settings to join the phone hotspot.');
});
handle('join-hotspot', async (ssid, password) => {
  requireIdle();
  await joinHotspot(ssid, password);
  return localAddresses();
});
handle('discover', discover);
handle('pick-file', async () => {
  requireIdle();
  const selection = await dialog.showOpenDialog(window, { properties: ['openFile'] });
  return selection.canceled ? null : selectFile(selection.filePaths[0]);
});
handle('drop-file', selectFile);
handle('pick-folder', async () => {
  requireIdle();
  const selection = await dialog.showOpenDialog(window, {
    defaultPath: output, properties: ['openDirectory', 'createDirectory'],
  });
  if (selection.canceled) return null;
  requireIdle();
  output = selection.filePaths[0];
  return path.basename(output) || output;
});
handle('send', (value) => {
  requireIdle();
  if (!file) throw new Error('Choose a file first.');
  const invitation = typeof value === 'string' ? value.trim() : '';
  if (!invitePattern.test(invitation)) throw new Error('Paste the complete invite code from the receiver.');
  return startJob('send', ['send', '--invite-stdin', '--retries', '2', '--', file], invitation);
});
handle('receive', (listen) => {
  requireIdle();
  if (!addresses.some((option) => option.listen === listen)) {
    throw new Error('Choose a local network address.');
  }
  return startJob('receive', ['receive', '--output', output, '--listen', listen]);
});
handle('cancel', () => {
  if (job) {
    job.cancelled = true;
    job.child.kill();
  }
});
handle('copy-invite', () => {
  if (!job?.invitation || job.cancelled) throw new Error('There is no active invite to copy.');
  clipboard.writeText(job.invitation);
});

function openWindow() {
  output = app.getPath('downloads');
  file = null;
  window = new BrowserWindow({
    title: 'Pitlane', width: 1240, height: 880, minWidth: 380, minHeight: 600,
    backgroundColor: '#101216', show: false, autoHideMenuBar: true,
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true, sandbox: true, nodeIntegration: false, spellcheck: false,
    },
  });
  window.webContents.setWindowOpenHandler(() => ({ action: 'deny' }));
  window.webContents.on('will-navigate', (event) => event.preventDefault());
  window.webContents.session.setPermissionRequestHandler((contents, permission, callback, details) => {
    callback(contents === window.webContents && permission === 'media' && cameraAllowed
      && details.mediaTypes?.includes('video') && !details.mediaTypes?.includes('audio'));
  });
  window.once('ready-to-show', () => window?.show());
  window.once('closed', () => {
    cameraAllowed = false;
    if (job) {
      job.cancelled = true;
      job.child.kill();
      job = null;
    }
    window = null;
  });
  window.loadFile(pagePath);
}

app.whenReady().then(() => { startResponder(); openWindow(); });
app.on('activate', () => { if (!window) openWindow(); });
app.on('window-all-closed', () => { if (process.platform !== 'darwin') app.quit(); });
