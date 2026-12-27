package com.sparta.account.jwt;

import java.nio.file.Path;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The token and signing key settings of contracts/config/config-catalogue.yaml (account.jwt.*, account.jwks.*,
 * account.secrets.*, account.token.*; ACC-01). No value is written here: defaults come from the catalogue, environment variables override
 * them. A missing or wrong value stops start-up with a message naming the setting.
 */
@ConfigurationProperties("sparta.account")
public record AccountJwtProperties(Jwt jwt, Jwks jwks, Secrets secrets, Token token) {

    public AccountJwtProperties {
        if (jwt == null || jwt.keySetFile() == null || jwt.keySetFile().isBlank()) {
            throw new IllegalArgumentException("missing setting sparta.account.jwt.key-set-file");
        }
        positive(jwt.keyRotationDays(), "sparta.account.jwt.key-rotation-days");
        positive(jwt.publishAheadSec(), "sparta.account.jwt.publish-ahead-sec");
        positive(jwks == null ? null : jwks.maxAgeSec(), "sparta.account.jwks.max-age-sec");
        positive(secrets == null ? null : secrets.refreshSec(), "sparta.account.secrets.refresh-sec");
        positive(token == null ? null : token.accessTtlSec(), "sparta.account.token.access-ttl-sec");
    }

    /** jwt.*: where the key set is, and the rotation's timing (§8.5). */
    public record Jwt(String keySetFile, Integer keyRotationDays, Integer publishAheadSec) {
    }

    /** jwks.*: how long a reader may cache GET /.well-known/jwks.json. */
    public record Jwks(Integer maxAgeSec) {
    }

    /** secrets.*: how often the secret is read again. */
    public record Secrets(Integer refreshSec) {
    }

    /** token.*: the access token's life. */
    public record Token(Integer accessTtlSec) {
    }

    /** The mounted secret's file. */
    public Path keySetFile() {
        return Path.of(jwt.keySetFile());
    }

    public Duration refreshInterval() {
        return Duration.ofSeconds(secrets.refreshSec());
    }

    public Duration accessTtl() {
        return Duration.ofSeconds(token.accessTtlSec());
    }

    private static void positive(Integer value, String name) {
        if (value == null || value <= 0) {
            throw new IllegalArgumentException("setting " + name + " must be a positive number, not " + value);
        }
    }
}
