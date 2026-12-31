const assert = require('node:assert/strict');
const { createHash } = require('node:crypto');
const { readFile } = require('node:fs/promises');
const { existsSync } = require('node:fs');
const { spawn } = require('node:child_process');
const net = require('node:net');
const path = require('node:path');
const { chromium } = require('playwright');

async function port() {
  const server = net.createServer();
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const value = server.address().port;
  server.close();
  return value;
}
async function waitServer(url) {
  for (let attempt = 0; attempt < 60; attempt++) {
    try { if ((await fetch(url)).ok) return; } catch { /* Starting. */ }
    await new Promise((resolve) => setTimeout(resolve, 250));
  }
  throw new Error('Web development server did not start.');
}
async function transfer(sender, receiver, name, contents) {
  await sender.locator('#file-input').setInputFiles({ name, mimeType: 'application/octet-stream', buffer: contents });
  await sender.locator('#send-file').click();
  await receiver.locator('#incoming-panel').waitFor({ state: 'visible', timeout: 20000 });
  await receiver.locator('#accept-file').click();
  await receiver.locator('#save-file').waitFor({ state: 'visible', timeout: 30000 });
  const downloadPromise = receiver.waitForEvent('download');
  await receiver.locator('#save-file').click();
  const download = await downloadPromise;
  const result = await readFile(await download.path());
  assert.equal(download.suggestedFilename(), name);
  assert.equal(createHash('sha256').update(result).digest('hex'),
    createHash('sha256').update(contents).digest('hex'));
  await sender.getByText(/Delivered and SHA-256 verified/).waitFor({ timeout: 30000 });
}

(async () => {
  const listen = await port();
  const url = `http://127.0.0.1:${listen}`;
  const server = spawn(process.execPath, ['dev-server.mjs'], {
    cwd: path.join(__dirname, '..'), env: { ...process.env, PORT: String(listen) },
    stdio: 'ignore',
  });
  let browser;
  try {
    await waitServer(url);
    browser = await chromium.launch({ executablePath: existsSync(chromium.executablePath())
      ? chromium.executablePath() : '/usr/bin/chromium', headless: true,
      args: ['--no-sandbox', '--disable-features=WebRtcHideLocalIpsWithMdns',
        '--force-webrtc-ip-handling-policy=default_public_and_private_interfaces'] });
    const first = await browser.newPage({ acceptDownloads: true });
    const second = await browser.newPage({ acceptDownloads: true });
    const errors = [];
    for (const page of [first, second]) page.on('pageerror', (error) => errors.push(error.message));
    await first.goto(url);
    await first.locator('#create-room').click();
    try { await first.locator('#room-panel').waitFor({ state: 'visible', timeout: 30000 }); }
    catch (error) {
      console.error('Room creation status:', await first.locator('#connection-status').textContent(), errors,
        await first.evaluate(() => window.__pitlaneDebug?.()));
      throw error;
    }
    assert.match(await first.locator('.pair-note').textContent(), /both devices/);
    const link = await first.locator('#room-link').inputValue();
    assert.match(link, /#key=/);
    await second.goto(link);
    try {
      for (const page of [first, second]) {
        await page.getByText(/Connected securely/).waitFor({ timeout: 30000 });
      }
    } catch (error) {
      console.error('Pairing status:', await first.locator('#connection-status').textContent(),
        await second.locator('#connection-status').textContent(), errors,
        await first.evaluate(() => window.__pitlaneDebug?.()),
        await second.evaluate(() => window.__pitlaneDebug?.()));
      throw error;
    }
    await transfer(first, second, 'first.bin', Buffer.from('Pitlane browser transfer\n'.repeat(4096)));
    await transfer(second, first, 'reply.bin', Buffer.from('Back to first device\n'.repeat(3072)));
    assert.deepEqual(errors, []);
    console.log('Browser smoke passed: QR link pairing and verified transfers in both directions.');
  } finally {
    await browser?.close();
    server.kill();
  }
})().catch((error) => { console.error(error); process.exitCode = 1; });
