package com.sparta.gateway;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The access token check's settings (GW-02; sparta.gateway.jwt.* and .jwks.*, defaults in
 * contracts/config/config-catalogue.yaml).
 *
 * @param jwt  what a token may be
 * @param jwks how Account's public keys are kept
 */
@ConfigurationProperties("sparta.gateway")
public record JwtProperties(Jwt jwt, Jwks jwks) {

    /**
     * @param clockSkewSec   how far past exp a token still counts (5 s): pod clocks differ a little
     * @param maxLifetimeSec how far ahead exp may be (900 s, NFR-SE-15); Account gives 60 s
     */
    public record Jwt(long clockSkewSec, long maxLifetimeSec) {

        public Jwt {
            if (clockSkewSec < 0) {
                throw new IllegalArgumentException("sparta.gateway.jwt.clock-skew-sec must be 0 or more");
            }
            if (maxLifetimeSec <= 0) {
                throw new IllegalArgumentException("sparta.gateway.jwt.max-lifetime-sec must be above 0");
            }
        }

        public Duration clockSkew() {
            return Duration.ofSeconds(clockSkewSec);
        }

        public Duration maxLifetime() {
            return Duration.ofSeconds(maxLifetimeSec);
        }
    }

    /**
     * @param cacheSec              how long fetched keys are used before they are fetched again (300 s)
     * @param refreshMinIntervalSec an unknown kid fetches the keys again at most once in this time (30 s), so
     *                              forged kids can't flood Account
     */
    public record Jwks(long cacheSec, long refreshMinIntervalSec) {

        public Jwks {
            if (cacheSec <= 0) {
                throw new IllegalArgumentException("sparta.gateway.jwks.cache-sec must be above 0");
            }
            if (refreshMinIntervalSec < 0) {
                throw new IllegalArgumentException("sparta.gateway.jwks.refresh-min-interval-sec must be 0 or more");
            }
        }

        public Duration cache() {
            return Duration.ofSeconds(cacheSec);
        }

        public Duration refreshMinInterval() {
            return Duration.ofSeconds(refreshMinIntervalSec);
        }
    }

    public JwtProperties {
        if (jwt == null || jwks == null) {   // platform-base always gives the catalogue's defaults
            throw new IllegalArgumentException("sparta.gateway.jwt.* and sparta.gateway.jwks.* must be set");
        }
    }
}
