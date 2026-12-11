-- Atomic token bucket. One call refills the bucket from the elapsed time and then tries to spend tokens.
-- KEYS[1]  bucket key (hash with fields "tokens" and "ts")
-- ARGV[1]  capacity (max tokens)
-- ARGV[2]  refill tokens added per period
-- ARGV[3]  refill period in milliseconds
-- ARGV[4]  tokens requested by this call
-- Returns {allowed (1/0), whole tokens left, retry-after in ms (0 when allowed)}.
-- The clock is Redis TIME so API instances with different system clocks agree.

local time = redis.call('TIME')
local now_ms = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)

local capacity = tonumber(ARGV[1])
local refill_tokens = tonumber(ARGV[2])
local refill_period_ms = tonumber(ARGV[3])
local requested = tonumber(ARGV[4])

local state = redis.call('HMGET', KEYS[1], 'tokens', 'ts')
local tokens = tonumber(state[1])
local last_ms = tonumber(state[2])
if tokens == nil or last_ms == nil then
    tokens = capacity
    last_ms = now_ms
end

local elapsed_ms = math.max(0, now_ms - last_ms)
tokens = math.min(capacity, tokens + elapsed_ms * refill_tokens / refill_period_ms)

local allowed = 0
local retry_after_ms = 0
if tokens >= requested then
    tokens = tokens - requested
    allowed = 1
else
    retry_after_ms = math.ceil((requested - tokens) * refill_period_ms / refill_tokens)
end

redis.call('HSET', KEYS[1], 'tokens', tostring(tokens), 'ts', tostring(now_ms))
local ttl_ms = math.ceil((capacity - tokens) * refill_period_ms / refill_tokens) + 1000
redis.call('PEXPIRE', KEYS[1], ttl_ms)

return {allowed, math.floor(tokens), retry_after_ms}