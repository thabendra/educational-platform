package com.sparta.account.feedback;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.account.jwt.TestKeys;
import com.sparta.account.signup.TestRedis;
import com.sparta.contracts.account.v1.AccountServiceGrpc;
import com.sparta.contracts.account.v1.FeedbackCategory;
import com.sparta.contracts.account.v1.FeedbackPriority;
import com.sparta.contracts.account.v1.FeedbackSeverity;
import com.sparta.contracts.account.v1.FeedbackType;
import com.sparta.contracts.account.v1.SubmitFeedbackRequest;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.GrpcErrorMapper;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.grpc.CallerContext;
import com.sparta.platform.core.id.Ids;
import com.sparta.platform.testing.AccessTest;
import com.sparta.platform.testing.ApiTest;

import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.stub.MetadataUtils;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * AccountService/SubmitFeedback (GraphQL submitFeedback) on a whole Account with PostgreSQL (ACC-19 AC-1 to AC-6, the
 * field rules, the access tests per role, nothing private logged).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + SubmitFeedbackApiTest.SERVER,
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class SubmitFeedbackApiTest {

    static final String SERVER = "account-submit-feedback-test";
    static final String TITLE = "Upload stops";
    static final String DESCRIPTION = "The upload stops at 90 percent every time.";

    @Container
    @ServiceConnection
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redisContainer = TestRedis.create();

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        registry.add("sparta.account.jwt.key-set-file", TestKeys::keySetFile);
    }

    @Autowired
    JdbcTemplate sql;

    @Autowired
    MeterRegistry meters;

    ManagedChannel channel;
    UUID mia;

    @BeforeEach
    void aCustomer() {
        sql.update("DELETE FROM feedback");
        sql.update("DELETE FROM outbox");
        sql.update("DELETE FROM action_log");
        sql.update("DELETE FROM vendor_invites");
        sql.update("DELETE FROM users");
        mia = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, username, first_name, last_name) "
                + "VALUES (?, 'CUSTOMER', 'ACTIVE', 'mia@example.test', 'mia_lee', 'Mia', 'Lee')", mia);
        channel = InProcessChannelBuilder.forName(SERVER).build();
    }

    @AfterEach
    void disconnect() {
        channel.shutdownNow();
    }

    // ── AC-1: a valid problem is a NEW item with the customer and the time ───────────────────────────

    @Test
    @ApiTest("AccountService/SubmitFeedback")
    @ApiTest("Mutation.submitFeedback")
    @AccessTest(value = "Mutation.submitFeedback", role = "CUSTOMER")
    void ac1_aValidProblemIsStoredNewWithTheCustomerAndTheReplyHasItsId() {
        double created = count("problem", "created");

        String id = asMia().submitFeedback(problem().setTitle("  " + TITLE + " ").setRating(4).build())
                .getFeedbackId();

        Map<String, Object> row = sql.queryForMap("SELECT * FROM feedback WHERE id = ?::uuid", id);
        assertThat(row).containsEntry("customer_id", mia).containsEntry("type", "PROBLEM")
                .containsEntry("category", "UPLOAD").containsEntry("severity", "HIGH").containsEntry("priority", null)
                .containsEntry("title", TITLE).containsEntry("description", DESCRIPTION)
                .containsEntry("rating", 4).containsEntry("status", "NEW");
        assertThat(row.get("created_at")).isNotNull();
        assertThat(count("problem", "created")).isEqualTo(created + 1);
    }

    @Test
    @ApiTest("AccountService/SubmitFeedback")
    void aValidImprovementWithAMultiLineDescriptionAndNoRatingIsStored() {
        String description = "Please add\nchapters to\tlong videos, like a book.";

        String id = asMia().submitFeedback(improvement(FeedbackCategory.CATEGORY_NEW_FEATURE)
                .setDescription(description).build()).getFeedbackId();

        assertThat(sql.queryForMap("SELECT type, category, severity, priority, description, rating FROM feedback "
                + "WHERE id = ?::uuid", id)).containsEntry("type", "IMPROVEMENT")
                .containsEntry("category", "NEW_FEATURE").containsEntry("severity", null)
                .containsEntry("priority", "IMPORTANT").containsEntry("description", description).containsEntry("rating", null);
    }

    // ── AC-2: a 6th within 24 hours is FEEDBACK_LIMIT ────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/SubmitFeedback")
    void ac2_aSixthItemWithin24HoursIsTheLimitAndAnOlderOneDoesNotCount() {
        String old = asMia().submitFeedback(problem().build()).getFeedbackId();
        sql.update("UPDATE feedback SET created_at = now() - interval '25 hours', version = version + 1 "
                + "WHERE id = ?::uuid", old);
        for (int i = 0; i < 5; i++) {
            asMia().submitFeedback(problem().build());
        }
        double limited = count("problem", "limit");
        UUID sixth = Ids.newId();

        SpartaException e = error(() -> asMia().submitFeedback(problem().setIdempotencyKey(sixth.toString()).build()));

        assertThat(e.code()).isEqualTo(ErrorCode.FEEDBACK_LIMIT);
        assertThat(sql.queryForObject("SELECT count(*) FROM feedback", Long.class)).isEqualTo(6);
        assertThat(count("problem", "limit")).isEqualTo(limited + 1);
        // A repeat of the refused one has no row: it is checked again (the spec's edge case).
        assertThat(error(() -> asMia().submitFeedback(problem().setIdempotencyKey(sixth.toString()).build())).code())
                .isEqualTo(ErrorCode.FEEDBACK_LIMIT);
    }

    // ── AC-3: the same idempotencyKey twice → one item, the same id ──────────────────────────────────

    @Test
    @ApiTest("AccountService/SubmitFeedback")
    void ac3_theSameKeyTwiceIsOneItemAndTheSameId() {
        String key = Ids.newId().toString();
        double repeats = count("problem", "repeat");

        String first = asMia().submitFeedback(problem().setIdempotencyKey(key).build()).getFeedbackId();
        String second = asMia().submitFeedback(problem().setIdempotencyKey(key).setTitle("Another title").build())
                .getFeedbackId();

        assertThat(second).isEqualTo(first);
        assertThat(sql.queryForObject("SELECT count(*) FROM feedback", Long.class)).isEqualTo(1);
        assertThat(sql.queryForObject("SELECT title FROM feedback", String.class)).isEqualTo(TITLE);   // the first
        assertThat(count("problem", "repeat")).isEqualTo(repeats + 1);
    }

    @Test
    @ApiTest("AccountService/SubmitFeedback")
    void aRepeatOfAStoredItemStillGivesItsIdAtTheLimit() {
        String key = Ids.newId().toString();
        String first = asMia().submitFeedback(problem().setIdempotencyKey(key).build()).getFeedbackId();
        for (int i = 0; i < 4; i++) {
            asMia().submitFeedback(problem().build());
        }

        assertThat(asMia().submitFeedback(problem().setIdempotencyKey(key).build()).getFeedbackId()).isEqualTo(first);
    }

    // ── AC-4: 6 at the same moment with 0 today → exactly 5 stored ───────────────────────────────────

    @Test
    @ApiTest("AccountService/SubmitFeedback")
    void ac4_sixDifferentItemsAtTheSameMomentStoreExactlyFive() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(6);
        List<CompletableFuture<ErrorCode>> calls = new ArrayList<>();
        try {
            for (int i = 0; i < 6; i++) {
                calls.add(CompletableFuture.supplyAsync(() -> {
                    await(start);
                    try {
                        asMia().submitFeedback(problem().build());
                        return null;
                    } catch (StatusRuntimeException e) {
                        return GrpcErrorMapper.toException(e).code();
                    }
                }, pool));
            }
            start.countDown();
            List<ErrorCode> results = new ArrayList<>();
            for (CompletableFuture<ErrorCode> call : calls) {
                results.add(call.get(30, TimeUnit.SECONDS));
            }

            assertThat(results).filteredOn(code -> code == null).hasSize(5);
            assertThat(results).filteredOn(code -> code != null).containsExactly(ErrorCode.FEEDBACK_LIMIT);
            assertThat(sql.queryForObject("SELECT count(*) FROM feedback", Long.class)).isEqualTo(5);
        } finally {
            pool.shutdownNow();
        }
    }

    // ── AC-5, AC-6 and the other field rules ─────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/SubmitFeedback")
    void ac5_anImprovementWithAProblemCategoryIsFieldInvalidOnCategory() {
        assertField(improvement(FeedbackCategory.CATEGORY_UPLOAD), "category");
        assertField(problem().setCategory(FeedbackCategory.CATEGORY_NEW_FEATURE), "category");
        assertField(problem().setCategory(FeedbackCategory.FEEDBACK_CATEGORY_UNSPECIFIED), "category");
        // PERFORMANCE and OTHER are in both lists (CR-15).
        assertThat(asMia().submitFeedback(improvement(FeedbackCategory.CATEGORY_PERFORMANCE).build())
                .getFeedbackId()).isNotEmpty();
    }

    @Test
    @ApiTest("AccountService/SubmitFeedback")
    void ac6_aProblemWithAPriorityOrAnImprovementWithASeverityIsFieldInvalid() {
        assertField(problem().setPriority(FeedbackPriority.PRIORITY_IMPORTANT), "priority");
        assertField(improvement(FeedbackCategory.CATEGORY_SOCIAL).setSeverity(FeedbackSeverity.SEVERITY_LOW),
                "severity");
        assertField(problem().setSeverity(FeedbackSeverity.FEEDBACK_SEVERITY_UNSPECIFIED), "severity");
        assertField(improvement(FeedbackCategory.CATEGORY_SOCIAL)
                .setPriority(FeedbackPriority.FEEDBACK_PRIORITY_UNSPECIFIED), "priority");
    }

    @Test
    @ApiTest("AccountService/SubmitFeedback")
    void theKeyTypeLengthsLinesAndRatingAreChecked() {
        assertField(problem().setIdempotencyKey(""), "idempotencyKey");
        assertField(problem().setIdempotencyKey("double-click-1"), "idempotencyKey");
        assertField(problem().setType(FeedbackType.FEEDBACK_TYPE_UNSPECIFIED), "type");
        for (String title : new String[] {"Slow", "  Slow  ", "x".repeat(101), "Upload\nstops"}) {
            assertField(problem().setTitle(title), "title");
        }
        for (String description : new String[] {"Too short text.", "x".repeat(2001),
                "Twenty characters\u0000 or more"}) {
            assertField(problem().setDescription(description), "description");
        }
        for (int rating : new int[] {0, 6, -1}) {
            assertField(problem().setRating(rating), "rating");
        }
        assertThat(sql.queryForObject("SELECT count(*) FROM feedback", Long.class)).isZero();
        assertThat(asMia().submitFeedback(problem().setTitle("x".repeat(100)).setDescription("é".repeat(2000))
                .setRating(5).build()).getFeedbackId()).isNotEmpty();   // the edges, counted in characters
    }

    // ── who may call ──────────────────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/SubmitFeedback")
    @AccessTest(value = "Mutation.submitFeedback", role = "VENDOR")
    @AccessTest(value = "Mutation.submitFeedback", role = "SUPER_ADMIN")
    void aVendorOrTheSuperAdminIsForbidden() {
        for (String role : new String[] {"VENDOR", "SUPER_ADMIN"}) {
            assertThat(error(() -> as(mia, role).submitFeedback(problem().build())).code())
                    .isEqualTo(ErrorCode.FORBIDDEN);
        }
        assertThat(sql.queryForObject("SELECT count(*) FROM feedback", Long.class)).isZero();
    }

    @Test
    @ApiTest("AccountService/SubmitFeedback")
    @AccessTest(value = "Mutation.submitFeedback", role = AccessTest.NO_TOKEN)
    void withoutAUserIsUnauthenticated() {
        assertThat(error(() -> AccountServiceGrpc.newBlockingStub(channel).submitFeedback(problem().build())).code())
                .isEqualTo(ErrorCode.UNAUTHENTICATED);
    }

    @Test
    void theSubmitIsLoggedWithoutTheTitleOrTheDescription(CapturedOutput output) {
        String id = asMia().submitFeedback(problem().build()).getFeedbackId();

        assertThat(output.getAll()).contains("feedback.submitted").contains(id).contains(mia.toString())
                .doesNotContain(TITLE).doesNotContain(DESCRIPTION);
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────────

    private static SubmitFeedbackRequest.Builder problem() {
        return SubmitFeedbackRequest.newBuilder().setIdempotencyKey(Ids.newId().toString())
                .setType(FeedbackType.PROBLEM).setCategory(FeedbackCategory.CATEGORY_UPLOAD)
                .setSeverity(FeedbackSeverity.SEVERITY_HIGH).setTitle(TITLE).setDescription(DESCRIPTION);
    }

    private static SubmitFeedbackRequest.Builder improvement(FeedbackCategory category) {
        return SubmitFeedbackRequest.newBuilder().setIdempotencyKey(Ids.newId().toString())
                .setType(FeedbackType.IMPROVEMENT).setCategory(category)
                .setPriority(FeedbackPriority.PRIORITY_IMPORTANT).setTitle("Chapters in videos")
                .setDescription("Long videos would be easier with chapters.");
    }

    private void assertField(SubmitFeedbackRequest.Builder request, String field) {
        SpartaException e = error(() -> asMia().submitFeedback(request.build()));
        assertThat(e.code()).as(field).isEqualTo(ErrorCode.FIELD_INVALID);
        assertThat(e.field()).isEqualTo(field);
    }

    private AccountServiceGrpc.AccountServiceBlockingStub asMia() {
        return as(mia, "CUSTOMER");
    }

    private AccountServiceGrpc.AccountServiceBlockingStub as(UUID userId, String role) {
        Metadata headers = new Metadata();
        headers.put(CallerContext.USER_ID, userId.toString());
        headers.put(CallerContext.USER_ROLE, role);
        return AccountServiceGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
    }

    private static SpartaException error(Runnable call) {
        StatusRuntimeException e = catchThrowableOfType(StatusRuntimeException.class, call::run);
        assertThat(e).as("the call should fail").isNotNull();
        return GrpcErrorMapper.toException(e);
    }

    private double count(String type, String result) {
        var counter = meters.find(FeedbackService.METRIC).tag("type", type).tag("result", result).counter();
        return counter == null ? 0 : counter.count();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
