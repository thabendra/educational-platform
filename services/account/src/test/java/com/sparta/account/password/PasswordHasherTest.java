package com.sparta.account.password;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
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
        PasswordHasher costlier = new PasswordHasher(TestSignupSettings.with(
                new AccountSignupProperties.Password(8, 128, new AccountSignupProperties.Argon2(32768, 3, 1)), 50,
                "^[a-z]+$", TestSignupSettings.CODE));

        assertThat(costlier.hash("Secret12")).startsWith("$argon2id$v=19$m=32768,t=3,p=1$");
        assertThat(costlier.matches("Secret12", old)).isTrue();
    }

    @Test
    void aMissingOrBrokenHashMatchesNothing() {
        assertThat(hasher.matches("Secret12", null)).isFalse();
        assertThat(hasher.matches("Secret12", "not-a-hash")).isFalse();
    }

    // ── login (ACC-06) ───────────────────────────────────────────────────────

    @Test
    void theDummyCheckIsAlwaysFalseAndDoesTheSameArgon2Work() {
        String real = hasher.hash("Secret12");
        hasher.matches("warm-up", real);
        hasher.dummyCheck("warm-up");

        long dummy = median(() -> hasher.dummyCheck("Secret12"));
        long wrong = median(() -> hasher.matches("Wrong123", real));

        assertThat(hasher.dummyCheck("Secret12")).isFalse();
        assertThat(hasher.dummyCheck("")).isFalse();
        assertThat(Math.abs(dummy - wrong)).as("dummy %d ms, wrong password %d ms", dummy, wrong).isLessThan(20);
    }

    @Test
    void aHashOfAnotherCostNeedsARehash_oneOfTheCurrentCostDoesNot() {
        PasswordHasher costlier = new PasswordHasher(TestSignupSettings.with(
                new AccountSignupProperties.Password(8, 128, new AccountSignupProperties.Argon2(19456, 3, 1)), 50,
                "^[a-z]+$", TestSignupSettings.CODE));
        PasswordHasher moreLanes = new PasswordHasher(TestSignupSettings.with(
                new AccountSignupProperties.Password(8, 128, new AccountSignupProperties.Argon2(19456, 2, 2)), 50,
                "^[a-z]+$", TestSignupSettings.CODE));
        String current = hasher.hash("Secret12");

        assertThat(hasher.needsRehash(current)).isFalse();
        assertThat(costlier.needsRehash(current)).as("iterations raised").isTrue();
        assertThat(moreLanes.needsRehash(current)).as("lanes changed").isTrue();
        assertThat(hasher.needsRehash(costlier.hash("Secret12"))).as("lowered too: the settings win").isTrue();
    }

    @Test
    void aMissingOrForeignHashIsNeverRehashed() {
        assertThat(hasher.needsRehash(null)).isFalse();
        assertThat(hasher.needsRehash("not-a-hash")).isFalse();
        assertThat(hasher.needsRehash("$2a$10$abcdefghijklmnopqrstuv")).isFalse();   // bcrypt
        assertThat(hasher.needsRehash("$argon2i$v=19$m=4096,t=3,p=1$c2FsdA$aGFzaA")).isFalse();
    }

    private static long median(Runnable work) {
        long[] ms = new long[9];
        for (int i = 0; i < ms.length; i++) {
            long start = System.nanoTime();
            work.run();
            ms[i] = (System.nanoTime() - start) / 1_000_000;
        }
        Arrays.sort(ms);
        return ms[ms.length / 2];
    }
}
