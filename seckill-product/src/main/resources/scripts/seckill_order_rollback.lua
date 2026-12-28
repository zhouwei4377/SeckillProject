-- KEYS[1] = stock key
-- KEYS[2] = order debit idempotency key
-- ARGV[1] = quantity
local qty = tonumber(ARGV[1])
if not qty or qty <= 0 then
  return -3
end

local previous = redis.call('get', KEYS[2])
if not previous then
  return tonumber(redis.call('get', KEYS[1]) or '0')
end

local previousQty = string.match(previous, '^(%d+):')
if tonumber(previousQty) ~= qty then
  return -3
end

local restored = redis.call('incrby', KEYS[1], qty)
redis.call('del', KEYS[2])
return restored
