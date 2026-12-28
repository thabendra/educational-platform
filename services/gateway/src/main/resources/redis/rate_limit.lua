-- rate_limit (GW-03, §6.2): check and count every bucket of one request in one atomic call.
-- Sliding window over 60 s: two one-minute counters, the previous one weighted by the part of it still inside the
-- window. Refuses when any bucket's weighted count + 1 is over its limit, and then counts nothing (AC-4); otherwise
-- adds 1 to every bucket's current counter. Every key lives 120 s (Gateway Redis is volatile-ttl, §6.1).
-- The same math in Java: com.sparta.gateway.SlidingWindow (the in-memory fallback uses it).
--
-- KEYS  per bucket: its current minute's key, then its previous minute's key
-- ARGV  1 now (ms, the gateway's clock), 2 window (ms), 3 key TTL (ms), then one limit per bucket
-- returns {allowed 0/1, the tightest bucket's limit, its remaining, retryAfterSec (the largest wait of the full
--          buckets; 0 when allowed), the deciding bucket's number from 1 (refused: the full one with the largest
--          wait; allowed: the tightest)}

local now = tonumber(ARGV[1])
local window = tonumber(ARGV[2])
local ttl = tonumber(ARGV[3])
local elapsed = now % window
local weight = (window - elapsed) / window

-- How long until one more request fits, if no other arrives.
local function wait_ms(prev, cur, limit)
  local room = limit - 1 - cur
  if room >= 0 then
    if prev <= 0 then return 0 end
    local t = (window - elapsed) - room * window / prev
    if t < 0 then return 0 end
    return t
  end
  -- The current minute alone is full: wait into the next one, where it is the previous minute.
  return (window - elapsed) + window * (1 - (limit - 1) / cur)
end

local buckets = #KEYS / 2
local weighted, limits = {}, {}
local allowed = 1
local retry_ms = -1
local refused_by = 0
for i = 1, buckets do
  local cur = tonumber(redis.call('GET', KEYS[2 * i - 1]) or '0')
  local prev = tonumber(redis.call('GET', KEYS[2 * i]) or '0')
  local limit = tonumber(ARGV[3 + i])
  weighted[i] = prev * weight + cur
  limits[i] = limit
  if weighted[i] + 1 > limit then
    allowed = 0
    local wait = wait_ms(prev, cur, limit)
    if wait > retry_ms then retry_ms, refused_by = wait, i end
  end
end

if allowed == 1 then
  for i = 1, buckets do
    redis.call('INCR', KEYS[2 * i - 1])
    redis.call('PEXPIRE', KEYS[2 * i - 1], ttl)
  end
end

local tight_limit, tight_remaining, tight = 0, -1, 0
for i = 1, buckets do
  local remaining = math.floor(limits[i] - weighted[i] - allowed)
  if remaining < 0 then remaining = 0 end
  if tight_remaining < 0 or remaining < tight_remaining then
    tight_limit, tight_remaining, tight = limits[i], remaining, i
  end
end

local retry_sec = 0
local decider = tight
if allowed == 0 then
  retry_sec = math.max(1, math.ceil(retry_ms / 1000))
  decider = refused_by
end
return {allowed, tight_limit, math.max(tight_remaining, 0), retry_sec, decider}
