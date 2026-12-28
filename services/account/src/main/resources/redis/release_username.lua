-- release_username (ACC-03): the request failed, so its hold goes, but only if it is still this sign-up's: a slow
-- failure never deletes a newer hold. KEYS: 1 username:{lower(username)}  ARGV: 1 signupId. Returns 1 when released.
if redis.call('GET', KEYS[1]) == ARGV[1] then
  return redis.call('DEL', KEYS[1])
end
return 0
