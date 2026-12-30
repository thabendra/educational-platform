# account

## What the service does

Owns the accounts: sign-up, login, sessions, password reset and invites. It is the only service that can create
access tokens: it signs them with its private key and publishes the public keys (JWKS), so the gateway and Chat
check tokens without calling it (§8.5).

## Its specs

- `sparta-spec/backend/03-account/` — ACC-01 (signing keys and JWKS) to ACC-10; built so far: ACC-01, ACC-02
  (sessions and refresh), ACC-03 (start sign-up), ACC-04 (verify the code, the sync method), ACC-05 (resend the
  code), ACC-06 (login and lockout), ACC-07 (logout), ACC-08 to ACC-10 (password reset: the request, verify the
  code, set the new password),
  ACC-11 (profile view and edit), ACC-12 (change password), ACC-13 (the Super Admin's Customers and Vendors
  lists), ACC-14 (suspend and reactivate a customer), ACC-15 (create a vendor and the invite link), ACC-16 (rename,
  suspend and reactivate a vendor), ACC-17 (remove a vendor), ACC-18 (the action
  log), ACC-19 (submit feedback), ACC-20 (the Feedback page and the admin home).

## How to run it locally

```bash
# PostgreSQL first (docker compose comes with PLT-02), then, from the repository root:
SPRING_DATASOURCE_PASSWORD=<local password> ./gradlew :services:account:bootRun
curl localhost:8081/actuator/health/readiness
```

Tests: `./gradlew :services:account:check` (needs Docker for Testcontainers): tests, coverage ≥ 70 %, the migration
upgrade test and locked versions (see `libs/platform-starter/README.md`, Build gates).

Image: `docker build -f deploy/docker/Dockerfile.service --build-arg SERVICE=account --build-arg GIT_COMMIT=$(git rev-parse HEAD) -t sparta/account:$(git rev-parse HEAD) .`

On kind:
`helm dependency build services/account/chart && helm upgrade --install account services/account/chart --set image.digest=<digest> --set-string secretValues.SPRING_DATASOURCE_PASSWORD=... --set-string secretValues.MIGRATION_DB_USERNAME=... --set-string secretValues.MIGRATION_DB_PASSWORD=...`

## Settings it reads

Every service reads the shared `sparta.service.*` settings (ports, timeouts, pool size) from
`contracts/config/config-catalogue.yaml`. Its own settings live under `sparta.account.*` in the
same catalogue and are read with `@ConfigurationProperties("sparta.account")`.

