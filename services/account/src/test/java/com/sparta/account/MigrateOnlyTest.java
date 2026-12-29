package com.sparta.account;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import com.sparta.account.admin.AccountListQueries;
import com.sparta.account.admin.AccountStatusService;
import com.sparta.account.admin.ActionLog;
import com.sparta.account.admin.AdminListService;
import com.sparta.account.jwt.JwksController;
import com.sparta.account.jwt.KeySetLoader;
import com.sparta.account.jwt.TokenIssuer;
import com.sparta.account.login.LoginController;
import com.sparta.account.login.LoginService;
import com.sparta.account.login.LoginStore;
import com.sparta.account.logout.LogoutController;
import com.sparta.account.logout.LogoutService;
import com.sparta.account.password.PasswordChangeService;
import com.sparta.account.password.PasswordChanger;
import com.sparta.account.profile.AccountGrpcService;
import com.sparta.account.profile.ProfileService;
import com.sparta.account.signup.AccountCreator;
import com.sparta.account.signup.CodeEmail;
import com.sparta.account.signup.SignupController;
import com.sparta.account.signup.ResendService;
import com.sparta.account.signup.SignupService;
import com.sparta.account.session.RefreshController;
import com.sparta.account.session.SessionGauge;
import com.sparta.account.session.SessionService;
import com.sparta.account.session.SessionStore;
import com.sparta.account.reset.ResetController;
import com.sparta.account.reset.ResetService;
import com.sparta.account.reset.ResetStore;
import com.sparta.account.reset.ResetCompleteService;
import com.sparta.account.reset.ResetVerifyService;
import com.sparta.account.signup.SignupStore;
import com.sparta.account.signup.VerifyService;
import com.sparta.account.vendor.InviteController;
import com.sparta.account.feedback.FeedbackService;
import com.sparta.account.feedback.FeedbackStore;
import com.sparta.account.vendor.InviteService;
import com.sparta.account.vendor.VendorInvites;
import com.sparta.account.vendor.VendorService;
import com.sparta.account.video.ActiveUploads;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationStartedEvent;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import software.amazon.awssdk.services.ses.SesClient;

/**
 * The chart's Flyway Job (SPARTA_MIGRATE_ONLY=true) starts Account without the signing key set: it is mounted into
 * Account's pods only. The migration runs and the process exits, with none of the JWT parts (ACC-01; found on kind,
 * where the Job failed with "the signing key set ... can't be read"), and none of sign-up's parts or AWS clients either
 * (ACC-03; found on kind, where the Job failed with "Unable to load region"): the Job has no AWS settings and never
 * calls AWS. The test-only AWS region and email sender are blanked here, so this starts like the real Job.
 */
@Testcontainers
class MigrateOnlyTest {

    @Container
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    @TempDir
    Path dir;

    @Test
    void theFlywayJobRunsWithoutTheSigningKeysOrAws() {
        List<Class<?>> appBeans = new ArrayList<>();
        SpringApplication app = new SpringApplication(AccountApplication.class);
        app.addListeners((ApplicationStartedEvent started) -> {   // before the migrate-only runner closes the context
            for (Class<?> type : List.of(KeySetLoader.class, TokenIssuer.class, JwksController.class,
                    SignupController.class, SignupService.class, ResendService.class, VerifyService.class,
                    AccountCreator.class, LoginStore.class, LoginService.class, LoginController.class,
                    ActiveUploads.class, LogoutService.class, LogoutController.class,
                    ProfileService.class, AccountGrpcService.class, AdminListService.class,
                    AccountListQueries.class, ActionLog.class, AccountStatusService.class,
                    CodeEmail.class, SignupStore.class, ResetStore.class, ResetService.class, ResetController.class,
                    VendorInvites.class, VendorService.class, InviteService.class, InviteController.class,
                    FeedbackStore.class, FeedbackService.class,
                    ResetVerifyService.class, ResetCompleteService.class, PasswordChanger.class,
                    PasswordChangeService.class,
                    SesClient.class, SessionStore.class, SessionService.class, SessionGauge.class,
                    RefreshController.class)) {
                if (started.getApplicationContext().getBeanNamesForType(type).length > 0) {
                    appBeans.add(type);
                }
            }
        });

        var context = app.run(
                "--sparta.migrate-only=true",
                "--sparta.account.jwt.key-set-file=" + dir.resolve("no-such-keys.json"),
                "--spring.cloud.aws.region.static=",   // the Job has no AWS settings
                "--spring.cloud.aws.endpoint=",
                "--sparta.email.from=",
                "--spring.datasource.url=" + db.getJdbcUrl(),
                "--spring.datasource.username=" + db.getUsername(),
                "--SPRING_DATASOURCE_PASSWORD=" + db.getPassword());

        assertThat(appBeans).isEmpty();
        assertThat(context.isActive()).as("the process exits after the migration").isFalse();
    }
}
