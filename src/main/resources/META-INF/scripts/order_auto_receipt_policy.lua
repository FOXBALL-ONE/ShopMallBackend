-- Both keys share a Redis Cluster slot. MSET publishes a revision and its checksum together.
local operation = ARGV[1]
local history = redis.call('GET', KEYS[1])
local checksum = redis.call('GET', KEYS[2])

if history or checksum then
    if not history or history == '' or not checksum or checksum ~= redis.sha1hex(history)
        or redis.call('PTTL', KEYS[1]) ~= -1 or redis.call('PTTL', KEYS[2]) ~= -1 then
        return redis.error_reply('Invalid order auto-receipt policy history')
    end
    if operation ~= 'append' then return history end
    if history ~= ARGV[2] then return '' end
elseif operation ~= 'load' then
    return ''
end

-- Establish the boundary at the write, using Redis server time for all writers.
local now = redis.call('TIME')
local days = ARGV[3]
local before = ''
local operator = ''
if history then
    local previousSeconds, previousMicros, previousDays = string.match(history, '\n(%d+)|(%d+)|(%d+)|[^\n]*$')
    local seconds = tonumber(now[1])
    local micros = tonumber(now[2])
    if seconds < tonumber(previousSeconds)
        or (seconds == tonumber(previousSeconds) and micros <= tonumber(previousMicros)) then
        return redis.error_reply('Order auto-receipt policy clock did not advance')
    end
    before = previousDays
    operator = ARGV[4]
else
    history = ARGV[2]
end

local updated = history .. '\n' .. table.concat({now[1], now[2], days, before, operator}, '|')
redis.call('MSET', KEYS[1], updated, KEYS[2], redis.sha1hex(updated))
return updated
