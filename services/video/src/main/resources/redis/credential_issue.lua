-- credential_issue (VID-02, A-12, NFR-SE-15): a new upload credential, in one step.
-- KEYS: 1 upcred:{hash}
-- ARGV: 1 videoId  2 uploadId  3 vendorId  4 createdAt (epoch ms)  5 idle life (ms)
-- Returns 1. The hash is of 256 random bits: a clash is not possible in practice, and HSET would only overwrite it.
redis.call('HSET', KEYS[1], 'videoId', ARGV[1], 'uploadId', ARGV[2], 'vendorId', ARGV[3], 'createdAt', ARGV[4])
redis.call('PEXPIRE', KEYS[1], tonumber(ARGV[5]))
return 1
