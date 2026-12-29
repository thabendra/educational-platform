package com.sparta.account;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

import java.time.Duration;

import com.sparta.account.jwt.TestKeys;
import com.sparta.account.admin.AccountAdminProperties;
import com.sparta.account.login.AccountLoginProperties;
import com.sparta.account.feedback.AccountFeedbackProperties;
import com.sparta.account.reset.AccountResetProperties;
import com.sparta.account.session.AccountSessionProperties;
import com.sparta.account.signup.AccountSignupProperties;
import com.sparta.account.vendor.AccountVendorProperties;
import com.sparta.platform.testing.ErrorSchema;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.core.env.Environment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The copied service starts, is ready, and answers errors in the shared format. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true", // stands in for the migration Job
        "spring.grpc.server.port=0",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
class AccountApplicationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    @DynamicPropertySource
    static void signingKeys(DynamicPropertyRegistry registry) {   // ACC-01: Account doesn't start without them
        registry.add("sparta.account.jwt.key-set-file", TestKeys::keySetFile);
    }

    @LocalServerPort
    int port;

    @LocalManagementPort
    int managementPort;

    @Autowired
    AccountSignupProperties signup;

    @Autowired
    AccountSessionProperties sessions;

    @Autowired
    AccountLoginProperties logins;

    @Autowired
    AccountAdminProperties admin;

    @Autowired
    AccountResetProperties resets;

    @Autowired
    Environment environment;

    @Test
    void startsAndIsReady() {
        given().port(managementPort).get("/actuator/health/readiness").then().statusCode(200)
                .body("status", equalTo("UP"));
    }

    @Test
    void unknownPathIsAnErrorInTheSharedFormat() {
        String body = given().port(port).get("/no-such-path").then().statusCode(404)
                .header("Cache-Control", "no-store")
                .body("error.code", equalTo("NOT_FOUND")).extract().asString();
        ErrorSchema.assertValid(body);
    }

    @Test
    void theSignupSettingsAreTheCataloguesDefaults() {   // contracts/config/config-catalogue.yaml, ACC-03
        assertThat(signup.password().minLength()).isEqualTo(8);
        assertThat(signup.password().maxLength()).isEqualTo(128);
        assertThat(signup.password().argon2()).isEqualTo(new AccountSignupProperties.Argon2(19456, 2, 1));
        assertThat(signup.name().maxLength()).isEqualTo(50);
        assertThat(signup.username().pattern()).isEqualTo("^[A-Za-z0-9_]{3,30}$");
        assertThat(signup.code()).isEqualTo(new AccountSignupProperties.Code(6, 600, 60, 5, 5, 5));
        assertThat(signup.signup()).isEqualTo(new AccountSignupProperties.Signup(24, 600));
    }

    @Test
    void theSessionSettingsAreTheCataloguesDefaults() {   // ACC-02: 30 min idle, 30 days Remember me, a 30 s repeat
        assertThat(sessions.session()).isEqualTo(new AccountSessionProperties.Session(1800, 2_592_000, 30));
    }

    @Test
    void theLoginSettingsAreTheCataloguesDefaults() {   // ACC-06: 5 failures in a row lock for 15 minutes
        assertThat(logins.login()).isEqualTo(new AccountLoginProperties.Login(5, 900));
    }

    @Test
    void theResetTokenSettingIsTheCataloguesDefault() {   // ACC-09: a reset token lives 10 minutes
        assertThat(resets.reset()).isEqualTo(new AccountResetProperties.Reset(600));
    }

    @Test
    void theAdminListSettingIsTheCataloguesDefault() {   // ACC-13: pages of 20
        assertThat(admin.adminList()).isEqualTo(new AccountAdminProperties.AdminList(20));
    }

    @Test
    void theSuspensionReasonSettingIsTheCataloguesDefault() {   // ACC-14: reasons of 1 to 500 characters
        assertThat(admin.suspension()).isEqualTo(new AccountAdminProperties.Suspension(500));
    }

    @Autowired
    AccountVendorProperties vendors;

    @Test
    void theVendorSettingsAreTheCataloguesDefaults() {   // ACC-15
        assertThat(vendors.vendorName()).isEqualTo(new AccountVendorProperties.VendorName(2, 50));
        assertThat(vendors.vendorInvite()).isEqualTo(new AccountVendorProperties.VendorInvite(48,
                "https://app.sparta.example/invite"));
    }

    @Autowired
    AccountFeedbackProperties feedback;

    @Test
    void theFeedbackSettingsAreTheCataloguesDefaults() {   // ACC-19
        assertThat(feedback.perDay()).isEqualTo(5);
        assertThat(feedback.title()).isEqualTo(new AccountFeedbackProperties.Range(5, 100));
        assertThat(feedback.description()).isEqualTo(new AccountFeedbackProperties.Range(20, 2000));
        assertThat(feedback.problemCategories()).containsExactly("VIDEO_PLAYBACK", "UPLOAD", "ACCOUNT_LOGIN",
                "CHAT_GROUPS", "DOUBTS_ANSWERS", "NOTIFICATIONS", "SEARCH_HOME", "PERFORMANCE", "OTHER");
        assertThat(feedback.improvementCategories()).containsExactly("NEW_FEATURE", "VIDEOS_LEARNING", "SOCIAL",
                "DESIGN_USABILITY", "PERFORMANCE", "OTHER");
        assertThat(feedback.severities()).containsExactly("LOW", "MEDIUM", "HIGH", "CRITICAL");
        assertThat(feedback.priorities()).containsExactly("NICE_TO_HAVE", "IMPORTANT", "ESSENTIAL");
    }

    @Test
    void gettingARedisConnectionMayTakeTheConnectTimeout() {   // service.redis-connect-timeout-ms
        // Getting the connection may take longer (ACC-03 on kind: the first sign-up after start-up got 503); each
        // command still gives up after 200 ms, through Lettuce's TimeoutOptions (SignupApiTest checks it on Redis).
        assertThat(environment.getProperty("spring.data.redis.timeout", Duration.class)).hasMillis(2000);
        assertThat(environment.getProperty("spring.data.redis.connect-timeout", Duration.class)).hasMillis(2000);
    }
}
