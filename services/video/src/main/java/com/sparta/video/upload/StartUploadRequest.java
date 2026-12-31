package com.sparta.video.upload;

/**
 * StartUploadRequest of contracts/openapi/video-api.yaml (startUpload). Every part may be missing in what the browser
 * sends: {@link UploadRules} names the missing one (FIELD_INVALID). The file's type, size and resolution are the
 * browser's readings of the file (FR-UP-05); the Worker checks the real file (WRK-02).
 *
 * @param title       1 to 100 characters
 * @param description 1 to 5,000 characters
 * @param file        the video file as the browser read it
 * @param thumbnail   the thumbnail image
 */
public record StartUploadRequest(String title, String description, VideoFile file, Thumbnail thumbnail) {

    /**
     * The video file.
     *
     * @param fileName    the file's name, which ends in .mp4
     * @param contentType video/mp4
     * @param sizeBytes   at most 4 GB
     * @param width       wider than its height
     * @param height      one of the accepted heights
     * @param durationSec optional; there is no length limit (BR-UP-01)
     */
    public record VideoFile(String fileName, String contentType, Long sizeBytes, Integer width, Integer height,
            Integer durationSec) {
    }

    /**
     * The thumbnail.
     *
     * @param contentType image/jpeg or image/png
     * @param sizeBytes   at most 2 MB
     */
    public record Thumbnail(String contentType, Long sizeBytes) {
    }
}
