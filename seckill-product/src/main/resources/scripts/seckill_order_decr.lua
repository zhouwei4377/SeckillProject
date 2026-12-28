-- KEYS[1] = stock key
-- KEYS[2] = order debit idempotency key
-- ARGV[1] = quantity
local qty = tonumber(ARGV[1])
if not qty or qty <= 0 then
  return -3
end

local previous = redis.call('get', KEYS[2])
if previous then
  local previousQty, previousStock = string.match(previous, '^(%d+):(-?%d+)$')
  if tonumber(previousQty) ~= qty then
    return -3
  end
  return tonumber(previousStock)
end

local stock = tonumber(redis.call('get', KEYS[1]) or '-1')
if stock == -1 then
  return -2
end
if stock < qty then
  return -1
end

local remaining = redis.call('decrby', KEYS[1], qty)
redis.call('set', KEYS[2], qty .. ':' .. remaining, 'EX', 2592000)
return remaining
