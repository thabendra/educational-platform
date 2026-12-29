-- undo_reset (ACC-08, NFR-RE-06): the reset email could not be sent (after the reply), so the send is given back to the
-- limits: the cooldown and one code of the hour. The code nobody received goes; the reset stays, so the person can
-- resend from the same screen (they already got 202, FR-FP-02).
-- KEYS: 1 reset:{email}  2 code_cooldown:{email}  3 code_count:{email}
-- ARGV: 1 resetId
-- A newer reset of the email that took over meanwhile is left alone, and so are the limits it used.
if redis.call('HGET', KEYS[1], 'resetId') ~= ARGV[1] then
  return 0
end
redis.call('HDEL', KEYS[1], 'codeHash', 'codeExpiresAt')
redis.call('DEL', KEYS[2])
local count = tonumber(redis.call('GET', KEYS[3]) or '0')
if count > 1 then
  redis.call('DECR', KEYS[3])
elseif count == 1 then
  redis.call('DEL', KEYS[3])
end
return 1
