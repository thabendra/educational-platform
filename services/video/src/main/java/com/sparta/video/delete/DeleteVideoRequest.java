package com.sparta.video.delete;

/**
 * DeleteVideoRequest of contracts/openapi/video-api.yaml (deleteVideo, VID-16, FR-DL-03, CR-24).
 *
 * @param reason             optional, at most 500 characters; required when reported
 * @param reportToSuperAdmin required: send the reason to the Super Admin
 */
public record DeleteVideoRequest(String reason, Boolean reportToSuperAdmin) {

    /** The reason is the vendor's private text: never in a log line. */
    @Override
    public String toString() {
        return "DeleteVideoRequest[reason=" + (reason == null ? "none" : "…") + ", reportToSuperAdmin="
                + reportToSuperAdmin + "]";
    }
}
