package com.sparta.account.signup;

import java.util.UUID;

/**
 * A checked sign-up as it goes into signup:{id} (§8.6): the form's fields with the password already hashed. The
 * email and username are kept as typed; the keys use them in lower case. Never logged: toString shows only ids.
 */
public record PendingSignup(UUID signupId, String firstName, String lastName, String username, String email,
        String passwordHash) {

    @Override
    public String toString() {
        return "PendingSignup[signupId=" + signupId + "]";
    }
}
