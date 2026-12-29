package com.sparta.account.reset;

import java.util.UUID;

/**
 * ResetStarted of account-api.yaml: the 202 of start and resend, the same for every email (FR-FP-02).
 *
 * @param codeExpiresInSec how long the code works (account.code.ttl-sec)
 * @param resendAfterSec when a new code may be asked for (account.code.resend-cooldown-sec)
 */
public record ResetStarted(UUID resetId, int codeExpiresInSec, int resendAfterSec) {
}
