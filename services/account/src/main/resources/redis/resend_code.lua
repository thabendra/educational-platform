-- resend_code (ACC-05): a new code for a pending sign-up, in one atomic step, so two resends at once never both
-- pass, and when a limit refuses nothing changes (not even the username hold).
-- KEYS: 1 signup:{signupId}  2 username:{lower(username)}  3 code_cooldown:{email}  4 code_count:{email}
-- ARGV: 1 signupId  2 cooldown s  3 codes per window  4 window s  5 resends per sign-up  6 username hold s
--       7 codeHash  8 codeExpiresAt (epoch ms)
-- Returns {'OK', resends done} | {'NOT_FOUND'} | {'REPLACED'} | {'TAKEN'} | {'COOLDOWN', seconds left}
--       | {'LIMIT', seconds left} | {'RESENDS_USED'}.
-- The sign-up's own TTL (24 h from its start) is left as it is: HSET keeps it.
if redis.call('EXISTS', KEYS[1]) == 0 then
  return {'NOT_FOUND'}
end
if redis.call('HEXISTS', KEYS[1], 'replacedBy') == 1 then
  return {'REPLACED'}
end

-- FR-SU-15: the username is reserved only while the latest code is valid. Held by another sign-up meanwhile: taken.
local holder = redis.call('GET', KEYS[2])
if holder and holder ~= ARGV[1] then
  return {'TAKEN'}
end

local left = redis.call('TTL', KEYS[3])
if left > 0 then
  return {'COOLDOWN', left}
elseif left == -1 then                       -- a cooldown without an end: count it as a full one
  return {'COOLDOWN', tonumber(ARGV[2])}
end

local count = tonumber(redis.call('GET', KEYS[4]) or '0')
if count >= tonumber(ARGV[3]) then
  local reset = redis.call('TTL', KEYS[4])
  if reset < 0 then reset = tonumber(ARGV[4]) end
  return {'LIMIT', reset}
end

local resends = tonumber(redis.call('HGET', KEYS[1], 'resends') or '0')
if resends >= tonumber(ARGV[5]) then
  return {'RESENDS_USED'}
end

-- Only the newest code works; its 10 minutes and 5 tries start again.
redis.call('HSET', KEYS[1], 'codeHash', ARGV[7], 'codeExpiresAt', ARGV[8], 'tries', 0, 'resends', resends + 1)
redis.call('SET', KEYS[2], ARGV[1], 'EX', tonumber(ARGV[6]))
redis.call('SET', KEYS[3], '1', 'EX', tonumber(ARGV[2]))
if redis.call('INCR', KEYS[4]) == 1 then
  redis.call('EXPIRE', KEYS[4], tonumber(ARGV[4]))
end
return {'OK', resends + 1}
