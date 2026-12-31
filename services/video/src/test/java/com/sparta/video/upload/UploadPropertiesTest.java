package com.sparta.video.upload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

class UploadPropertiesTest {

    /** The catalogue's defaults (contracts/config/config-catalogue.yaml, video.upload.*). */
    static UploadProperties defaults() {
        return new UploadProperties(4_294_967_296L, 100, 5_000, 2_097_152L, List.of("image/jpeg", "image/png"),
                List.of(1080, 720, 480, 360, 240), 5_242_880L, 52_428_800L, 900, 900, 24, 4, 600, 20, 10, 60);
    }

    @Test
    void theCataloguesDefaultsAreValid() {
        UploadProperties settings = defaults();
        assertThat(settings.partUrlTtl()).isEqualTo(Duration.ofMinutes(15));
        assertThat(settings.credentialIdle()).isEqualTo(Duration.ofMinutes(15));
        assertThat(settings.credentialMaxAge()).isEqualTo(Duration.ofHours(24));
    }

    @Test
    void lengthsCanOnlyNarrowTheColumns() {
        assertThatThrownBy(() -> new UploadProperties(4_294_967_296L, 101, 5_000, 2_097_152L, List.of("image/png"),
                List.of(720), 5_242_880L, 52_428_800L, 900, 900, 24, 4, 600, 20, 10, 60))
                .hasMessageContaining("sparta.video.upload.title-max-length must be from 1 to 100");
        assertThatThrownBy(() -> new UploadProperties(4_294_967_296L, 100, 5_001, 2_097_152L, List.of("image/png"),
                List.of(720), 5_242_880L, 52_428_800L, 900, 900, 24, 4, 600, 20, 10, 60))
                .hasMessageContaining("description-max-length must be from 1 to 5000");
    }

    @Test
    void thumbnailTypesAreTheContractsOnly() {
        assertThatThrownBy(() -> new UploadProperties(4_294_967_296L, 100, 5_000, 2_097_152L, List.of("image/gif"),
                List.of(720), 5_242_880L, 52_428_800L, 900, 900, 24, 4, 600, 20, 10, 60))
                .hasMessageContaining("image/gif is not one of the contract's");
        assertThatThrownBy(() -> new UploadProperties(4_294_967_296L, 100, 5_000, 2_097_152L,
                List.of("image/png", " image/png"), List.of(720), 5_242_880L, 52_428_800L, 900, 900, 24, 4, 600, 20, 10, 60))
                .hasMessageContaining("lists a type twice");
        assertThatThrownBy(() -> new UploadProperties(4_294_967_296L, 100, 5_000, 2_097_152L, List.of(),
                List.of(720), 5_242_880L, 52_428_800L, 900, 900, 24, 4, 600, 20, 10, 60))
                .hasMessageContaining("thumbnail-types must list at least one");
    }

    @Test
    void heightsArePositiveAndListedOnce() {
        assertThatThrownBy(() -> new UploadProperties(4_294_967_296L, 100, 5_000, 2_097_152L, List.of("image/png"),
                List.of(720, 720), 5_242_880L, 52_428_800L, 900, 900, 24, 4, 600, 20, 10, 60)).hasMessageContaining("a height twice");
        assertThatThrownBy(() -> new UploadProperties(4_294_967_296L, 100, 5_000, 2_097_152L, List.of("image/png"),
                Arrays.asList(720, null), 5_242_880L, 52_428_800L, 900, 900, 24, 4, 600, 20, 10, 60))
                .hasMessageContaining("at least 1, not null");
    }

    @Test
    void partsKeepToS3sLimits() {
        assertThatThrownBy(() -> new UploadProperties(4_294_967_296L, 100, 5_000, 2_097_152L, List.of("image/png"),
                List.of(720), 1_048_576L, 52_428_800L, 900, 900, 24, 4, 600, 20, 10, 60))
                .hasMessageContaining("part-min-bytes must be from 5242880");
        assertThatThrownBy(() -> new UploadProperties(4_294_967_296L, 100, 5_000, 2_097_152L, List.of("image/png"),
                List.of(720), 10_485_760L, 5_242_880L, 900, 900, 24, 4, 600, 20, 10, 60))
                .hasMessageContaining("part-max-bytes must be from 10485760");
        // 10,000 parts of 5 MiB hold about 48.8 GiB, not 100 GiB.
        assertThatThrownBy(() -> new UploadProperties(107_374_182_400L, 100, 5_000, 2_097_152L,
                List.of("image/png"), List.of(720), 5_242_880L, 5_242_880L, 900, 900, 24, 4, 600, 20, 10, 60))
                .hasMessageContaining("max-file-bytes must be from 1 to 52428800000");
    }

