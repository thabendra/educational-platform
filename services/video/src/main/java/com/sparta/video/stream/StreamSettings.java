package com.sparta.video.stream;

import java.nio.file.Path;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The stream cookie's settings (VID-10), defaults in contracts/config/config-catalogue.yaml.
 *
 * @param stream  the cookie's life (60 s), when the player renews (40 s), its domain and the key file
 * @param secrets how often the key file is read again (300 s)
 */
@ConfigurationProperties("sparta.video")
public record StreamSettings(Stream stream, Secrets secrets) {

    public StreamSettings {
        if (stream == null || secrets == null) {
            throw new IllegalArgumentException("sparta.video.stream and sparta.video.secrets must be set");
        }
    }

    /**
     * @param cookieTtlSec  the cookie's and the policy's life (NFR-SE-20)
     * @param renewAfterSec when the player asks again, less than the life (NFR-SE-21: no gap)
     * @param cookieDomain  the cookies' Domain (A-35); empty or null is a host-only cookie
     * @param keyFile       the mounted secret {key-pair-id, private-key}
     */
    public record Stream(Integer cookieTtlSec, Integer renewAfterSec, String cookieDomain, Path keyFile) {
        public Stream {
            if (cookieTtlSec == null || cookieTtlSec < 1) {
                throw new IllegalArgumentException("sparta.video.stream.cookie-ttl-sec must be at least 1");
            }
            if (renewAfterSec == null || renewAfterSec < 1 || renewAfterSec >= cookieTtlSec) {
                throw new IllegalArgumentException("sparta.video.stream.renew-after-sec must be at least 1 and less"
                        + " than cookie-ttl-sec");
            }
            cookieDomain = cookieDomain == null || cookieDomain.isBlank() ? null : cookieDomain.strip();
            if (cookieDomain != null && !cookieDomain.matches("[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?")) {
                throw new IllegalArgumentException("sparta.video.stream.cookie-domain must be a domain name such as"
                        + " sparta.example");
            }
            if (keyFile == null || keyFile.toString().isBlank()) {
                throw new IllegalArgumentException("sparta.video.stream.key-file must be set");
            }
        }
    }

    public record Secrets(Integer refreshSec) {
        public Secrets {
            if (refreshSec == null || refreshSec < 1) {
                throw new IllegalArgumentException("sparta.video.secrets.refresh-sec must be at least 1");
            }
        }
    }
}
