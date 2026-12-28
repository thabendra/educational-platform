package com.sparta.account.signup;

/** What resend_code answered (ACC-05). Nothing changed unless the answer is Sent. */
public sealed interface ResendResult {

    /** The new code is stored; {@code resendsDone} resends of this sign-up so far, this one included. */
    record Sent(int resendsDone) implements ResendResult {
    }

    /** No such sign-up, or its 24 h are over: 404 SIGNUP_NOT_FOUND. */
    record NotFound() implements ResendResult {
    }

    /** A newer sign-up of the same email replaced it: 410 SIGNUP_REPLACED. */
    record Replaced() implements ResendResult {
    }

    /** Another sign-up holds the username now (FR-SU-15): 409 USERNAME_TAKEN. */
    record UsernameTaken() implements ResendResult {
    }

    /** The 60 s cooldown is running (FR-SU-07): 429 RESEND_TOO_SOON with details.retryAfterSec. */
    record TooSoon(int retryAfterSec) implements ResendResult {
    }

    /** The email's hourly limit is used up (FR-SU-14): 429 CODE_LIMIT. */
    record Limit(int retryAfterSec) implements ResendResult {
    }

    /** All resends of this sign-up are used (FR-SU-15): 429 CODE_LIMIT. */
    record ResendsUsed() implements ResendResult {
    }
}
