-- end_signup (ACC-04): a verified sign-up is over, because its account now exists or because the email or username
-- was taken meanwhile (FR-SU-13). Removes its hash, and the email pointer and username hold only while they still
-- point to it: a newer sign-up of the same email, or another holder of the username, keeps its own.
-- KEYS: 1 signup:{signupId}  2 signup_email:{lower(email)}  3 username:{lower(username)}
-- ARGV: 1 signupId
-- Returns the number of keys removed.
local removed = redis.call('DEL', KEYS[1])
for i = 2, 3 do
  if redis.call('GET', KEYS[i]) == ARGV[1] then
    removed = removed + redis.call('DEL', KEYS[i])
  end
end
return removed
