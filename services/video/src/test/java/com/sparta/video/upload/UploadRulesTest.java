package com.sparta.video.upload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.video.upload.StartUploadRequest.Thumbnail;
import com.sparta.video.upload.StartUploadRequest.VideoFile;
import com.sparta.video.upload.UploadRules.CheckedUpload;

class UploadRulesTest {

    private final UploadRules rules = new UploadRules(UploadPropertiesTest.defaults());

    static VideoFile file(String name, String type, Long size, Integer width, Integer height) {
        return new VideoFile(name, type, size, width, height, 3540);
    }

    static StartUploadRequest request(String title, String description, VideoFile file, Thumbnail thumbnail) {
        return new StartUploadRequest(title, description, file, thumbnail);
    }

    static StartUploadRequest valid() {
        return request("Intro to Java", "The first lesson of the Java course.",
                file("intro.mp4", "video/mp4", 734_003_200L, 1280, 720), new Thumbnail("image/jpeg", 182_340L));
    }

    private void refused(StartUploadRequest request, ErrorCode code, String field) {
        assertThatThrownBy(() -> rules.check(request)).isInstanceOfSatisfying(SpartaException.class, e -> {
            assertThat(e.code()).isEqualTo(code);
            assertThat(e.field()).isEqualTo(field);
        });
    }

    @Test
    void aValidFormBecomesTheRowsValues() {
        CheckedUpload upload = rules.check(request("  Intro to Java ", "The first lesson\nof the Java course.\t",
                file("Intro.MP4", "video/mp4", 734_003_200L, 1280, 720), new Thumbnail("image/png", 182_340L)));
        assertThat(upload).isEqualTo(new CheckedUpload("Intro to Java", "The first lesson\nof the Java course.",
                "introtojava", "thefirstlessonofthejavacourse.", 734_003_200L, 1280, 720, 3540, "image/png", "png"));
    }

    @Test
    void keysIgnoreCapitalLettersAndSpaces() {
        assertThat(UploadRules.key("Intro  to C")).isEqualTo(UploadRules.key("intro to c")).isEqualTo("introtoc");
        assertThat(UploadRules.key("Intro\u00A0to\tC\n")).isEqualTo("introtoc");   // any white space
        assertThat(UploadRules.key("İSTANBUL")).isEqualTo("istanbul").hasSize(8);  // one character stays one
        assertThat(UploadRules.key("Intro to C++")).isNotEqualTo(UploadRules.key("Intro to C"));
    }

    @Test
    void titleAndDescriptionLengthsAndLines() {
        refused(request(null, "d", valid().file(), valid().thumbnail()), ErrorCode.FIELD_INVALID, "title");
        refused(request("   ", "d", valid().file(), valid().thumbnail()), ErrorCode.FIELD_INVALID, "title");
        refused(request("a".repeat(101), "d", valid().file(), valid().thumbnail()), ErrorCode.FIELD_INVALID,
                "title");
        refused(request("two\nlines", "d", valid().file(), valid().thumbnail()), ErrorCode.FIELD_INVALID, "title");
        refused(request("t", "", valid().file(), valid().thumbnail()), ErrorCode.FIELD_INVALID, "description");
        refused(request("t", "a".repeat(5_001), valid().file(), valid().thumbnail()), ErrorCode.FIELD_INVALID,
                "description");
        refused(request("t", "bell\u0007", valid().file(), valid().thumbnail()), ErrorCode.FIELD_INVALID,
                "description");
        // 100 characters outside the BMP are 200 chars in Java, still 100 characters.
        assertThat(rules.check(request("😀".repeat(100), "a".repeat(5_000), valid().file(), valid().thumbnail()))
                .title()).hasSize(200);
    }

    @Test
    void onlyMp4Files() {
        refused(request("t", "d", null, valid().thumbnail()), ErrorCode.FIELD_INVALID, "file");
        refused(request("t", "d", file(" ", "video/mp4", 1L, 1280, 720), valid().thumbnail()),
                ErrorCode.FIELD_INVALID, "file.fileName");
        refused(request("t", "d", file("a".repeat(252) + ".mp4", "video/mp4", 1L, 1280, 720), valid().thumbnail()),
                ErrorCode.FIELD_INVALID, "file.fileName");
        refused(request("t", "d", file("intro.mp4", null, 1L, 1280, 720), valid().thumbnail()),
                ErrorCode.FIELD_INVALID, "file.contentType");
        refused(request("t", "d", file("intro.mov", "video/quicktime", 1L, 1280, 720), valid().thumbnail()),
                ErrorCode.FILE_TYPE_NOT_ALLOWED, "file");   // AC-3
        refused(request("t", "d", file("intro.mov", "video/mp4", 1L, 1280, 720), valid().thumbnail()),
                ErrorCode.FILE_TYPE_NOT_ALLOWED, "file");
        refused(request("t", "d", file("intro.mp4", "video/webm", 1L, 1280, 720), valid().thumbnail()),
                ErrorCode.FILE_TYPE_NOT_ALLOWED, "file");
    }

