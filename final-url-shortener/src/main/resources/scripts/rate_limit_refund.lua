-- Gives back one reservation of a fixed-window rate limit counter.
-- KEYS[1]: rl:{bucket}:{id}:{window}
-- Decrements only when the key exists and is above 0, so the counter never goes below 0 and a missing
-- key (expired window) stays missing. Returns the new count, or -1 when nothing was changed.
local current = tonumber(redis.call('GET', KEYS[1]))
if current == nil or current <= 0 then
  return -1
end
return redis.call('DECR', KEYS[1])
