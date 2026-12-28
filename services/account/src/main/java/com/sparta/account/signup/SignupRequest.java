package com.sparta.account.signup;

/**
 * The body of POST /v1/signups (contracts/openapi/account-api.yaml#SignupRequest). The JSON reader of platform-web
 * has already trimmed every text, refused control characters and unknown fields, and made an empty text null
 * (CON-04). {@link SignupRules} checks the rest.
 *
 * <p>Never logged: {@link #toString()} leaves out the email, the password and its confirmation (NFR-SE-10).
 */
public record SignupRequest(String firstName, String lastName, String username, String email, String password,
        String passwordConfirm) {

    @Override
    public String toString() {
        return "SignupRequest[username=" + username + "]";   // names and username are public (data classes)
    }
}
