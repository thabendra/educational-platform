package com.sparta.account.signup;

/** What verify_otp answered (ACC-04). Only Verified used the code up; Wrong used one try. */
public sealed interface VerifyResult {

    /** The code was right and is now deleted: the pending data, to create the account from. */
    record Verified(PendingSignup signup) implements VerifyResult {
    }

    /** A wrong code (FR-SU-08): 400 CODE_INVALID with details.triesLeft; at 0 the code is deleted. */
    record Wrong(int triesLeft) implements VerifyResult {
    }

    /** The code's 10 minutes are over, or it was used or deleted (FR-SU-06, FR-SU-08): 400 CODE_EXPIRED. */
    record Expired() implements VerifyResult {
    }

    /** No such sign-up, or its 24 h are over (FR-SU-10): 404 SIGNUP_NOT_FOUND. */
    record NotFound() implements VerifyResult {
    }

    /** A newer sign-up of the same email replaced it (FR-SU-12): 410 SIGNUP_REPLACED. */
    record Replaced() implements VerifyResult {
    }
}
