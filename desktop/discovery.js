const dgram = require('node:dgram');
const os = require('node:os');

const PORT = 43211;
const PROBE = Buffer.from('PITLANE_DISCOVER_V1');
const REPLY = Buffer.from('PITLANE_PEER_V1:desktop');

function broadcastAddresses() {
  const result = new Set(['255.255.255.255']);
  for (const interfaces of Object.values(os.networkInterfaces())) {
    for (const info of interfaces || []) {
      if (info.family !== 'IPv4' || info.internal || !info.netmask) continue;
      const bytes = (value) => value.split('.').map(Number);
      const ip = bytes(info.address);
      const mask = bytes(info.netmask);
      result.add(ip.map((octet, index) => (octet | (~mask[index] & 255)) & 255).join('.'));
    }
  }
  return [...result];
}

function startResponder() {
  const socket = dgram.createSocket({ type: 'udp4', reuseAddr: true });
  socket.on('message', (message, sender) => {
    if (message.equals(PROBE)) socket.send(REPLY, sender.port, sender.address, () => {});
  });
  socket.on('error', () => socket.close());
  socket.bind(PORT, '0.0.0.0');
  return socket;
}

function discover(timeout = 1800) {
  return new Promise((resolve) => {
    const peers = new Map();
    const ownAddresses = new Set(Object.values(os.networkInterfaces()).flatMap((items) =>
      (items || []).filter((info) => info.family === 'IPv4').map((info) => info.address)));
    const socket = dgram.createSocket('udp4');
    let done = false;
    const finish = () => {
      if (done) return;
      done = true;
      socket.close();
      resolve([...peers.values()]);
    };
    socket.on('message', (message, sender) => {
      const match = /^PITLANE_PEER_V1:(android|desktop)$/.exec(message.toString('utf8'));
      if (match && !ownAddresses.has(sender.address)) {
        peers.set(sender.address, match[1] === 'android' ? 'Android phone' : 'Computer');
      }
    });
    socket.on('error', finish);
    socket.bind(0, '0.0.0.0', () => {
      socket.setBroadcast(true);
      for (const address of broadcastAddresses()) socket.send(PROBE, PORT, address, () => {});
      setTimeout(finish, timeout);
    });
  });
}

module.exports = { startResponder, discover, broadcastAddresses };
