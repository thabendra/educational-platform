package com.sparta.engagement.people;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.contracts.engagement.v1.EngagementServiceGrpc;
import com.sparta.contracts.engagement.v1.FindPeopleRequest;
import com.sparta.contracts.engagement.v1.PersonResult;
import com.sparta.contracts.engagement.v1.Relation;
import com.sparta.engagement.TestAws;
import com.sparta.engagement.TestSync;
import com.sparta.platform.core.grpc.CallerContext;
import com.sparta.platform.core.id.Ids;

import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.stub.MetadataUtils;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * gRPC EngagementService/FindPeople (ENG-02 AC-1 to AC-5) on a whole Engagement with real PostgreSQL: who can be
 * found, the order and the cap, my relation to each, wildcards, the callers, and the trigram indexes in the plan.
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + FindPeopleTest.SERVER,
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@Import(TestSync.class)
class FindPeopleTest {

    static final String SERVER = "engagement-people-test";

    @Container
    @ServiceConnection
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    @Container
    static LocalStackContainer aws = TestAws.create();

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        TestAws.settings(registry, aws);
    }

    @Autowired
    JdbcTemplate sql;

    @Autowired
    MeterRegistry meters;

    ManagedChannel channel;
    UUID zoe;

    @BeforeEach
    void open() {
        channel = InProcessChannelBuilder.forName(SERVER).build();
        sql.update("DELETE FROM friend_pairs");
        sql.update("DELETE FROM user_copy");
        zoe = person("CUSTOMER", "ACTIVE", "zoe", "Zoe", "Park");
    }

    @AfterEach
    void close() {
        channel.shutdownNow();
    }

    @Test
    void ac1_onlyActiveCustomersByUsernameOrName() {
        UUID john = person("CUSTOMER", "ACTIVE", "john_s", "John", "Smith");
        UUID johanna = person("CUSTOMER", "ACTIVE", "jo99", "Johanna", null);
        UUID vendor = person("VENDOR", "ACTIVE", null, null, null);
        sql.update("UPDATE user_copy SET vendor_name = 'Johnny''s Channel' WHERE user_id = ?", vendor);
        person("SUPER_ADMIN", "ACTIVE", "johan_admin", "Johan", "Admin");
        person("CUSTOMER", "SUSPENDED", "johnson", "Jim", "Johnson");
        person("CUSTOMER", "DELETED", "johnny_gone", "Johnny", "Gone");

        assertThat(ids(find(zoe, "joh"))).containsExactlyInAnyOrder(john, johanna);
        assertThat(ids(find(zoe, "JOH"))).containsExactlyInAnyOrder(john, johanna);   // capitals ignored
        assertThat(ids(find(zoe, "john smith"))).containsExactly(john);                 // the full name
        assertThat(ids(find(zoe, "  john   smith "))).containsExactly(john);            // spaces made one (D213 a)
        assertThat(find(zoe, "nobody")).isEmpty();
    }

    @Test
    void ac1_theCardIsPublicDataOnly() {
        UUID john = person("CUSTOMER", "ACTIVE", "john_s", "John", "Smith");

        PersonResult result = find(zoe, "john").get(0);

        assertThat(result.getPerson().getId()).isEqualTo(john.toString());
        assertThat(result.getPerson().getUsername()).isEqualTo("john_s");
        assertThat(result.getPerson().getFirstName()).isEqualTo("John");
        assertThat(result.getPerson().getLastName()).isEqualTo("Smith");
        assertThat(result.getRelation()).isEqualTo(Relation.NONE);
    }

    @Test
    void ac2_theSearcherIsNeverFound() {
        UUID john = person("CUSTOMER", "ACTIVE", "john_s", "John", "Smith");
        UUID johnny = person("CUSTOMER", "ACTIVE", "johnny", "Johnny", "Bell");

        assertThat(ids(find(john, "john"))).containsExactly(johnny);
    }

    @Test
    void ac3_tooShortOrTooLongIsFieldInvalid() {
        assertThat(refused(zoe, "CUSTOMER", "jo")).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(zoe, "CUSTOMER", "   ")).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(zoe, "CUSTOMER", "x".repeat(51))).isEqualTo(Status.Code.INVALID_ARGUMENT);
    }

    @Test
    void ac4_myRelationToEachResult() {
        UUID friend = person("CUSTOMER", "ACTIVE", "sam_friend", "Sam", "One");
        UUID sent = person("CUSTOMER", "ACTIVE", "sam_sent", "Sam", "Two");
        UUID received = person("CUSTOMER", "ACTIVE", "sam_received", "Sam", "Three");
        UUID declinedByMe = person("CUSTOMER", "ACTIVE", "sam_declined", "Sam", "Four");
        UUID stranger = person("CUSTOMER", "ACTIVE", "sam_stranger", "Sam", "Five");
        pair(friend, friend, "FRIENDS");
        pair(sent, zoe, "PENDING");
        pair(received, received, "PENDING");
        pair(declinedByMe, declinedByMe, "DECLINED");

        List<PersonResult> found = find(zoe, "sam_");

        assertThat(found).hasSize(5);
        assertThat(relationOf(found, friend)).isEqualTo(Relation.FRIENDS);
        assertThat(relationOf(found, sent)).isEqualTo(Relation.REQUEST_SENT);
        assertThat(relationOf(found, received)).isEqualTo(Relation.REQUEST_RECEIVED);
        assertThat(relationOf(found, declinedByMe)).isEqualTo(Relation.NONE);
        assertThat(relationOf(found, stranger)).isEqualTo(Relation.NONE);
    }

    @Test
    void ac5_wildcardsMatchThemselves() {
        UUID literal = person("CUSTOMER", "ACTIVE", "j%n_fan", "Jay", "Fan");
        person("CUSTOMER", "ACTIVE", "john", "John", "Plain");
        UUID underscore = person("CUSTOMER", "ACTIVE", "a_b_c", "Abc", "Lit");
        person("CUSTOMER", "ACTIVE", "axbxc", "Axb", "Other");

        assertThat(ids(find(zoe, "j%n"))).containsExactly(literal);
        assertThat(ids(find(zoe, "a_b"))).containsExactly(underscore);
    }

    @Test
    void exactThenStartingWithThenTheRest() {
        UUID contains = person("CUSTOMER", "ACTIVE", "joanne", "Jo", "Anne");
        UUID exact = person("CUSTOMER", "ACTIVE", "ann", "Ann", "Exact");
        UUID prefix = person("CUSTOMER", "ACTIVE", "anna_b", "Anna", "Bee");
        UUID byName = person("CUSTOMER", "ACTIVE", "lee77", "Ann", "Lee");

        List<UUID> found = ids(find(zoe, "Ann"));

        assertThat(found.get(0)).isEqualTo(exact);
        assertThat(found.get(1)).isEqualTo(prefix);
        assertThat(found.subList(2, 4)).containsExactlyInAnyOrder(contains, byName);
    }

    @Test
    void atMostTwentyThenUsernameAToZ() {
        for (int i = 24; i >= 0; i--) {
            person("CUSTOMER", "ACTIVE", String.format("user_xyz_%02d", i), "Many", "Alike");
        }

        List<PersonResult> found = find(zoe, "xyz");

        assertThat(found).hasSize(20);
        assertThat(found).extracting(r -> r.getPerson().getUsername())
                .containsExactlyElementsOf(java.util.stream.IntStream.range(0, 20)
                        .mapToObj(i -> String.format("user_xyz_%02d", i)).toList());
    }

    @Test
    void onlyACustomerMaySearchAndEachSearchIsTimed() {
        double before = timed();

        find(zoe, "zoe");

        assertThat(timed()).isEqualTo(before + 1);
        assertThat(refused(zoe, "VENDOR", "john")).isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(refused(zoe, "SUPER_ADMIN", "john")).isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(refused(null, null, "john")).isEqualTo(Status.Code.UNAUTHENTICATED);
    }

    @Test
    void theSearchUsesTheTrigramIndexes() {
        String plan = sql.execute((ConnectionCallback<String>) con -> {
            try (Statement off = con.createStatement()) {
                off.execute("SET enable_seqscan = off");   // a tiny table would be scanned; the plan is what counts
            }
            try (PreparedStatement explain = con.prepareStatement("EXPLAIN " + PeopleSearch.SEARCH)) {
                Object[] args = {zoe, zoe, zoe, "%joh%", "%joh%", "joh", "joh%", "joh", "joh", 20};
                for (int i = 0; i < args.length; i++) {
                    explain.setObject(i + 1, args[i]);
                }
                StringBuilder lines = new StringBuilder();
                try (ResultSet rs = explain.executeQuery()) {
                    while (rs.next()) {
                        lines.append(rs.getString(1)).append('\n');
                    }
                }
                return lines.toString();
            } finally {
                try (Statement on = con.createStatement()) {
                    on.execute("RESET enable_seqscan");
                }
            }
        });

        assertThat(plan).contains("user_copy_username_trgm_idx").contains("user_copy_fullname_trgm_idx");
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    UUID person(String role, String status, String username, String first, String last) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO user_copy (user_id, role, username, first_name, last_name, version, status,"
                + " status_version) VALUES (?, ?, ?, ?, ?, 1, ?, 1)", id, role, username, first, last, status);
        return id;
    }

    /** The pair of zoe and {@code other}, asked by {@code requester}. */
    void pair(UUID other, UUID requester, String status) {
        sql.update("INSERT INTO friend_pairs (id, user_lo, user_hi, requester_id, status, declined_at, friends_since)"
                + " VALUES (?, least(?::uuid, ?::uuid), greatest(?::uuid, ?::uuid), ?, ?,"
                + " CASE WHEN ? = 'DECLINED' THEN now() END, CASE WHEN ? = 'FRIENDS' THEN now() END)",
                Ids.newId(), zoe, other, zoe, other, requester, status, status, status);
    }

    EngagementServiceGrpc.EngagementServiceBlockingStub stub(UUID user, String role) {
        EngagementServiceGrpc.EngagementServiceBlockingStub stub = EngagementServiceGrpc.newBlockingStub(channel);
        if (user == null) {
            return stub;
        }
        Metadata headers = new Metadata();
        headers.put(CallerContext.USER_ID, user.toString());
        headers.put(CallerContext.USER_ROLE, role);
        return stub.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
    }

    List<PersonResult> find(UUID user, String text) {
        return stub(user, "CUSTOMER").findPeople(FindPeopleRequest.newBuilder().setText(text).build()).getItemsList();
    }

    Status.Code refused(UUID user, String role, String text) {
        return catchThrowableOfType(StatusRuntimeException.class, () -> stub(user, role)
                .findPeople(FindPeopleRequest.newBuilder().setText(text).build())).getStatus().getCode();
    }

    static List<UUID> ids(List<PersonResult> found) {
        return found.stream().map(r -> UUID.fromString(r.getPerson().getId())).toList();
    }

    static Relation relationOf(List<PersonResult> found, UUID person) {
        return found.stream().filter(r -> r.getPerson().getId().equals(person.toString())).findFirst().orElseThrow()
                .getRelation();
    }

    double timed() {
        var timer = meters.find("engagement.find.people").timer();
        return timer == null ? 0 : timer.count();
    }
}
