-- resend_reset (ACC-08, decision D34 a): a new code for the current reset of an email, the same steps for a real and a
-- decoy reset, so the answers and their timing match (FR-FP-02).
-- KEYS: 1 reset_id:{resetId}
-- ARGV: 1 resetId  2 cooldown s  3 codes per window  4 window s  5 codeHash of the new code (real)
--       6 a random codeHash (decoy)  7 codeExpiresAt (epoch ms)
-- Returns {'OK', count, userId, decoy} | {'NOT_FOUND'} | {'COOLDOWN', seconds left} | {'LIMIT', seconds left}.
-- Nothing changes unless OK. The reset keeps its own TTL (1 h from its start): HSET keeps it.
-- Account Redis runs with cluster mode off (PLT-10), so the email's keys may be touched without being in KEYS.
local email = redis.call('GET', KEYS[1])
if not email then
  return {'NOT_FOUND'}
end
local resetKey = 'reset:{' .. email .. '}'
if redis.call('HGET', resetKey, 'resetId') ~= ARGV[1] then   -- gone, or a newer reset took over: not this one's
  return {'NOT_FOUND'}
end

local cooldownKey = 'code_cooldown:{' .. email .. '}'
local countKey = 'code_count:{' .. email .. '}'
local left = redis.call('TTL', cooldownKey)
if left > 0 then
  return {'COOLDOWN', left}
elseif left == -1 then                       -- a cooldown without an end: count it as a full one
  return {'COOLDOWN', tonumber(ARGV[2])}
end

local count = tonumber(redis.call('GET', countKey) or '0')
if count >= tonumber(ARGV[3]) then
  local reset = redis.call('TTL', countKey)
  if reset < 0 then reset = tonumber(ARGV[4]) end
  return {'LIMIT', reset}
end

-- Only the newest code works; its 10 minutes and 5 tries start again.
local decoy = redis.call('HGET', resetKey, 'decoy') or '1'
local codeHash = ARGV[5]
if decoy ~= '0' then codeHash = ARGV[6] end
redis.call('HSET', resetKey, 'codeHash', codeHash, 'codeExpiresAt', ARGV[7], 'tries', 0)
redis.call('SET', cooldownKey, '1', 'EX', tonumber(ARGV[2]))
local sent = redis.call('INCR', countKey)
if sent == 1 then
  redis.call('EXPIRE', countKey, tonumber(ARGV[4]))
end
return {'OK', sent, redis.call('HGET', resetKey, 'userId') or '', decoy}
