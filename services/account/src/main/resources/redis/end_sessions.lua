-- end_sessions (ACC-02, FR-LI-11, NFR-SE-16): deletes sessions with their working refresh token at once.
-- ALL / EXCEPT:  KEYS: 1 user_sessions:{userId}   ARGV: 1 'ALL' | 'EXCEPT'  2 the kept session's refreshHash (EXCEPT)
-- TOKEN:         KEYS: 1 rt:{refreshHash}         ARGV: 1 'TOKEN'  (the session of that token)
-- TOKEN_OF:      KEYS: 1 rt:{refreshHash}         ARGV: 1 'TOKEN_OF'  2 userId  (logout, ACC-07: the session of that
--                token only when it is this user's; another user's token changes nothing, not even its rt key)
-- Missing keys are skipped. Used tokens (rt_used) stay until their TTL: using one finds no session, so it is
-- reuse, and ending a user with no sessions changes nothing more. Returns the number of sessions ended.
local function end_one(sid)
  local session = 'session:{' .. sid .. '}'
  local s = redis.call('HMGET', session, 'refreshHash', 'userId')
  if s[1] then
    redis.call('DEL', 'rt:{' .. s[1] .. '}')
  end
  if s[2] then
    redis.call('SREM', 'user_sessions:{' .. s[2] .. '}', sid)
  end
  return redis.call('DEL', session)
end

if ARGV[1] == 'TOKEN' or ARGV[1] == 'TOKEN_OF' then
  local sid = redis.call('GET', KEYS[1])
  if not sid then
    return 0
  end
  if ARGV[1] == 'TOKEN_OF' and redis.call('HGET', 'session:{' .. sid .. '}', 'userId') ~= ARGV[2] then
    return 0
  end
  redis.call('DEL', KEYS[1])
  return end_one(sid)
end

local keep = nil
if ARGV[1] == 'EXCEPT' then
  keep = redis.call('GET', 'rt:{' .. ARGV[2] .. '}')
end
local ended = 0
for _, sid in ipairs(redis.call('SMEMBERS', KEYS[1])) do
  if sid ~= keep then
    ended = ended + end_one(sid)
    redis.call('SREM', KEYS[1], sid)
  end
end
return ended
