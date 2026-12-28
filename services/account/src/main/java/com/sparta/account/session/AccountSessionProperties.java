package com.sparta.account.session;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The session settings of contracts/config/config-catalogue.yaml (account.session.*, ACC-02). No value is written
 * here: defaults come from the catalogue, environment variables override them. A missing or wrong value stops
 * start-up with a message naming the setting.
 */
@ConfigurationProperties("sparta.account")
public record AccountSessionProperties(Session session) {

    public AccountSessionProperties {
        positive(session == null ? null : session.idleTtlSec(), "sparta.account.session.idle-ttl-sec");
        positive(session.rememberMeTtlSec(), "sparta.account.session.remember-me-ttl-sec");
        positive(session.refreshRepeatSec(), "sparta.account.session.refresh-repeat-sec");
        if (session.refreshRepeatSec() >= session.idleTtlSec()) {
            throw new IllegalArgumentException("setting sparta.account.session.refresh-repeat-sec ("
                    + session.refreshRepeatSec() + ") must be below sparta.account.session.idle-ttl-sec ("
                    + session.idleTtlSec() + ")");
        }
    }

    /**
     * session.*: without Remember me a session lives idle-ttl-sec and only an active refresh extends it; with
     * Remember me (customers) remember-me-ttl-sec (FR-LI-06). A rotated refresh token may be repeated once within
     * refresh-repeat-sec when its answer was lost (CR-17).
     */
    public record Session(Integer idleTtlSec, Integer rememberMeTtlSec, Integer refreshRepeatSec) {
    }

    /** The life of a new session, and of one an active refresh extends. */
    public long ttlSec(boolean rememberMe) {
        return rememberMe ? session.rememberMeTtlSec() : session.idleTtlSec();
    }

    private static void positive(Integer value, String name) {
        if (value == null || value <= 0) {
            throw new IllegalArgumentException("setting " + name + " must be a positive number, not " + value);
        }
    }
}
