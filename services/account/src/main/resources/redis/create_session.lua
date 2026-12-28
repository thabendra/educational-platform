-- create_session (ACC-02, §8.6): a new session with its one working refresh token.
-- KEYS: 1 session:{sid}  2 rt:{refreshHash}  3 user_sessions:{userId}
-- ARGV: 1 sid  2 userId  3 role  4 refreshHash  5 rememberMe (1|0)  6 now ms  7 ttl ms
-- Also drops the user's dead members first: sids whose session key has expired.
local ttl = tonumber(ARGV[7])
for _, sid in ipairs(redis.call('SMEMBERS', KEYS[3])) do
  if redis.call('EXISTS', 'session:{' .. sid .. '}') == 0 then
    redis.call('SREM', KEYS[3], sid)
  end
end
redis.call('HSET', KEYS[1], 'userId', ARGV[2], 'role', ARGV[3], 'refreshHash', ARGV[4], 'rememberMe', ARGV[5],
  'createdAt', ARGV[6], 'lastActiveAt', ARGV[6])
redis.call('PEXPIRE', KEYS[1], ttl)
redis.call('SET', KEYS[2], ARGV[1], 'PX', ttl)
redis.call('SADD', KEYS[3], ARGV[1])
-- user_sessions lives as long as the user's longest session
if redis.call('PTTL', KEYS[3]) < ttl then
  redis.call('PEXPIRE', KEYS[3], ttl)
end
return 'OK'