    @Test
    void theSweepersInterval() {   // D141 a
        assertThat(defaults().sweeperCron()).isEqualTo("0 * * * * *");
        assertThat(new UploadProperties(4_294_967_296L, 100, 5_000, 2_097_152L, List.of("image/png"), List.of(720),
                5_242_880L, 52_428_800L, 900, 900, 24, 4, 600, 20, 10, 15).sweeperCron()).isEqualTo("*/15 * * * * *");
        assertThatThrownBy(() -> new UploadProperties(4_294_967_296L, 100, 5_000, 2_097_152L, List.of("image/png"),
                List.of(720), 5_242_880L, 52_428_800L, 900, 900, 24, 4, 600, 20, 10, 45))
                .hasMessageContaining("sweeper-interval-sec must divide 60");
        assertThatThrownBy(() -> new UploadProperties(4_294_967_296L, 100, 5_000, 2_097_152L, List.of("image/png"),
                List.of(720), 5_242_880L, 52_428_800L, 900, 900, 24, 4, 600, 20, 10, 120))
                .hasMessageContaining("sweeper-interval-sec must be from 1 to 60");
    }

    @Test
    void thePartUrlAndEndedCredentialSettings() {
        UploadProperties settings = defaults();
        assertThat(settings.maxParallelParts()).isEqualTo(4);
        assertThat(settings.endedCredentialTtl()).isEqualTo(Duration.ofMinutes(10));
        assertThat(settings.manualPauseLife()).isEqualTo(Duration.ofMinutes(20));
        assertThat(settings.networkSilence()).isEqualTo(Duration.ofMinutes(10));
        assertThatThrownBy(() -> new UploadProperties(4_294_967_296L, 100, 5_000, 2_097_152L, List.of("image/png"),
                List.of(720), 5_242_880L, 52_428_800L, 900, 900, 24, 5, 600, 20, 10, 60))
                .hasMessageContaining("max-parallel-parts must be from 1 to 4");   // the contract's maxItems
        assertThatThrownBy(() -> new UploadProperties(4_294_967_296L, 100, 5_000, 2_097_152L, List.of("image/png"),
                List.of(720), 5_242_880L, 52_428_800L, 900, 900, 24, 4, 0, 20, 10, 60))
                .hasMessageContaining("ended-credential-ttl-sec must be from 1 to 86400");
        assertThatThrownBy(() -> new UploadProperties(4_294_967_296L, 100, 5_000, 2_097_152L, List.of("image/png"),
                List.of(720), 5_242_880L, 52_428_800L, 900, 900, 24, 4, 600, null, 10, 60))
                .hasMessageContaining("manual-pause-delete-min must be from 1 to 1440");
        assertThatThrownBy(() -> new UploadProperties(4_294_967_296L, 100, 5_000, 2_097_152L, List.of("image/png"),
                List.of(720), 5_242_880L, 52_428_800L, 900, 900, 24, 4, 600, 20, 1_441, 60))
                .hasMessageContaining("network-silent-delete-min must be from 1 to 1440");
    }

    @Test
    void theCredentialsIdleLifeFitsItsWholeLife() {
        assertThatThrownBy(() -> new UploadProperties(4_294_967_296L, 100, 5_000, 2_097_152L, List.of("image/png"),
                List.of(720), 5_242_880L, 52_428_800L, 900, 3_601, 1, 4, 600, 20, 10, 60))
                .hasMessageContaining("credential-idle-sec must be from 1 to 3600");
        assertThatThrownBy(() -> new UploadProperties(4_294_967_296L, 100, 5_000, 2_097_152L, List.of("image/png"),
                List.of(720), 5_242_880L, 52_428_800L, 604_801, 900, 24, 4, 600, 20, 10, 60))
                .hasMessageContaining("part-url-ttl-sec must be from 1 to 604800");
        assertThatThrownBy(() -> new UploadProperties(4_294_967_296L, 100, 5_000, 2_097_152L, List.of("image/png"),
                List.of(720), 5_242_880L, 52_428_800L, 900, 900, null, 4, 600, 20, 10, 60))
                .hasMessageContaining("credential-max-hours must be from 1");
    }
}
