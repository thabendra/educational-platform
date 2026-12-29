-- restore_reset_token (ACC-10, decision D43 a): puts a taken reset token back for only the time it had left, when
-- the new password was refused (PASSWORD_SAME_AS_CURRENT, AC-6) or the database failed: the person may try again.
-- KEYS: 1 reset_tok:{tokenHash}
-- ARGV: 1 userId  2 resetId  3 ms left (the caller has taken off the time since it was taken)
-- Returns 1 when put back; 0 when there is no time left or the key exists.
local left = tonumber(ARGV[3])
if left <= 0 or redis.call('EXISTS', KEYS[1]) == 1 then
  return 0
end
redis.call('HSET', KEYS[1], 'userId', ARGV[1], 'resetId', ARGV[2])
redis.call('PEXPIRE', KEYS[1], left)
return 1
