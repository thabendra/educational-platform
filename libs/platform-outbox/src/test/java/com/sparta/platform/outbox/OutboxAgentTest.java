package com.sparta.platform.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import com.sparta.platform.testing.OtelCollector;
import com.sparta.platform.testing.OtelCollector.Item;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.MessageSystemAttributeName;

/**
 * PLT-08 AC-10 with the real OpenTelemetry Java agent, whose AWS SDK instrumentation could add its own trace attribute
 * to SQS messages: an event sent by the outbox carries exactly one traceparent, and it is the relay's publish span's
 * (otel-agent.properties turns the agent's messaging propagation off). Runs in `agentTest`.
 */
@Tag("agent")
@SpringBootTest(classes = OutboxAgentTest.Service.class, webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
                "spring.application.name=account",
                "spring.flyway.enabled=true",
                "spring.grpc.server.port=0",
                "sparta.aws.account-id=000000000000",
                "sparta.email.from=no-reply@sparta.test",
        })
@Testcontainers
class OutboxAgentTest {

    private static final String QUEUE = "sparta-jobs";

    @Container
    static final OtelCollector COLLECTOR = new OtelCollector();

    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("account").withUsername("account_app").withPassword("test-only-password");

    @Container
    static final LocalStackContainer AWS = new LocalStackContainer(DockerImageName.parse("localstack/localstack:4.14.0"));

    static SqsClient sqs;
    static String queueUrl;

    /** A sending service: everything from auto-configuration; the agent provides OpenTelemetry. */
    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class Service {
    }

    @DynamicPropertySource
    static void connections(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", DB::getJdbcUrl);
        registry.add("spring.datasource.username", DB::getUsername);
        registry.add("spring.datasource.password", DB::getPassword);
        registry.add("spring.cloud.aws.endpoint", () -> AWS.getEndpoint().toString());
        registry.add("spring.cloud.aws.region.static", AWS::getRegion);
        registry.add("spring.cloud.aws.credentials.access-key", AWS::getAccessKey);
        registry.add("spring.cloud.aws.credentials.secret-key", AWS::getSecretKey);
    }

    @BeforeAll
    static void createQueue() {
        sqs = SqsClient.builder().endpointOverride(AWS.getEndpoint()).region(Region.of(AWS.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(AWS.getAccessKey(), AWS.getSecretKey()))).build();
        queueUrl = sqs.createQueue(q -> q.queueName(QUEUE)).queueUrl();
    }

    @AfterAll
    static void close() {
        sqs.close();
    }

    @Autowired
    Outbox outbox;

    @Autowired
    TransactionTemplate transaction;

    @Test
    void anOutboxMessageCarriesExactlyOneTraceparentTheRelays() throws Exception {                     // AC-10
        Span request = GlobalOpenTelemetry.getTracer("test").spanBuilder("POST /test").startSpan();
        UUID eventId;
        try (var _ = request.makeCurrent()) {
            eventId = transaction.execute(status -> outbox.add("queue:" + QUEUE, "test.happened", 1,
                    UUID.randomUUID(), 0, Map.of("note", "x")));
        } finally {
            request.end();
        }

        Message message = receive(eventId, Duration.ofSeconds(10));
        assertThat(message.messageAttributes().keySet().stream().filter(k -> k.equalsIgnoreCase("traceparent")))
                .hasSize(1);
        // Note: the agent's AWS SDK instrumentation sends X-Amzn-Trace-Id on every AWS call, which SQS keeps as the
        // system attribute AWSTraceHeader. It is not a message attribute; listeners read only traceparent (PLT-05).
        String traceparent = message.messageAttributes().get("traceparent").stringValue();

        // It names the relay's publish span (a child of the request), not a span the agent made for the SQS call.
        Item publish = COLLECTOR.await(COLLECTOR::spans,
                s -> s.name().equals("publish " + QUEUE) && eventId.toString().equals(
                        s.attributes().get("messaging.message.id")), "publish span");
        assertThat(publish.traceId()).isEqualTo(request.getSpanContext().getTraceId());
        // Flags: 01 sampled, plus 02 (random trace id, W3C level 2) when the agent's SDK sets it.
        assertThat(traceparent).matches("00-" + publish.traceId() + "-" + publish.spanId() + "-0[13]");
    }

    private static Message receive(UUID eventId, Duration within) throws InterruptedException {
        long end = System.nanoTime() + within.toNanos();
        while (System.nanoTime() < end) {
            for (Message m : sqs.receiveMessage(r -> r.queueUrl(queueUrl).maxNumberOfMessages(10).waitTimeSeconds(1)
                    .messageAttributeNames("All").messageSystemAttributeNames(MessageSystemAttributeName.ALL))
                    .messages()) {
                var id = m.messageAttributes().get("eventId");
                if (id != null && id.stringValue().equals(eventId.toString())) {
                    return m;
                }
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Event " + eventId + " did not arrive within " + within);
    }
}
