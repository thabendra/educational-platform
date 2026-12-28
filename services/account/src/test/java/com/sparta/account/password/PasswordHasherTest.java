package com.sparta.account.password;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Base64;

import org.junit.jupiter.api.Test;

import com.sparta.account.signup.AccountSignupProperties;
import com.sparta.account.signup.TestSignupSettings;

/** NFR-SE-01: Argon2id with the settings' cost, the standard string form, a fresh salt each time. */
class PasswordHasherTest {

    private final PasswordHasher hasher = new PasswordHasher(TestSignupSettings.defaults());

    @Test
    void theHashIsArgon2idWithTheSettingsCost() {
        String hash = hasher.hash("Secret12");

        assertThat(hash).startsWith("$argon2id$v=19$m=19456,t=2,p=1$");
        String[] parts = hash.split("\\$");   // "", argon2id, v=19, m=...,t=...,p=..., salt, hash
        assertThat(parts).hasSize(6);
        assertThat(Base64.getDecoder().decode(parts[4])).hasSize(16);
        assertThat(Base64.getDecoder().decode(parts[5])).hasSize(32);
        assertThat(hash.length()).isLessThanOrEqualTo(255);   // fits users.password_hash
        assertThat(hash).doesNotContain("Secret12");
    }

    @Test
    void aHashMatchesItsPasswordOnly() {
        String hash = hasher.hash("Secret12");

        assertThat(hasher.matches("Secret12", hash)).isTrue();
        assertThat(hasher.matches("secret12", hash)).isFalse();
        assertThat(hasher.matches("Secret12 ", hash)).isFalse();
    }

    @Test
    void onePasswordGivesADifferentHashEachTime() {   // a random salt per hash
        assertThat(hasher.hash("Secret12")).isNotEqualTo(hasher.hash("Secret12"));
    }

    @Test
    void aHashMadeWithAnOlderCostStillMatches() {   // the cost is in the string, so a raised setting breaks no login
        String old = hasher.hash("Secret12");
        PasswordHasher costlier = new PasswordHasher(new AccountSignupProperties(
                new AccountSignupProperties.Password(8, 128, new AccountSignupProperties.Argon2(32768, 3, 1)),
                new AccountSignupProperties.Name(50), new AccountSignupProperties.Username("^[a-z]+$")));

        assertThat(costlier.hash("Secret12")).startsWith("$argon2id$v=19$m=32768,t=3,p=1$");
        assertThat(costlier.matches("Secret12", old)).isTrue();
    }

    @Test
    void aMissingOrBrokenHashMatchesNothing() {
        assertThat(hasher.matches("Secret12", null)).isFalse();
        assertThat(hasher.matches("Secret12", "not-a-hash")).isFalse();
    }
}
