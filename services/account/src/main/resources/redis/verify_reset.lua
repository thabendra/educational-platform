-- verify_reset (ACC-09, decision D39 a): checks a typed reset code and, when it is right, makes the reset token, in one
-- atomic step: parallel guesses never pass the wrong-tries limit (FR-FP-03), and of two devices with the right code
-- only one gets a token, the other CODE_ALREADY_USED (FR-FP-11).
-- KEYS: 1 reset_id:{resetId}  2 reset_tok:{tokenHash}
-- ARGV: 1 resetId  2 codeHash of the typed code (SignupCodes.hash of resetId and code)  3 now (epoch ms)
--       4 wrong tries per code  5 token TTL s
-- Returns {'OK', userId} | {'WRONG', tries left} | {'EXPIRED'} | {'NOT_FOUND'} | {'REPLACED'} | {'USED'}.
-- A decoy behaves the same: its hash is random, so every code is WRONG, then EXPIRED (FR-FP-02).
-- Account Redis runs with cluster mode off (PLT-10), so reset:{email} may be touched without being in KEYS.
local email = redis.call('GET', KEYS[1])
if not email then
  return {'NOT_FOUND'}
end
local resetKey = 'reset:{' .. email .. '}'
local current = redis.call('HGET', resetKey, 'resetId')
if not current then
  return {'NOT_FOUND'}
end
if current ~= ARGV[1] then                   -- a newer request took over (FR-FP-04)
  return {'REPLACED'}
end
if redis.call('HGET', resetKey, 'used') == '1' then
  return {'USED'}
end

local fields = redis.call('HMGET', resetKey, 'codeHash', 'codeExpiresAt')
local codeHash, expiresAt = fields[1], fields[2]
if not codeHash or not expiresAt or tonumber(expiresAt) <= tonumber(ARGV[3]) then
  return {'EXPIRED'}
end

if codeHash ~= ARGV[2] then
  local tries = redis.call('HINCRBY', resetKey, 'tries', 1)
  local left = tonumber(ARGV[4]) - tries
  if left <= 0 then
    redis.call('HDEL', resetKey, 'codeHash', 'codeExpiresAt')
    left = 0
  end
  return {'WRONG', left}
end

-- Right: single use. The reset stays (used), so a second device is told CODE_ALREADY_USED until the reset ends.
redis.call('HSET', resetKey, 'used', 1)
redis.call('HDEL', resetKey, 'codeHash', 'codeExpiresAt')
local userId = redis.call('HGET', resetKey, 'userId') or ''
redis.call('HSET', KEYS[2], 'userId', userId, 'resetId', ARGV[1])
redis.call('EXPIRE', KEYS[2], tonumber(ARGV[5]))
return {'OK', userId}
