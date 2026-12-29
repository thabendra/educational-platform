package com.sparta.account.signup;

/** The catalogue's defaults for unit tests that build the classes by hand; Spring loads the real ones. */
public final class TestSignupSettings {

    private TestSignupSettings() {
    }

    public static AccountSignupProperties defaults() {
        return with(8, 128, 50, "^[A-Za-z0-9_]{3,30}$");
    }

    public static AccountSignupProperties with(int passwordMin, int passwordMax, int nameMax, String usernamePattern) {
        return with(new AccountSignupProperties.Password(passwordMin, passwordMax,
                new AccountSignupProperties.Argon2(19456, 2, 1)), nameMax, usernamePattern, CODE);
    }

    /** The catalogue's code settings: 6 digits, 600 s, a 60 s cooldown, 5 per email per hour, 5 resends, 5 wrong tries. */
    public static final AccountSignupProperties.Code CODE = new AccountSignupProperties.Code(6, 600, 60, 5, 5, 5);

    /** 24 h pending, a 600 s username hold. */
    public static final AccountSignupProperties.Signup SIGNUP = new AccountSignupProperties.Signup(24, 600);

    public static AccountSignupProperties with(AccountSignupProperties.Password password, int nameMax,
            String usernamePattern, AccountSignupProperties.Code code) {
        return new AccountSignupProperties(password, new AccountSignupProperties.Name(nameMax),
                new AccountSignupProperties.Username(usernamePattern), code, SIGNUP);
    }

    public static AccountSignupProperties withCode(AccountSignupProperties.Code code) {
        return with(defaults().password(), 50, "^[A-Za-z0-9_]{3,30}$", code);
    }
}
