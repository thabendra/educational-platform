package com.sparta.account.session;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import com.sparta.account.jwt.Role;
import com.sparta.account.signup.TestRedis;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** account_sessions_active: the sessions in Redis, counted with SCAN on a timer (ACC-02, decision D1 a). */
@Testcontainers
class SessionGaugeTest {

    @Container
    static GenericContainer<?> container = TestRedis.create();

    static StringRedisTemplate redis;

    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final SessionStore store = new SessionStore(redis, SessionStoreTest.CATALOGUE);

    @BeforeAll
    static void connect() {
        redis = TestRedis.template(container);
    }

    @AfterAll
    static void disconnect() {
        ((LettuceConnectionFactory) redis.getConnectionFactory()).destroy();
    }

    @BeforeEach
    void empty() {
        redis.execute(connection -> {
            connection.serverCommands().flushAll();
            return null;
        }, true);
    }

    void sessions(int n) {
        for (int i = 0; i < n; i++) {
            store.create(UUID.randomUUID(), UUID.randomUUID(), Role.CUSTOMER, "hash-" + UUID.randomUUID(), false,
                    Instant.now());
        }
    }

    double gauge() {
        return meters.get(SessionGauge.GAUGE).gauge().value();
    }

    @Test
    void countsOnlySessionKeysAcrossManyScanBatches() {
        sessions(2_500);   // more than two SCAN batches of 1000
        redis.opsForValue().set("signup:{x}", "not a session");
        SessionGauge gauge = new SessionGauge(redis, meters);

        gauge.count();

        assertThat(gauge()).isEqualTo(2_500);
    }

    @Test
    void theTimerCountsAgainAndARedisFailureKeepsTheLastCount() throws Exception {
        sessions(3);
        SessionGauge gauge = new SessionGauge(redis, meters, Duration.ofMillis(200));
        gauge.start();
        try {
            Thread.sleep(500);
            assertThat(gauge()).isEqualTo(3);

            sessions(2);
            Thread.sleep(500);
            assertThat(gauge()).isEqualTo(5);
        } finally {
            gauge.stop();
        }
        assertThat(gauge.isRunning()).isFalse();
    }

    @Test
    void aFailedCountKeepsTheLastValue() {
        sessions(4);
        StringRedisTemplate own = TestRedis.template(container);   // a connection this test can take away
        SessionGauge gauge = new SessionGauge(own, meters);
        gauge.count();
        assertThat(gauge()).isEqualTo(4);

        ((LettuceConnectionFactory) own.getConnectionFactory()).destroy();   // Redis unreachable from now on
        sessions(1);
        gauge.count();   // fails inside, throws nothing

        assertThat(gauge()).isEqualTo(4);
    }
}
