package com.sparta.worker.probe;

/**
 * What the encoder needs to know about an accepted file (WRK-02 main flow 3).
 *
 * @param width       the displayed width, after the rotation
 * @param height      the displayed height, one of worker.ladder.heights
 * @param rotation    the rotation the player applies: 0, 90, 180 or 270 degrees (D86)
 * @param fps         the frame rate, rounded (a variable rate too; WRK-03 encodes at a fixed rate)
 * @param durationSec the length, above 0
 * @param videoCodec  the picture's codec as FFprobe names it, such as h264
 * @param audioCodec  the first sound track's codec, such as aac
 */
public record ProbeResult(int width, int height, int rotation, int fps, double durationSec, String videoCodec,
        String audioCodec) {
}
