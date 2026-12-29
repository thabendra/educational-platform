package com.sparta.account.signup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** A missing or wrong setting stops start-up with a message naming it. (The defaults: AccountApplicationTest.) */
class AccountSignupPropertiesTest {

    @Test
    void theDefaultsAreAccepted() {
        assertThat(TestSignupSettings.defaults().usernamePattern().matcher("john_1").matches()).isTrue();
    }

    @Test
    void aMissingOrNonPositiveNumberIsNamed() {
        assertThatThrownBy(() -> TestSignupSettings.with(0, 128, 50, "^a$"))
                .hasMessageContaining("sparta.account.password.min-length");
        assertThatThrownBy(() -> TestSignupSettings.with(8, 128, -1, "^a$"))
                .hasMessageContaining("sparta.account.name.max-length");
        assertThatThrownBy(() -> new AccountSignupProperties(null, new AccountSignupProperties.Name(50),
                new AccountSignupProperties.Username("^a$"), TestSignupSettings.CODE, TestSignupSettings.SIGNUP))
                .hasMessageContaining("sparta.account.password.min-length");
        assertThatThrownBy(() -> TestSignupSettings.with(
                new AccountSignupProperties.Password(8, 128, new AccountSignupProperties.Argon2(19456, 0, 1)), 50,
                "^a$", TestSignupSettings.CODE)).hasMessageContaining("sparta.account.password.argon2.iterations");
        assertThatThrownBy(() -> TestSignupSettings.withCode(new AccountSignupProperties.Code(6, 600, 0, 5, 5, 5)))
                .hasMessageContaining("sparta.account.code.resend-cooldown-sec");
        assertThatThrownBy(() -> TestSignupSettings.withCode(new AccountSignupProperties.Code(6, 600, 60, 5, 5, 0)))
                .hasMessageContaining("sparta.account.code.wrong-tries");
        assertThatThrownBy(() -> new AccountSignupProperties(TestSignupSettings.defaults().password(),
                new AccountSignupProperties.Name(50), new AccountSignupProperties.Username("^a$"),
                TestSignupSettings.CODE, new AccountSignupProperties.Signup(24, null)))
                .hasMessageContaining("sparta.account.signup.username-hold-sec");
    }

    @Test
    void aMinimumAboveTheMaximumIsRefused() {
        assertThatThrownBy(() -> TestSignupSettings.with(20, 10, 50, "^a$"))
                .hasMessageContaining("min-length (20) is above sparta.account.password.max-length (10)");
    }

    @Test
    void aMissingOrBrokenUsernamePatternIsNamed() {
        assertThatThrownBy(() -> TestSignupSettings.with(8, 128, 50, " "))
                .hasMessage("missing setting sparta.account.username.pattern");
        assertThatThrownBy(() -> TestSignupSettings.with(8, 128, 50, "^[a-z"))
                .hasMessageContaining("sparta.account.username.pattern is no regular expression");
    }
}
