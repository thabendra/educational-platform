package com.sparta.video;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationStartedEvent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.platform.copy.ResyncJob;

/**
 * The chart's Flyway Job (SPARTA_MIGRATE_ONLY=true) starts Video only to migrate: the platform libraries are off
 * there (no Copies, no ResyncJobs, no listener, no AWS clients), so none of Video's own parts that need them may be
 * built either. The migrations run (vendor_copy and its trigger function, VID-01) and the process exits. Found on
 * kind, where the Job failed after VID-01: the vendor copy's beans asked for beans the Job doesn't have.
 */
@Testcontainers
class MigrateOnlyTest {

    @Container
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    @Test
    void theFlywayJobMigratesAndExits_withoutTheVendorCopysParts() {
        List<String> appBeans = new ArrayList<>();
        SpringApplication app = new SpringApplication(VideoApplication.class);
        app.addListeners((ApplicationStartedEvent started) -> {   // before the migrate-only runner closes the context
            var built = started.getApplicationContext();
            appBeans.addAll(List.of(built.getBeanNamesForType(ResyncJob.class)));
            for (String name : List.of("vendorCopyListener", "uploadRules", "uploadStore", "rawStorage",
                    "uploadCredentials", "uploadService", "uploadController", "videoLookupGrpcService",
                    "uploadGauge", "uploadAccess", "partUrlService",
                    "completeService", "pauseCancelService",
                    "uploadVendorSignals", "uploadEnding", "uploadSweeper",
                    "mediaFiles", "processingStore", "processingResultListener",
                    "videoSyncGrpcService",
                    "myVideosStore", "videoGrpcService",
                    "streamKey", "streamSigner",
                    "watchStore", "watchAccess", "streamViewers", "streamAccessController",
                    "historyStore", "availableVideos", "historyService",
                    "viewStore", "viewService",
                    "feedStore", "feedRedis", "feedCache", "homeService",
                    "subscriptionFeed", "channelStore",
                    "deleteStore", "deleteService", "deleteController", "deleteJob",
                    "cdnInvalidation", "deleteGauge", "removedVendorVideos", "countsStore",
                    "countsListener", "rawPurge", "videoJobs", "clearOldPositions")) {
                if (built.containsBean(name)) {
                    appBeans.add(name);
                }
            }
        });

        var context = app.run(
                "--sparta.migrate-only=true",
                "--spring.cloud.aws.region.static=",   // the Job has no AWS settings
                "--spring.cloud.aws.endpoint=",
                "--spring.datasource.url=" + db.getJdbcUrl(),
                "--spring.datasource.username=" + db.getUsername(),
                "--SPRING_DATASOURCE_PASSWORD=" + db.getPassword());

        assertThat(appBeans).isEmpty();
        assertThat(context.isActive()).as("the process exits after the migration").isFalse();
        JdbcTemplate sql = new JdbcTemplate(new DriverManagerDataSource(db.getJdbcUrl(), db.getUsername(),
                db.getPassword()));
        assertThat(sql.queryForObject("SELECT count(*) FROM information_schema.tables WHERE table_name = "
                + "'vendor_copy'", Long.class)).isEqualTo(1);
    }
}
