package com.sparta.account.signup;

/** The catalogue's defaults for unit tests that build the classes by hand; Spring loads the real ones. */
public final class TestSignupSettings {

    private TestSignupSettings() {
    }

    public static AccountSignupProperties defaults() {
        return with(8, 128, 50, "^[A-Za-z0-9_]{3,30}$");
    }

    public static AccountSignupProperties with(int passwordMin, int passwordMax, int nameMax, String usernamePattern) {
        return new AccountSignupProperties(
                new AccountSignupProperties.Password(passwordMin, passwordMax,
                        new AccountSignupProperties.Argon2(19456, 2, 1)),
                new AccountSignupProperties.Name(nameMax), new AccountSignupProperties.Username(usernamePattern));
    }
}
