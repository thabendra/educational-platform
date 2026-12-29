-- record_failure (ACC-06, FR-LI-03): one wrong login for an email, in one atomic step, so parallel guesses lock it
-- after exactly max-failures. Change password (ACC-12, FR-PF-04) counts its wrong current passwords here too.
-- KEYS: 1 fail:{lower(email)}  2 lock:{lower(email)}
-- ARGV: 1 max failures  2 lock s (also the life of the count, from its first failure)
-- Returns {'COUNTED', failures left} | {'LOCKED', seconds left}. The failure that locks clears the count, so after
-- the lock the email starts again from 0.
local left = redis.call('TTL', KEYS[2])
if left > 0 then
  return {'LOCKED', left}                    -- locked meanwhile by a parallel failure: not counted again
elseif left == -1 then                       -- a lock without an end: count it as a full one
  return {'LOCKED', tonumber(ARGV[2])}
end

local failures = redis.call('INCR', KEYS[1])
if redis.call('TTL', KEYS[1]) < 0 then       -- the first failure, or a count that lost its end
  redis.call('EXPIRE', KEYS[1], tonumber(ARGV[2]))
end
if failures >= tonumber(ARGV[1]) then
  redis.call('SET', KEYS[2], '1', 'EX', tonumber(ARGV[2]))
  redis.call('DEL', KEYS[1])
  return {'LOCKED', tonumber(ARGV[2])}
end
return {'COUNTED', tonumber(ARGV[1]) - failures}
