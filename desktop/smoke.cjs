const assert = require('node:assert/strict');
const { createHash, randomBytes } = require('node:crypto');
const { mkdtemp, mkdir, writeFile, readFile, rm } = require('node:fs/promises');
const os = require('node:os');
const path = require('node:path');
const { _electron: electron } = require('playwright');
const { expect } = require('playwright/test');

(async () => {
  const workspace = await mkdtemp(path.join(os.tmpdir(), 'pitlane-ui-'));
  const apps = [];
  try {
    const destination = path.join(workspace, 'received');
    const source = path.join(workspace, 'sample.bin');
    const contents = randomBytes(16 * 1024 * 1024);
    await mkdir(destination);
    await writeFile(source, contents);
    async function launch() {
      const instance = await electron.launch({
        args: [__dirname], chromiumSandbox: true, timeout: 30000,
      });
      apps.push(instance);
      const page = await instance.firstWindow();
      const failures = [];
      page.on('pageerror', (error) => failures.push(error.message));
      await expect(page.locator('#status-text')).toHaveText('Ready to transfer');
      await expect(page.locator('#address-select option')).not.toHaveCount(1);
      return { instance, page, failures };
    }
    const receiver = await launch();
    if (process.env.PITLANE_SMOKE_SCREENSHOT) {
      await receiver.page.screenshot({ path: process.env.PITLANE_SMOKE_SCREENSHOT, fullPage: true });
    }
    await receiver.instance.evaluate(({ dialog }, folder) => {
      dialog.showOpenDialog = async () => ({ canceled: false, filePaths: [folder] });
    }, destination);
    await receiver.page.locator('#receive-tab').click();
    await receiver.page.locator('#choose-folder').click();
    await expect(receiver.page.locator('#folder-name')).toHaveText('received');
    await receiver.page.locator('#receive-panel > .connection-settings summary').click();
    await receiver.page.locator('#address-select').selectOption('127.0.0.1:0');
    await receiver.page.locator('#receive-button').click();
    await expect(receiver.page.locator('#invitation-box')).toBeVisible();
    // A cancelled listener must release its process so another can start.
    await receiver.page.locator('#cancel-button').click();
    await expect(receiver.page.locator('#cancel-button')).toBeHidden();
    await receiver.page.locator('#receive-button').click();
    await expect(receiver.page.locator('#invitation-code')).toHaveValue(/^dropbox-v1:/);
    const invitation = await receiver.page.locator('#invitation-code').inputValue();
    const sender = await launch();
    await sender.instance.evaluate(({ dialog }, file) => {
      dialog.showOpenDialog = async () => ({ canceled: false, filePaths: [file] });
    }, source);
    await sender.page.locator('#choose-file').click();
    await expect(sender.page.locator('#file-name')).toHaveText('sample.bin');
    await sender.page.locator('#invite-input').fill(invitation);
    await sender.page.locator('#send-button').click();
    for (const { page, failures } of [sender, receiver]) {
      await expect(page.locator('#status-badge')).toHaveAttribute('data-state', 'success', { timeout: 30000 });
      await expect(page.locator('#progress-label')).toHaveText('100%');
      assert.equal(Number.parseFloat(await page.locator('#speed-value').textContent()), 0);
      assert.ok(Number.parseFloat(await page.locator('#peak-value').textContent()) > 0);
      assert.deepEqual(failures, []);
    }
    const received = await readFile(path.join(destination, 'sample.bin'));
    assert.equal(createHash('sha256').update(received).digest('hex'),
      createHash('sha256').update(contents).digest('hex'));
    // A phone-size layout must fit without horizontal scrolling.
    await sender.instance.evaluate(({ BrowserWindow }) => {
      BrowserWindow.getAllWindows()[0].setSize(390, 844);
    });
    assert.ok(await sender.page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
    console.log('Desktop smoke passed: cancel/restart, verified real file transfer, measured speed and responsive layout.');
  } finally {
    await Promise.allSettled(apps.map((instance) => instance.close()));
    await rm(workspace, { recursive: true, force: true });
  }
})().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
