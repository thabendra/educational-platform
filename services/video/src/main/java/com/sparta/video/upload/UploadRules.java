package com.sparta.video.upload;

import java.util.Locale;
import java.util.regex.Pattern;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

/**
 * The form and file rules of starting an upload (VID-02, FR-UP-02, FR-UP-06, BR-UP-01, BR-UP-03, BR-PR-02, BR-PR-03,
 * CR-14), from the settings (video.upload.*). In this order, the first broken rule is the reply:
 *
 * <ol>
 *   <li>title, then description: trimmed, then 1 to title-max-length (100) and description-max-length (5,000)
 *       characters. The title is one line (no control characters); the description may have line breaks and tabs.
 *       Missing, empty or wrong → FIELD_INVALID naming the field.</li>
 *   <li>file: present, with a fileName of 1 to 255 characters.</li>
 *   <li>Type: contentType video/mp4 and a name ending in .mp4 → else FILE_TYPE_NOT_ALLOWED (a missing contentType is
 *       FIELD_INVALID).</li>
 *   <li>Size: sizeBytes at least 1 (else FIELD_INVALID), at most max-file-bytes → else FILE_TOO_LARGE.</li>
 *   <li>Resolution: width and height at least 1 (else FIELD_INVALID); the height one of accepted-heights and the width
 *       larger → else RESOLUTION_NOT_ALLOWED. durationSec, when sent, at least 1.</li>
 *   <li>thumbnail: present with both parts (else FIELD_INVALID); a type of thumbnail-types and at most
 *       thumbnail-max-bytes → else THUMBNAIL_INVALID.</li>
 * </ol>
 *
 * The duplicate keys ({@link #key}) are the text in lower case with every space removed (FR-UP-07, CR-11).
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class UploadRules {

    /** The video and the thumbnail, as the rules let them through: the rows and keys they become. */
    public record CheckedUpload(String title, String description, String titleKey, String descriptionKey,
            long sizeBytes, int width, int height, Integer durationSec, String thumbnailType,
            String thumbnailExtension) {
    }

    static final String MP4_TYPE = "video/mp4";
    static final String MP4_NAME = ".mp4";
    static final int FILE_NAME_MAX = 255;

    private static final Pattern SPACES = Pattern.compile("\\s+", Pattern.UNICODE_CHARACTER_CLASS);
    /** Control characters other than line breaks and tabs, which only the description may have. */
    private static final Pattern TITLE_CONTROL = Pattern.compile("\\p{Cc}");
    private static final Pattern DESCRIPTION_CONTROL = Pattern.compile("[\\p{Cc}&&[^\\n\\r\\t]]");

    private final UploadProperties settings;

    public UploadRules(UploadProperties settings) {
        this.settings = settings;
    }

    /** The request after the rules; the first broken one throws its code. */
    public CheckedUpload check(StartUploadRequest request) {
        String title = text(request.title(), settings.titleMaxLength(), TITLE_CONTROL, "title");
        String description = text(request.description(), settings.descriptionMaxLength(), DESCRIPTION_CONTROL,
                "description");
        StartUploadRequest.VideoFile file = request.file();
        if (file == null) {
            throw invalid("file");
        }
        String name = file.fileName();
        if (name == null || name.isBlank() || name.codePointCount(0, name.length()) > FILE_NAME_MAX) {
            throw invalid("file.fileName");
        }
        if (file.contentType() == null) {
            throw invalid("file.contentType");
        }
        if (!MP4_TYPE.equalsIgnoreCase(file.contentType().strip())
                || !name.strip().toLowerCase(Locale.ROOT).endsWith(MP4_NAME)) {
            throw new SpartaException(ErrorCode.FILE_TYPE_NOT_ALLOWED, "file");
        }
        if (file.sizeBytes() == null || file.sizeBytes() < 1) {
            throw invalid("file.sizeBytes");
        }
        if (file.sizeBytes() > settings.maxFileBytes()) {
            throw new SpartaException(ErrorCode.FILE_TOO_LARGE, "file");
        }
        if (file.width() == null || file.width() < 1) {
            throw invalid("file.width");
        }
        if (file.height() == null || file.height() < 1) {
            throw invalid("file.height");
        }
        if (!settings.acceptedHeights().contains(file.height()) || file.width() <= file.height()) {
            throw new SpartaException(ErrorCode.RESOLUTION_NOT_ALLOWED, "file");
        }
        if (file.durationSec() != null && file.durationSec() < 1) {
            throw invalid("file.durationSec");
        }
        StartUploadRequest.Thumbnail thumbnail = request.thumbnail();
        if (thumbnail == null) {
            throw invalid("thumbnail");
        }
        if (thumbnail.contentType() == null) {
            throw invalid("thumbnail.contentType");
        }
        if (thumbnail.sizeBytes() == null || thumbnail.sizeBytes() < 1) {
            throw invalid("thumbnail.sizeBytes");
        }
        String type = thumbnail.contentType().strip().toLowerCase(Locale.ROOT);
        if (!settings.thumbnailTypes().contains(type) || thumbnail.sizeBytes() > settings.thumbnailMaxBytes()) {
            throw new SpartaException(ErrorCode.THUMBNAIL_INVALID, "thumbnail");
        }
        return new CheckedUpload(title, description, key(title), key(description), file.sizeBytes(), file.width(),
                file.height(), file.durationSec(), type, UploadProperties.THUMBNAIL_EXTENSIONS.get(type));
    }

    /**
     * The duplicate key: every space (any Unicode white space) removed, each character in lower case. Each character
     * stays one character ("İ" becomes "i", not "i̇"), so the key is never longer than the text and fits its column.
     */
    public static String key(String text) {
        String noSpaces = SPACES.matcher(text).replaceAll("");
        StringBuilder key = new StringBuilder(noSpaces.length());
        noSpaces.codePoints().map(Character::toLowerCase).forEach(key::appendCodePoint);
        return key.toString();
    }

    private static String text(String value, int max, Pattern control, String field) {
        if (value == null) {
            throw invalid(field);
        }
        String text = value.strip();
        int length = text.codePointCount(0, text.length());
        if (length < 1 || length > max || control.matcher(text).find()) {
            throw invalid(field);
        }
        return text;
    }

    private static SpartaException invalid(String field) {
        return new SpartaException(ErrorCode.FIELD_INVALID, field);
    }
}
