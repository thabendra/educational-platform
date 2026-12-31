package com.sparta.video.processing;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import com.sparta.contracts.events.ProcessingResult.Reason;

/** The plain words of each reason code (VID-07, NFR-US-03). */
class RejectReasonsTest {

    @Test
    void eachCodeTheVendorCanFixHasItsWords() {
        assertThat(RejectReasons.text(Reason.NOT_LANDSCAPE))
                .isEqualTo("The video must be wider than it is tall. Rotate or crop it and upload it again.");
        assertThat(RejectReasons.text(Reason.NO_AUDIO)).startsWith("The video has no sound.");
        assertThat(RejectReasons.text(Reason.NO_VIDEO)).startsWith("The file has no picture.");
        assertThat(RejectReasons.text(Reason.NOT_MP4)).startsWith("The file is not a real MP4 video.");
        assertThat(RejectReasons.text(Reason.RESOLUTION_NOT_ACCEPTED)).contains("1080p, 720p, 480p, 360p or 240p");
        assertThat(RejectReasons.text(Reason.THUMBNAIL_INVALID)).contains("JPG or PNG of up to 2 MB");
        assertThat(RejectReasons.text(Reason.THUMBNAIL_MISSING)).startsWith("The thumbnail did not arrive.");
        for (Reason reason : Reason.values()) {
            assertThat(RejectReasons.text(reason)).as(reason.name()).hasSizeLessThanOrEqualTo(500)   // the column
                    .doesNotContain("_");                                                         // never a code
        }
    }

    @Test
    void anythingElseReadsLikeFailed() {
        for (Reason reason : new Reason[] {Reason.INTERNAL, Reason.UNKNOWN, null}) {
            assertThat(RejectReasons.known(reason)).isFalse();
            assertThat(RejectReasons.text(reason)).isEqualTo(RejectReasons.FAILED);
        }
        assertThat(RejectReasons.known(Reason.NOT_MP4)).isTrue();
        assertThat(RejectReasons.FAILED).isEqualTo("We couldn't prepare this video. Try uploading it again; if it"
                + " keeps failing, export it again as MP4.");
    }
}
