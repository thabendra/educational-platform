package com.sparta.account.reset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** account.reset.*: a missing or non-positive value stops start-up, naming the setting. */
class AccountResetPropertiesTest {

    @Test
    void theCatalogueValueIsKept() {
        assertThat(new AccountResetProperties(new AccountResetProperties.Reset(600)).reset().tokenTtlSec())
                .isEqualTo(600);
    }

    @Test
    void aMissingOrNonPositiveValueIsNamed() {
        assertThatThrownBy(() -> new AccountResetProperties(null))
                .hasMessageContaining("sparta.account.reset.token-ttl-sec");
        assertThatThrownBy(() -> new AccountResetProperties(new AccountResetProperties.Reset(null)))
                .hasMessageContaining("sparta.account.reset.token-ttl-sec");
        assertThatThrownBy(() -> new AccountResetProperties(new AccountResetProperties.Reset(0)))
                .hasMessageContaining("sparta.account.reset.token-ttl-sec");
    }
}
