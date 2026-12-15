package com.sparta.platform.core.id;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;

class IdsTest {

    @Test
    void tenThousandIdsAreUniqueVersion7AndSortInTheOrderMade() {           // AC-1
        List<UUID> made = new ArrayList<>();
        for (int i = 0; i < 10_000; i++) {
            made.add(Ids.newId());
        }

        assertThat(new HashSet<>(made)).hasSize(10_000);
        assertThat(made).allSatisfy(id -> {
            assertThat(id.version()).isEqualTo(7);
            assertThat(id.variant()).isEqualTo(2);                         // RFC 9562 variant bits 10
        });
        assertThat(made).isSortedAccordingTo(UUID::compareTo);
    }

    @Test
    void theFirst48BitsAreTheTimeTheIdWasMade() {
        long before = Instant.now().toEpochMilli();
        UUID id = Ids.newId();
        long after = Instant.now().toEpochMilli();

        long millis = id.getMostSignificantBits() >>> 16;
        assertThat(millis).isBetween(before, after);
    }

    @Test
    void theNextIdCannotBeGuessedFromTheLastOne() {
        UUID first = Ids.newId();
        UUID second = Ids.newId();

        // Same millisecond or not, the random part must not just count up by one.
        long step = second.getLeastSignificantBits() - first.getLeastSignificantBits();
        assertThat(Math.abs(step)).isGreaterThan(1_000_000L);
    }

    @Test
    void idsMadeOnManyThreadsAtOnceAreAllDifferent() throws Exception {
        Set<UUID> all = ConcurrentHashMap.newKeySet();
        try (var pool = Executors.newFixedThreadPool(8)) {
            List<Future<?>> work = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                work.add(pool.submit(() -> {
                    for (int i = 0; i < 50_000; i++) {
                        all.add(Ids.newId());
                    }
                }));
            }
            for (Future<?> f : work) {
                f.get();
            }
        }
        assertThat(all).hasSize(8 * 50_000);
    }

    @Test
    void makingIdsIsNotABottleneck() {
        // The target is 1 million per second per pod; a laptop running other work measured about that.
        // The test uses a 5x margin so a busy CI machine does not fail it by chance.
        for (int i = 0; i < 500_000; i++) {
            Ids.newId();
        }
        int count = 1_000_000;
        long start = System.nanoTime();
        for (int i = 0; i < count; i++) {
            Ids.newId();
        }
        double perSecond = count / ((System.nanoTime() - start) / 1e9);
        assertThat(perSecond).isGreaterThan(200_000);
    }
}
