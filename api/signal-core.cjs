const ROOM = /^[a-f0-9]{32}$/;
const PEER = /^[a-f0-9]{16}$/;
const PACKET = /^[A-Za-z0-9_-]{1,24000}$/;

function memoryStore() {
  const rooms = new Map();
  function entry(room) {
    const now = Date.now();
    for (const [id, value] of rooms) if (value.expires < now) rooms.delete(id);
    if (!rooms.has(room)) rooms.set(room, { events: [], expires: now + 600000 });
    return rooms.get(room);
  }
  return {
    async append(room, event) {
      const value = entry(room);
      if (value.events.length >= 64) throw new Error('room-full');
      value.events.push(event);
    },
    async list(room, after) {
      const events = entry(room).events.slice(after, after + 32);
      return { events, cursor: after + events.length };
    },
  };
}

function redisStore(url, token) {
  if (!url || !token) throw new Error('Configure UPSTASH_REDIS_REST_URL and UPSTASH_REDIS_REST_TOKEN.');
  async function command(args) {
    const response = await fetch(url, {
      method: 'POST', headers: { authorization: `Bearer ${token}`, 'content-type': 'application/json' },
      body: JSON.stringify(args), signal: AbortSignal.timeout(8000),
    });
    if (!response.ok) throw new Error('signaling-store-unavailable');
    const payload = await response.json();
    if (payload.error) throw new Error('signaling-store-unavailable');
    return payload.result;
  }
  return {
    async append(room, event) {
      const key = `pitlane:signal:${room}`;
      if (Number(await command(['LLEN', key])) >= 64) throw new Error('room-full');
      await command(['RPUSH', key, JSON.stringify(event)]);
      await command(['EXPIRE', key, 600]);
    },
    async list(room, after) {
      const rows = await command(['LRANGE', `pitlane:signal:${room}`, after, after + 31]);
      const events = (rows || []).map((row) => JSON.parse(row));
      return { events, cursor: after + events.length };
    },
  };
}

function json(res, status, body) {
  res.writeHead(status, {
    'content-type': 'application/json; charset=utf-8',
    'cache-control': 'no-store', 'referrer-policy': 'no-referrer',
    'x-content-type-options': 'nosniff',
  });
  res.end(JSON.stringify(body));
}

function createHandler(store) {
  return async (req, res) => {
    try {
      const url = new URL(req.url, 'http://localhost');
      if (url.pathname !== '/api/signal') return json(res, 404, { error: 'not-found' });
      if (req.method === 'GET') {
        const room = url.searchParams.get('room');
        const after = Number(url.searchParams.get('after') || 0);
        if (!ROOM.test(room || '') || !Number.isSafeInteger(after) || after < 0 || after > 64) {
          return json(res, 400, { error: 'invalid-request' });
        }
        return json(res, 200, await store.list(room, after));
      }
      if (req.method !== 'POST') return json(res, 405, { error: 'method-not-allowed' });
      let raw = '';
      if (req.body !== undefined) raw = typeof req.body === 'string' ? req.body : JSON.stringify(req.body);
      else for await (const chunk of req) {
        raw += chunk;
        if (raw.length > 32768) return json(res, 413, { error: 'too-large' });
      }
      if (raw.length > 32768) return json(res, 413, { error: 'too-large' });
      const body = JSON.parse(raw);
      if (!ROOM.test(body.room || '') || !PEER.test(body.from || '')
          || !PACKET.test(body.packet || '')) return json(res, 400, { error: 'invalid-request' });
      await store.append(body.room, { from: body.from, packet: body.packet });
      return json(res, 200, { ok: true });
    } catch (error) {
      return json(res, error.message === 'room-full' ? 409 : 503, {
        error: error.message === 'room-full' ? 'room-full' : 'signaling-unavailable',
      });
    }
  };
}

module.exports = { createHandler, memoryStore, redisStore };
