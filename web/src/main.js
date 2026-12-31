import QRCode from 'qrcode';

const MAX_FILE = 64 * 1024 * 1024;
const CHUNK = 16 * 1024;
const $ = (id) => document.getElementById(id);
const ui = Object.fromEntries([
  'create-room', 'room-panel', 'room-qr', 'room-link', 'copy-link', 'leave-room',
  'connection-status', 'file-input', 'send-file', 'incoming-panel', 'incoming-detail',
  'accept-file', 'decline-file', 'progress', 'transfer-status', 'save-file',
].map((id) => [id, $(id)]));
let session;
let incoming;
let outgoing;
let savedUrl;
if (import.meta.env.DEV) window.__pitlaneDebug = () => session && ({
  signaling: session.pc.signalingState, ice: session.pc.iceConnectionState,
  gathering: session.pc.iceGatheringState,
  connection: session.pc.connectionState,
  localLength: session.pc.localDescription?.sdp.length,
  remoteLength: session.pc.remoteDescription?.sdp.length,
  localCandidates: (session.pc.localDescription?.sdp.match(/a=candidate:/g) || []).length,
  remoteCandidates: (session.pc.remoteDescription?.sdp.match(/a=candidate:/g) || []).length,
});

function randomHex(bytes) {
  return [...crypto.getRandomValues(new Uint8Array(bytes))]
    .map((byte) => byte.toString(16).padStart(2, '0')).join('');
}
function base64url(bytes) {
  let binary = '';
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}
function unbase64url(value) {
  const binary = atob(value.replace(/-/g, '+').replace(/_/g, '/')
    .padEnd(Math.ceil(value.length / 4) * 4, '='));
  return Uint8Array.from(binary, (character) => character.charCodeAt(0));
}
function bytesText(bytes) {
  return bytes < 1024 ? `${bytes} B` : bytes < 1024 * 1024
    ? `${(bytes / 1024).toFixed(1)} KiB` : `${(bytes / 1024 / 1024).toFixed(1)} MiB`;
}
function safeName(name) {
  return String(name).replace(/[\\/\x00-\x1f\x7f]/g, '_').slice(0, 180) || 'received-file';
}
function status(value) { ui['connection-status'].textContent = value; }
function transferStatus(value) { ui['transfer-status'].textContent = value; }
function controls() {
  const ready = session?.channel?.readyState === 'open';
  ui['file-input'].disabled = !ready || Boolean(incoming || outgoing);
  ui['send-file'].disabled = !ready || !ui['file-input'].files?.length || Boolean(incoming || outgoing);
}
function resetFileLink() {
  if (savedUrl) URL.revokeObjectURL(savedUrl);
  savedUrl = null;
  ui['save-file'].hidden = true;
  ui['save-file'].removeAttribute('href');
}
function closeSession() {
  if (session) {
    session.active = false;
    session.channel?.close();
    session.pc.close();
  }
  session = null; incoming = null; outgoing = null;
  ui['incoming-panel'].hidden = true;
  ui['room-panel'].hidden = true;
  ui['leave-room'].hidden = true;
  ui['create-room'].hidden = false;
  ui['progress'].value = 0;
  resetFileLink();
  controls();
}
async function keyFrom(secret) {
  const bytes = unbase64url(secret);
  if (bytes.length !== 32) throw new Error('Invalid pairing link.');
  return crypto.subtle.importKey('raw', bytes, 'AES-GCM', false, ['encrypt', 'decrypt']);
}
async function encrypt(key, message) {
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const data = new TextEncoder().encode(JSON.stringify(message));
  const cipher = new Uint8Array(await crypto.subtle.encrypt({ name: 'AES-GCM', iv }, key, data));
  const packet = new Uint8Array(iv.length + cipher.length);
  packet.set(iv); packet.set(cipher, iv.length);
  return base64url(packet);
}
async function decrypt(key, packet) {
  const bytes = unbase64url(packet);
  if (bytes.length < 29) throw new Error('Invalid pairing message.');
  const plain = await crypto.subtle.decrypt({ name: 'AES-GCM', iv: bytes.slice(0, 12) }, key, bytes.slice(12));
  return JSON.parse(new TextDecoder().decode(plain));
}
async function postSignal(current, message) {
  const response = await fetch('/api/signal', {
    method: 'POST', headers: { 'content-type': 'application/json' },
    body: JSON.stringify({ room: current.room, from: current.peerId,
      packet: await encrypt(current.key, message) }),
  });
  if (!response.ok) throw new Error('Pairing service unavailable. Try again later.');
}
async function poll(current) {
  let failures = 0;
  while (current.active && current.channel?.readyState !== 'open') {
    try {
      const response = await fetch(`/api/signal?room=${current.room}&after=${current.cursor}`, { cache: 'no-store' });
      if (!response.ok) throw new Error('Pairing service unavailable.');
      const result = await response.json();
      current.cursor = result.cursor;
      for (const event of result.events) {
        if (!current.active || event.from === current.peerId) continue;
        let message;
        try { message = await decrypt(current.key, event.packet); }
        catch { continue; /* Another visitor without the room secret cannot join. */ }
        try { await onSignal(current, message); }
        catch { if (current.active) status('Pairing failed. Create a new room and retry.'); }
      }
      failures = 0;
    } catch {
      failures++;
      if (failures === 3 && current.active) status('Pairing service unreachable. Check internet and retry.');
    }
    await new Promise((resolve) => setTimeout(resolve, 1100));
  }
}
function waitIce(pc) {
  if (pc.iceGatheringState === 'complete') return Promise.resolve();
  return new Promise((resolve) => {
    const finish = () => { pc.removeEventListener('icegatheringstatechange', check); clearTimeout(timer); resolve(); };
    const check = () => { if (pc.iceGatheringState === 'complete') finish(); };
    const timer = setTimeout(finish, 12000);
    pc.addEventListener('icegatheringstatechange', check);
  });
}
function attachChannel(current, channel) {
  current.channel = channel;
  channel.binaryType = 'arraybuffer';
  channel.bufferedAmountLowThreshold = 64 * 1024;
  channel.onopen = () => {
    if (session !== current) return;
    status('Connected securely. Choose a file on either device.');
    controls();
  };
  channel.onclose = () => {
    if (session !== current) return;
    status('Connection closed. Create a new room to reconnect.');
    incoming = null; outgoing = null; ui['incoming-panel'].hidden = true; controls();
  };
  channel.onmessage = (event) => {
    if (session !== current) return;
    if (typeof event.data === 'string') {
      try { onControl(current, JSON.parse(event.data)); }
      catch { transferStatus('Could not read peer message.'); }
    } else if (event.data instanceof ArrayBuffer) receiveChunk(event.data);
  };
}
function newPeer(current, host) {
  const pc = new RTCPeerConnection({ iceServers: [{ urls: 'stun:stun.l.google.com:19302' }] });
  current.pc = pc;
  pc.onconnectionstatechange = () => {
    if (session !== current) return;
    if (pc.connectionState === 'failed') status('Direct connection failed. Check network or try another connection.');
  };
  if (host) attachChannel(current, pc.createDataChannel('pitlane-file', { ordered: true }));
  else pc.ondatachannel = (event) => attachChannel(current, event.channel);
  return pc;
}
async function onSignal(current, message) {
  if (!message || typeof message !== 'object') return;
  if (!current.host && message.type === 'offer' && !current.answered
      && message.sdp?.type === 'offer') {
    current.answered = true;
    await current.pc.setRemoteDescription(message.sdp);
    await current.pc.setLocalDescription(await current.pc.createAnswer());
    await waitIce(current.pc);
    await postSignal(current, { type: 'answer', sdp: current.pc.localDescription });
    status('Connecting directly to the other device…');
  } else if (current.host && message.type === 'answer'
      && current.pc.signalingState === 'have-local-offer' && message.sdp?.type === 'answer') {
    await current.pc.setRemoteDescription(message.sdp);
    status('Connecting directly to the other device…');
  }
}
async function start(host, room, secret) {
  if (!window.isSecureContext || !window.RTCPeerConnection || !crypto.subtle) {
    status('Use a modern browser over HTTPS to start a secure transfer.');
    return;
  }
  closeSession();
  const current = { room, key: await keyFrom(secret), peerId: randomHex(8), host, cursor: 0, active: true };
  session = current;
  newPeer(current, host);
  ui['create-room'].hidden = true;
  ui['leave-room'].hidden = false;
  status(host ? 'Preparing private pairing link…' : 'Looking for the other device…');
  if (host) {
    await current.pc.setLocalDescription(await current.pc.createOffer());
    await waitIce(current.pc);
    if (!current.pc.localDescription.sdp.includes('a=candidate:')) {
      throw new Error('This browser has no usable network route. Check Wi-Fi or VPN settings.');
    }
    await postSignal(current, { type: 'offer', sdp: current.pc.localDescription });
    const link = new URL(location.pathname, location.origin);
    link.searchParams.set('room', room);
    link.hash = `key=${secret}`;
    ui['room-link'].value = link.href;
    ui['room-qr'].src = await QRCode.toDataURL(link.href, { margin: 2, width: 320 });
    ui['room-panel'].hidden = false;
    status('Scan this QR on the second device. Keep this page open.');
  }
  poll(current);
}
function sendControl(message) { session.channel.send(JSON.stringify(message)); }
async function hash(buffer) {
  const digest = new Uint8Array(await crypto.subtle.digest('SHA-256', buffer));
  return [...digest].map((byte) => byte.toString(16).padStart(2, '0')).join('');
}
async function sendFile() {
  const file = ui['file-input'].files?.[0];
  if (!file || session?.channel?.readyState !== 'open' || incoming || outgoing) return;
  if (file.size > MAX_FILE) return transferStatus('File is over 64 MiB. Choose a smaller file.');
  outgoing = { file, accepted: false };
  controls(); resetFileLink(); ui['progress'].value = 0;
  try {
    transferStatus(`Preparing ${safeName(file.name)}…`);
    outgoing.sha256 = await hash(await file.arrayBuffer());
    if (session?.channel?.readyState !== 'open') throw new Error('Connection closed.');
    sendControl({ type: 'file', name: safeName(file.name), size: file.size, sha256: outgoing.sha256 });
    transferStatus('Waiting for the other device to accept…');
  } catch (error) { outgoing = null; controls(); transferStatus(error.message); }
}
async function streamFile(current) {
  try {
    const file = outgoing.file;
    for (let offset = 0; offset < file.size; offset += CHUNK) {
      if (session !== current || current.channel.readyState !== 'open') throw new Error('Connection closed.');
      while (current.channel.bufferedAmount > 256 * 1024) {
        await new Promise((resolve) => {
          current.channel.addEventListener('bufferedamountlow', resolve, { once: true });
          setTimeout(resolve, 2000);
        });
        if (current.channel.readyState !== 'open') throw new Error('Connection closed.');
      }
      current.channel.send(await file.slice(offset, offset + CHUNK).arrayBuffer());
      ui['progress'].value = Math.round(Math.min(file.size, offset + CHUNK) / Math.max(file.size, 1) * 100);
      transferStatus(`Sending ${safeName(file.name)} · ${ui['progress'].value}%`);
    }
    sendControl({ type: 'done' });
    transferStatus('Sent. Waiting for SHA-256 verification…');
  } catch (error) { outgoing = null; controls(); transferStatus(error.message); }
}
function receiveChunk(data) {
  if (!incoming?.accepted) return;
  incoming.bytes += data.byteLength;
  if (incoming.bytes > incoming.size) {
    sendControl({ type: 'rejected' }); incoming = null; controls();
    return transferStatus('Received more bytes than expected. Transfer stopped.');
  }
  incoming.chunks.push(data);
  ui['progress'].value = Math.round(incoming.bytes / Math.max(incoming.size, 1) * 100);
  transferStatus(`Receiving ${incoming.name} · ${ui['progress'].value}%`);
}
async function finishReceive() {
  const item = incoming;
  if (!item?.accepted) return;
  try {
    if (item.bytes !== item.size) throw new Error('File ended early.');
    const blob = new Blob(item.chunks);
    if (await hash(await blob.arrayBuffer()) !== item.sha256) throw new Error('SHA-256 did not match.');
    resetFileLink();
    savedUrl = URL.createObjectURL(blob);
    ui['save-file'].href = savedUrl;
    ui['save-file'].download = item.name;
    ui['save-file'].hidden = false;
    sendControl({ type: 'verified' });
    transferStatus(`Verified ${item.name}. Tap Save received file.`);
  } catch (error) {
    sendControl({ type: 'rejected' });
    transferStatus(`Transfer failed: ${error.message}`);
  } finally { incoming = null; controls(); }
}
function onControl(current, message) {
  if (!message || typeof message !== 'object') return;
  if (message.type === 'file') {
    if (incoming || outgoing || typeof message.name !== 'string' || !Number.isSafeInteger(message.size)
        || message.size < 0 || message.size > MAX_FILE || !/^[a-f0-9]{64}$/.test(message.sha256 || '')) {
      sendControl({ type: 'rejected' }); return;
    }
    incoming = { name: safeName(message.name), size: message.size, sha256: message.sha256,
      chunks: [], bytes: 0, accepted: false };
    ui['incoming-detail'].textContent = `${incoming.name} · ${bytesText(incoming.size)} wants to arrive.`;
    ui['incoming-panel'].hidden = false;
    transferStatus('Accept or decline this file.'); controls();
  } else if (message.type === 'accept' && outgoing && !outgoing.accepted) {
    outgoing.accepted = true; streamFile(current);
  } else if (message.type === 'done') finishReceive();
  else if (message.type === 'verified' && outgoing) {
    transferStatus(`Delivered and SHA-256 verified: ${safeName(outgoing.file.name)}.`);
    outgoing = null; controls();
  } else if (message.type === 'rejected' && outgoing) {
    transferStatus('The other device declined or could not verify the file.');
    outgoing = null; controls();
  }
}

