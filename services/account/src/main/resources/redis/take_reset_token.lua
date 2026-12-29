-- take_reset_token (ACC-10, decision D43 a): takes a reset token in one atomic step, as the spec's GETDEL: of two
-- completes with one token only one gets it (double click), the other RESET_TOKEN_INVALID.
-- KEYS: 1 reset_tok:{tokenHash}
-- Returns {'OK', userId, resetId, ms left} | {'NOT_FOUND'}. The caller compares the resetId with the path's.
local fields = redis.call('HMGET', KEYS[1], 'userId', 'resetId')
local left = redis.call('PTTL', KEYS[1])
if not fields[1] or not fields[2] or left <= 0 then
  return {'NOT_FOUND'}
end
redis.call('DEL', KEYS[1])
return {'OK', fields[1], fields[2], left}
