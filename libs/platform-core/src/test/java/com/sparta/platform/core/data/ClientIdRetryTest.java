package com.sparta.platform.core.data;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.sparta.platform.core.id.Ids;

/**
 * PLT-03 AC-6 (NFR-DI-02): a create the browser sends again with the same client id makes one row, and
 * every attempt returns that row's id. The create below is the pattern a feature writes (the spec's
 * "Same browser retry id again" flow), on the test-only table example_upload.
 */
@SpringBootTest(classes = ExampleApplication.class)
class ClientIdRetryTest {

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry r) {
        JpaTestSupport.register(r);
    }

    @Autowired
    JdbcTemplate jdbc;

    record Upload(UUID id, String name) {
    }

    /**
     * INSERT … ON CONFLICT (owner_id, client_id) DO NOTHING RETURNING id; no row back means the first
     * attempt already made it, so that row is returned as if just created.
     */
    Upload create(UUID owner, UUID clientId, String name) {
        List<UUID> inserted = jdbc.queryForList("""
                INSERT INTO example_upload (id, owner_id, client_id, name) VALUES (?, ?, ?, ?)
                ON CONFLICT (owner_id, client_id) DO NOTHING
                RETURNING id""", UUID.class, Ids.newId(), owner, clientId, name);
        if (!inserted.isEmpty()) {
            return new Upload(inserted.getFirst(), name);
        }
        return jdbc.queryForObject("SELECT id, name FROM example_upload WHERE owner_id = ? AND client_id = ?",
                (rs, n) -> new Upload(rs.getObject("id", UUID.class), rs.getString("name")), owner, clientId);
    }

    @Test
    void sentTwiceMakesOneRowAndBothCallsGetTheSameId() {                                      // AC-6
        UUID owner = Ids.newId();
        UUID clientId = UUID.randomUUID();

        Upload first = create(owner, clientId, "holiday.mp4");
        Upload retry = create(owner, clientId, "holiday.mp4");

        assertThat(retry.id()).isEqualTo(first.id());
        assertThat(rows(owner)).isEqualTo(1);
    }

    @Test
    void aRetryWithDifferentContentGetsTheFirstRowUnchanged() {
        UUID owner = Ids.newId();
        UUID clientId = UUID.randomUUID();

        Upload first = create(owner, clientId, "first.mp4");
        Upload retry = create(owner, clientId, "changed.mp4");

        assertThat(retry).isEqualTo(first);
        assertThat(retry.name()).isEqualTo("first.mp4");
        assertThat(jdbc.queryForObject("SELECT version FROM example_upload WHERE id = ?", Long.class, first.id()))
                .isZero();
        assertThat(rows(owner)).isEqualTo(1);
    }

    @Test
    void retriesArrivingAtTheSameMomentStillMakeOneRow() throws Exception {
        int attempts = 8;
        ExecutorService pool = Executors.newFixedThreadPool(attempts);
        try {
            for (int round = 0; round < 20; round++) {
                UUID owner = Ids.newId();
                UUID clientId = UUID.randomUUID();
                CountDownLatch start = new CountDownLatch(1);
                List<Future<Upload>> results = new ArrayList<>();
                for (int i = 0; i < attempts; i++) {
                    results.add(pool.submit(() -> {
                        start.await();
                        return create(owner, clientId, "same.mp4");
                    }));
                }
                start.countDown();

                UUID firstId = results.getFirst().get().id();
                for (Future<Upload> result : results) {
                    assertThat(result.get().id()).isEqualTo(firstId);
                }
                assertThat(rows(owner)).as("round %d", round).isEqualTo(1);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void theSameClientIdFromTwoOwnersMakesTwoRows() {
        UUID clientId = UUID.randomUUID();
        UUID anna = Ids.newId();
        UUID ben = Ids.newId();

        Upload annas = create(anna, clientId, "a.mp4");
        Upload bens = create(ben, clientId, "b.mp4");

        assertThat(bens.id()).isNotEqualTo(annas.id());
        assertThat(rows(anna)).isEqualTo(1);
        assertThat(rows(ben)).isEqualTo(1);
    }

    private int rows(UUID owner) {
        return jdbc.queryForObject("SELECT count(*) FROM example_upload WHERE owner_id = ?", Integer.class, owner);
    }
}