ui['create-room'].addEventListener('click', async () => {
  ui['create-room'].disabled = true;
  try { await start(true, randomHex(16), base64url(crypto.getRandomValues(new Uint8Array(32)))); }
  catch (error) {
    closeSession();
    status(error.message.startsWith('This browser has no usable network route')
      ? error.message : 'Could not create the room. Check internet and try again.');
  }
  finally { ui['create-room'].disabled = false; }
});
ui['leave-room'].addEventListener('click', () => { closeSession(); status('Room closed on this device.'); });
ui['copy-link'].addEventListener('click', async () => {
  try { await navigator.clipboard.writeText(ui['room-link'].value); ui['copy-link'].textContent = 'Copied'; }
  catch { ui['copy-link'].textContent = 'Select and copy link'; ui['room-link'].type = 'text'; ui['room-link'].select(); }
});
ui['file-input'].addEventListener('change', controls);
ui['send-file'].addEventListener('click', sendFile);
ui['accept-file'].addEventListener('click', () => {
  if (!incoming || session?.channel?.readyState !== 'open') return;
  incoming.accepted = true; ui['incoming-panel'].hidden = true; ui['progress'].value = 0;
  sendControl({ type: 'accept' }); transferStatus(`Receiving ${incoming.name}…`);
});
ui['decline-file'].addEventListener('click', () => {
  if (!incoming) return;
  incoming = null; ui['incoming-panel'].hidden = true;
  sendControl({ type: 'rejected' }); transferStatus('File declined.'); controls();
});
window.addEventListener('beforeunload', closeSession);
const room = new URLSearchParams(location.search).get('room');
const secret = new URLSearchParams(location.hash.slice(1)).get('key');
if (room || secret) {
  history.replaceState(null, '', location.pathname);
  if (!/^[a-f0-9]{32}$/.test(room || '') || !/^[A-Za-z0-9_-]{43}$/.test(secret || '')) {
    status('Invalid pairing link. Ask the other device for a fresh QR.');
  } else start(false, room, secret).catch(() => {
    closeSession(); status('Could not join the room. Ask for a fresh QR.');
  });
}
