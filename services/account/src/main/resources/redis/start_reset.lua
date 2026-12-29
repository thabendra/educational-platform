-- start_reset (ACC-08, decision D34 a): a pending password reset for one email, in one atomic step, real or decoy.
-- KEYS: 1 reset:{email}  2 reset_id:{resetId}  3 code_cooldown:{email}  4 code_count:{email}
-- ARGV: 1 resetId  2 reset TTL s  3 cooldown s  4 codes per window  5 window s  6 email (lower case)
--       7 userId ('' for a decoy)  8 decoy ('1' or '0')  9 codeHash (a random one for a decoy)
--       10 codeExpiresAt (epoch ms)
-- Returns {'OK', count} | {'COOLDOWN', seconds left} | {'LIMIT', seconds left}. Nothing changes unless OK.
-- The limits are the sign-up's (FR-SU-14, shared): a decoy counts like a real reset, so they reveal nothing (FR-FP-02).
-- A newer reset replaces the hash (FR-FP-04); the older reset_id key stays, pointing at the email, so its verify
-- finds another current resetId (CODE_REPLACED, ACC-09).
local left = redis.call('TTL', KEYS[3])
if left > 0 then
  return {'COOLDOWN', left}
elseif left == -1 then                       -- a cooldown without an end: count it as a full one
  return {'COOLDOWN', tonumber(ARGV[3])}
end

local count = tonumber(redis.call('GET', KEYS[4]) or '0')
if count >= tonumber(ARGV[4]) then
  local reset = redis.call('TTL', KEYS[4])
  if reset < 0 then reset = tonumber(ARGV[5]) end
  return {'LIMIT', reset}
end

local ttl = tonumber(ARGV[2])
redis.call('DEL', KEYS[1])                   -- nothing of the older reset (its tries, its use) carries over
redis.call('HSET', KEYS[1], 'resetId', ARGV[1], 'userId', ARGV[7], 'decoy', ARGV[8], 'codeHash', ARGV[9],
  'codeExpiresAt', ARGV[10], 'tries', 0, 'used', 0)
redis.call('EXPIRE', KEYS[1], ttl)
redis.call('SET', KEYS[2], ARGV[6], 'EX', ttl)
redis.call('SET', KEYS[3], '1', 'EX', tonumber(ARGV[3]))
local sent = redis.call('INCR', KEYS[4])
if sent == 1 then
  redis.call('EXPIRE', KEYS[4], tonumber(ARGV[5]))
end
return {'OK', sent}
