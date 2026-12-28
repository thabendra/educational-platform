-- send_code (ACC-03 step 7): one atomic step, so two sign-ups for one email never mix (FR-SU-12).
-- KEYS: 1 signup:{newId}  2 signup_email:{email}  3 code_cooldown:{email}  4 code_count:{email}
-- ARGV: 1 newId  2 pending TTL s  3 cooldown s  4 codes per window  5 window s
--       6 firstName  7 lastName  8 username  9 email  10 passwordHash  11 codeHash  12 codeExpiresAt (epoch ms)
--       13 createdAt (epoch ms)
-- Returns {'OK', count} | {'COOLDOWN', seconds left} | {'LIMIT', seconds left}. Nothing changes unless OK.
-- Account Redis runs with cluster mode off (PLT-10), so the older sign-up's key may be touched without being in KEYS.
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

-- An older sign-up of this email is replaced: it loses its code, and keeps its hash until its own end, so its
-- screen can be told SIGNUP_REPLACED (ACC-04).
local older = redis.call('GET', KEYS[2])
if older and older ~= ARGV[1] then
  local olderKey = 'signup:{' .. older .. '}'
  if redis.call('EXISTS', olderKey) == 1 then
    redis.call('HSET', olderKey, 'replacedBy', ARGV[1])
    redis.call('HDEL', olderKey, 'codeHash', 'codeExpiresAt')
  end
end

local pending = tonumber(ARGV[2])
redis.call('HSET', KEYS[1], 'firstName', ARGV[6], 'lastName', ARGV[7], 'username', ARGV[8], 'email', ARGV[9],
  'passwordHash', ARGV[10], 'codeHash', ARGV[11], 'codeExpiresAt', ARGV[12], 'tries', 0, 'resends', 0,
  'createdAt', ARGV[13])
redis.call('EXPIRE', KEYS[1], pending)
redis.call('SET', KEYS[2], ARGV[1], 'EX', pending)
redis.call('SET', KEYS[3], '1', 'EX', tonumber(ARGV[3]))
local sent = redis.call('INCR', KEYS[4])
if sent == 1 then
  redis.call('EXPIRE', KEYS[4], tonumber(ARGV[5]))
end
return {'OK', sent}