    @Test
    void atMostFourGigabytes() {
        refused(request("t", "d", file("a.mp4", "video/mp4", 0L, 1280, 720), valid().thumbnail()),
                ErrorCode.FIELD_INVALID, "file.sizeBytes");
        refused(request("t", "d", file("a.mp4", "video/mp4", 5_368_709_120L, 1280, 720), valid().thumbnail()),
                ErrorCode.FILE_TOO_LARGE, "file");   // AC-3: 5 GB
        assertThat(rules.check(request("t", "d", file("a.mp4", "video/mp4", 4_294_967_296L, 1280, 720),
                valid().thumbnail())).sizeBytes()).isEqualTo(4_294_967_296L);
    }

    @ParameterizedTest
    @CsvSource({"1920,1080", "1280,720", "854,480", "640,360", "426,240", "1000,720"})
    void anAcceptedLandscapeResolution(int width, int height) {
        assertThat(rules.check(request("t", "d", file("a.mp4", "video/mp4", 1L, width, height), valid().thumbnail()))
                .height()).isEqualTo(height);
    }

    @ParameterizedTest
    @CsvSource({"1600,900", "720,1280", "720,720", "1920,1088"})   // AC-2: 900p, vertical, square
    void otherResolutionsAreRefused(int width, int height) {
        refused(request("t", "d", file("a.mp4", "video/mp4", 1L, width, height), valid().thumbnail()),
                ErrorCode.RESOLUTION_NOT_ALLOWED, "file");
    }

    @Test
    void missingSizesAndDurationAreFieldErrors() {
        refused(request("t", "d", file("a.mp4", "video/mp4", 1L, null, 720), valid().thumbnail()),
                ErrorCode.FIELD_INVALID, "file.width");
        refused(request("t", "d", file("a.mp4", "video/mp4", 1L, 1280, 0), valid().thumbnail()),
                ErrorCode.FIELD_INVALID, "file.height");
        refused(request("t", "d", new VideoFile("a.mp4", "video/mp4", 1L, 1280, 720, 0), valid().thumbnail()),
                ErrorCode.FIELD_INVALID, "file.durationSec");
        assertThat(rules.check(request("t", "d", new VideoFile("a.mp4", "video/mp4", 1L, 1280, 720, null),
                valid().thumbnail())).durationSec()).isNull();
    }

    @Test
    void aJpgOrPngThumbnailOfAtMostTwoMegabytes() {
        refused(request("t", "d", valid().file(), null), ErrorCode.FIELD_INVALID, "thumbnail");
        refused(request("t", "d", valid().file(), new Thumbnail(null, 1L)), ErrorCode.FIELD_INVALID,
                "thumbnail.contentType");
        refused(request("t", "d", valid().file(), new Thumbnail("image/png", null)), ErrorCode.FIELD_INVALID,
                "thumbnail.sizeBytes");
        refused(request("t", "d", valid().file(), new Thumbnail("image/gif", 1L)), ErrorCode.THUMBNAIL_INVALID,
                "thumbnail");
        refused(request("t", "d", valid().file(), new Thumbnail("image/jpeg", 2_097_153L)),
                ErrorCode.THUMBNAIL_INVALID, "thumbnail");
        assertThat(rules.check(request("t", "d", valid().file(), new Thumbnail("IMAGE/JPEG", 2_097_152L)))
                .thumbnailExtension()).isEqualTo("jpg");
    }

    @Test
    void theFirstBrokenRuleIsTheReply() {
        refused(request("", "d", file("a.mov", "video/mp4", 5_368_709_120L, 720, 1280), null),
                ErrorCode.FIELD_INVALID, "title");
        refused(request("t", "d", file("a.mov", "video/mp4", 5_368_709_120L, 720, 1280), null),
                ErrorCode.FILE_TYPE_NOT_ALLOWED, "file");
    }
}
