const test = require('node:test');
const assert = require('node:assert/strict');
const http = require('node:http');
const { createHandler, memoryStore } = require('../../api/signal-core.cjs');

test('signaling stores opaque packets and rejects malformed requests', async () => {
  const server = http.createServer(createHandler(memoryStore()));
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const base = `http://127.0.0.1:${server.address().port}`;
  try {
    const room = 'a'.repeat(32);
    const first = await fetch(`${base}/api/signal`, { method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ room, from: 'b'.repeat(16), packet: 'opaque_123' }),
    });
    assert.equal(first.status, 200);
    const result = await (await fetch(`${base}/api/signal?room=${room}&after=0`)).json();
    assert.deepEqual(result, { events: [{ from: 'b'.repeat(16), packet: 'opaque_123' }], cursor: 1 });
    const next = await (await fetch(`${base}/api/signal?room=${room}&after=1`)).json();
    assert.deepEqual(next, { events: [], cursor: 1 });
    const bad = await fetch(`${base}/api/signal`, { method: 'POST', body: JSON.stringify({
      room: 'invalid', from: 'b'.repeat(16), packet: 'x',
    }) });
    assert.equal(bad.status, 400);
    assert.equal(first.headers.get('cache-control'), 'no-store');
  } finally { server.close(); }
});
