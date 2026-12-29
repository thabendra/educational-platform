package com.sparta.account.vendor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.account.jwt.TestKeys;
import com.sparta.account.session.RefreshTokens;
import com.sparta.account.vendor.VendorInvites.Invite;
import com.sparta.account.vendor.VendorInvites.Status;
import com.sparta.platform.core.id.Ids;

/** ACC-15's invite links in vendor_invites (V7) on a real PostgreSQL: add, find, lock, use, expire. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
class VendorInvitesTest {

    static final Instant LATER = Instant.now().plus(48, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MILLIS);

    @Container
    @ServiceConnection
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    @DynamicPropertySource
    static void signingKeys(DynamicPropertyRegistry registry) {
        registry.add("sparta.account.jwt.key-set-file", TestKeys::keySetFile);
    }

    @Autowired
    JdbcTemplate sql;

    @Autowired
    VendorInvites invites;

    @Autowired
    PlatformTransactionManager transactions;

    final RefreshTokens tokens = new RefreshTokens();
    UUID vendor;

    @BeforeEach
    void aVendor() {
        sql.update("DELETE FROM vendor_invites");
        sql.update("DELETE FROM users");
        vendor = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, vendor_name) VALUES (?, 'VENDOR', 'INVITED', ?, ?)",
                vendor, "club@example.test", "Code Club");
    }

    @Test
    void aNewLinkIsSentWithOnlyItsHashStored() {
        String token = tokens.newToken();
        UUID id = inTransaction(() -> invites.add(vendor, RefreshTokens.hash(token), LATER));

        Map<String, Object> row = sql.queryForMap("SELECT * FROM vendor_invites WHERE id = ?", id);
        assertThat(row).containsEntry("user_id", vendor).containsEntry("status", "SENT")
                .containsEntry("token_hash", RefreshTokens.hash(token)).containsEntry("used_at", null)
                .containsEntry("version", 0L);
        assertThat(row.values()).doesNotContain(token);
        assertThat(invites.find(RefreshTokens.hash(token))).contains(new Invite(id, vendor, Status.SENT, LATER));
        assertThat(invites.find(RefreshTokens.hash(tokens.newToken()))).isEmpty();
    }

    @Test
    void aLinkWorksOnlyWhileSentAndBeforeItsTime() {   // CR-25: a SENT row past its hours reads as EXPIRED
        Invite sent = new Invite(Ids.newId(), vendor, Status.SENT, LATER);

        assertThat(sent.usableAt(LATER.minusMillis(1))).isTrue();
        assertThat(sent.usableAt(LATER)).isFalse();
        assertThat(new Invite(sent.id(), vendor, Status.USED, LATER).usableAt(Instant.now())).isFalse();
        assertThat(new Invite(sent.id(), vendor, Status.EXPIRED, LATER).usableAt(Instant.now())).isFalse();
    }

    @Test
    void aResendEndsEverySentLinkOfTheUserAndOnlyThose() {
        String first = RefreshTokens.hash(tokens.newToken());
        String second = RefreshTokens.hash(tokens.newToken());
        UUID used = inTransaction(() -> invites.add(vendor, first, LATER));
        inTransaction(() -> invites.markUsed(used));
        inTransaction(() -> invites.add(vendor, second, LATER));

        assertThat(inTransaction(() -> invites.expireSent(vendor))).isEqualTo(1);

        assertThat(invites.find(first).orElseThrow().status()).isEqualTo(Status.USED);
        assertThat(invites.find(second).orElseThrow().status()).isEqualTo(Status.EXPIRED);
        assertThat(inTransaction(() -> invites.expireSent(vendor))).isZero();
    }

    @Test
    void aLinkIsUsedOnceAndAnExpiredOneCannotBeUsed() {
        String hash = RefreshTokens.hash(tokens.newToken());
        UUID id = inTransaction(() -> invites.add(vendor, hash, LATER));

        assertThat(inTransaction(() -> invites.markUsed(id))).isTrue();
        assertThat(inTransaction(() -> invites.markUsed(id))).isFalse();
        assertThat(sql.queryForMap("SELECT used_at IS NOT NULL AS used, version FROM vendor_invites WHERE id = ?",
                id)).containsEntry("used", true).containsEntry("version", 1L);

        UUID failed = inTransaction(() -> invites.add(vendor, RefreshTokens.hash(tokens.newToken()), LATER));
        assertThat(invites.expire(failed)).isTrue();   // its email failed (AC-3)
        assertThat(invites.expire(failed)).isFalse();
        assertThat(inTransaction(() -> invites.markUsed(failed))).isFalse();
    }

    @Test
    void theLockMakesASecondAcceptWaitAndSeeTheLinkUsed() throws Exception {   // two accepts with one link at once
        String hash = RefreshTokens.hash(tokens.newToken());
        UUID id = inTransaction(() -> invites.add(vendor, hash, LATER));
        CountDownLatch firstHasTheLock = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        try (ExecutorService threads = Executors.newFixedThreadPool(2)) {
            Future<Status> first = threads.submit(() -> inTransaction(() -> {
                Invite invite = invites.lock(hash).orElseThrow();
                firstHasTheLock.countDown();
                await(release);
                invites.markUsed(invite.id());
                return invite.status();
            }));
            assertThat(firstHasTheLock.await(10, TimeUnit.SECONDS)).isTrue();
            Future<Status> second = threads.submit(() -> inTransaction(() -> invites.lock(hash).orElseThrow()
                    .status()));
            Thread.sleep(300);
            assertThat(second.isDone()).as("the second waits for the first's lock").isFalse();
            release.countDown();

            assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(Status.SENT);
            assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(Status.USED);
        }
        assertThat(invites.find(hash).orElseThrow().id()).isEqualTo(id);
    }

    @Test
    void addingLockingAndUsingNeedTheCallersTransaction() {
        String hash = RefreshTokens.hash(tokens.newToken());

        assertThatThrownBy(() -> invites.add(vendor, hash, LATER)).isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> invites.lock(hash)).isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> invites.markUsed(Ids.newId())).isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> invites.expireSent(vendor)).isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void theTableRefusesASecondRowWithTheSameHashAndAnUnknownUser() {
        String hash = RefreshTokens.hash(tokens.newToken());
        inTransaction(() -> invites.add(vendor, hash, LATER));

        assertThatThrownBy(() -> inTransaction(() -> invites.add(vendor, hash, LATER)))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("vendor_invites_token_hash_uk");
        assertThatThrownBy(() -> inTransaction(() -> invites.add(Ids.newId(), RefreshTokens.hash(tokens.newToken()),
                LATER))).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("vendor_invites_user_id_fk");
    }

    private <T> T inTransaction(Supplier<T> work) {
        return new TransactionTemplate(transactions).execute(tx -> work.get());
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
