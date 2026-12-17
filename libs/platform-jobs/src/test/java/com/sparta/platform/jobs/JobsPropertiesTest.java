package com.sparta.platform.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/** The job settings bind from sparta.* like the starter provides them from the config catalogue. */
class JobsPropertiesTest {

    private static Map<String, String> catalogueDefaults() {
        Map<String, String> p = new HashMap<>();
        p.put("sparta.jobs.lease-sec", "60");
        p.put("sparta.jobs.renew-every-sec", "20");
        p.put("sparta.jobs.start-jitter-max-sec", "300");
        p.put("sparta.purge.batch-size", "1000");
        p.put("sparta.purge.pause-ms", "100");
        p.put("sparta.purge.daily-cron", "0 0 2 * * *");
        p.put("sparta.purge.max-run-minutes", "60");
        p.put("sparta.service.job-statement-timeout-ms", "60000");
        p.put("sparta.service.http-port", "8080");              // other sparta.* settings are ignored here
        return p;
    }

    private static JobsProperties bind(Map<String, String> settings) {
        return new Binder(new MapConfigurationPropertySource(settings)).bindOrCreate("sparta", JobsProperties.class);
    }

    @Test
    void bindsTheCatalogueSettings() {
        JobsProperties p = bind(catalogueDefaults());

        assertThat(p.jobs().lease()).isEqualTo(Duration.ofSeconds(60));
        assertThat(p.jobs().renewEvery()).isEqualTo(Duration.ofSeconds(20));
        assertThat(p.jobs().startJitterMax()).isEqualTo(Duration.ofSeconds(300));
        assertThat(p.purge().batchSize()).isEqualTo(1000);
        assertThat(p.purge().pause()).isEqualTo(Duration.ofMillis(100));
        assertThat(p.purge().dailyCron()).isEqualTo("0 0 2 * * *");
        assertThat(p.purge().maxRun()).isEqualTo(Duration.ofMinutes(60));
        assertThat(p.service().jobStatementTimeout()).isEqualTo(Duration.ofSeconds(60));
    }

    @Test
    void aMissingSettingStopsStartUpNamingIt() {
        Map<String, String> settings = catalogueDefaults();
        settings.remove("sparta.purge.pause-ms");

        assertThatThrownBy(() -> bind(settings)).isInstanceOf(BindException.class)
                .rootCause().hasMessageContaining("sparta.purge.pause-ms");
    }

    @Test
    void aRenewNotShorterThanTheLeaseIsRefused() {
        Map<String, String> settings = catalogueDefaults();
        settings.put("sparta.jobs.renew-every-sec", "60");

        assertThatThrownBy(() -> bind(settings)).isInstanceOf(BindException.class)
                .rootCause().hasMessageContaining("sparta.jobs.renew-every-sec");
    }

    @Test
    void aZeroBatchSizeIsRefused() {
        Map<String, String> settings = catalogueDefaults();
        settings.put("sparta.purge.batch-size", "0");

        assertThatThrownBy(() -> bind(settings)).isInstanceOf(BindException.class)
                .rootCause().hasMessageContaining("sparta.purge.batch-size");
    }

    @Test
    void aZeroJitterIsAllowed() {
        Map<String, String> settings = catalogueDefaults();
        settings.put("sparta.jobs.start-jitter-max-sec", "0");

        assertThat(bind(settings).jobs().startJitterMax()).isZero();
    }
}
