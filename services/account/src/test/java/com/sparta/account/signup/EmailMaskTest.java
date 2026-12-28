package com.sparta.account.signup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The masked address of the 202 reply (the contract's example "t****@example.test"). */
class EmailMaskTest {

    @ParameterizedTest
    @CsvSource({
            "tom@example.test,                 t****@example.test",
            "t@example.test,                   t****@example.test",
            "Theodora.Long@Mail.Example.Test,  T****@Mail.Example.Test",
    })
    void theFirstCharacterFourStarsAndTheDomain(String email, String masked) {
        assertThat(EmailMask.mask(email)).isEqualTo(masked);
    }

    @Test
    void theMaskDoesNotTellTheLength() {
        assertThat(EmailMask.mask("ab@example.test")).isEqualTo(EmailMask.mask("abcdefghij@example.test"));
    }

    @Test
    void notAnAddressIsRefusedWithoutQuotingIt() {
        assertThatThrownBy(() -> EmailMask.mask("private-text")).hasMessage("not an email address");
        assertThatThrownBy(() -> EmailMask.mask("@example.test")).hasMessage("not an email address");
        assertThatThrownBy(() -> EmailMask.mask(null)).hasMessage("not an email address");
    }
}
