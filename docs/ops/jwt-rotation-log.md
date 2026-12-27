# JWT signing key rotations (ACC-01)

One row per new CURRENT key on AWS, added by `scripts/ops/rotate-jwt-key.sh aws` (init, step 2, emergency) and
committed by the owner. `.github/workflows/jwt-rotation-reminder.yml` reads it every month and opens an issue when
the key turns 90 days old (account.jwt.key-rotation-days) before the next run. Rotations on kind are not logged.

| Date (UTC) | What | CURRENT kid |
|---|---|---|
