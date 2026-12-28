package com.sparta.account.signup;

/** What send_code answered: the code is stored, or the email must wait (nothing changed then). */
public sealed interface SendResult {

    /** Stored; {@code sentThisHour} codes went to this email in the current hour, this one included. */
    record Sent(int sentThisHour) implements SendResult {
    }

    /** The 60 s cooldown is running (FR-SU-07): 429 RESEND_TOO_SOON with details.retryAfterSec. */
    record TooSoon(int retryAfterSec) implements SendResult {
    }

    /** The hourly limit is used up (FR-SU-14): 429 CODE_LIMIT. */
    record Limit(int retryAfterSec) implements SendResult {
    }
}
