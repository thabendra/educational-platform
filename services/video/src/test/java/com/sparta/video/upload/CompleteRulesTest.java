package com.sparta.video.upload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.video.upload.CompleteService.CompleteUploadRequest;
import com.sparta.video.upload.CompleteService.PartListed;
import com.sparta.video.upload.RawStorage.StoredPart;

/** What complete checks before S3 joins the parts (VID-04, §5.1). */
class CompleteRulesTest {

    static final long MIN = 5L * 1024 * 1024;
    static final List<StoredPart> S3 = List.of(new StoredPart(1, "\"aa\"", MIN), new StoredPart(2, "\"bb\"", MIN + 1),
            new StoredPart(3, "\"cc\"", 10));
    static final long FILE = 2 * MIN + 11;

    static void field(CompleteUploadRequest request, String field) {
        assertThatThrownBy(() -> CompleteService.checkRequest(request)).isInstanceOfSatisfying(SpartaException.class,
                e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.FIELD_INVALID);
                    assertThat(e.field()).isEqualTo(field);
                });
    }

    static void mismatch(List<PartListed> listed, Integer part) {
        assertThatThrownBy(() -> CompleteService.matchParts(listed, S3, FILE, MIN))
                .isInstanceOfSatisfying(SpartaException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.PARTS_MISMATCH);
                    assertThat(e.details()).isEqualTo(part == null ? Map.of() : Map.of("part", part));
                });
    }

    @Test
    void theRequestsShape() {
        field(null, "parts");
        field(new CompleteUploadRequest(null), "parts");
        field(new CompleteUploadRequest(List.of()), "parts");
        field(new CompleteUploadRequest(Arrays.asList(new PartListed(1, "a", 1L), null)), "parts[1]");
        field(new CompleteUploadRequest(List.of(new PartListed(0, "a", 1L))), "parts[0].partNumber");
        field(new CompleteUploadRequest(List.of(new PartListed(10_001, "a", 1L))), "parts[0].partNumber");
        field(new CompleteUploadRequest(List.of(new PartListed(1, "a", 1L), new PartListed(1, "a", 1L))),
                "parts[1].partNumber");
        field(new CompleteUploadRequest(List.of(new PartListed(1, " ", 1L))), "parts[0].etag");
        field(new CompleteUploadRequest(List.of(new PartListed(1, "a".repeat(101), 1L))), "parts[0].etag");
        field(new CompleteUploadRequest(List.of(new PartListed(1, "a", 0L))), "parts[0].sizeBytes");
        assertThat(CompleteService.checkRequest(new CompleteUploadRequest(List.of(new PartListed(1, "a", 1L)))))
                .hasSize(1);
    }

    @Test
    void matchingPartsInAnyOrder() {
        List<PartListed> listed = List.of(new PartListed(3, "cc", 10L), new PartListed(1, "\"AA\"", MIN),
                new PartListed(2, "bb", MIN + 1));
        assertThat(CompleteService.matchParts(listed, S3, FILE, MIN)).isEqualTo(S3);
    }

    @Test
    void theFirstWrongPartIsNamed() {
        mismatch(List.of(new PartListed(1, "aa", MIN), new PartListed(3, "cc", 10L)), 2);               // a gap
        mismatch(List.of(new PartListed(1, "aa", MIN), new PartListed(2, "xx", MIN + 1),
                new PartListed(3, "cc", 10L)), 2);                                                     // its ETag
        mismatch(List.of(new PartListed(1, "aa", MIN), new PartListed(2, "bb", MIN),
                new PartListed(3, "cc", 10L)), 2);                                                     // its size
        mismatch(List.of(new PartListed(1, "aa", MIN), new PartListed(2, "bb", MIN + 1),
                new PartListed(3, "cc", 10L), new PartListed(4, "dd", 1L)), 3);   // 3 is small and no longer last
        assertThatThrownBy(() -> CompleteService.matchParts(List.of(new PartListed(1, "aa", MIN),
                new PartListed(2, "zz", 1L)), S3.subList(0, 1), MIN + 1, MIN))
                .isInstanceOfSatisfying(SpartaException.class,
                        e -> assertThat(e.details()).isEqualTo(Map.of("part", 2)));                    // not in S3
        mismatch(List.of(new PartListed(1, "aa", MIN), new PartListed(2, "bb", MIN + 1)), null);       // the total
    }

    @Test
    void onlyTheLastPartMayBeSmall() {
        List<StoredPart> s3 = List.of(new StoredPart(1, "a", 10), new StoredPart(2, "b", MIN));
        assertThatThrownBy(() -> CompleteService.matchParts(List.of(new PartListed(1, "a", 10L),
                new PartListed(2, "b", MIN)), s3, MIN + 10, MIN)).hasMessageContaining("PARTS_MISMATCH");
        assertThat(CompleteService.matchParts(List.of(new PartListed(1, "a", 10L)), s3, 10, MIN)).hasSize(1);
    }

    @Test
    void etags() {
        assertThat(CompleteService.sameEtag("\"Ab\"", "\"ab\"")).isTrue();
        assertThat(CompleteService.sameEtag("ab", "\"ab\"")).isTrue();
        assertThat(CompleteService.sameEtag("ab", null)).isFalse();
        assertThat(CompleteService.sameEtag("\"", "\"")).isTrue();
    }
}
