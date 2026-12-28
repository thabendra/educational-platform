package com.sparta.account.signup;

/**
 * The address as a reply may show it: "tom@example.test" → "t****@example.test" (the contract's CodeSent example).
 * The first character of the local part, always four stars, so the mask does not tell how long the name is, then
 * the domain. Only for addresses {@link SignupRules#validEmail} accepted.
 */
public final class EmailMask {

    static final String STARS = "****";

    private EmailMask() {
    }

    public static String mask(String email) {
        int at = email == null ? -1 : email.lastIndexOf('@');
        if (at < 1) {
            throw new IllegalArgumentException("not an email address");   // never the value: it is private
        }
        int first = email.offsetByCodePoints(0, 1);
        return email.substring(0, first) + STARS + email.substring(at);
    }
}
