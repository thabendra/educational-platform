-- undo_resend (ACC-05, NFR-RE-06): the new code's email could not be sent, so the resend is given back to the limits:
-- the cooldown, one code of the hour and one resend. The code nobody received goes, and the old one stays gone (it
-- was replaced): the visitor asks again. The renewed username hold stays (it only lasts 10 minutes).
-- KEYS: 1 signup:{signupId}  2 code_cooldown:{email}  3 code_count:{email}
-- The cooldown is this resend's own: while it lasts no other send for the email can run.
if redis.call('EXISTS', KEYS[1]) == 1 then   -- never make a hash without its TTL
  redis.call('HDEL', KEYS[1], 'codeHash', 'codeExpiresAt')
  if tonumber(redis.call('HGET', KEYS[1], 'resends') or '0') > 0 then
    redis.call('HINCRBY', KEYS[1], 'resends', -1)
  end
end
redis.call('DEL', KEYS[2])
local count = tonumber(redis.call('GET', KEYS[3]) or '0')
if count > 1 then
  redis.call('DECR', KEYS[3])
elseif count == 1 then
  redis.call('DEL', KEYS[3])
end
return 1
