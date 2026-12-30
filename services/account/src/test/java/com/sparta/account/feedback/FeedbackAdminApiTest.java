package com.sparta.account.feedback;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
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
import com.sparta.contracts.account.v1.FeedbackItem;
import com.sparta.contracts.account.v1.FeedbackPriority;
import com.sparta.contracts.account.v1.FeedbackSeverity;
import com.sparta.contracts.account.v1.FeedbackStatus;
import com.sparta.contracts.account.v1.FeedbackType;
import com.sparta.contracts.account.v1.ListFeedbackRequest;
import com.sparta.contracts.account.v1.ListFeedbackResponse;
import com.sparta.contracts.common.v1.IdRequest;
import com.sparta.contracts.common.v1.OffsetPageInfo;
import com.sparta.contracts.common.v1.OffsetPageRequest;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.GrpcErrorMapper;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.grpc.CallerContext;
import com.sparta.platform.core.id.Ids;
import com.sparta.platform.grpc.GrpcRequestIdInterceptor;
import com.sparta.platform.testing.AccessTest;
import com.sparta.platform.testing.ApiTest;

import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.stub.MetadataUtils;

/**
 * ListFeedback, GetFeedback and MarkFeedbackReviewed (GraphQL feedbackItems, feedbackItem, markFeedbackReviewed) on a
 * whole Account with PostgreSQL (ACC-20 AC-1 to AC-3, the filters and the paging, the access tests per role, the log):
 * the real gRPC server with the platform's interceptors and error handler, reached in memory.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + FeedbackAdminApiTest.SERVER,
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class FeedbackAdminApiTest {

    static final String SERVER = "account-feedback-admin-test";
    static final Instant T = Instant.now().truncatedTo(ChronoUnit.MILLIS).minus(Duration.ofDays(3));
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

    ManagedChannel channel;
    final UUID admin = UUID.randomUUID();
    UUID mia;
    UUID leo;

    @BeforeEach
    void twoCustomers() {
        sql.update("DELETE FROM feedback");
        sql.update("DELETE FROM outbox");
        sql.update("DELETE FROM action_log");
        sql.update("DELETE FROM vendor_invites");
        sql.update("DELETE FROM users");
        mia = customer("mia_lee");
        leo = customer("leo_ray");
        channel = InProcessChannelBuilder.forName(SERVER).build();
    }

    @AfterEach
    void disconnect() {
        channel.shutdownNow();
    }

    // ── AC-1: filtered by type PROBLEM and severity HIGH ───────────────────────────────────────────

    @Test
    @ApiTest("AccountService/ListFeedback")
    @ApiTest("Query.feedbackItems")
    @AccessTest(value = "Query.feedbackItems", role = "SUPER_ADMIN")
    void ac1_problemAndHigh_onlyThose_newestFirst() {
        UUID oldHigh = problem(mia, "UPLOAD", "HIGH", "NEW", 30);
        problem(mia, "UPLOAD", "LOW", "NEW", 20);
        UUID newHigh = problem(leo, "VIDEO_PLAYBACK", "HIGH", "REVIEWED", 10);
        improvement(leo, "NEW_FEATURE", "IMPORTANT", "NEW", 5);

        ListFeedbackResponse page = asAdmin().listFeedback(ListFeedbackRequest.newBuilder()
                .setType(FeedbackType.PROBLEM).setSeverity(FeedbackSeverity.SEVERITY_HIGH).build());

        assertThat(page.getItemsList()).extracting(FeedbackItem::getId)
                .containsExactly(newHigh.toString(), oldHigh.toString());
        assertThat(page.getPageInfo()).isEqualTo(OffsetPageInfo.newBuilder().setPage(1).setPageSize(20)
                .setTotalItems(2).setTotalPages(1).build());
    }

    @Test
    @ApiTest("AccountService/ListFeedback")
    void aSeverityWithTypeImprovementIsAnEmptyPageNotAnError() {
        improvement(mia, "NEW_FEATURE", "IMPORTANT", "NEW", 5);

        ListFeedbackResponse page = asAdmin().listFeedback(ListFeedbackRequest.newBuilder()
                .setType(FeedbackType.IMPROVEMENT).setSeverity(FeedbackSeverity.SEVERITY_HIGH).build());

        assertThat(page.getItemsList()).isEmpty();
        assertThat(page.getPageInfo().getTotalItems()).isZero();
        assertThat(page.getPageInfo().getTotalPages()).isZero();
    }

    @Test
    @ApiTest("AccountService/ListFeedback")
    void eachFilterAlone_andNoFilterIsEveryItem() {
        UUID upload = problem(mia, "UPLOAD", "LOW", "NEW", 40);
        UUID playback = problem(mia, "VIDEO_PLAYBACK", "CRITICAL", "REVIEWED", 30);
        UUID feature = improvement(leo, "NEW_FEATURE", "ESSENTIAL", "NEW", 20);
        UUID social = improvement(leo, "SOCIAL", "NICE_TO_HAVE", "REVIEWED", 10);

        assertThat(ids(ListFeedbackRequest.getDefaultInstance())).containsExactly(social, feature, playback, upload);
        assertThat(ids(ListFeedbackRequest.newBuilder().setType(FeedbackType.IMPROVEMENT).build()))
                .containsExactly(social, feature);
        assertThat(ids(ListFeedbackRequest.newBuilder().setCategory(FeedbackCategory.CATEGORY_UPLOAD).build()))
                .containsExactly(upload);
        assertThat(ids(ListFeedbackRequest.newBuilder().setSeverity(FeedbackSeverity.SEVERITY_CRITICAL).build()))
                .containsExactly(playback);
        assertThat(ids(ListFeedbackRequest.newBuilder().setPriority(FeedbackPriority.PRIORITY_ESSENTIAL).build()))
                .containsExactly(feature);
        assertThat(ids(ListFeedbackRequest.newBuilder().setStatus(FeedbackStatus.REVIEWED).build()))
                .containsExactly(social, playback);
        assertThat(ids(ListFeedbackRequest.newBuilder().setType(FeedbackType.PROBLEM)
                .setCategory(FeedbackCategory.CATEGORY_NEW_FEATURE).build())).isEmpty();
    }

    @Test
    @ApiTest("AccountService/ListFeedback")
    void theSameTimeIsOrderedByIdNewestFirst() {
        UUID first = problem(mia, "UPLOAD", "LOW", "NEW", 10);
        UUID second = problem(mia, "UPLOAD", "LOW", "NEW", 10);   // UUIDv7: the later id is the greater

        assertThat(ids(ListFeedbackRequest.getDefaultInstance())).containsExactly(second, first);
    }

    @Test
    @ApiTest("AccountService/ListFeedback")
    void unsetPagingIsPageOneOfTheSetting_aSizeAbove100Is100_aPagePastTheLastIsEmpty() {
        for (int i = 0; i < 25; i++) {
            problem(i % 2 == 0 ? mia : leo, "UPLOAD", "LOW", "NEW", 100 - i);
        }

        ListFeedbackResponse unset = asAdmin().listFeedback(ListFeedbackRequest.getDefaultInstance());
        ListFeedbackResponse page2 = asAdmin().listFeedback(paged(2, 10));
        ListFeedbackResponse big = asAdmin().listFeedback(paged(1, 500));
        ListFeedbackResponse past = asAdmin().listFeedback(paged(9, 10));

        assertThat(unset.getItemsCount()).isEqualTo(20);
        assertThat(unset.getPageInfo()).isEqualTo(OffsetPageInfo.newBuilder().setPage(1).setPageSize(20)
                .setTotalItems(25).setTotalPages(2).build());
        assertThat(page2.getItemsCount()).isEqualTo(10);
        assertThat(page2.getItems(0).getId()).isEqualTo(unset.getItems(10).getId());
        assertThat(big.getPageInfo().getPageSize()).isEqualTo(100);
        assertThat(big.getItemsCount()).isEqualTo(25);
        assertThat(past.getItemsList()).isEmpty();
        assertThat(past.getPageInfo().getTotalItems()).isEqualTo(25);
    }

    @Test
    @ApiTest("AccountService/ListFeedback")
    void aWrongPageOrAValueOfNoContractIsFieldInvalidNamingIt() {
        assertField(paged(-1, 10), "page");
        assertField(paged(1, -5), "pageSize");
        assertField(ListFeedbackRequest.newBuilder().setTypeValue(99).build(), "type");
        assertField(ListFeedbackRequest.newBuilder().setCategoryValue(99).build(), "category");
        assertField(ListFeedbackRequest.newBuilder().setSeverityValue(99).build(), "severity");
        assertField(ListFeedbackRequest.newBuilder().setPriorityValue(99).build(), "priority");
        assertField(ListFeedbackRequest.newBuilder().setStatusValue(99).build(), "status");
    }

    // ── AC-2: an item opened shows every field and the customer's username ─────────────────────────────

    @Test
    @ApiTest("AccountService/GetFeedback")
    @ApiTest("Query.feedbackItem")
    @AccessTest(value = "Query.feedbackItem", role = "SUPER_ADMIN")
    void ac2_aProblemOpened_everyFieldAndTheUsername() {
        UUID id = problem(mia, "UPLOAD", "HIGH", "NEW", 30);
        sql.update("UPDATE feedback SET rating = 4, version = version + 1 WHERE id = ?", id);

        FeedbackItem item = asAdmin().getFeedback(id(id));

        assertThat(item).isEqualTo(FeedbackItem.newBuilder().setId(id.toString()).setCustomerUsername("mia_lee")
                .setType(FeedbackType.PROBLEM).setCategory(FeedbackCategory.CATEGORY_UPLOAD)
                .setSeverity(FeedbackSeverity.SEVERITY_HIGH).setTitle(TITLE).setDescription(DESCRIPTION)
                .setRating(4).setStatus(FeedbackStatus.NEW)
                .setCreatedAt(com.google.protobuf.Timestamp.newBuilder()
                        .setSeconds(T.minus(Duration.ofMinutes(30)).getEpochSecond()).setNanos(T.getNano()))
                .build());
    }

    @Test
    @ApiTest("AccountService/GetFeedback")
    void anImprovementHasItsPriority_noSeverity_andNoRatingWhenNoneWasGiven() {
        UUID id = improvement(leo, "DESIGN_USABILITY", "NICE_TO_HAVE", "REVIEWED", 5);

        FeedbackItem item = asAdmin().getFeedback(id(id));

        assertThat(item.getCustomerUsername()).isEqualTo("leo_ray");
        assertThat(item.getCategory()).isEqualTo(FeedbackCategory.CATEGORY_DESIGN_USABILITY);
        assertThat(item.getPriority()).isEqualTo(FeedbackPriority.PRIORITY_NICE_TO_HAVE);
        assertThat(item.getSeverity()).isEqualTo(FeedbackSeverity.FEEDBACK_SEVERITY_UNSPECIFIED);
        assertThat(item.hasRating()).isFalse();
        assertThat(item.getStatus()).isEqualTo(FeedbackStatus.REVIEWED);
    }

    @Test
    @ApiTest("AccountService/GetFeedback")
    void anUnknownIdOrNoUuidIsNotFound() {
        assertThat(error(() -> asAdmin().getFeedback(id(Ids.newId()))).code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(error(() -> asAdmin().getFeedback(IdRequest.newBuilder().setId("not-a-uuid").build())).code())
                .isEqualTo(ErrorCode.NOT_FOUND);
    }

    // ── AC-3: 3 NEW, one marked Reviewed twice, the New count is 2 ─────────────────────────────────────

    @Test
    @ApiTest("AccountService/MarkFeedbackReviewed")
    @ApiTest("Mutation.markFeedbackReviewed")
    @AccessTest(value = "Mutation.markFeedbackReviewed", role = "SUPER_ADMIN")
    void ac3_threeNew_oneMarkedTwice_theNewCountIs2_theRepeatChangesNothing() {
        UUID id = problem(mia, "UPLOAD", "HIGH", "NEW", 30);
        problem(mia, "UPLOAD", "LOW", "NEW", 20);
        improvement(leo, "SOCIAL", "IMPORTANT", "NEW", 10);

        FeedbackItem first = asAdmin().markFeedbackReviewed(id(id));
        Timestamp reviewedAt = reviewedAt(id);
        FeedbackItem again = asAdmin().markFeedbackReviewed(id(id));

        assertThat(first.getStatus()).isEqualTo(FeedbackStatus.REVIEWED);
        assertThat(again).isEqualTo(first);
        assertThat(reviewedAt).isNotNull();
        assertThat(reviewedAt(id)).isEqualTo(reviewedAt);
        assertThat(sql.queryForObject("SELECT version FROM feedback WHERE id = ?", Long.class, id)).isEqualTo(1L);
        assertThat(asAdmin().listFeedback(ListFeedbackRequest.newBuilder().setStatus(FeedbackStatus.NEW).build())
                .getPageInfo().getTotalItems()).isEqualTo(2);
    }

    @Test
    @ApiTest("AccountService/MarkFeedbackReviewed")
    void markingAnUnknownIdOrNoUuidIsNotFound() {
        assertThat(error(() -> asAdmin().markFeedbackReviewed(id(Ids.newId()))).code())
                .isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(error(() -> asAdmin().markFeedbackReviewed(IdRequest.newBuilder().setId("x").build())).code())
                .isEqualTo(ErrorCode.NOT_FOUND);
    }

    @Test
    @ApiTest("AccountService/MarkFeedbackReviewed")
    void twoAdminsMarkingTheSameItemAtOnce_bothSeeReviewed_itChangesOnce(CapturedOutput output) throws Exception {
        UUID id = problem(mia, "UPLOAD", "HIGH", "NEW", 30);
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            List<CompletableFuture<FeedbackItem>> calls = List.of(
                    CompletableFuture.supplyAsync(() -> {
                        await(start);
                        return asAdmin().markFeedbackReviewed(id(id));
                    }, pool),
                    CompletableFuture.supplyAsync(() -> {
                        await(start);
                        return asAdmin().markFeedbackReviewed(id(id));
                    }, pool));
            start.countDown();
            for (CompletableFuture<FeedbackItem> call : calls) {
                assertThat(call.get(10, TimeUnit.SECONDS).getStatus()).isEqualTo(FeedbackStatus.REVIEWED);
            }
        }
        assertThat(sql.queryForObject("SELECT version FROM feedback WHERE id = ?", Long.class, id)).isEqualTo(1L);
        assertThat(reviewedLines(output)).isEqualTo(1);
    }

    @Test
    void theReviewIsLoggedOnceWithTheItemTheAdminAndTheRequest_neverTheText(CapturedOutput output) {
        UUID id = problem(mia, "UPLOAD", "HIGH", "NEW", 30);
        String requestId = Ids.newId().toString();

        asAdmin(requestId).markFeedbackReviewed(id(id));
        asAdmin().markFeedbackReviewed(id(id));   // a repeat: no change, no log

        String logs = output.getAll();
        assertThat(logs).contains("feedback.reviewed").contains(id.toString()).contains(admin.toString())
                .contains(requestId).doesNotContain(TITLE).doesNotContain(DESCRIPTION);
        assertThat(reviewedLines(output)).isEqualTo(1);
    }

    // ── Access: the Super Admin only ─────────────────────────────────────────────────────────────────

    @Test
    @AccessTest(value = "Query.feedbackItems", role = "CUSTOMER")
    @AccessTest(value = "Query.feedbackItems", role = "VENDOR")
    @AccessTest(value = "Query.feedbackItem", role = "CUSTOMER")
    @AccessTest(value = "Query.feedbackItem", role = "VENDOR")
    @AccessTest(value = "Mutation.markFeedbackReviewed", role = "CUSTOMER")
    @AccessTest(value = "Mutation.markFeedbackReviewed", role = "VENDOR")
    void aCustomerOrAVendorIsForbidden_andNothingChanges() {
        UUID id = problem(mia, "UPLOAD", "HIGH", "NEW", 30);
        for (String role : List.of("CUSTOMER", "VENDOR")) {
            AccountServiceGrpc.AccountServiceBlockingStub caller = as(mia, role, null);
            assertThat(error(() -> caller.listFeedback(ListFeedbackRequest.getDefaultInstance())).code())
                    .as(role).isEqualTo(ErrorCode.FORBIDDEN);
            assertThat(error(() -> caller.getFeedback(id(id))).code()).as(role).isEqualTo(ErrorCode.FORBIDDEN);
            assertThat(error(() -> caller.markFeedbackReviewed(id(id))).code()).as(role)
                    .isEqualTo(ErrorCode.FORBIDDEN);
        }
        assertThat(sql.queryForObject("SELECT status FROM feedback WHERE id = ?", String.class, id)).isEqualTo("NEW");
    }

    @Test
    @AccessTest(value = "Query.feedbackItems", role = AccessTest.NO_TOKEN)
    @AccessTest(value = "Query.feedbackItem", role = AccessTest.NO_TOKEN)
    @AccessTest(value = "Mutation.markFeedbackReviewed", role = AccessTest.NO_TOKEN)
    void noUserIsUnauthenticated() {
        UUID id = problem(mia, "UPLOAD", "HIGH", "NEW", 30);
        var anonymous = AccountServiceGrpc.newBlockingStub(channel);
        assertThat(error(() -> anonymous.listFeedback(ListFeedbackRequest.getDefaultInstance())).code())
                .isEqualTo(ErrorCode.UNAUTHENTICATED);
        assertThat(error(() -> anonymous.getFeedback(id(id))).code()).isEqualTo(ErrorCode.UNAUTHENTICATED);
        assertThat(error(() -> anonymous.markFeedbackReviewed(id(id))).code()).isEqualTo(ErrorCode.UNAUTHENTICATED);
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────────

    private UUID customer(String username) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, username, first_name, last_name) "
                + "VALUES (?, 'CUSTOMER', 'ACTIVE', ?, ?, 'First', 'Last')", id, username + "@example.test", username);
        return id;
    }

    /** A problem sent minutesBefore minutes before T. */
    private UUID problem(UUID customer, String category, String severity, String status, int minutesBefore) {
        return feedback(customer, "PROBLEM", category, severity, null, status, minutesBefore);
    }

    private UUID improvement(UUID customer, String category, String priority, String status, int minutesBefore) {
        return feedback(customer, "IMPROVEMENT", category, null, priority, status, minutesBefore);
    }

    private UUID feedback(UUID customer, String type, String category, String severity, String priority,
            String status, int minutesBefore) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO feedback (id, customer_id, client_request_id, type, category, severity, priority, "
                + "title, description, status, reviewed_at, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, customer, Ids.newId(), type, category, severity, priority, TITLE, DESCRIPTION, status,
                "REVIEWED".equals(status) ? Timestamp.from(T) : null,
                Timestamp.from(T.minus(Duration.ofMinutes(minutesBefore))));
        return id;
    }

    private static long reviewedLines(CapturedOutput output) {
        return output.getAll().lines().filter(line -> line.contains("feedback.reviewed")).count();
    }

    private Timestamp reviewedAt(UUID id) {
        return sql.queryForObject("SELECT reviewed_at FROM feedback WHERE id = ?", Timestamp.class, id);
    }

    private List<UUID> ids(ListFeedbackRequest request) {
        return asAdmin().listFeedback(request).getItemsList().stream().map(item -> UUID.fromString(item.getId()))
                .toList();
    }

    private static ListFeedbackRequest paged(int page, int pageSize) {
        return ListFeedbackRequest.newBuilder()
                .setPage(OffsetPageRequest.newBuilder().setPage(page).setPageSize(pageSize)).build();
    }

    private static IdRequest id(UUID id) {
        return IdRequest.newBuilder().setId(id.toString()).build();
    }

    private void assertField(ListFeedbackRequest request, String field) {
        SpartaException e = error(() -> asAdmin().listFeedback(request));
        assertThat(e.code()).as(field).isEqualTo(ErrorCode.FIELD_INVALID);
        assertThat(e.field()).isEqualTo(field);
    }

    private AccountServiceGrpc.AccountServiceBlockingStub asAdmin() {
        return as(admin, "SUPER_ADMIN", null);
    }

    private AccountServiceGrpc.AccountServiceBlockingStub asAdmin(String requestId) {
        return as(admin, "SUPER_ADMIN", requestId);
    }

    private AccountServiceGrpc.AccountServiceBlockingStub as(UUID userId, String role, String requestId) {
        Metadata headers = new Metadata();
        headers.put(CallerContext.USER_ID, userId.toString());
        headers.put(CallerContext.USER_ROLE, role);
        if (requestId != null) {
            headers.put(GrpcRequestIdInterceptor.KEY, requestId);
        }
        return AccountServiceGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
    }

    private static SpartaException error(Runnable call) {
        StatusRuntimeException e = catchThrowableOfType(StatusRuntimeException.class, call::run);
        assertThat(e).as("the call should fail").isNotNull();
        return GrpcErrorMapper.toException(e);
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
