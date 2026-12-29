package com.sparta.account.login;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The login settings of contracts/config/config-catalogue.yaml (account.login.*, ACC-06). No value is written here:
 * defaults come from the catalogue, environment variables override them. A missing or wrong value stops start-up with
 * a message naming the setting. (account.login.per-ip-per-min is the gateway's, GW-03.)
 */
@ConfigurationProperties("sparta.account")
public record AccountLoginProperties(Login login) {

    public AccountLoginProperties {
        positive(login == null ? null : login.maxFailures(), "sparta.account.login.max-failures");
        positive(login.lockSec(), "sparta.account.login.lock-sec");
    }

    /**
     * login.*: max-failures wrong logins in a row lock the email for lock-sec (FR-LI-03); the count of failures
     * also lives lock-sec from the first one.
     */
    public record Login(Integer maxFailures, Integer lockSec) {
    }

    private static void positive(Integer value, String name) {
        if (value == null || value <= 0) {
            throw new IllegalArgumentException("setting " + name + " must be a positive number, not " + value);
        }
    }
}
