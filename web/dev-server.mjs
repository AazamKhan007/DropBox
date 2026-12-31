import http from 'node:http';
import { createRequire } from 'node:module';
import { createServer } from 'vite';

const require = createRequire(import.meta.url);
const { createHandler, memoryStore } = require('../api/signal-core.cjs');
const signal = createHandler(memoryStore());
const vite = await createServer({ server: { middlewareMode: true, hmr: false }, appType: 'spa' });
const server = http.createServer((req, res) => {
  if (new URL(req.url, 'http://localhost').pathname === '/api/signal') return signal(req, res);
  res.setHeader('Referrer-Policy', 'no-referrer');
  res.setHeader('Cache-Control', 'no-store');
  return vite.middlewares(req, res);
});
const port = Number(process.env.PORT || 5173);
server.listen(port, '127.0.0.1', () => console.log(`Pitlane web development: http://127.0.0.1:${port}`));
