(() => {
  'use strict';

  const byId = (id) => document.getElementById(id);
  const ui = Object.fromEntries([
    'send-tab', 'receive-tab', 'send-panel', 'receive-panel', 'choose-file', 'drop-target',
    'file-name', 'file-detail', 'invite-input', 'send-button', 'choose-folder', 'folder-name',
    'address-select', 'receive-button', 'invitation-box', 'invitation-code', 'copy-code',
    'cancel-button', 'status-text', 'status-badge', 'speed-value', 'peak-value', 'bytes-value',
    'progress-bar', 'progress-label', 'activity-list', 'scan-qr', 'camera-box',
    'camera-video', 'stop-camera', 'invitation-qr', 'same-wifi', 'phone-hotspot',
    'usb-cable', 'connection-help', 'refresh-connections', 'open-wifi-settings',
    'hotspot-join', 'hotspot-ssid', 'hotspot-password', 'join-hotspot',
    'find-devices', 'nearby-devices',
  ].map((id) => [id, byId(id)]));
  const bridge = window.pitlane;
  let direction = 'send';
  let selectedFile;
  let transfer;
  let lastSample;
  let rate = 0;
  let peak = 0;
  let hasRate = false;
  let copyTimer;
  let connectionMode = 'same-wifi';
  let availableAddresses = [];
  let cameraStream;
  let cameraFrame;

  function formatBytes(bytes) {
    if (bytes < 1000) return `${bytes} B`;
    for (const [factor, unit] of [[1e12, 'TB'], [1e9, 'GB'], [1e6, 'MB'], [1e3, 'KB']]) {
      if (bytes >= factor) return `${(bytes / factor).toFixed(1)} ${unit}`;
    }
    return '0 B';
  }

  function speedText(speed) {
    return speed >= 100 ? speed.toFixed(0) : speed.toFixed(1);
  }

  function renderSpeed(speed) {
    ui['speed-value'].textContent = speedText(speed);
    ui['peak-value'].textContent = `${speedText(peak)} MB/s`;
    window.PitlaneGauge?.setSpeed(speed);
  }

  function status(state, message) {
    const names = {
      idle: 'Ready', waiting: 'Waiting', active: 'Transferring',
      success: 'Complete', error: 'Needs attention',
    };
    ui['status-badge'].dataset.state = state;
    const label = ui['status-badge'].querySelector('[data-status-label]') || ui['status-badge'];
    label.textContent = names[state];
    ui['status-text'].textContent = message;
  }

  function activity(label, detail, state = 'idle') {
    const list = ui['activity-list'];
    list.querySelector('.empty-activity')?.remove();
    const item = document.createElement('li');
    item.dataset.state = state;
    const title = document.createElement('strong');
    title.textContent = label;
    const description = document.createElement('span');
    description.textContent = detail;
    item.append(title, description);
    list.prepend(item);
    while (list.children.length > 3) list.lastElementChild.remove();
  }

  function refreshControls() {
    const busy = Boolean(transfer);
    ui['send-tab'].disabled = busy;
    ui['receive-tab'].disabled = busy;
    ui['choose-file'].disabled = busy || !bridge;
    ui['invite-input'].disabled = busy || !bridge;
    ui['send-button'].disabled = busy || !selectedFile || !ui['invite-input'].value.trim();
    ui['choose-folder'].disabled = busy || !bridge;
    for (const mode of ['same-wifi', 'phone-hotspot', 'usb-cable']) ui[mode].disabled = busy || !bridge;
    ui['refresh-connections'].disabled = busy || !bridge;
    ui['open-wifi-settings'].disabled = busy || !bridge;
    ui['join-hotspot'].disabled = busy || !bridge;
    ui['find-devices'].disabled = busy || !bridge;
    ui['scan-qr'].disabled = busy || !bridge;
    ui['address-select'].disabled = busy || !ui['address-select'].value;
    ui['receive-button'].disabled = busy || !ui['address-select'].value;
    ui['cancel-button'].hidden = !busy;
    ui['cancel-button'].disabled = Boolean(transfer?.stopping);
  }

  function selectDirection(next) {
    direction = next;
    for (const mode of ['send', 'receive']) {
      const active = direction === mode;
      ui[`${mode}-tab`].setAttribute('aria-selected', String(active));
      ui[`${mode}-tab`].tabIndex = active ? 0 : -1;
      ui[`${mode}-panel`].hidden = !active;
    }
  }

  function setProgress(bytes, total) {
    const ratio = total === 0 ? (transfer?.progressSeen ? 100 : 0) : (bytes / total) * 100;
    ui['progress-bar'].value = ratio;
    ui['progress-label'].textContent = `${Math.floor(ratio)}%`;
    ui['bytes-value'].textContent = `${formatBytes(bytes)} / ${formatBytes(total)}`;
  }

  function resetTelemetry() {
    lastSample = undefined;
    rate = 0;
    peak = 0;
    hasRate = false;
    setProgress(0, 0);
    renderSpeed(0);
  }

  function measure(sample) {
    if (lastSample && sample.elapsed_ms > lastSample.elapsed_ms) {
      const delta = sample.bytes - lastSample.bytes;
      const duration = sample.elapsed_ms - lastSample.elapsed_ms;
      const measured = delta / duration / 1000;
      if (delta >= 0) {
        rate = hasRate ? rate * 0.55 + measured * 0.45 : measured;
        peak = Math.max(peak, measured);
        hasRate = true;
      }
    }
    lastSample = sample;
    renderSpeed(rate);
  }

  function message(error) {
    return String(error?.message || 'Something interrupted the transfer.')
      .replace(/^Error invoking remote method '[^']+': Error: /, '');
  }

  function finish(event) {
    const mode = transfer.mode;
    transfer = null;
    if (event.type === 'completed') {
      ui['progress-bar'].value = 100;
      ui['progress-label'].textContent = '100%';
      ui['bytes-value'].textContent = `${formatBytes(event.bytes)} / ${formatBytes(event.bytes)}`;
      status('success', mode === 'send' ? 'File delivered and verified.' : 'File saved and verified.');
      const resume = event.resumed_from ? ` · resumed at ${formatBytes(event.resumed_from)}` : '';
      activity(
        event.name || (mode === 'send' ? 'File sent' : 'File received'),
        `${formatBytes(event.bytes)} · Verified${resume}`, 'success',
      );
      if (mode === 'send') ui['invite-input'].value = '';
    } else if (event.type === 'cancelled') {
      status('idle', 'Transfer stopped.');
      activity('Transfer stopped', 'Any received progress stays on the receiving device.');
    } else {
      status('error', event.message);
      activity('Transfer stopped', event.message, 'error');
    }
    renderSpeed(0);
    ui['invitation-box'].hidden = true;
    ui['invitation-code'].value = '';
    ui['invitation-qr'].removeAttribute('src');
    refreshControls();
  }

  function onEvent(event) {
    if (!transfer || (transfer.id !== undefined && transfer.id !== event.id)) return;
    transfer.id = event.id;
    if (event.type === 'phase') {
      const phases = {
        preparing: 'Preparing the file…', connecting: 'Connecting to the receiver…',
        waiting: 'Waiting for the sender…', retrying: 'Reconnecting and checking saved progress…',
      };
      if (event.phase === 'retrying') {
        lastSample = undefined;
        rate = 0;
        hasRate = false;
        renderSpeed(0);
      }
      status('waiting', phases[event.phase]);
    } else if (event.type === 'invitation') {
      ui['invitation-code'].value = event.value;
      if (event.qr) ui['invitation-qr'].src = event.qr;
      ui['invitation-box'].hidden = false;
      status('waiting', 'Share the invite with the sender.');
    } else if (event.type === 'progress') {
      transfer.progressSeen = true;
      status('active', transfer.mode === 'send' ? 'Sending file…' : 'Receiving file…');
      setProgress(event.bytes, event.total);
      measure(event);
    } else {
      finish(event);
    }
  }

  async function start(mode) {
    if (transfer || !bridge) return;
    closeCamera();
    const current = { mode };
    transfer = current;
    resetTelemetry();
    ui['invitation-box'].hidden = true;
    status('waiting', mode === 'send' ? 'Preparing the file…' : 'Opening a local connection…');
    refreshControls();
    try {
      current.id = mode === 'send'
        ? await bridge.send(ui['invite-input'].value)
        : await bridge.receive(ui['address-select'].value);
    } catch (error) {
      if (transfer === current) finish({ type: 'error', message: message(error) });
    }
  }

  function showFile(file) {
    if (!file) return;
    selectedFile = file;
    ui['file-name'].textContent = file.name;
    ui['file-detail'].textContent = formatBytes(file.size);
    ui['drop-target'].classList.add('has-file');
    refreshControls();
  }

  async function selectFile(choose) {
    try {
      showFile(await choose());
    } catch (error) {
      status('error', message(error));
    }
  }

  for (const mode of ['send', 'receive']) {
    ui[`${mode}-tab`].addEventListener('click', () => selectDirection(mode));
    ui[`${mode}-tab`].addEventListener('keydown', (event) => {
      if (['ArrowLeft', 'ArrowRight', 'Home', 'End'].includes(event.key) && !transfer) {
        event.preventDefault();
        const next = event.key === 'Home' ? 'send'
          : event.key === 'End' ? 'receive' : mode === 'send' ? 'receive' : 'send';
        selectDirection(next);
        ui[`${next}-tab`].focus();
      }
    });
  }
  selectDirection('send');
  resetTelemetry();
  refreshControls();
  if (!bridge) {
    status('idle', 'Open Pitlane on your desktop to start a transfer.');
    return;
  }

  bridge.onEvent(onEvent);
  ui['choose-file'].addEventListener('click', () => selectFile(bridge.pickFile));
  function closeCamera() {
    cancelAnimationFrame(cameraFrame);
    cameraStream?.getTracks().forEach((track) => track.stop());
    cameraStream = null;
    ui['camera-box'].hidden = true;
    bridge.cameraPermission(false).catch(() => {});
  }
  ui['stop-camera'].addEventListener('click', closeCamera);
  ui['scan-qr'].addEventListener('click', async () => {
    try {
      await bridge.cameraPermission(true);
      cameraStream = await navigator.mediaDevices.getUserMedia({ video: { facingMode: 'environment' }, audio: false });
      ui['camera-video'].srcObject = cameraStream;
      ui['camera-box'].hidden = false;
      const canvas = document.createElement('canvas');
      const context = canvas.getContext('2d', { willReadFrequently: true });
      const read = () => {
        if (!cameraStream) return;
        const video = ui['camera-video'];
        if (video.readyState >= 2 && video.videoWidth) {
          canvas.width = video.videoWidth; canvas.height = video.videoHeight;
          context.drawImage(video, 0, 0);
          const pixels = context.getImageData(0, 0, canvas.width, canvas.height);
          const result = window.jsQR(pixels.data, pixels.width, pixels.height);
          if (result?.data && /^dropbox-v1:\/\/[^\s/]{1,96}\/[\da-f]{64}\/[\da-f]{64}$/i.test(result.data)) {
            ui['invite-input'].value = result.data;
            refreshControls();
            closeCamera();
            status('idle', 'QR connected. Choose a file and send.');
            return;
          }
        }
        cameraFrame = requestAnimationFrame(read);
      };
      cameraFrame = requestAnimationFrame(read);
    } catch (error) {
      closeCamera();
      status('error', `Could not use camera: ${message(error)}`);
    }
  });
  ui['invite-input'].addEventListener('input', refreshControls);
  ui['send-button'].addEventListener('click', () => start('send'));
  ui['receive-button'].addEventListener('click', () => start('receive'));
  ui['address-select'].addEventListener('change', refreshControls);
  ui['choose-folder'].addEventListener('click', async () => {
    try {
      const folder = await bridge.pickFolder();
      if (folder) ui['folder-name'].textContent = folder;
    } catch (error) {
      status('error', message(error));
    }
  });
  ui['copy-code'].addEventListener('click', async () => {
    try {
      await bridge.copyInvite();
      const button = ui['copy-code'];
      button.textContent = 'Copied';
      clearTimeout(copyTimer);
      copyTimer = setTimeout(() => { button.textContent = 'Copy invite'; }, 1600);
    } catch (error) {
      status('error', message(error));
    }
  });
  ui['cancel-button'].addEventListener('click', async () => {
    if (!transfer) return;
    transfer.stopping = true;
    refreshControls();
    try { await bridge.cancel(); } catch (error) {
      if (transfer) transfer.stopping = false;
      refreshControls();
      status('error', message(error));
    }
  });
  // Drop handling stays scoped to the selected local file.
  document.addEventListener('dragover', (event) => event.preventDefault());
  document.addEventListener('drop', (event) => event.preventDefault());
  for (const type of ['dragenter', 'dragover']) {
    ui['drop-target'].addEventListener(type, (event) => {
      event.preventDefault();
      if (!transfer) ui['drop-target'].classList.add('is-dragover');
    });
  }
  ui['drop-target'].addEventListener('dragleave', (event) => {
    if (!ui['drop-target'].contains(event.relatedTarget)) {
      ui['drop-target'].classList.remove('is-dragover');
    }
  });
  ui['drop-target'].addEventListener('drop', (event) => {
    event.preventDefault();
    ui['drop-target'].classList.remove('is-dragover');
    if (transfer) return;
    if (event.dataTransfer.files.length === 1) {
      selectFile(() => bridge.dropFile(event.dataTransfer.files[0]));
    } else {
      status('error', 'Choose one file to send.');
    }
  });
  function showAddresses(addresses) {
    availableAddresses = addresses;
    const previous = ui['address-select'].value;
    ui['address-select'].replaceChildren(new Option('Select a local address', '', true, true));
    for (const option of addresses) {
      const loopback = option.address.startsWith('127.') || option.address === '::1';
      ui['address-select'].add(new Option(
        loopback ? `${option.address} · This computer` : `${option.address} · ${option.interface}`,
        option.listen,
      ));
    }
    const ranked = [...addresses].sort((a, b) => modeScore(b) - modeScore(a));
    const lan = ranked.find((option) => modeScore(option) > 0);
    ui['address-select'].value = addresses.some((option) => option.listen === previous && connectionMode === 'same-wifi')
      ? previous : lan?.listen || '';
    if (!lan) status('error', connectionMode === 'usb-cable'
      ? 'No USB tethering adapter found. Enable USB tethering, then refresh.'
      : 'Connect the devices, then tap Refresh connections.');
    refreshControls();
  }
  function modeScore(option) {
    const name = option.interface.toLowerCase();
    const base = scoreConnection(option);
    if (base <= 0) return base;
    const usb = /usb|rndis|ncm|enx|^enp[^ ]*u\d|ethernet gadget/.test(name);
    if (connectionMode === 'usb-cable') return usb ? base + 100 : 0;
    if (connectionMode === 'phone-hotspot') {
      return /^(wl|wifi|wi-fi|wlan)/.test(name) || /^en\d+$/.test(name) ? base + 20 : 0;
    }
    return base;
  }
  const tips = {
    'same-wifi': 'Connect both devices to the same Wi-Fi, then share your code.',
    'phone-hotspot': 'Start the hotspot on Android, enter its Wi-Fi name and password below, then tap Join. Your computer may ask to approve the connection. Internet is not needed.',
    'usb-cable': 'Connect the Android USB cable and enable USB tethering on the phone. Then Refresh connections. The transfer uses the cable.',
  };
  for (const mode of Object.keys(tips)) {
    ui[mode].addEventListener('click', () => {
      connectionMode = mode;
      for (const choice of Object.keys(tips)) ui[choice].classList.toggle('is-selected', choice === mode);
      ui['connection-help'].textContent = tips[mode];
      ui['open-wifi-settings'].hidden = mode !== 'phone-hotspot';
      ui['hotspot-join'].hidden = mode !== 'phone-hotspot';
      showAddresses(availableAddresses);
    });
  }
  ui['refresh-connections'].addEventListener('click', () => {
    bridge.refreshAddresses().then(showAddresses).catch((error) => status('error', message(error)));
  });
  ui['find-devices'].addEventListener('click', async () => {
    ui['nearby-devices'].textContent = 'Looking for Pitlane devices…';
    try {
      const peers = await bridge.discover();
      ui['nearby-devices'].textContent = peers.length
        ? `Nearby: ${peers.join(', ')}. Pair by scanning the receiver QR.`
        : 'No Pitlane device found. Check the connection or pair by QR.';
    } catch { ui['nearby-devices'].textContent = 'Discovery unavailable. Pair by QR.'; }
  });
  ui['open-wifi-settings'].addEventListener('click', () => {
    bridge.openWifiSettings().catch((error) => status('error', message(error)));
  });
  ui['join-hotspot'].addEventListener('click', async () => {
    ui['join-hotspot'].disabled = true;
    status('waiting', 'Joining phone hotspot… Confirm the connection if your computer asks.');
    try {
      const addresses = await bridge.joinHotspot(ui['hotspot-ssid'].value, ui['hotspot-password'].value);
      ui['hotspot-password'].value = '';
      showAddresses(addresses);
      status('idle', 'Hotspot join requested. If the connection is ready, create or scan a receive code.');
    } catch (error) {
      status('error', message(error));
    } finally { refreshControls(); }
  });
  bridge.setup().then(({ folder, addresses }) => {
    ui['folder-name'].textContent = folder;
    showAddresses(addresses);
  }).catch((error) => status('error', message(error)));

  function scoreConnection(option) {
    const name = option.interface.toLowerCase();
    const ip = option.address.toLowerCase();
    if (ip.startsWith('127.') || ip === '::1') return 0;
    if (/^(docker|br-|veth|virbr|vethernet|vmnet|vbox|tailscale|tun|tap|utun|zt)/.test(name)) return -1;
    const ipv4 = ip.includes('.');
    if (/^(wl|wifi|wi-fi|wlan|en|eth|ethernet)/.test(name)) return ipv4 ? 40 : 20;
    return ipv4 ? 30 : 10;
  }
})();
