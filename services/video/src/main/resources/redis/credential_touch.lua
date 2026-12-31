-- credential_touch (VID-03, A-12, NFR-SE-15, CR-24): check an upload credential, and extend it, in one step.
-- KEYS: 1 upcred:{hash}
-- ARGV: 1 uploadId of the call  2 now (epoch ms)  3 longest life (ms, 24 h)  4 the life to set (ms: the idle life, 900 s;
--       20 min for a manual pause, VID-05)  5 '1' to extend (a part-URL request, resume, pause), '0' not (GET)
-- Returns {'OK', videoId, vendorId} | {'ENDED', videoId, vendorId, state} | {'INVALID'}.
--   missing, or another upload's            → INVALID
--   ended (COMPLETED, CANCELLED, ENDED)     → ENDED, never extended: it lives out its own short TTL
--   createdAt + longest life passed         → deleted, INVALID
--   else                                    → OK, extended to min(the life, the time left of its longest life)
if redis.call('EXISTS', KEYS[1]) == 0 then
  return {'INVALID'}
end
local h = redis.call('HMGET', KEYS[1], 'uploadId', 'videoId', 'vendorId', 'createdAt', 'ended')
if h[1] ~= ARGV[1] then
  return {'INVALID'}
end
if h[5] then
  return {'ENDED', h[2], h[3], h[5]}
end
local left = tonumber(h[4]) + tonumber(ARGV[3]) - tonumber(ARGV[2])
if left <= 0 then
  redis.call('DEL', KEYS[1])
  return {'INVALID'}
end
if ARGV[5] == '1' then
  redis.call('PEXPIRE', KEYS[1], math.min(tonumber(ARGV[4]), left))
end
return {'OK', h[2], h[3]}
