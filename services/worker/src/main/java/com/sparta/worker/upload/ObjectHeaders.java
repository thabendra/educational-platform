package com.sparta.worker.upload;

import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;

import software.amazon.awssdk.services.s3.model.PutObjectRequest;

/**
 * The headers of every stream file in sparta-media (WRK-05): the type the players need, and a year in every cache,
 * since a published file never changes (§8.11). A file of another kind is refused (D94): it is a bug in the encode
 * step, and the try fails rather than publish a file no player asked for.
 *
 * <pre>
 * .m4s .mp4  video/mp4                       segments and init files (CMAF, video and audio)
 * .m3u8      application/vnd.apple.mpegurl   HLS media playlists and master.m3u8
 * .mpd       application/dash+xml            manifest.mpd
 * .json      application/json                meta.json (the done marker's half, WRK-01)
 * </pre>
 */
public final class ObjectHeaders {

    public static final String CACHE_CONTROL = "public, max-age=31536000, immutable";
    private static final Map<String, String> TYPES = Map.of(
            "m4s", "video/mp4",
            "mp4", "video/mp4",
            "m3u8", "application/vnd.apple.mpegurl",
            "mpd", "application/dash+xml",
            "json", "application/json");

    private ObjectHeaders() {
    }

    /** The Content-Type of a stream file, from its extension (any case). */
    public static String contentType(Path file) {
        String name = file.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String type = dot < 0 ? null : TYPES.get(name.substring(dot + 1).toLowerCase(Locale.ROOT));
        if (type == null) {
            throw new IllegalArgumentException("no stream file type for " + name + ": only .m4s, .mp4, .m3u8, "
                    + ".mpd and .json are published");
        }
        return type;
    }

    /** The request with the file's Content-Type and the year-long Cache-Control. */
    public static PutObjectRequest withHeaders(PutObjectRequest request, Path file) {
        return request.toBuilder().contentType(contentType(file)).cacheControl(CACHE_CONTROL).build();
    }
}
