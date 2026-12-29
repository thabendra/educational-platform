-- verify_otp (ACC-04): checks a typed code in one atomic step, so parallel guesses can never pass the wrong-tries
-- limit (FR-SU-08), and a right code works only once.
-- KEYS: 1 signup:{signupId}
-- ARGV: 1 codeHash of the typed code (SignupCodes.hash)  2 now (epoch ms)  3 wrong tries per code
-- Returns {'OK', firstName, lastName, username, email, passwordHash} | {'WRONG', tries left} | {'EXPIRED'}
--       | {'NOT_FOUND'} | {'REPLACED'}.
-- A right code is deleted (single use); so is the code at the last wrong try: from then on it is EXPIRED.
-- The hash itself stays: the caller removes it with end_signup once the account exists.
if redis.call('EXISTS', KEYS[1]) == 0 then
  return {'NOT_FOUND'}
end
if redis.call('HEXISTS', KEYS[1], 'replacedBy') == 1 then
  return {'REPLACED'}
end

local fields = redis.call('HMGET', KEYS[1], 'codeHash', 'codeExpiresAt')
local codeHash, expiresAt = fields[1], fields[2]
if not codeHash or not expiresAt or tonumber(expiresAt) <= tonumber(ARGV[2]) then
  return {'EXPIRED'}
end

if codeHash ~= ARGV[1] then
  local tries = redis.call('HINCRBY', KEYS[1], 'tries', 1)
  local left = tonumber(ARGV[3]) - tries
  if left <= 0 then
    redis.call('HDEL', KEYS[1], 'codeHash', 'codeExpiresAt')
    left = 0
  end
  return {'WRONG', left}
end

redis.call('HDEL', KEYS[1], 'codeHash', 'codeExpiresAt')
local data = redis.call('HMGET', KEYS[1], 'firstName', 'lastName', 'username', 'email', 'passwordHash')
return {'OK', data[1], data[2], data[3], data[4], data[5]}
