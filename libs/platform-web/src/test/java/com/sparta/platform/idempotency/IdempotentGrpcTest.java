package com.sparta.platform.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.contracts.account.v1.AccountServiceGrpc;
import com.sparta.contracts.account.v1.CreateVendorRequest;
import com.sparta.contracts.account.v1.Vendor;
import com.sparta.platform.conventions.Idempotent;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.GrpcErrorMapper;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.grpc.CallerContext;

import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;

/**
 * @Idempotent on a gRPC method (CON-04 AC-1 to AC-5 over gRPC): the real generated AccountService/CreateVendor, whose
 * request has idempotency_key, on an in-process server of a running service with PostgreSQL.
 */
@SpringBootTest(classes = IdempotentGrpcTest.App.class, properties = {"spring.application.name=web",
        "spring.flyway.enabled=true", "spring.grpc.server.port=0", "management.server.port=0",
        "spring.grpc.server.inprocess.name=" + IdempotentGrpcTest.SERVER})
@Testcontainers
class IdempotentGrpcTest {

    static final String SERVER = "sparta-idempotent-grpc-test";
    static final String ADMIN = "0193ab00-0000-7000-8000-000000000007";

    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("web").withUsername("web").withPassword("test-only-password");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", DB::getJdbcUrl);
        registry.add("spring.datasource.username", DB::getUsername);
        registry.add("spring.datasource.password", DB::getPassword);
    }

    /** Nested classes of a test class are not found by the component scan: the service is imported. */
    @SpringBootApplication
    @Import({Vendors.class, Calls.class})
    static class App {
    }

    /** What the method did, outside the service (which is a proxy, because of @Idempotent). */
    public static class Calls {
        final AtomicInteger runs = new AtomicInteger();
        final AtomicBoolean failAfterInsert = new AtomicBoolean();
        final AtomicBoolean replyLater = new AtomicBoolean();
        volatile CountDownLatch hold = new CountDownLatch(0);
    }

    /** A gRPC create: one row per call, VENDOR_NAME_TAKEN for a name that exists. */
    public static class Vendors extends AccountServiceGrpc.AccountServiceImplBase {

        final JdbcTemplate jdbc;
        final Calls calls;

        public Vendors(JdbcTemplate jdbc, Calls calls) {
            this.jdbc = jdbc;
            this.calls = calls;
        }

        @Override
        @Idempotent(scope = "test.createVendor")
        public void createVendor(CreateVendorRequest request, StreamObserver<Vendor> reply) {
            calls.runs.incrementAndGet();
            String name = request.getVendorName();
            if (jdbc.queryForObject("SELECT count(*) FROM test_account WHERE name = ?", Long.class, name) > 0) {
                throw new SpartaException(ErrorCode.VENDOR_NAME_TAKEN, "vendorName");
            }
            UUID id = UUID.randomUUID();
            jdbc.update("INSERT INTO test_account (id, name) VALUES (?, ?)", id, name);
            if (calls.failAfterInsert.getAndSet(false)) {
                throw new IllegalStateException("the disk is full");
            }
            await(calls.hold);
            Vendor vendor = Vendor.newBuilder().setId(id.toString()).setVendorName(name)
                    .setEmail(request.getEmail()).build();
            if (calls.replyLater.get()) {
                Thread.ofVirtual().start(() -> {
                    reply.onNext(vendor);
                    reply.onCompleted();
                });
                return;
            }
            reply.onNext(vendor);
            reply.onCompleted();
        }
    }

    @Autowired
    Calls calls;

    @Autowired
    JdbcTemplate jdbc;

    ManagedChannel channel;

    @BeforeEach
    void setUp() {
        jdbc.execute("TRUNCATE test_account, idempotency_record");
        calls.runs.set(0);
        calls.failAfterInsert.set(false);
        calls.replyLater.set(false);
        calls.hold = new CountDownLatch(0);
        channel = InProcessChannelBuilder.forName(SERVER).build();
    }

    @AfterEach
    void close() throws InterruptedException {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    AccountServiceGrpc.AccountServiceBlockingStub stub(String userId) {
        var stub = AccountServiceGrpc.newBlockingStub(channel).withDeadlineAfter(15, TimeUnit.SECONDS);
        if (userId == null) {
            return stub;
        }
        Metadata headers = new Metadata();
        headers.put(CallerContext.USER_ID, userId);
        headers.put(CallerContext.USER_ROLE, "ADMIN");
        return stub.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
    }

    Vendor create(String key, String name) {
        return stub(ADMIN).createVendor(request(key, name, "shop@example.com"));
    }

    static CreateVendorRequest request(String key, String name, String email) {
        var request = CreateVendorRequest.newBuilder().setVendorName(name).setEmail(email);
        if (key != null) {
            request.setIdempotencyKey(key);
        }
        return request.build();
    }

    static SpartaException error(Runnable call) {
        try {
            call.run();
        } catch (StatusRuntimeException e) {
            return GrpcErrorMapper.toException(e);
        }
        throw new AssertionError("the call should have failed");
    }

    long rows() {
        return jdbc.queryForObject("SELECT count(*) FROM test_account", Long.class);
    }

    @Test
    void theSameKeyAndRequestTwiceCreateOneRowAndGiveTheSameReply() {   // AC-1
        String key = UUID.randomUUID().toString();

        Vendor first = create(key, "Acme");
        Vendor second = create(key, "Acme");

        assertThat(second).isEqualTo(first);
        assertThat(rows()).isEqualTo(1);
        assertThat(calls.runs).hasValue(1);
    }

    @Test
    void theSameKeyWithOtherDetailsIsKeyReused() {   // AC-2
        String key = UUID.randomUUID().toString();
        create(key, "Acme");

        SpartaException reused = error(() -> create(key, "Other"));

        assertThat(reused.code()).isEqualTo(ErrorCode.IDEMPOTENCY_KEY_REUSED);
        assertThat(rows()).isEqualTo(1);
    }

    @Test
    void twoCallsAtOnceDoTheWorkOnce() throws Exception {   // AC-3
        String key = UUID.randomUUID().toString();
        calls.hold = new CountDownLatch(1);
        CompletableFuture<Vendor> first = CompletableFuture.supplyAsync(() -> create(key, "Acme"));
        waitUntil(() -> calls.runs.get() == 1);
        CompletableFuture<Vendor> second = CompletableFuture.supplyAsync(() -> create(key, "Acme"));
        Thread.sleep(300);
        assertThat(second).isNotDone();
        calls.hold.countDown();

        assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(first.get(10, TimeUnit.SECONDS));
        assertThat(calls.runs).hasValue(1);
        assertThat(rows()).isEqualTo(1);
    }

    @Test
    void aBusinessErrorIsReplayedWithoutRunningAgain() {   // AC-4
        create(UUID.randomUUID().toString(), "Acme");
        String key = UUID.randomUUID().toString();
        SpartaException taken = error(() -> create(key, "Acme"));
        assertThat(taken.code()).isEqualTo(ErrorCode.VENDOR_NAME_TAKEN);
        int runs = calls.runs.get();

        jdbc.update("DELETE FROM test_account");
        SpartaException retry = error(() -> create(key, "Acme"));

        assertThat(retry.code()).isEqualTo(ErrorCode.VENDOR_NAME_TAKEN);
        assertThat(calls.runs).hasValue(runs);
        assertThat(rows()).isZero();
    }

    @Test
    void anUnexpectedErrorLeavesNoRecordSoTheRetryRunsAgain() {   // AC-5
        String key = UUID.randomUUID().toString();
        calls.failAfterInsert.set(true);
        assertThatThrownBy(() -> create(key, "Acme")).isInstanceOfSatisfying(StatusRuntimeException.class,
                e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.INTERNAL));
        assertThat(rows()).isZero();

        create(key, "Acme");

        assertThat(calls.runs).hasValue(2);
        assertThat(rows()).isEqualTo(1);
    }

    @Test
    void aMissingOrBadKeyIsFieldInvalid() {
        SpartaException missing = error(() -> create(null, "Acme"));
        SpartaException bad = error(() -> create("abc", "Acme"));

        assertThat(missing.code()).isEqualTo(ErrorCode.FIELD_INVALID);
        assertThat(missing.field()).isEqualTo("idempotency_key");
        assertThat(bad.code()).isEqualTo(ErrorCode.FIELD_INVALID);
        assertThat(bad.field()).isEqualTo("idempotency_key");
        assertThat(calls.runs).hasValue(0);
    }

    @Test
    void theClientGetsNoReplyWhenTheCommitFails() {
        // A reply over 16 KB can't be stored, so the transaction rolls back after the method already replied:
        // the stand-in observer kept that reply, and the client gets the error instead.
        String key = UUID.randomUUID().toString();
        String email = "x".repeat(20_000) + "@example.com";

        assertThatThrownBy(() -> stub(ADMIN).createVendor(request(key, "Acme", email)))
                .isInstanceOfSatisfying(StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.INTERNAL));
        assertThat(rows()).isZero();
    }

    @Test
    void aMethodThatRepliesLaterFailsAndKeepsNothing() {
        calls.replyLater.set(true);

        assertThatThrownBy(() -> create(UUID.randomUUID().toString(), "Acme"))
                .isInstanceOfSatisfying(StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.INTERNAL));
        assertThat(rows()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM idempotency_record", Long.class)).isZero();
    }

    @Test
    void theKeyBelongsToTheCallerAndServiceCallsShareOneOwner() {
        String key = UUID.randomUUID().toString();

        stub(ADMIN).createVendor(request(key, "Acme", "a@example.com"));
        stub(null).createVendor(request(key, "Other", "b@example.com"));

        assertThat(rows()).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT owner FROM idempotency_record ORDER BY owner", String.class))
                .containsExactly(ADMIN, "service");
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("held too long");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) {
                throw new AssertionError("timed out");
            }
            Thread.sleep(20);
        }
    }
}
