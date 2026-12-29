-- login_ok (ACC-06): after a successful login, in one atomic step. The failure count starts again ("in a row",
-- FR-LI-03), and a pending password reset of the account ends (FR-FP-13): its hash and the resetId pointer to it
-- (ACC-08), so the reset code stops working.
-- KEYS: 1 fail:{lower(email)}  2 reset:{lower(email)}
-- Returns the number of keys removed. Missing keys are skipped.
local removed = 0
local resetId = redis.call('HGET', KEYS[2], 'resetId')
if resetId then
  removed = removed + redis.call('DEL', 'reset_id:{' .. resetId .. '}')
end
return removed + redis.call('DEL', KEYS[1], KEYS[2])
