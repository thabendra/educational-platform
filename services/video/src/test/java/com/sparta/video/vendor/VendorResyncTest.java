package com.sparta.video.vendor;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.contracts.account.v1.AccountStatus;
import com.sparta.contracts.account.v1.AccountSyncItem;
import com.sparta.contracts.account.v1.AccountSyncPage;
import com.sparta.contracts.account.v1.AccountSyncServiceGrpc;
import com.sparta.contracts.common.v1.Role;
import com.sparta.contracts.common.v1.SyncPageRequest;
import com.sparta.contracts.test.GrpcStub;
import com.sparta.platform.copy.SyncPage;
import com.sparta.platform.grpc.client.GrpcClients;
import com.sparta.video.TestAccount;
import com.sparta.video.TestAws;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * The resync of vendor_copy (VID-01 AC-5): Video starts with an empty copy, and a stand-in Account holds 500 vendors
 * among customers and a Super Admin; the start-up resync pages through ListAccountsForSync and writes the 500, three
 * groups each, at Account's version plus 1; customers are left out, a removed vendor is DELETED.
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "sparta.aws.account-id=000000000000",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@Import(VendorResyncTest.StandIn.class)
class VendorResyncTest {

    static final int VENDORS = 500;
    static final List<AccountSyncItem> ACCOUNTS = accounts();

    @Container
    @ServiceConnection
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    @Container
    static LocalStackContainer aws = TestAws.create();

    /** A stand-in Account: the accounts in id order, in pages after after_id, like Account's own. */
    static final GrpcStub ACCOUNT = GrpcStub.of(AccountSyncServiceGrpc.class)
            .answer(AccountSyncServiceGrpc.getListAccountsForSyncMethod(), VendorResyncTest::page);

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        TestAws.settings(registry, aws);
        registry.add("sparta.copy.resync-pause-ms", () -> "0");
    }

    @AfterAll
    static void close() {
        ACCOUNT.close();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class StandIn {

        /** The app's client to Account, with caller video's real policy, on the stand-in's channel. */
        @Bean(destroyMethod = "close")
        GrpcClients grpcClientsToTheStandIn(MeterRegistry meters) {
            return TestAccount.answering(ACCOUNT, meters);
        }
    }

    @Autowired
    JdbcTemplate sql;

    @Test
    void ac5_anEmptyCopyIsFilledAtStartUpWithTheVendorsOnly() throws Exception {
        long end = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (count() < VENDORS && System.nanoTime() < end) {
            Thread.sleep(200);
        }

        assertThat(count()).isEqualTo(VENDORS);
        assertThat(ACCOUNT.requests(AccountSyncServiceGrpc.getListAccountsForSyncMethod()))
                .extracting(SyncPageRequest::getPageSize).containsOnly(500);
        AccountSyncItem first = ACCOUNTS.stream().filter(a -> a.getRole() == Role.VENDOR).findFirst().orElseThrow();
        Map<String, Object> row = sql.queryForMap("SELECT * FROM vendor_copy WHERE vendor_id = ?",
                UUID.fromString(first.getUserId()));
        assertThat(row).containsEntry("channel_name", first.getVendorName())
                .containsEntry("name_version", first.getVersion() + 1)
                .containsEntry("status_version", first.getVersion() + 1)
                .containsEntry("rights_version", first.getVersion() + 1);
        assertThat(sql.queryForObject("SELECT count(*) FROM vendor_copy WHERE status = 'DELETED'", Long.class))
                .isEqualTo(VENDORS / 50);
        assertThat(sql.queryForObject("SELECT count(*) FROM vendor_copy WHERE rights_accepted", Long.class))
                .isEqualTo(VENDORS / 2);
    }

    @Test
    void aPageBecomesThreeRowsPerVendor_noneForOthers_aRemovedVendorIsDeleted() {
        UUID kim = UUID.randomUUID();
        AccountSyncPage page = AccountSyncPage.newBuilder()
                .addItems(AccountSyncItem.newBuilder().setUserId(kim.toString()).setRole(Role.VENDOR)
                        .setStatus(AccountStatus.REMOVED).setVendorName("Kim Films").setVersion(0)
                        .setContentRightsAccepted(true))
                .addItems(AccountSyncItem.newBuilder().setUserId(UUID.randomUUID().toString()).setRole(Role.CUSTOMER)
                        .setStatus(AccountStatus.ACTIVE).setUsername("mia_k").setVersion(3))
                .setNextAfterId("next").build();

        SyncPage rows = VendorSync.page(page);

        assertThat(rows.nextAfterId()).isEqualTo("next");
        assertThat(rows.rows()).containsExactly(
                new SyncPage.Row(VendorCopy.NAME, kim, Map.of("channel_name", "Kim Films"), 1),
                new SyncPage.Row(VendorCopy.STATUS, kim, Map.of("status", "DELETED"), 1),
                new SyncPage.Row(VendorCopy.RIGHTS, kim, Map.of("rights_accepted", true), 1));
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    private long count() {
        return sql.queryForObject("SELECT count(*) FROM vendor_copy", Long.class);
    }

    /** 500 vendors (every 50th removed, every second with the rights) between 100 customers and one Super Admin. */
    private static List<AccountSyncItem> accounts() {
        List<AccountSyncItem> all = new ArrayList<>();
        for (int i = 0; i < VENDORS; i++) {
            all.add(AccountSyncItem.newBuilder().setUserId(id(i)).setRole(Role.VENDOR)
                    .setStatus(i % 50 == 0 ? AccountStatus.REMOVED : AccountStatus.ACTIVE)
                    .setVendorName("Channel " + i).setVersion(i % 7).setContentRightsAccepted(i % 2 == 0).build());
            if (i % 5 == 0) {
                all.add(AccountSyncItem.newBuilder().setUserId(id(10_000 + i)).setRole(Role.CUSTOMER)
                        .setStatus(AccountStatus.ACTIVE).setUsername("user_" + i).setVersion(1).build());
            }
        }
        all.add(AccountSyncItem.newBuilder().setUserId(id(99_999)).setRole(Role.SUPER_ADMIN)
                .setStatus(AccountStatus.ACTIVE).setVersion(2).build());
        all.sort((a, b) -> a.getUserId().compareTo(b.getUserId()));
        return all;
    }

    private static String id(int n) {
        return String.format("00000000-0000-4000-8000-%012d", n);
    }

    private static AccountSyncPage page(SyncPageRequest request) {
        List<AccountSyncItem> after = ACCOUNTS.stream()
                .filter(a -> request.getAfterId().isEmpty() || a.getUserId().compareTo(request.getAfterId()) > 0)
                .limit(request.getPageSize()).toList();
        boolean last = after.isEmpty() || after.getLast() == ACCOUNTS.getLast();
        return AccountSyncPage.newBuilder().addAllItems(after)
                .setNextAfterId(last ? "" : after.getLast().getUserId()).build();
    }
}
