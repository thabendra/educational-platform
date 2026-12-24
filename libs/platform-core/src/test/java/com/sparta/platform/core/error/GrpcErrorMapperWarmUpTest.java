package com.sparta.platform.core.error;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Map;

import io.grpc.StatusRuntimeException;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.search.Search;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * GrpcErrorMapper.warmUp (CON-02): cold, the first error of a process took over a second (the JSON mapper about
 * 0.6 s, protobuf's Status and Any about 0.35 s, the catalogue texts about 0.1 s); after the warm-up an error is fast,
 * and the warm-up counts no error.
 */
class GrpcErrorMapperWarmUpTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @BeforeEach
    void listen() {
        Metrics.addRegistry(registry);
    }

    @AfterEach
    void stop() {
        Metrics.removeRegistry(registry);
    }

    @Test
    void theWarmUpCountsNoError() {
        double before = errorsCounted();

        GrpcErrorMapper.warmUp();

        assertThat(errorsCounted()).isEqualTo(before);
    }

    @Test
    void afterTheWarmUpAnErrorIsSentAndReadBackQuickly() {
        GrpcErrorMapper.warmUp();

        long start = System.nanoTime();
        var sent = GrpcErrorMapper.toStatus(new SpartaException(ErrorCode.FIELD_INVALID, "title",
                Map.of("reason", "blank")));
        SpartaException back = GrpcErrorMapper.toException(
                new StatusRuntimeException(sent.getStatus(), sent.getTrailers()));
        Duration took = Duration.ofNanos(System.nanoTime() - start);

        assertThat(back.code()).isEqualTo(ErrorCode.FIELD_INVALID);
        assertThat(took).isLessThan(Duration.ofMillis(100));
    }

    @Test
    void theWarmUpCanRunAgain() {
        double before = errorsCounted();

        GrpcErrorMapper.warmUp();
        GrpcErrorMapper.warmUp();

        assertThat(errorsCounted()).isEqualTo(before);
    }

    @Test
    void aRealErrorIsStillCounted() {   // the warm-up skips the count, toStatus keeps it
        double before = errorsCounted();

        GrpcErrorMapper.toStatus(new SpartaException(ErrorCode.FORBIDDEN));

        assertThat(errorsCounted()).isEqualTo(before + 1);
    }

    private double errorsCounted() {
        return Search.in(registry).name(ErrorMetrics.NAME).counters().stream().mapToDouble(c -> c.count()).sum();
    }
}
