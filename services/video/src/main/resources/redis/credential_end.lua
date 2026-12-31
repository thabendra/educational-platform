-- credential_end (VID-03, CR-24): an upload ended; its credential can only hear the result again for a short time.
-- KEYS: 1 upcred:{hash}
-- ARGV: 1 state (COMPLETED | CANCELLED | ENDED)  2 ended life (ms, 600 s)
-- Returns 1 when it was ended now; 0 when the key is gone (expired, or deleted for a suspension) or already ended: the
-- first end stays, and an ended credential is never extended.
if redis.call('EXISTS', KEYS[1]) == 0 or redis.call('HEXISTS', KEYS[1], 'ended') == 1 then
  return 0
end
redis.call('HSET', KEYS[1], 'ended', ARGV[1])
redis.call('PEXPIRE', KEYS[1], tonumber(ARGV[2]))
return 1
