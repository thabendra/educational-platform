package com.sparta.account.jwt;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;

import com.sparta.account.jwt.KeySetParser.InvalidKeySetException;
import com.sparta.account.jwt.SigningKey.State;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Keeps Account's signing keys (ACC-01, §8.5). At start it reads the key set from the mounted secret
 * (account.jwt.key-set-file) and Account refuses to start when it can't: no keys, no tokens (AC-5). Then every
 * account.secrets.refresh-sec it reads the file again: a changed, valid set replaces the old one in one step, so the
 * signer and the JWKS always come from the same {@link KeySet}; an unreadable or invalid one is refused, the old set
 * stays, and keys.invalid is logged at WARN and counted (AC-4).
 *
 * <p>Reading a mounted file is local, so the secret's 2 s timeout of the spec needs no code: Kubernetes (or External
 * Secrets on AWS) writes the file, and a failed write is only seen as an old or invalid file here.
 *
 * <p>Metrics: account_jwt_keys{state} (1 when the set has a key in that state), account_jwt_current_key_age_days (for
 * the key-age reminder, PLT-17) and account_jwt_keys_invalid_total. Logs name kids only, never key material.
 *
 * <p>Off in migrate-only mode: the Flyway Job of the chart starts Account only to migrate, and the key set is mounted
 * into Account's pods only, never into that Job.
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public final class KeySetLoader implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(KeySetLoader.class);

    private final Path file;
    private final Duration refreshInterval;
    private final Clock clock;
    private final Counter invalid;

    private volatile KeySet keys;
    private volatile String lastText;
    private ThreadPoolTaskScheduler timer;

    public KeySetLoader(AccountJwtProperties properties, MeterRegistry meters, ObjectProvider<Clock> clock) {
        this.file = properties.keySetFile();
        this.refreshInterval = properties.refreshInterval();
        this.clock = clock.getIfAvailable(Clock::systemUTC);
        String text;
        try {
            text = read();
            this.keys = KeySetParser.parse(text);
        } catch (IOException e) {
            throw new IllegalStateException("Account can't start: the signing key set " + file + " can't be read ("
                    + e.getClass().getSimpleName() + ")");
        } catch (InvalidKeySetException e) {
            throw new IllegalStateException("Account can't start: the signing key set is invalid: " + e.getMessage());
        }
        this.lastText = text;
        loaded(keys);

        this.invalid = Counter.builder("account.jwt.keys.invalid")
                .description("Key set reads refused (unreadable or invalid); the old set stays").register(meters);
        for (State state : State.values()) {
            Gauge.builder("account.jwt.keys", this, loader -> loader.has(state) ? 1 : 0).tag("state", state.name())
                    .description("1 when the key set has a key in this state").register(meters);
        }
        Gauge.builder("account.jwt.current.key.age.days", this, KeySetLoader::currentKeyAgeDays)
                .description("Age of the CURRENT signing key, in days").register(meters);
    }

    /** The key set in use now. A refresh replaces the whole snapshot, never a part of it. */
    public KeySet current() {
        return keys;
    }

    /** Reads the file again; a changed, valid set replaces the old one. Runs every refresh-sec. */
    void refresh() {
        String text;
        try {
            text = read();
        } catch (IOException e) {
            refused("the key set file can't be read (" + e.getClass().getSimpleName() + ")");
            return;
        }
        if (text.equals(lastText)) {
            return;
        }
        KeySet next;
        try {
            next = KeySetParser.parse(text);
        } catch (InvalidKeySetException e) {
            refused(e.getMessage());
            return;
        }
        keys = next;
        lastText = text;
        loaded(next);
    }

    private String read() throws IOException {
        return Files.readString(file, StandardCharsets.UTF_8);
    }

    private boolean has(State state) {
        return keys.keys().stream().anyMatch(key -> key.state() == state);
    }

    private double currentKeyAgeDays() {
        return Duration.between(keys.current().createdAt(), clock.instant()).toSeconds() / 86_400.0;
    }

    private void loaded(KeySet set) {
        log.atInfo()
                .addKeyValue("event", "keys.loaded")
                .addKeyValue("currentKid", set.current().kid())
                .addKeyValue("nextKid", kid(set.next()))
                .addKeyValue("previousKid", kid(set.previous()))
                .log("keys.loaded");
    }

    private static String kid(Optional<SigningKey> key) {
        return key.map(k -> k.kid().toString()).orElse(null);
    }

    private void refused(String reason) {
        invalid.increment();
        log.atWarn()
                .addKeyValue("event", "keys.invalid")
                .addKeyValue("reason", reason)
                .addKeyValue("currentKid", keys.current().kid())
                .log("keys.invalid");
    }

    // ---------- the refresh schedule ----------

    @Override
    public synchronized void start() {
        if (timer != null) {
            return;
        }
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("jwt-keys-");
        scheduler.setPoolSize(1);
        scheduler.initialize();
        scheduler.scheduleWithFixedDelay(this::refreshSafely, clock.instant().plus(refreshInterval), refreshInterval);
        timer = scheduler;
    }

    private void refreshSafely() {
        try {
            refresh();
        } catch (RuntimeException e) {   // never stop the schedule; the old set stays
            refused("the refresh failed (" + e.getClass().getSimpleName() + ")");
        }
    }

    @Override
    public synchronized void stop() {
        if (timer != null) {
            timer.shutdown();
            timer = null;
        }
    }

    @Override
    public synchronized boolean isRunning() {
        return timer != null;
    }
}
