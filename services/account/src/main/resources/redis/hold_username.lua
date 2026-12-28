-- hold_username (ACC-03 step 6): only one sign-up holds a username at a time (NFR-DI-01).
-- KEYS: 1 username:{lower(username)}  2 signup_email:{lower(email)}
-- ARGV: 1 signupId  2 hold s
-- Free → held. Held by the current sign-up of the same email (the visitor submitting again) → taken over, as the
-- newer sign-up replaces that one (FR-SU-12). Held by anyone else → 'TAKEN', nothing changes.
local holder = redis.call('GET', KEYS[1])
if holder == ARGV[1] then
  return 'HELD'
end
if holder then
  local current = redis.call('GET', KEYS[2])
  if not current or current ~= holder then
    return 'TAKEN'
  end
end
redis.call('SET', KEYS[1], ARGV[1], 'EX', tonumber(ARGV[2]))
return 'HELD'
