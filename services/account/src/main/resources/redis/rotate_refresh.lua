-- rotate_refresh (ACC-02, NFR-SE-03, NFR-SE-17, CR-17): one refresh token in, a new one out, atomically.
-- KEYS: 1 rt:{hash}  2 rt_used:{hash}  3 rt:{newHash}
-- ARGV: 1 hash  2 newHash  3 now ms  4 repeat ms  5 idle ttl ms  6 remember-me ttl ms  7 active (1|0)
-- Returns {'OK', sid, userId, rememberMe, createdAt, ttl ms, repeated (1|0)} | {'EXPIRED'} | {'REUSED', userId}.
-- A session's life is its key's TTL (no second clock): an active refresh, or any refresh of a Remember me session,
-- sets it again; otherwise the new token gets what is left. The time is the service's, passed in.
local now = tonumber(ARGV[3])

-- the session goes on with newHash as its one working token; returns the session's TTL from now
local function go_on(session, sid, user_sessions)
  local remember = redis.call('HGET', session, 'rememberMe')
  local ttl
  if ARGV[7] == '1' or remember == '1' then
    ttl = tonumber(remember == '1' and ARGV[6] or ARGV[5])
    redis.call('PEXPIRE', session, ttl)
    redis.call('HSET', session, 'lastActiveAt', ARGV[3])
    if redis.call('PTTL', user_sessions) < ttl then
      redis.call('PEXPIRE', user_sessions, ttl)
    end
  else
    ttl = redis.call('PTTL', session)
  end
  redis.call('SET', KEYS[3], sid, 'PX', ttl)
  redis.call('HSET', session, 'refreshHash', ARGV[2])
  return ttl
end

local function answer(session, sid, ttl, repeated)
  local s = redis.call('HMGET', session, 'userId', 'rememberMe', 'createdAt')
  return {'OK', sid, s[1], s[2], s[3], ttl, repeated}
end

-- used before: the one allowed repeat of a lost answer, or reuse
if redis.call('EXISTS', KEYS[2]) == 1 then
  local used = redis.call('HMGET', KEYS[2], 'sid', 'userId', 'usedAt', 'nextHash', 'repeated')
  local sid, user_id, used_at, next_hash, repeated = used[1], used[2], tonumber(used[3]), used[4], used[5]
  local session = 'session:{' .. sid .. '}'
  if repeated == '0' and now - used_at <= tonumber(ARGV[4])
      and redis.call('HGET', session, 'refreshHash') == next_hash then
    -- cancel the unused replacement: from now on it is a used token, and using it is reuse
    local left = redis.call('PTTL', session)
    redis.call('DEL', 'rt:{' .. next_hash .. '}')
    redis.call('HSET', 'rt_used:{' .. next_hash .. '}', 'sid', sid, 'userId', user_id, 'usedAt', ARGV[3],
      'nextHash', ARGV[2], 'repeated', '1')
    redis.call('PEXPIRE', 'rt_used:{' .. next_hash .. '}', left)
    local ttl = go_on(session, sid, 'user_sessions:{' .. user_id .. '}')
    redis.call('HSET', KEYS[2], 'nextHash', ARGV[2], 'repeated', '1')
    return answer(session, sid, ttl, 1)
  end
  return {'REUSED', user_id}
end

local sid = redis.call('GET', KEYS[1])
if not sid then
  return {'EXPIRED'}
end
local session = 'session:{' .. sid .. '}'
if redis.call('EXISTS', session) == 0 then
  redis.call('DEL', KEYS[1])
  return {'EXPIRED'}
end
local user_id = redis.call('HGET', session, 'userId')
local ttl = go_on(session, sid, 'user_sessions:{' .. user_id .. '}')
redis.call('DEL', KEYS[1])
redis.call('HSET', KEYS[2], 'sid', sid, 'userId', user_id, 'usedAt', ARGV[3], 'nextHash', ARGV[2], 'repeated', '0')
redis.call('PEXPIRE', KEYS[2], ttl)
return answer(session, sid, ttl, 0)
