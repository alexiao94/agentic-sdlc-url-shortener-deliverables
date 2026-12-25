-- Fixed-window rate limit counter: one atomic decision per call.
-- KEYS[1]: rl:{bucket}:{id}:{minute}
-- ARGV[1]: window length in seconds (60)
-- Returns {count, ttlSeconds}.
local count = redis.call('INCR', KEYS[1])
if count == 1 then
  redis.call('EXPIRE', KEYS[1], ARGV[1])
end
local ttl = redis.call('TTL', KEYS[1])
if ttl < 0 then
  -- Repair a counter that somehow lost its expiry, so no key lives forever.
  redis.call('EXPIRE', KEYS[1], ARGV[1])
  ttl = tonumber(ARGV[1])
end
return {count, ttl}
