const test = require('node:test');
const assert = require('node:assert/strict');
const { readFile } = require('node:fs/promises');
const { joinHotspot, validateCredentials, windowsProfile } = require('./wifi-join');

test('rejects invalid credentials before invoking an OS command', async () => {
  assert.throws(() => validateCredentials('', 'password123'));
  assert.throws(() => validateCredentials('Phone', 'short'));
  let called = false;
  await assert.rejects(joinHotspot('Phone', 'short', 'linux', () => { called = true; }));
  assert.equal(called, false);
});

test('Linux and macOS join the selected phone hotspot', async () => {
  const calls = [];
  const invoke = async (...args) => {
    calls.push(args);
    return { stdout: 'Hardware Port: Wi-Fi\nDevice: en0\n\nHardware Port: Ethernet\nDevice: en1\n' };
  };
  await joinHotspot('Pitlane Phone', 'securepass', 'linux', invoke);
  await joinHotspot('Pitlane Phone', 'securepass', 'darwin', invoke);
  assert.deepEqual(calls[0][1].slice(0, 6), ['--wait', '25', 'device', 'wifi', 'connect', 'Pitlane Phone']);
  assert.deepEqual(calls[2][1], ['-setairportnetwork', 'en0', 'Pitlane Phone', 'securepass']);
});

test('Windows profile escapes hotspot credentials', () => {
  const profile = windowsProfile('A&B', 'secret<pass');
  assert.match(profile, /A&amp;B/);
  assert.match(profile, /secret&lt;pass/);
  assert.doesNotMatch(profile, /secret<pass/);
});

test('Windows requests connection with a temporary WPA2 profile', async () => {
  const calls = [];
  let profile;
  await joinHotspot('Phone AP', 'securepass', 'win32', async (program, args) => {
    assert.equal(program, 'netsh');
    calls.push(args);
    if (args[1] === 'add') profile = await readFile(args[3].slice('filename='.length), 'utf8');
    return { stdout: '' };
  });
  assert.match(profile, /<name>Phone AP<\/name>/);
  assert.deepEqual(calls[1], ['wlan', 'connect', 'name=Phone AP']);
});
