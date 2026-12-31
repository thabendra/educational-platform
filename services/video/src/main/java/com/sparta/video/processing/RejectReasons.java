package com.sparta.video.processing;

import java.util.EnumMap;
import java.util.Map;

import com.sparta.contracts.events.ProcessingResult.Reason;

/**
 * The plain words a vendor reads for a rejected or failed video (VID-07, NFR-US-03): videos.rejected_reason and
 * video.rejected's reason. The Worker's codes (WRK-02, WRK-04); any other code, INTERNAL and a value added later
 * (UNKNOWN) read like FAILED.
 */
public final class RejectReasons {

    public static final String FAILED = "We couldn't prepare this video. Try uploading it again; if it keeps failing,"
            + " export it again as MP4.";

    private static final Map<Reason, String> TEXTS = new EnumMap<>(Map.of(
            Reason.NO_AUDIO, "The video has no sound. Add a sound track and upload it again.",
            Reason.NO_VIDEO, "The file has no picture. Check the file and upload it again.",
            Reason.NOT_LANDSCAPE, "The video must be wider than it is tall. Rotate or crop it and upload it again.",
            Reason.NOT_MP4, "The file is not a real MP4 video. Export it again as MP4 and upload it.",
            Reason.RESOLUTION_NOT_ACCEPTED, "The video must be 1080p, 720p, 480p, 360p or 240p. Export it in one of"
                    + " these and upload it again.",
            Reason.THUMBNAIL_INVALID, "The thumbnail must be a JPG or PNG of up to 2 MB. Choose another image and"
                    + " upload again.",
            Reason.THUMBNAIL_MISSING, "The thumbnail did not arrive. Upload the video again with its thumbnail."));

    private RejectReasons() {
    }

    /** True for a code the vendor can fix (a REJECTED with it is a reject); false: treated like FAILED. */
    public static boolean known(Reason reason) {
        return reason != null && TEXTS.containsKey(reason);
    }

    /** The reason's words, or FAILED's. */
    public static String text(Reason reason) {
        return reason == null ? FAILED : TEXTS.getOrDefault(reason, FAILED);
    }
}
