package com.sparta.account.signup;

import java.util.UUID;

/** The 202 reply of start sign-up (contracts/openapi/account-api.yaml#CodeSent): the web app shows the code screen. */
public record CodeSent(UUID signupId, String emailMasked, int codeExpiresInSec, int resendAfterSec, int resendsLeft) {
}