The catalogue names each one and its environment variable. Sign-up (ACC-03) reads `sparta.account.password.*`
(lengths, Argon2id cost), `name.max-length`, `username.pattern`, `code.*` (length, life, cooldown, per hour,
resends) and `signup.*` (pending life, username hold). It also needs `SPARTA_EMAIL_FROM`, the verified SES sender
of the code emails: without it Account does not start. Sessions (ACC-02) read `sparta.account.session.*`:
`idle-ttl-sec` (30 min), `remember-me-ttl-sec` (30 days) and `refresh-repeat-sec` (30 s, the one repeat of a lost
reply), and `token.access-ttl-sec` (60 s) for the access tokens. Verify (ACC-04) reads `code.wrong-tries` (5). Login (ACC-06) reads `login.max-failures` (5) and
`login.lock-sec` (900). Password reset (ACC-08) reads the same `code.*` as sign-up (life, cooldown, per hour:
the hourly count is shared); its verify (ACC-09) reads `code.wrong-tries` (5) and `reset.token-ttl-sec` (600);
setting the new password (ACC-10) reads `password.*`, the sign-up's rule. Change password (ACC-12) reads
`password.*` and the login's `login.max-failures` and `login.lock-sec`: a wrong current password counts as a failed
login. The
profile (ACC-11) reads `name.max-length` and `username.pattern`, the same rules as
sign-up. The admin lists (ACC-13) read `admin-list.page-size` (20, from 1 to 100). Suspend (ACC-14) reads
`suspension.reason-max-length` (500, from 1 to 500: the columns' size). Vendors (ACC-15) read
`vendor-name.min-length` and `max-length` (2 and 50; at most 50, the column's size), `vendor-invite.ttl-hours` (48)
and `vendor-invite.link-url` (`https://app.sparta.example/invite`: the web page of the emailed link, an absolute
http(s) address without a `#` part). Feedback (ACC-19) reads `feedback.per-day` (5),
`feedback.title-length` (`5-100`) and `feedback.description-length` (`20-2000`: only narrower than the table's
checks), and the CR-15 lists `feedback.problem-categories`, `improvement-categories`, `severities` and
`priorities` (only the proto's names, without its prefix: `UPLOAD` for `CATEGORY_UPLOAD`). A wrong one stops
start-up, naming it. The retention purges (ACC-23) read `retention.action-log-days` (365), `retention.feedback-days`
(365) and `retention.invite-links-days` (30), and the platform's `shared.purge.*` (02:00 UTC, batches of 1,000); 0
or less stops start-up. The Super Admin's bootstrap Job (ACC-21) reads `bootstrap.admin-email`
(`SPARTA_BOOTSTRAP_ADMIN_EMAIL`, the chart's `bootstrap.adminEmail`; empty: no Job) and the invite's
`vendor-invite.*`. The
outbox (ACC-04 on) reads `sparta.outbox.*` and needs `SPARTA_AWS_ACCOUNT_ID` (`000000000000` on LocalStack, set
for every service in `deploy/helm/values/local.yaml`): without it Account does not start.

Secrets (environment variables from the Kubernetes Secret, never in files): `SPRING_DATASOURCE_PASSWORD`,
`SPRING_DATA_REDIS_PASSWORD`.

## Contracts it serves and calls

- Serves: `grpc.health.v1` Health/Check; `GET /.well-known/jwks.json` (ACC-01); `POST /v1/signups` (ACC-03,
  `contracts/openapi/account-api.yaml#startSignup`); `POST /v1/auth/refresh` (ACC-02, `#refresh`);
  `POST /v1/signups/{signupId}/resend` (ACC-05, `#resendSignupCode`); `POST /v1/signups/{signupId}/verify`
  (ACC-04, `#verifySignup`); `POST /v1/auth/login` (ACC-06, `#login`); `POST /v1/auth/logout` and
  `POST /v1/auth/logout-all` (ACC-07, `#logout`, `#logoutAll`); `POST /v1/password-resets` and
  `POST /v1/password-resets/{resetId}/resend` (ACC-08, `#startPasswordReset`, `#resendPasswordResetCode`);
  `POST /v1/password-resets/{resetId}/verify` (ACC-09, `#verifyPasswordReset`);
  `POST /v1/password-resets/{resetId}/complete` (ACC-10, `#completePasswordReset`); gRPC `AccountSyncService/ListAccountsForSync`
  (ACC-04, `contracts/proto/sparta/account/v1/account.proto`); gRPC `AccountService/GetMe` and `UpdateProfile`
  (ACC-11, the same file; for GraphQL `me`, `myProfile`, `updateProfile`); `ChangePassword` (ACC-12; GraphQL
  `changePassword`); `SuspendAccount` and `ReactivateAccount` (ACC-14 customers, ACC-16 vendors; GraphQL
  `suspendCustomer`, `reactivateCustomer`, `suspendVendor`, `reactivateVendor`); `RenameVendor` (ACC-16; GraphQL
  `renameVendor`); `RemoveVendor` (ACC-17; GraphQL `removeVendor`);
  `ListActionLog` (ACC-18; GraphQL `actionLog`); `AcceptContentRights` (ACC-22; GraphQL `acceptContentRights`);
  `SubmitFeedback` (ACC-19; GraphQL `submitFeedback`); `ListFeedback`, `GetFeedback`,
  `MarkFeedbackReviewed` and `GetAdminHome` (ACC-20; GraphQL `feedbackItems`, `feedbackItem`,
  `markFeedbackReviewed`, `adminHome`); `CreateVendor` and `ResendVendorInvite` (ACC-15; GraphQL `createVendor`,
  `resendVendorInvite`); `POST /v1/invites/inspect` and `POST /v1/invites/accept` (ACC-15, `#inspectInvite`,
  `#acceptInvite`); `ListCustomers`, `GetCustomer` and
  `ListVendors` (ACC-13; GraphQL `customers`, `customer`, `vendors`). The other AccountService methods answer
  UNIMPLEMENTED until their specs are built.
- Calls: Video `VideoLookupService/HasActiveUpload` (ACC-07 and ACC-12, `contracts/proto/sparta/video/v1/video.proto`), with
  caller account's policy in `contracts/proto/client-policies.yaml` (1 s, 2 tries, the breaker of video, fail open),
  through `libs/platform-grpc-client`.
- Sends: `account.created` (ACC-04) and `account.renamed` (ACC-11), `contracts/asyncapi/events.yaml`, through the outbox (`libs/platform-outbox`) to
  the SNS topic `sparta-account-events`.
- Uses: its PostgreSQL (`users`, `outbox`, `vendor_invites`, `idempotency_record`), its own Redis (pending sign-ups,
  codes, username holds, sessions, login lockouts and password resets: the Lua scripts in `src/main/resources/redis/`),
  SES (the code emails of sign-up and reset) and SNS (events); LocalStack on kind.

## Sessions and refresh (ACC-02)

```
POST /v1/auth/refresh {refreshToken: T1, active}
  rotate_refresh (one Lua call):  T1 working          → T2 is the session's one working token, T1 kept as used
                                  T1 used ≤ 30 s ago, its replacement unused, not repeated → once more (CR-17)
                                  T1 used otherwise   → reuse: every session of the user ends, 401
                                  no session          → 401 SESSION_EXPIRED
  then the user's status and role from PostgreSQL (500 ms): SUSPENDED → 403, REMOVED → 401, else the current role
  and a session created before users.password_changed_at (ACC-10) → deleted, 401 SESSION_EXPIRED
```

- Redis keys: `session:{sid}` (hash), `rt:{hash}` → sid, `rt_used:{hash}` (reuse and the one repeat),
  `user_sessions:{userId}`. Only SHA-256 hashes of refresh tokens are stored; tokens and hashes are never logged.
- A session's life is its key's TTL: an active refresh (or any refresh of a Remember me session) sets it again.
- `SessionService` (create, refresh, endOne, endAll, endAllExcept) is what login, logout, password changes and
  suspensions use.
- The password_changed_at check is the backstop of a password change: its own clean-up ends every session, and a
  session it missed ends at its next refresh. Both times are whole milliseconds of the app's clock.
- Metrics: `account_refresh_total{result=ok|repeated|expired|reused|suspended|password_changed}`; `account_sessions_active`, every
  pod's SCAN count of `session:*` each 60 s (take the max). Logs: `session.created` INFO, `session.reuse` WARN.
- Calls: no other service (sessions and refresh).

## Resend the sign-up code (ACC-05)

```
POST /v1/signups/{signupId}/resend   (no body, no Idempotency-Key: the 60 s cooldown limits it)
  not a UUID / no sign-up → 404 SIGNUP_NOT_FOUND     replaced by a newer one → 410 SIGNUP_REPLACED
  username in users → 409 USERNAME_TAKEN
  resend_code (one Lua call): the hold held by another sign-up → 409; cooldown → 429 RESEND_TOO_SOON;
     5 codes this hour (shared with password reset) → 429 CODE_LIMIT (retryAfterSec);
     5 resends used → 429 CODE_LIMIT (no wait: only a new sign-up helps);
     else the new code (only it works, 10 min, 5 tries) and the username hold renewed for 10 min
  the email; SES down → undo_resend gives back the cooldown and the counts → 503 EMAIL_UNAVAILABLE
  202 CodeSent {…, resendsLeft}
```

- Metric `account_signup_resend_total{result=ok|not_found|replaced|username_taken|too_soon|limited|email_down}`;
  log `signup.code_resent` INFO (signupId, emailDomain; never the email or the code).

## Verify the code (ACC-04)

```
POST /v1/signups/{signupId}/verify {code}   (not idempotent: the code works once)
  code not 6 digits → 400 FIELD_INVALID (no try used; the JSON reader trims, so a pasted code works)
  not a UUID → 404 SIGNUP_NOT_FOUND
  verify_otp (one Lua call): no sign-up → 404; replaced → 410 SIGNUP_REPLACED; code over 10 min or used → 400
     CODE_EXPIRED (no try); wrong → 400 CODE_INVALID (details.triesLeft; at 0 the code is deleted);
     right → the code is deleted and the pending data comes back
  one transaction: INSERT users (CUSTOMER, ACTIVE, UUIDv7) + outbox account.created (never the email)
     users_email_uk / users_username_uk hit → nothing saved, end_signup → 409 EMAIL_ALREADY_REGISTERED / USERNAME_TAKEN
  end_signup (the hash; the email pointer and the username hold only while they point here), then a session
     without Remember me (SessionService.create)
  201 AuthTokens {accessToken, …, refreshToken, …, user, home: CUSTOMER_DASHBOARD}
```

- After a right code, a down database or Redis is 503 and the code is used up: the person resends (the spec's
  accepted risk). If only the session fails, the account stays: 503, then a retry is 404 and the web app offers
  Log in.
- Metric `account_signup_verified_total{result=ok|wrong|expired|not_found|replaced|taken}`; logs `signup.verified`
  INFO (userId, signupId) and `signup.taken` INFO (signupId, reason). Never the code, the email or the hash.
- Setting `account.code.wrong-tries` (5).

### The sync method (ACC-04)

`AccountSyncService/ListAccountsForSync(after_id, page_size)`: the pages the resync jobs of Video, Engagement and
Chat rebuild their user copies from (PLT-06); the mesh lets only them call it (PLT-11).

- Every account after `after_id` in id order (UUIDv7, so new accounts come after the cursor), removed ones too.
  Role, status, names, vendor name, version, content rights; never the email or the password hash.
- `page_size` 0 or less → 500, above 1000 → 1000. `next_after_id` only on a full page; empty means the last page.
  An `after_id` that is not a UUID → `INVALID_ARGUMENT` FIELD_INVALID.

## Login and lockout (ACC-06)

```
POST /v1/auth/login {email, password, rememberMe?}   (one login for every role)
  email rule / password 1–128 characters → 400 FIELD_INVALID (no failure counted)
  e = lower(trimmed email); lock:{e} → 429 ACCOUNT_LOCKED (details.retryAfterSec, Retry-After), before any hashing
  the account by lower(email); Argon2id against its hash, or against a dummy hash (no account, no password)
  wrong password, unknown email, REMOVED or INVITED → record_failure (one Lua call):
     fail:{e} + 1 (lives 15 min from the first); the 5th in a row → lock:{e} 15 min → 429, else 401
     INVALID_CREDENTIALS: the same body and the same time for all of them (FR-LI-02)
  SUSPENDED, only after a right password → 403 ACCOUNT_SUSPENDED (nothing counted)
  login_ok (one Lua call): fail:{e} and a pending reset (reset:{e} and its reset_id:{…}) go (FR-FP-13)
  last_login_at = now, version + 1 (no version check); a new hash when the Argon2 cost changed
  a session: Remember me (30 days) for customers only; a Super Admin login ends the older session
  200 AuthTokens {…, user, home: CUSTOMER_DASHBOARD | VENDOR_DASHBOARD | CONTENT_RIGHTS | ADMIN_HOME}
```

- Counted per email, never per user, so an unknown email behaves like a known one; the gateway's 20 logins per
  minute per IP (GW-03) stops one IP trying many emails. A login never lifts a lock: password reset does (ACC-09).
- Redis or the database down → 503 SERVICE_UNAVAILABLE: nobody logs in without the lockout check.
- Settings `account.login.max-failures` (5), `account.login.lock-sec` (900).
- Metric `account_login_total{result=ok|wrong|locked|suspended}`; logs `login.ok` INFO (userId, role) and
  `login.locked` WARN (emailHash: the first 16 hex characters of SHA-256 of the lower-case email). Never the email or
  the password.
- `LoginStore.recordFailure` is also what change password (ACC-12) counts wrong current passwords with (FR-PF-04).

## Logout (ACC-07)

```
POST /v1/auth/logout {refreshToken}        POST /v1/auth/logout-all
  X-User-Id + X-Role (only the gateway sets them, GW-02): missing or bad → 401 UNAUTHENTICATED
  logout: refreshToken not 43 base64url characters, or no body → 400 FIELD_INVALID
  X-Role VENDOR only: Video HasActiveUpload(userId)
     active → 409 UPLOAD_IN_PROGRESS, every session stays (FR-UP-20)
     slow (1 s), down, breaker open or any error → WARN upload_check.failed_open, go on (FAIL_OPEN)
  logout:     end_sessions TOKEN_OF (one Lua call): the token's session ends only if it is this user's
  logout-all: end_sessions ALL: every session of the user
  204, also for an unknown, ended or other user's token: safe to repeat, and it tells nothing
```

- The access JWT has no session id (NFR-SE-19), so logout names its session by the refresh token. The refresh token is
  dead at once; the access token lives up to its 60 s (NFR-SE-16).
- Another user's token ends nothing, not even its `rt:{hash}` key.
- Fail open is accepted: if Video is down a vendor may log out during an upload, and the upload still finishes on its
  own credential (A-12). Video isn't on kind yet, so there every vendor logout fails open.
- Account Redis down → 503 SERVICE_UNAVAILABLE.
- Metric `account_logout_total{kind=one|all, result=ok|upload_in_progress}`; log `logout` INFO (userId, kind,
  ended). Never the refresh token.

## Password reset: the request (ACC-08)

```
POST /v1/password-resets {email}   (Idempotency-Key required; its record in PostgreSQL)
  email not one (≤ 254) → 400 FIELD_INVALID
  202 ResetStarted {resetId, codeExpiresInSec, resendAfterSec} at once: the same for every email (FR-FP-02)
  then, on a virtual thread with the request's requestId:
    users by lower(email): ACTIVE, any role → a real reset · unknown, INVITED, SUSPENDED, REMOVED, sign-up only → a decoy
    start_reset (one Lua call): cooldown or 5 codes this hour (shared with sign-up) → no new code, the current reset stays
       else reset:{email} {resetId, userId, decoy, codeHash, codeExpiresAt, tries 0, used 0} + reset_id:{resetId}, 1 h;
       an older reset is replaced, its reset_id still points to the email (CODE_REPLACED in ACC-09)
    real only: the reset email; SES fails → undo_reset (the code goes, the limits come back), WARN

POST /v1/password-resets/{resetId}/resend   (no body, no Idempotency-Key: the 60 s cooldown limits it)
  resend_reset (one Lua call), before the reply: not a UUID, unknown or not the current reset → 404 RESET_NOT_FOUND;
     cooldown → 429 RESEND_TOO_SOON; 5 codes this hour → 429 CODE_LIMIT (both with retryAfterSec);
     else a new code (real) or a new random hash (decoy), 10 min and 5 tries again
  202 ResetStarted; then the email (real), the same path for a decoy
```

- A decoy's hash is 32 random bytes: no code matches it, and ACC-09 and ACC-10 behave the same for every email.
- `send_code`'s reset mode is built as its own scripts (`start_reset`, `resend_reset`, `undo_reset`) on the same limit
  keys: `send_code` is written around the sign-up's keys (decided 2026-12-29, in the spec).
- The Idempotency-Key record is in the database's `idempotency_record`, not in Account Redis: the 202 still goes out
  while Redis is down, as the spec's alternative flow asks (decided 2026-12-29). The step after the reply then fails
  and logs `reset.failed` ERROR (the error's class only); the person tries again.
- A start inside the cooldown still answers with a new resetId that nothing stores, so its resend is 404: the same
  for every email, so it tells nothing (as the spec says).
- An email that fails after the reply shows no error (the 202 is out, FR-FP-02): the person resends (accepted risk).
- Metric `account_reset_started_total{kind=real|decoy}`; logs `reset.started` INFO and `reset.not_started` INFO
  (resetId, reason), `reset.email_failed` WARN (resetId, SES's error code). Never the email, the code, or whether a
  reset is a decoy.
- Smoke checks 19–20: a reset for a new unknown email is 202, and its resend right away is 429 RESEND_TOO_SOON.

## Password reset: verify the code (ACC-09)

```
POST /v1/password-resets/{resetId}/verify {code}   (not idempotent: the code is single use)
  code not 6 digits → 400 FIELD_INVALID on code, no try used     resetId not a UUID → 404 RESET_NOT_FOUND
  verify_reset (one Lua call, with the SHA-256 of a new reset token):
    no reset_id or no reset:{email}  → 404 RESET_NOT_FOUND   (its hour over, or a login ended it: FR-FP-13)
    another current resetId          → 410 CODE_REPLACED
    used                             → 409 CODE_ALREADY_USED
    no code, or past its 10 minutes  → 400 CODE_EXPIRED   (also after 5 wrong tries, or a failed email)
    wrong                            → 400 CODE_INVALID {triesLeft}; the 5th deletes the code
    right                            → used = 1, the code deleted, reset_tok:{tokenHash} = {userId, resetId} 600 s
  200 ResetToken {resetToken, resetTokenExpiresInSec}
Account Redis down → 503 SERVICE_UNAVAILABLE
```

- The token has the refresh token's form (§8.5): 256 random bits, 43 base64url characters; Redis keeps only its
  SHA-256. ACC-10 reads `reset_tok:{hash}` and deletes it (single use).
- The check and the token are one atomic step: of two devices with the right code, one gets the token, the other 409.
- A decoy answers the same: its hash is random, so every code is CODE_INVALID, then CODE_EXPIRED; never a token.
- `verify_otp`'s reset mode is built as its own script, `verify_reset` (decided 2026-12-29, in the spec).
- Metric `account_reset_verified_total{result=ok|wrong|expired|not_found|replaced|used}`; log `reset.verified` INFO
  (resetId). Never the code or the token.
- Smoke check 21: a code for check 19's decoy is 400 CODE_INVALID with 4 tries left.

## Password reset: set the new password (ACC-10)

```
POST /v1/password-resets/{resetId}/complete {resetToken, newPassword, newPasswordConfirm}   (single-use token)
  resetToken missing → 400 FIELD_INVALID · newPassword by FR-SU-04 → 400 FIELD_INVALID · PASSWORD_MISMATCH
  resetId not a UUID → 404 RESET_NOT_FOUND
  take_reset_token (one Lua call, as GETDEL): malformed, none, or of another reset → 401 RESET_TOKEN_INVALID
  the user now: REMOVED or none → 404 RESET_NOT_FOUND · SUSPENDED → 403 ACCOUNT_SUSPENDED
  Argon2id: the current password → 400 PASSWORD_SAME_AS_CURRENT, the token put back for its time left
  one transaction: password_hash, password_changed_at, version + 1, outbox email:password_changed
                   {to, templateData: {name}}            the database down → 503, the token put back
  after commit: end_reset (fail, lock, reset, reset_id) · every session ends · a new one (no Remember me)
  200 AuthTokens                                         Account Redis down here → 503 + ERROR log
```

- Two completes with one token (a double click): take_reset_token gives it to one; the other is 401.
- An upload in progress goes on: it runs on its own credential (A-12), which Account never touches (FR-FP-15).
- Migration `V8__users_password_changed_at.sql` (the spec's V3: the next free number). Refresh (ACC-02) ends any
  session created before it, so the sessions end even when the Redis clean-up failed.
- The SES template `password_changed` is not made here: until it exists, the relay keeps the email rows as failed.
- Metric `account_reset_completed_total{result=ok|invalid_token|not_found|suspended|same_password|unavailable}`;
  logs `password.reset` INFO (userId), `password.reset_incomplete` ERROR. Never a password, the token or the email.
- Smoke check 22: a made-up token for check 19's decoy reset is 401 RESET_TOKEN_INVALID.

## Profile (ACC-11)

```
GraphQL (@auth checks the role first) ─ gRPC + x-user-id, x-user-role ─▶ AccountService
  Callers (grpc/Callers): no user, no role or a role of no contract → UNAUTHENTICATED;
                          a role the method doesn't allow → FORBIDDEN (PERMISSION_DENIED)   (NFR-SE-04)
  GetMe (any role): the caller's own ACTIVE row, else UNAUTHENTICATED (a token outlives its account ≤ 60 s)
     CUSTOMER username, firstName, lastName · VENDOR vendorName, mustAcceptContentRights · SUPER_ADMIN none
     + id, role (the row's), email (the user's own)
  UpdateProfile (CUSTOMER) {firstName, lastName, username}
     CON-04 text rules (TextNormalizer: gRPC strings come untrimmed, "" when unset), then FR-PF-02
     nothing changed → Me, no write, no event
     a new username held by a pending sign-up (username:{lower}) → USERNAME_TAKEN; capitals only: no check
     one transaction: UPDATE users … version + 1 … RETURNING version   (no version check: the last save wins)
                      + outbox account.renamed {userId, username, firstName, lastName, vendorName: null, role},
                        aggregateVersion = that version
     users_username_uk → USERNAME_TAKEN; the old username is free at once
     → Me, read again
```

- Copies elsewhere (Video, Chat, Engagement) keep only an account.renamed newer than theirs (PLT-06), so two quick
  renames end on the second.
- Errors: FIELD_INVALID (naming the field), USERNAME_TAKEN, FORBIDDEN, UNAUTHENTICATED. A database that is down
  (connections refused) is UNAVAILABLE within the connect timeout (2 s).
- A database that hangs with its connections open is ended by the caller's deadline (GraphQL's 2 s) long before the
  platform's socket backstop (63 s, PLT-01). The save isn't stopped by that: once the database answers, it goes
  through whole (row and event); saving the same values again changes nothing.
- Metric `account_profile_updated_total{renamed=true|false}` (true: the username changed; an unchanged save counts
  nothing); log `profile.updated` INFO (userId, usernameChanged). Never names or email.
- No smoke check: AccountService is gRPC behind GraphQL; GraphQL's smoke checks (BFF-06) cover it end to end.

## Change password (ACC-12)

```
GraphQL changePassword (@auth CUSTOMER, VENDOR, SUPER_ADMIN; 5 / min per user) ─ gRPC ─▶ AccountService/ChangePassword
  {currentPassword, newPassword, newPasswordConfirm, refreshToken (this device's)}
  fields → FIELD_INVALID / PASSWORD_MISMATCH (no failure counted)    not ACTIVE → UNAUTHENTICATED
  lock:{email} → ACCOUNT_LOCKED {retryAfterSec}    VENDOR uploading (Video, fail open) → UPLOAD_IN_PROGRESS
  wrong current → record_failure → INVALID_CURRENT_PASSWORD, the 5th → ACCOUNT_LOCKED (as a login, FR-LI-03)
  new = current → PASSWORD_SAME_AS_CURRENT
  PasswordChanger.save: hash, password_changed_at, version + 1, outbox email:password_changed   (shared with ACC-10)
  after commit: login_ok (fail:{email}, the pending reset) · every session ends · a new one for this device
  {changedAt, accessToken, refreshToken}                  Account Redis down here → UNAVAILABLE + ERROR log
```

- The access token has no session id, so the request carries this device's refresh token. Its session is read
  before anything ends: a customer's Remember me session gives a Remember me session again; an unknown token or
  another user's gives a plain one (the caller still has a valid access token).
- The current password was just proved right, so "same as current" is a plain comparison: one Argon2id run, not two.
- Old sessions whose clean-up failed end at their next refresh (password_changed_at, ACC-02).
- Metric `account_password_changed_total{result=ok|invalid_current|locked|upload_in_progress|same_password|unavailable}`;
  logs `password.changed` INFO (userId), `password.change_incomplete` ERROR, `login.locked` WARN (emailHash).
  Never a password, the refresh token or the email.
- No smoke check: the method is reached only through the gateway's GraphQL.

## Customers and Vendors lists (ACC-13)

```
GraphQL customers / customer / vendors (@auth SUPER_ADMIN) ─ gRPC ─▶ AccountService (SUPER_ADMIN only, again)
  search   CON-04 rules, ≤ 100 characters; \ % _ match themselves; empty = all
  status   unset = all but REMOVED · customers ACTIVE | SUSPENDED · vendors any (REMOVED only when asked, CR-25)
  paging   page from 1; pageSize 1–100 (above 100 is 100); unset = page 1 of admin-list.page-size
  SELECT the profile and status columns only (NFR-PR-04) … ORDER BY created_at DESC, id DESC LIMIT … OFFSET …
         + COUNT(*) with the same filter → totalItems, totalPages
  vendors: + LEFT JOIN LATERAL the latest vendor_invites row → inviteStatus while INVITED:
           SENT, USED, or EXPIRED (a SENT link past its expires_at)
  GetCustomer: a customer who isn't removed, else NOT_FOUND
```

- Search: `lower(column) LIKE lower('%term%') ESCAPE '\'` on the full name, username or email (customers), or the
  vendor name or email (vendors). The GIN trigram indexes of `V4__users_search_indexes.sql` (`pg_trgm`) are on the
  same `lower(...)` expressions.
- `V7__create_vendor_invites.sql` is ACC-15's table, made early here because the Vendors list reads it (decided
  2026-12-29, noted in both specs). Nothing writes to it until ACC-15. Flyway runs versions out of order, so V3, V5
  and V6 can still come later.
- The count and the page are two statements: an account changing between them may make the page differ by one row.
- Errors: FIELD_INVALID naming the GraphQL argument (search, status, page, pageSize, id), NOT_FOUND, FORBIDDEN,
  UNAUTHENTICATED. Measured: a page among 10,000 customers well under the 2 s target (NFR-PE-08).
- The vendors' video counts are GraphQL's, from Video (BFF-05). Never logged: the search text and emails.
- No smoke check: gRPC behind GraphQL, as for the profile.

## Suspend and reactivate a customer (ACC-14)

```
GraphQL suspendCustomer / reactivateCustomer (@auth SUPER_ADMIN) ─ gRPC ─▶ AccountService/SuspendAccount | Reactivate
  caller not SUPER_ADMIN → FORBIDDEN · reason trimmed, 1–500 characters → FIELD_INVALID reason
  expected_role CUSTOMER or VENDOR (ACC-16, below) · any other → NOT_FOUND (never the Super Admin)
  one transaction:
    UPDATE users … WHERE id AND role = expected_role AND status = 'ACTIVE'   (reactivate: from 'SUSPENDED')
    1 row → action_log SUSPEND | REACTIVATE · outbox email:account_suspended | _reactivated {to, {name}}
            · outbox account.suspended | account.reactivated {userId, role}
    0 rows → no account, other role, REMOVED → NOT_FOUND · already in that state → changed false, nothing written
  after a real suspend: endAll, 3 tries (100 ms, 200 ms); still failing → ERROR account.sessions_not_ended, reply OK
  AccountChanged {accountId, role, status, customer, changed}
```

- Access ends within 1 minute whatever happens to the events: the sessions end at once, and refresh (ACC-02)
  refuses a SUSPENDED user even when that clean-up was missed. The last access token works up to 60 s (accepted).
- A double click or two admins at once: the conditional update lets one through, so one log row, one email and one
  event; the other reply is changed false.
- `action_log` (V9, the spec's V5: the next free number) is append-only: the migration revokes UPDATE from
  `<database>_app` where that role exists (kind; not the test databases). ACC-15 to ACC-18 write to it too.
- The reason is the Super Admin's only: in `users.suspension_reason` and `action_log.reason`, never in a log or the
  email. The SES templates `account_suspended` and `account_reactivated` are not made here (as `password_changed`).
- Metric `account_admin_actions_total{action=suspend|reactivate}` (real changes only); logs `account.suspended`,
  `account.reactivated` INFO (actorId, targetId, role, changed).
- No smoke check: gRPC behind GraphQL.

## Create a vendor and invite link (ACC-15)

```
GraphQL createVendor (@auth SUPER_ADMIN) ─ gRPC ─▶ AccountService/CreateVendor {idempotency_key, vendor_name, email}
  idempotency_key: Account Redis (CON-04) · name trimmed, 2–50 characters → FIELD_INVALID vendorName · email → email
  one transaction: users (VENDOR, INVITED, no password) + vendor_invites SENT (48 h, only the token's SHA-256)
                   + action_log CREATE_VENDOR + outbox account.created {vendorName, role VENDOR}
  unique indexes → VENDOR_NAME_TAKEN (any case, removed vendors too: CR-12) · EMAIL_ALREADY_REGISTERED
  after the commit: SES at once (2 tries, the code emails' breaker): <link-url>#token=<43 characters>
    SES fails → that link EXPIRED · EMAIL_UNAVAILABLE {vendorId}: the vendor stays, the admin resends
ResendVendorInvite {id}: INVITED only (else INVALID_STATE; not a vendor, removed → NOT_FOUND)
  every SENT link → EXPIRED + a new one + action_log RESEND_INVITE, then the email as above

web page /invite#token=… (the fragment never reaches a server) ─▶ POST /v1/invites/inspect {token}
  outside 20–200 characters → 400 FIELD_INVALID · not 43 base64url → 404 INVITE_NOT_FOUND (no lookup)
  unknown → 404 · USED → 409 INVITE_USED · EXPIRED, past 48 h, account no longer INVITED → 410 INVITE_EXPIRED
  200 {role, vendorName, emailMasked, expiresAt}
POST /v1/invites/accept {token, password, passwordConfirm}: the same checks + FR-SU-04 (the link stays usable)
  one transaction, the link locked FOR UPDATE: USED + password + INVITED → ACTIVE + outbox account.reactivated
  then a session (no Remember me) → 200 AuthTokens; a vendor's home is CONTENT_RIGHTS until ACC-22
```

- CreateVendor's key is kept in Account Redis, not the database (decision D58 a). The database store runs the whole
  call in one transaction, so a failed email would undo the vendor. With Redis the vendor commits first. The same
  key again gives the first reply. After an EMAIL_UNAVAILABLE the key is forgotten: a retry with it gets
  EMAIL_ALREADY_REGISTERED, never a second vendor, and the admin uses Resend.
- The invite email is a direct SES call, like the code emails (decision D59 a), never an outbox row: the token would
  wait there in plain text, and the admin must know at once that it failed. It needs no SES template.
- Two accepts of one link at once: the row lock lets one through; the other gets 409 INVITE_USED.
- The same links serve the Super Admin's first set-up (ACC-21): role SUPER_ADMIN, no channel name.
- Metric `account_vendor_invites_total{result=sent|email_failed|accepted|expired}`; logs `vendor.created`,
  `vendor.invite_resent`, `invite.accepted` INFO and `vendor.invite_email_failed` WARN (ids and SES's error code
  only). Never logged: the token, its hash, the link, the password, the email.
- Smoke check 23: inspect with a made-up token of the right shape is 404 INVITE_NOT_FOUND (the lookup and the error
  format). Create and accept are gRPC behind GraphQL and a real email: not on kind's smoke.

## Rename, suspend and reactivate a vendor (ACC-16)

```
GraphQL suspendVendor / reactivateVendor ─ gRPC ─▶ SuspendAccount | ReactivateAccount, expected_role VENDOR
  as ACC-14 above, with role VENDOR in the log, the event and the reply's vendor
  suspend: from ACTIVE or INVITED · users.status_before_suspension keeps which (V10)
  reactivate: back to it (ACTIVE when unknown) · already ACTIVE or INVITED → changed false
  reply vendor: suspensionReason and suspendedAt while SUSPENDED, both unset after reactivate (CR-25)
GraphQL renameVendor (@auth SUPER_ADMIN) ─ gRPC ─▶ AccountService/RenameVendor {accountId, newName}
  name trimmed, 2–50 characters (CreateVendor's rule) → FIELD_INVALID newName
  not a vendor, REMOVED → NOT_FOUND · the same name after the trim → changed false, nothing written
  one transaction: vendor_name + version + 1 · action_log RENAME_VENDOR details {oldName, newName}
                   · outbox account.renamed {vendorName, role VENDOR}
  taken in any case, removed vendors too → VENDOR_NAME_TAKEN newName (CR-12)
  reply Vendor {…, changed}
```

- An INVITED vendor who is suspended can't use the link (ACC-15 asks for INVITED: INVITE_EXPIRED). After the
  reactivate they are INVITED again, and a link still inside its 48 hours works.
- A new case ("code club" → "Code Club") is a rename: the channel shows the name as typed.
- Every copy of the name (Video, Engagement, Chat) follows account.renamed within a minute, by its version (PLT-06).
  Their videos staying listed and their uploads stopping on account.suspended are Video's (VID-18, VID-02).
- `changed` on the proto `Vendor` is set only in RenameVendor's reply (decision D63 a).
- Metric `account_admin_actions_total{action=rename}` too (real changes only); log `vendor.renamed` INFO (actorId,
  vendorId, changed).
- No smoke check: gRPC behind GraphQL.

## Remove a vendor (ACC-17)

```
GraphQL removeVendor (@auth SUPER_ADMIN) ─ gRPC ─▶ AccountService/RemoveVendor {accountId, typedName}
  one transaction, the vendor row locked (SELECT … FOR UPDATE):
    not a VENDOR → NOT_FOUND · already REMOVED → changed false, nothing written
    typedName trimmed, over 50 or ≠ vendor_name (capital letters count) → NAME_CONFIRMATION_MISMATCH
    users: REMOVED, password_hash NULL, version + 1 (email and vendor_name stay: the tombstone)
    vendor_invites: every SENT → EXPIRED · action_log REMOVE_VENDOR · outbox account.removed {userId, role VENDOR}
  after the commit: every session ends (3 tries, as a suspension)
  reply Vendor {…, status REMOVED, changed}
```

- It can't be undone. The typed name is checked on the server, so a slip in the web page can't remove the wrong
  vendor.
- The tombstone keeps the email and the name reserved forever: the unique indexes still hold them, so a new vendor
  or a rename gets EMAIL_ALREADY_REGISTERED or VENDOR_NAME_TAKEN (CR-10, CR-12). The login gives 401
  INVALID_CREDENTIALS (ACC-06). The Vendors list shows them only with the filter REMOVED (ACC-13).
- A rename at the same moment: the row lock makes the compare and the removal see one name. A rename that went
  first makes the typed name wrong; one that comes after waits, then finds the vendor REMOVED (NOT_FOUND).
- Account's work is one row. On account.removed, Video hides every video at once and deletes them within 24 hours
  (VID-18), Engagement removes the channel's subscriptions (ENG-13) and Notification the vendor's notices (NTF-09);
  the whole path is INT-03's test.
- Metric `account_admin_actions_total{action=remove}` (real changes only); log `vendor.removed` INFO (actorId,
  vendorId, changed).
- No smoke check: gRPC behind GraphQL.

## Action log (ACC-18)

```
GraphQL actionLog(targetId?, page, pageSize) (@auth SUPER_ADMIN) ─ gRPC ─▶ AccountService/ListActionLog
  target_id empty → every account · not a UUID → FIELD_INVALID targetId · no such account → an empty page
  page and pageSize as the Customers and Vendors lists (unset → 1 and 20, above 100 → 100, below 1 → FIELD_INVALID)
  SELECT … FROM action_log l JOIN users u ON u.id = l.target_id [WHERE l.target_id = ?]
         ORDER BY l.created_at DESC, l.id DESC LIMIT/OFFSET   + the count with the same filter
  items {id, action, actorName "Super Admin", targetId, targetName, reason?, at, oldName?} · pageInfo
```

- targetName is the name as it is now: the customer's username or the vendor's name. A renamed vendor's old entries
  show the new name; a removed vendor's entries show their reserved name (the tombstone stays in users).
- oldName is set only for RENAME_VENDOR (details.oldName, CR-25). reason only where one was given (a suspension).
- Every action is listed: SUSPEND, REACTIVATE, CREATE_VENDOR, RESEND_INVITE, RENAME_VENDOR, REMOVE_VENDOR.
- The indexes of V9 fit both reads: (target_id, created_at) for one account's log, (created_at) for the whole log.
- Kept 1 year: the purge (ACC-23) reads `retention.action-log-days`; this read shows what the table holds.
- The reasons are private: never logged. No metric or log line of its own (a read).
- No smoke check: gRPC behind GraphQL.

## Submit feedback (ACC-19)

```
GraphQL submitFeedback (@auth CUSTOMER, 5 / min) ─ gRPC ─▶ AccountService/SubmitFeedback
  {idempotency_key, type, category, severity, priority, title, description, rating?}
  caller not CUSTOMER → FORBIDDEN · the rules → FIELD_INVALID <field>:
    idempotencyKey a UUID · type PROBLEM | IMPROVEMENT · category from that type's list (CR-15)
    a problem: severity, no priority · an improvement: priority, no severity
    title trimmed, one line, 5–100 · description trimmed, line breaks allowed, 20–2000 · rating none or 1–5
  one transaction:
    pg_advisory_xact_lock(hashtext('feedback:' || customer_id))       one customer's submits in a line
    INSERT … ON CONFLICT (customer_id, client_request_id) DO NOTHING  nothing → a repeat: the first id
    the customer's other rows of the last 24 hours ≥ 5 → roll back, FEEDBACK_LIMIT (429)
  reply {feedback_id}: the web app says "Thank you for your feedback"
```

- `feedback` (V11, the spec's V9: the next free number) keeps the customer, the time, status NEW and the
  idempotencyKey as `client_request_id`. Its checks repeat the lengths, the rating and the type's own fields; the
  category lists are the settings', so CR-15 can change without a migration.
- 6 submits at the same moment: the lock lines them up, so exactly 5 are stored. The 24 hours are rolling: no time
  zone question.
- A double click stores one item. A repeat of a submit refused for the limit finds no row and is checked again.
- Feedback is private (the customer's and the Super Admin's, ACC-20): the title and description are never logged.
  Kept 1 year: the purge is ACC-23's.
- Metric `account_feedback_submitted_total{type=problem|improvement, result=created|repeat|limit}`; log
  `feedback.submitted` INFO (feedbackId, customerId, type, category, repeat).
- No smoke check: gRPC behind GraphQL.

## The Feedback page and the admin home (ACC-20)

```
GraphQL (@auth SUPER_ADMIN) ─ gRPC ─▶ AccountService          caller not SUPER_ADMIN → FORBIDDEN
  feedbackItems  ListFeedback   {type, category, severity, priority, status, page}
                   one fixed statement: (:type IS NULL OR f.type = :type) AND … for the 5 filters
                   JOIN users (the username) · created_at DESC, id DESC · page 1, account.admin-list.page-size
  feedbackItem   GetFeedback    {id} → every field and the username · unknown, or no UUID → NOT_FOUND
  markFeedbackReviewed  MarkFeedbackReviewed {id}
                   UPDATE … SET status = 'REVIEWED', reviewed_at = now(), version = version + 1
                     WHERE id = ? AND status = 'NEW'         then the item, as it is now
  adminHome      GetAdminHome   one statement:
                   count(*) FILTER (customers, not REMOVED), count(*) FILTER (vendors, not REMOVED),
                   (SELECT count(*) FROM feedback WHERE status = 'NEW')     the partial index feedback_new_idx
```

- Filters: unset is any. The table keeps `UPLOAD`, `HIGH`, `NICE_TO_HAVE`; the reply puts the proto's prefix back
  (`CATEGORY_UPLOAD`). A value of no contract is FIELD_INVALID naming the filter; filters that can't match together
  (a severity with type IMPROVEMENT) are an empty page.
- One fixed statement for every filter shape, no SQL built from text: the table stays small (at most 5 a day per
  customer, kept 1 year).
- Reviewed is safe to repeat, also for two admins at once: only a NEW item changes, both see REVIEWED. Only the call
  that changes it logs `feedback.reviewed` INFO (feedbackId, actorId; the requestId from the log context). Never
  logged: the title and the description. `reviewed_at` is stored; neither contract shows it.
- The admin home: an invited vendor counts, a removed one doesn't (as the Vendors page's default); the Super Admin
  is neither. 10,000 customers, 500 vendors and 3 new items answer in well under 2 s (AC-4).
- No metric of its own (reads, and a rare click). No smoke check: gRPC behind GraphQL.

## Content-rights acceptance (ACC-22)

```
GraphQL acceptContentRights (@auth VENDOR) ─ gRPC ─▶ AccountService/AcceptContentRights   not VENDOR → FORBIDDEN
  ProfileService.acceptContentRights: the caller's ACTIVE row, else UNAUTHENTICATED
    already accepted → Me as it is: no write, no event
    one transaction: UPDATE users SET rights_accepted_at = now(), version = version + 1
                       WHERE id = ? AND role = 'VENDOR' AND status = 'ACTIVE' AND rights_accepted_at IS NULL
                       RETURNING version
                     1 row → outbox account.content_rights_accepted {userId}, aggregateVersion = that version
    → Me, read again: mustAcceptContentRights false
```

- The statement is FR-VM-11's "I own or have the rights to the videos I upload"; Me shows
  `mustAcceptContentRights` true until it is accepted. Video's vendor copy follows the event, and a resync carries
  `content_rights_accepted` (AccountSyncItem), so its start upload can refuse with CONTENT_RIGHTS_NOT_ACCEPTED (VID-02).
- Safe to repeat: two devices at once, one update wins and both replies say accepted; one event, one version + 1.
- Log `vendor.rights_accepted` INFO (vendorId; the requestId from the log context), only for the first accept. No
  metric (once per vendor). No smoke check: gRPC behind GraphQL.

## Retention purges (ACC-23)

```
daily at shared.purge.daily-cron (02:00 UTC) + jitter, one pod (job_lock) · PurgeRunner (PLT-07), batches of 1,000
  account.purge-action-log  action_log      created_at < now() - 365 d                       index action_log_created_idx
  account.purge-feedback    feedback        created_at < now() - 365 d   (NEW or REVIEWED)    index feedback_created_idx (V13)
  account.purge-invites     vendor_invites  updated_at < now() - 30 d AND status <> 'SENT'    index vendor_invites_updated_idx
```

- The registrations are `jobs/AccountJobs` (NFR-PR-02, §8.12). Each batch takes the oldest rows through the time
  column's index; safe to run late or twice. A SENT link is never purged: it ends as EXPIRED (at the accept, or the
  next resend) and goes 30 days later. A removed vendor's action-log rows go after a year like the others.
- Not purged here: users (tombstones, CR-10); the outbox and idempotency records (their libraries' purges);
  sessions, codes, lockouts and pending sign-ups (Redis TTLs).
- Metric `job_rows_deleted_total{job}`; the jobs list and "run now" on the management port:
  `GET /actuator/jobs`, `curl -X POST localhost:8081/actuator/jobs/account.purge-feedback/run` (port-forward to
  `svc/account-management`). No smoke check: the jobs endpoint is the platform's, checked by its own smoke.

## The Super Admin's bootstrap Job (ACC-21)

```
helm upgrade --install account …     pre-upgrade: account-migrate (Flyway)  →  the new pods  →
  post-install / post-upgrade: Job account-bootstrap   (only when bootstrap.adminEmail is set)
    the Account image, SPRING_PROFILES_ACTIVE=bootstrap: no web or gRPC server, no outbox relay
    SuperAdminBootstrap.run(SPARTA_BOOTSTRAP_ADMIN_EMAIL)
      no Super Admin (any status but REMOVED)   → one transaction: users (SUPER_ADMIN, INVITED, no password)
                                                   + vendor_invites (SENT, 48 h)  → the email   bootstrap.created
      ACTIVE or SUSPENDED                       → nothing                                    bootstrap.skipped
      INVITED, a SENT link not expired          → nothing                                    bootstrap.skipped
      INVITED, no usable link                   → old links EXPIRED, a new one → the email   bootstrap.resent
    exit 0 · exit 1: the email failed (that link EXPIRED) or the set-up is wrong            bootstrap.failed
```

- One Super Admin, ever (FR-LI-07): the partial unique index `users_one_super_admin_uk` (V12) on role, for
  SUPER_ADMIN rows not REMOVED. Two Jobs at once: the second insert is refused and that run carries on with the
  first one's row. An email that is already a customer's or vendor's fails the Job naming the setting.
- Safe to run any number of times: every deploy runs it, and a lost or expired first email is fixed by the next
  deploy. The accept is ACC-15's page; it makes the Super Admin ACTIVE with no `account.reactivated` (no other
  service copies the Super Admin).
- The Job (`chart/templates/bootstrap-job.yaml`): the pods' ConfigMap, database app user, Redis, secret keys and
  files, and ServiceAccount (SES through its IAM role on AWS); outside the mesh, like the migration Job;
  `backoffLimit: 2`, at most 300 s. A failed run is kept until the next deploy: `kubectl -n sparta logs
  job/account-bootstrap`. The email and the link are never logged.
- The email is a setting per environment, not a secret: `bootstrap.adminEmail` in the environment's values;
  locally `values-local.yaml` sets `admin@example.test`. Its name and email change only in the database (FR-PF-06),
  by the owner, with the runbook's SQL.
- Locally the email lands in LocalStack SES: `deploy/local/scripts/admin-invite-link.sh` prints the newest link
  (open it in the browser to set the password).
- Smoke check (kind): the newest email to the Super Admin holds a link that inspects as SUPER_ADMIN (not used).
  Another service's smoke deploys Account at main-green without the Job (`--set bootstrap.adminEmail=`): an image
  older than ACC-21 has no bootstrap profile and would never exit.

## Owner

Account (ACC specs).
