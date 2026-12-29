package com.sparta.account.signup;

import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The sign-up settings of contracts/config/config-catalogue.yaml (account.password.*, account.name.*,
 * account.username.*, account.code.*, account.signup.*; ACC-03). No value is written here: defaults come from the
 * catalogue, environment variables override them. A missing or wrong value stops start-up with a message naming the
 * setting.
 */
@ConfigurationProperties("sparta.account")
public record AccountSignupProperties(Password password, Name name, Username username, Code code, Signup signup) {

    public AccountSignupProperties {
        Integer min = password == null ? null : password.minLength();
        Integer max = password == null ? null : password.maxLength();
        positive(min, "sparta.account.password.min-length");
        positive(max, "sparta.account.password.max-length");
        if (min > max) {
            throw new IllegalArgumentException("setting sparta.account.password.min-length (" + min
                    + ") is above sparta.account.password.max-length (" + max + ")");
        }
        Argon2 argon2 = password.argon2();
        positive(argon2 == null ? null : argon2.memoryKib(), "sparta.account.password.argon2.memory-kib");
        positive(argon2.iterations(), "sparta.account.password.argon2.iterations");
        positive(argon2.parallelism(), "sparta.account.password.argon2.parallelism");
        positive(name == null ? null : name.maxLength(), "sparta.account.name.max-length");
        if (username == null || username.pattern() == null || username.pattern().isBlank()) {
            throw new IllegalArgumentException("missing setting sparta.account.username.pattern");
        }
        try {
            Pattern.compile(username.pattern());
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException("setting sparta.account.username.pattern is no regular expression: "
                    + e.getDescription());
        }
        positive(code == null ? null : code.length(), "sparta.account.code.length");
        positive(code.ttlSec(), "sparta.account.code.ttl-sec");
        positive(code.resendCooldownSec(), "sparta.account.code.resend-cooldown-sec");
        positive(code.perEmailPerHour(), "sparta.account.code.per-email-per-hour");
        positive(code.resendsPerSignup(), "sparta.account.code.resends-per-signup");
        positive(code.wrongTries(), "sparta.account.code.wrong-tries");
        positive(signup == null ? null : signup.pendingTtlHours(), "sparta.account.signup.pending-ttl-hours");
        positive(signup.usernameHoldSec(), "sparta.account.signup.username-hold-sec");
    }

    /** password.*: its length (FR-SU-04, at most 128 so hashing stays cheap) and the Argon2id cost (NFR-SE-01). */
    public record Password(Integer minLength, Integer maxLength, Argon2 argon2) {
    }

    /** password.argon2.*: memory in KiB, passes over it, and lanes. */
    public record Argon2(Integer memoryKib, Integer iterations, Integer parallelism) {
    }

    /** name.*: first and last name (FR-PF-02). */
    public record Name(Integer maxLength) {
    }

    /** username.*: the whole rule as a regular expression (FR-SU-02). */
    public record Username(String pattern) {
    }

    /**
     * code.*: the emailed code (FR-SU-06), how often an email may get one (FR-SU-07, FR-SU-14), and the resends of
     * one sign-up (FR-SU-15; the 202 reply tells how many are left), and the wrong tries one code allows
     * (FR-SU-08, ACC-04).
     */
    public record Code(Integer length, Integer ttlSec, Integer resendCooldownSec, Integer perEmailPerHour,
            Integer resendsPerSignup, Integer wrongTries) {
    }

    /** signup.*: how long a pending sign-up and its username hold last (FR-SU-10, §5.8). */
    public record Signup(Integer pendingTtlHours, Integer usernameHoldSec) {
    }

    /** The username rule, compiled. */
    public Pattern usernamePattern() {
        return Pattern.compile(username.pattern());
    }

    private static void positive(Integer value, String name) {
        if (value == null || value <= 0) {
            throw new IllegalArgumentException("setting " + name + " must be a positive number, not " + value);
        }
    }
}
