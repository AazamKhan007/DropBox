(() => {
  'use strict';

  const byId = (id) => document.getElementById(id);
  const ui = Object.fromEntries([
    'send-tab', 'receive-tab', 'send-panel', 'receive-panel', 'choose-file', 'drop-target',
    'file-name', 'file-detail', 'invite-input', 'send-button', 'choose-folder', 'folder-name',
    'address-select', 'receive-button', 'invitation-box', 'invitation-code', 'copy-code',
    'cancel-button', 'status-text', 'status-badge', 'speed-value', 'peak-value', 'bytes-value',
    'progress-bar', 'progress-label', 'activity-list',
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
  bridge.setup().then(({ folder, addresses }) => {
    ui['folder-name'].textContent = folder;
    for (const option of addresses) {
      const loopback = option.address.startsWith('127.') || option.address === '::1';
      ui['address-select'].add(new Option(
        loopback ? `${option.address} · This computer` : `${option.address} · ${option.interface}`,
        option.listen,
      ));
    }
    const ranked = [...addresses].sort((a, b) => scoreConnection(b) - scoreConnection(a));
    const lan = ranked.find((option) => scoreConnection(option) > 0);
    ui['address-select'].value = lan?.listen || '';
    if (!lan) status('error', 'Connect to Wi-Fi or Ethernet, or choose an address in Connection settings.');
    refreshControls();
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
