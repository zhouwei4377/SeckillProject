-- KEYS[1] = stock key
-- KEYS[2] = order restore idempotency key
-- ARGV[1] = quantity
local qty = tonumber(ARGV[1])
if not qty or qty <= 0 then
  return -3
end

local previous = redis.call('get', KEYS[2])
if previous then
  if tonumber(previous) ~= qty then
    return -3
  end
  return tonumber(redis.call('get', KEYS[1]) or '0')
end

local restored = redis.call('incrby', KEYS[1], qty)
redis.call('set', KEYS[2], qty, 'EX', 2592000)
return restored
