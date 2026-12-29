package com.sparta.account.reset;

/**
 * ResetToken of account-api.yaml: the 200 of verify (ACC-09). The token is a secret: toString never shows it.
 *
 * @param resetToken 256 random bits, base64url (43 characters); Account Redis keeps only its SHA-256 (FR-FP-12)
 * @param resetTokenExpiresInSec how long it works, once (account.reset.token-ttl-sec)
 */
public record ResetToken(String resetToken, int resetTokenExpiresInSec) {

    @Override
    public String toString() {
        return "ResetToken[resetToken=<hidden>, resetTokenExpiresInSec=" + resetTokenExpiresInSec + "]";
    }
}
