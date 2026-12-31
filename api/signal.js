const { createHandler, redisStore } = require('./signal-core.cjs');

let handler;
module.exports = (req, res) => {
  try {
    handler ||= createHandler(redisStore(
      process.env.UPSTASH_REDIS_REST_URL,
      process.env.UPSTASH_REDIS_REST_TOKEN,
    ));
    return handler(req, res);
  } catch {
    res.status(503).json({ error: 'signaling-unavailable' });
  }
};
