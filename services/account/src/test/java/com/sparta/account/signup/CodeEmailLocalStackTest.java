package com.sparta.account.signup;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.utility.DockerImageName;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ses.SesClient;

/**
 * The code email through a real SES API (LocalStack, as on kind): it arrives with the code; an unverified sender is
 * refused.
 */
@Testcontainers
class CodeEmailLocalStackTest {

    static final String FROM = "no-reply@sparta.test";

    @Container
    static final LocalStackContainer AWS =
            new LocalStackContainer(DockerImageName.parse("localstack/localstack:4.14.0"));

    static SesClient ses;

    @BeforeAll
    static void connect() {
        ses = SesClient.builder().endpointOverride(AWS.getEndpoint()).region(Region.of(AWS.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(AWS.getAccessKey(), AWS.getSecretKey())))
                .build();
        ses.verifyEmailIdentity(v -> v.emailAddress(FROM));   // PLT-02 does this on kind
    }

    @AfterAll
    static void disconnect() {
        ses.close();
    }

    @Test
    void theCodeArrives() throws Exception {
        CodeEmail email = emailFrom(FROM);

        assertThat(email.send("mia@example.test", "042424")).isEmpty();

        String sent = sentTo("mia@example.test");
        assertThat(sent).contains(FROM).contains("Your SPARTA sign-up code").contains("042424")
                .contains("valid for 10 minutes");
    }

    @Test
    void anUnverifiedSenderIsARefusalNotARetry() throws Exception {
        CodeEmail email = emailFrom("nobody@unverified.test");

        assertThat(email.send("tom@example.test", "111111").orElseThrow()).startsWith("SES 400")
                .doesNotContain("tom@example.test");
        assertThat(sentTo("tom@example.test")).isEmpty();
    }

    private static CodeEmail emailFrom(String from) {
        return new CodeEmail(ses, new MockEnvironment().withProperty("sparta.email.from", from),
                TestSignupSettings.defaults(), new SimpleMeterRegistry());
    }

    /** The emails LocalStack's SES sent to an address, as JSON text (its /_aws/ses endpoint lists every one). */
    private static String sentTo(String to) throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            String all = http.send(HttpRequest.newBuilder(AWS.getEndpoint().resolve("/_aws/ses")).build(),
                    HttpResponse.BodyHandlers.ofString()).body();
            StringBuilder mine = new StringBuilder();
            for (String message : all.split("\\{\"Id\"")) {
                if (message.contains(to)) {
                    mine.append(message);
                }
            }
            return mine.toString();
        }
    }
}
