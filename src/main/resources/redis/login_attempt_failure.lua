-- Atomic fixed-window login failure counter shared across API instances.
-- KEYS[1]  attempt key (integer failure count)
-- ARGV[1]  window duration in milliseconds
-- Returns the incremented failure count.

local count = redis.call('INCR', KEYS[1])
if count == 1 or redis.call('PTTL', KEYS[1]) < 0 then
    redis.call('PEXPIRE', KEYS[1], tonumber(ARGV[1]))
end
return count
