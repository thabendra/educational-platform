package com.sparta.account.login;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** account.login.*: a missing or non-positive value stops start-up, naming the setting. */
class AccountLoginPropertiesTest {

    @Test
    void theCatalogueValuesAreKept() {
        AccountLoginProperties settings = new AccountLoginProperties(new AccountLoginProperties.Login(5, 900));
        assertThat(settings.login().maxFailures()).isEqualTo(5);
        assertThat(settings.login().lockSec()).isEqualTo(900);
    }

    @Test
    void aMissingOrNonPositiveValueIsNamed() {
        assertThatThrownBy(() -> new AccountLoginProperties(null))
                .hasMessageContaining("sparta.account.login.max-failures");
        assertThatThrownBy(() -> new AccountLoginProperties(new AccountLoginProperties.Login(0, 900)))
                .hasMessageContaining("sparta.account.login.max-failures");
        assertThatThrownBy(() -> new AccountLoginProperties(new AccountLoginProperties.Login(5, null)))
                .hasMessageContaining("sparta.account.login.lock-sec");
    }
}
