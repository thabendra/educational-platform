package com.sparta.video.upload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.video.upload.PartUrlService.PartAsked;

/** The part rules (VID-03, CR-02, D130 a): what a part-URL request may ask for. */
class PartRulesTest {

    static final long MIB = 1024L * 1024;
    static final UploadProperties SETTINGS = UploadPropertiesTest.defaults();

    static void refused(List<PartAsked> parts, ErrorCode code, String field) {
        assertThatThrownBy(() -> PartUrlService.checkParts(parts, 100 * MIB, SETTINGS))
                .isInstanceOfSatisfying(SpartaException.class, e -> {
                    assertThat(e.code()).isEqualTo(code);
                    assertThat(e.field()).isEqualTo(field);
                });
    }

    @Test
    void validPartsPass() {
        List<PartAsked> parts = List.of(new PartAsked(9, 5 * MIB), new PartAsked(10, 50 * MIB),
                new PartAsked(12, 1L), new PartAsked(11, 7 * MIB));
        assertThat(PartUrlService.checkParts(parts, 100 * MIB, SETTINGS)).isEqualTo(parts);
        assertThat(PartUrlService.checkParts(List.of(new PartAsked(1, 3L)), 3, SETTINGS)).hasSize(1);   // tiny file
    }

    @Test
    void howManyAndWhichNumbers() {
        refused(null, ErrorCode.FIELD_INVALID, "parts");
        refused(List.of(), ErrorCode.FIELD_INVALID, "parts");
        refused(Arrays.asList(new PartAsked(1, 5 * MIB), null), ErrorCode.FIELD_INVALID, "parts[1]");
        refused(List.of(new PartAsked(null, 5 * MIB)), ErrorCode.PART_NUMBER_INVALID, "parts[0].partNumber");
        refused(List.of(new PartAsked(2, 5 * MIB), new PartAsked(10_001, 5 * MIB)), ErrorCode.PART_NUMBER_INVALID,
                "parts[1].partNumber");
        refused(List.of(new PartAsked(3, 5 * MIB), new PartAsked(3, 5 * MIB)), ErrorCode.FIELD_INVALID, "parts");
    }

    @Test
    void sizes() {
        refused(List.of(new PartAsked(1, null)), ErrorCode.FIELD_INVALID, "parts[0].sizeBytes");
        refused(List.of(new PartAsked(1, 0L)), ErrorCode.FIELD_INVALID, "parts[0].sizeBytes");
        refused(List.of(new PartAsked(1, 50 * MIB + 1)), ErrorCode.PART_SIZE_INVALID, "parts[0].sizeBytes");
        assertThatThrownBy(() -> PartUrlService.checkParts(List.of(new PartAsked(1, 6 * MIB)), 5 * MIB, SETTINGS))
                .hasMessageContaining("PART_SIZE_INVALID");   // more than the whole file
        refused(List.of(new PartAsked(1, 1000L), new PartAsked(2, 5 * MIB)), ErrorCode.PART_SIZE_INVALID,
                "parts[0].sizeBytes");   // small, but not the highest
    }
}
