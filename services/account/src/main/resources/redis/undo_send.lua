-- undo_send (ACC-03, NFR-RE-06): the email could not be sent, so the send is given back to the limits.
-- KEYS: 1 signup:{newId}  2 signup_email:{email}  3 code_cooldown:{email}  4 code_count:{email}
-- ARGV: 1 newId
-- The new sign-up and its code go; an older sign-up it replaced stays replaced (the visitor is trying again).
-- The cooldown is this send's own: while it lasts no other send for the email can run.
redis.call('DEL', KEYS[1])
if redis.call('GET', KEYS[2]) == ARGV[1] then
  redis.call('DEL', KEYS[2])
end
redis.call('DEL', KEYS[3])
local count = tonumber(redis.call('GET', KEYS[4]) or '0')
if count > 1 then
  redis.call('DECR', KEYS[4])
elseif count == 1 then
  redis.call('DEL', KEYS[4])
end
return 1
