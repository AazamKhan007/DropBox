const { execFile } = require('node:child_process');
const { mkdtemp, writeFile, rm } = require('node:fs/promises');
const os = require('node:os');
const path = require('node:path');
const { promisify } = require('node:util');

const run = promisify(execFile);

function validateCredentials(ssid, password) {
  if (typeof ssid !== 'string' || !ssid.trim() || Buffer.byteLength(ssid) > 32
      || /[\x00-\x1f\x7f]/.test(ssid)) throw new Error('Enter the hotspot Wi-Fi name shown on your phone.');
  if (typeof password !== 'string' || password.length < 8 || password.length > 63
      || /[\x00-\x1f\x7f]/.test(password)) throw new Error('Enter the hotspot password shown on your phone.');
}

function xml(value) {
  return value.replace(/[&<>"']/g, (character) => ({
    '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&apos;',
  })[character]);
}

function windowsProfile(ssid, password) {
  return `<?xml version="1.0" encoding="UTF-8"?>\n<WLANProfile xmlns="http://www.microsoft.com/networking/WLAN/profile/v1"><name>${xml(ssid)}</name><SSIDConfig><SSID><name>${xml(ssid)}</name></SSID></SSIDConfig><connectionType>ESS</connectionType><connectionMode>manual</connectionMode><MSM><security><authEncryption><authentication>WPA2PSK</authentication><encryption>AES</encryption><useOneX>false</useOneX></authEncryption><sharedKey><keyType>passPhrase</keyType><protected>false</protected><keyMaterial>${xml(password)}</keyMaterial></sharedKey></security></MSM></WLANProfile>`;
}

async function joinHotspot(ssid, password, platform = process.platform, invoke = run) {
  validateCredentials(ssid, password);
  const options = { timeout: 35000, windowsHide: true, maxBuffer: 64 * 1024 };
  try {
    if (platform === 'linux') {
      await invoke('nmcli', ['--wait', '25', 'device', 'wifi', 'connect', ssid, 'password', password], options);
    } else if (platform === 'darwin') {
      const { stdout } = await invoke('networksetup', ['-listallhardwareports'], options);
      const wifi = stdout.split(/\n\s*\n/).find((entry) => /Hardware Port: (Wi-Fi|AirPort)/i.test(entry));
      const device = wifi?.match(/Device: (\S+)/)?.[1];
      if (!device) throw new Error('No Wi-Fi adapter was found.');
      await invoke('networksetup', ['-setairportnetwork', device, ssid, password], options);
    } else if (platform === 'win32') {
      const folder = await mkdtemp(path.join(os.tmpdir(), 'pitlane-hotspot-'));
      const profile = path.join(folder, 'wifi.xml');
      try {
        await writeFile(profile, windowsProfile(ssid, password), { mode: 0o600 });
        await invoke('netsh', ['wlan', 'add', 'profile', `filename=${profile}`, 'user=current'], options);
        await invoke('netsh', ['wlan', 'connect', `name=${ssid}`], options);
      } finally {
        await rm(folder, { recursive: true, force: true });
      }
    } else throw new Error('Automatic Wi-Fi join is unavailable on this system.');
  } catch {
    throw new Error('Could not join the phone hotspot automatically. Check its Wi-Fi name and password, or join it in Wi-Fi settings.');
  }
}

module.exports = { joinHotspot, validateCredentials, windowsProfile };
