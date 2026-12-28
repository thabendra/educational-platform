package com.sparta.account.signup;

import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The field and password settings of contracts/config/config-catalogue.yaml (account.password.*, account.name.*,
 * account.username.*; ACC-03). No value is written here: defaults come from the catalogue, environment variables
 * override them. A missing or wrong value stops start-up with a message naming the setting.
 */
@ConfigurationProperties("sparta.account")
public record AccountSignupProperties(Password password, Name name, Username username) {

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
