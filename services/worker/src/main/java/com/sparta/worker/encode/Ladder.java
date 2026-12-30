package com.sparta.worker.encode;

import java.util.Comparator;
import java.util.List;

import com.sparta.worker.WorkerProperties;
import com.sparta.worker.probe.ProbeResult;

/**
 * The renditions one video gets (WRK-03, FR-PR-01, BR-PR-01): its own height and every lower step of
 * worker.ladder.heights, highest first. A 720p upload gives 720, 480, 360, 240; a 240p one gives 240.
 *
 * <pre>
 * height   from the ladder, at most the source's (WRK-02 made sure the source's is a step)
 * width    the source's aspect ratio at that height, rounded to even (an odd source size too)
 * kbps     worker.ladder.video-kbps; maxrate 1.07 × kbps, bufsize 2 × kbps (main flow)
 * fps      the source's, at most 30; FFmpeg encodes at this fixed rate
 * gop      keyframe-sec × fps frames: the forced keyframes, the same moments in every rendition (A-16)
 * level    the lowest H.264 level whose limits hold the size, the rate and maxrate (D121): set with -level, so the
 *          CODECS value of the manifests is known before the encode
 * </pre>
 */
public final class Ladder {

    /** Frames per second above this are encoded at it (WRK-03). */
    public static final int MAX_FPS = 30;

    /** One rendition: what FFmpeg is told, and what the manifests say about it. */
    public record Rendition(int height, int width, int videoKbps, int fps, int gop, Level level) {

        public int maxrateKbps() {
            return maxrate(videoKbps);
        }

        public int bufsizeKbps() {
            return videoKbps * 2;
        }

        /** The RFC 6381 codec value of H.264 High at this level, for example avc1.640028 (level 4.0). */
        public String codecs() {
            return String.format("avc1.6400%02x", level.idc());
        }

        /** The folder (and its manifest id): v1080. */
        public String folder() {
            return "v" + height;
        }
    }

    /**
     * An H.264 level with its High-profile limits (ITU-T H.264 Table A-1; High's bitrate is 1.25 × the table's).
     *
     * @param name     what -level takes: 3.1
     * @param idc      the level in the codec value: 31
     * @param maxMbps  macroblocks a second
     * @param maxFs    macroblocks a frame
     * @param maxKbps  the High profile's bitrate limit
     */
    public record Level(String name, int idc, int maxMbps, int maxFs, int maxKbps) {
    }

    static final List<Level> LEVELS = List.of(
            new Level("3.0", 30, 40_500, 1_620, 12_500),
            new Level("3.1", 31, 108_000, 3_600, 17_500),
            new Level("3.2", 32, 216_000, 5_120, 25_000),
            new Level("4.0", 40, 245_760, 8_192, 25_000),
            new Level("4.1", 41, 245_760, 8_192, 62_500),
            new Level("4.2", 42, 522_240, 8_704, 62_500),
            new Level("5.0", 50, 589_824, 22_080, 168_750),
            new Level("5.1", 51, 983_040, 36_864, 300_000));

    private Ladder() {
    }

    /** The renditions of a probed source, highest first. */
    public static List<Rendition> of(ProbeResult source, WorkerProperties.Ladder ladder,
            WorkerProperties.Cmaf cmaf) {
        int fps = Math.min(source.fps(), MAX_FPS);
        List<Rendition> renditions = ladder.heights().stream()
                .filter(height -> height <= source.height())
                .sorted(Comparator.reverseOrder())
                .map(height -> rendition(height, width(source, height), ladder.kbps(height), fps,
                        cmaf.keyframeSec()))
                .toList();
        if (renditions.isEmpty()) {
            throw new IllegalArgumentException("no ladder step at or below the source's height " + source.height());
        }
        return renditions;
    }

    static Rendition rendition(int height, int width, int kbps, int fps, int keyframeSec) {
        return new Rendition(height, width, kbps, fps, keyframeSec * fps, level(width, height, fps, maxrate(kbps)));
    }

    static int maxrate(int kbps) {
        return (int) Math.round(kbps * 1.07);
    }

    /** The source's aspect ratio at {@code height}, rounded to the nearest even width (what scale=-2 gives). */
    static int width(ProbeResult source, int height) {
        long twice = Math.round((double) source.width() * height / source.height() / 2);
        return (int) Math.max(2, twice * 2);
    }

    /** The lowest level that holds this picture (macroblocks of 16 × 16, rounded up) at this rate and bitrate. */
    static Level level(int width, int height, int fps, int maxrateKbps) {
        int frame = ((width + 15) / 16) * ((height + 15) / 16);
        return LEVELS.stream()
                .filter(level -> frame <= level.maxFs() && (long) frame * fps <= level.maxMbps()
                        && maxrateKbps <= level.maxKbps())
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("no H.264 level up to 5.1 holds " + width + "x"
                        + height + " at " + fps + " fps and " + maxrateKbps + " kbps"));
    }
}
