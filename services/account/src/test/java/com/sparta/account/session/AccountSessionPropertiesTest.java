package com.sparta.account.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** A missing or wrong session setting stops start-up, naming it (the defaults: AccountApplicationTest). */
class AccountSessionPropertiesTest {

    static AccountSessionProperties with(Integer idle, Integer rememberMe, Integer repeat) {
        return new AccountSessionProperties(new AccountSessionProperties.Session(idle, rememberMe, repeat));
    }

    @Test
    void aRememberMeSessionLivesItsOwnTime() {
        AccountSessionProperties settings = with(1800, 2_592_000, 30);

        assertThat(settings.ttlSec(false)).isEqualTo(1800);
        assertThat(settings.ttlSec(true)).isEqualTo(2_592_000);
    }

    @Test
    void aMissingOrNonPositiveNumberIsNamed() {
        assertThatThrownBy(() -> new AccountSessionProperties(null))
                .hasMessageContaining("sparta.account.session.idle-ttl-sec");
        assertThatThrownBy(() -> with(1800, 0, 30)).hasMessageContaining("sparta.account.session.remember-me-ttl-sec");
        assertThatThrownBy(() -> with(1800, 2_592_000, null))
                .hasMessageContaining("sparta.account.session.refresh-repeat-sec");
    }

    @Test
    void theRepeatWindowMustBeShorterThanASession() {
        assertThatThrownBy(() -> with(30, 2_592_000, 30))
                .hasMessageContaining("refresh-repeat-sec (30) must be below sparta.account.session.idle-ttl-sec (30)");
    }
}
