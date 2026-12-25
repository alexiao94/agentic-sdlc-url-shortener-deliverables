-- Loads and refreshes one web session atomically.
-- KEYS[1] = websession:{sha256(sessionId)}
-- ARGV[1] = now (epoch millis), ARGV[2] = idle timeout (millis), ARGV[3] = absolute lifetime (millis)
-- Returns "keyId|epoch" (epoch 0 when the record has none), or nil when the session is missing, older than
-- the absolute lifetime or idle too long (in the last two cases the record is deleted).
local data = redis.call('HMGET', KEYS[1], 'keyId', 'createdAt', 'lastSeenAt', 'epoch')
if not data[1] then
  return false
end
local now = tonumber(ARGV[1])
local idle = tonumber(ARGV[2])
local maxLifetime = tonumber(ARGV[3])
local createdAt = tonumber(data[2])
local lastSeenAt = tonumber(data[3])
if createdAt == nil or lastSeenAt == nil or now - createdAt > maxLifetime or now - lastSeenAt > idle then
  redis.call('DEL', KEYS[1])
  return false
end
redis.call('HSET', KEYS[1], 'lastSeenAt', ARGV[1])
local ttl = idle
local remaining = maxLifetime - (now - createdAt)
if remaining < ttl then
  ttl = remaining
end
if ttl < 1 then
  ttl = 1
end
redis.call('PEXPIRE', KEYS[1], ttl)
local epoch = data[4]
if not epoch then
  epoch = '0'
end
return data[1] .. '|' .. epoch
