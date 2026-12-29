package com.sparta.account.reset;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The password reset settings of contracts/config/config-catalogue.yaml (account.reset.*, ACC-09, decision D41 a). No
 * value is written here: defaults come from the catalogue, environment variables override them. A missing or wrong
 * value stops start-up with a message naming the setting. (The code's settings are account.code.*, shared with
 * sign-up: AccountSignupProperties.)
 */
@ConfigurationProperties("sparta.account")
public record AccountResetProperties(Reset reset) {

    public AccountResetProperties {
        Integer ttl = reset == null ? null : reset.tokenTtlSec();
        if (ttl == null || ttl <= 0) {
            throw new IllegalArgumentException("setting sparta.account.reset.token-ttl-sec must be a positive number, "
                    + "not " + ttl);
        }
    }

    /** reset.*: the reset token of a right code lives token-ttl-sec, single use (FR-FP-12). */
    public record Reset(Integer tokenTtlSec) {
    }
}
