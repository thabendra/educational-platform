-- end_reset (ACC-10): after the new password is saved, in one atomic step. The lockout ends, so login works at once
-- (FR-FP-07); the email's pending reset ends with the resetId pointer to it, and the completed reset's own pointer
-- (FR-FP-13). The reset token was taken already. Missing keys are skipped.
-- KEYS: 1 fail:{email}  2 lock:{email}  3 reset:{email}  4 reset_id:{resetId of the completed reset}
-- Account Redis runs with cluster mode off (PLT-10), so the current reset's pointer may be touched without being in KEYS.
-- Returns the number of keys removed.
local removed = 0
local current = redis.call('HGET', KEYS[3], 'resetId')
if current then
  removed = removed + redis.call('DEL', 'reset_id:{' .. current .. '}')
end
return removed + redis.call('DEL', KEYS[1], KEYS[2], KEYS[3], KEYS[4])
