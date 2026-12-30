package com.sparta.worker.encode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.sparta.worker.WorkerProperties;
import com.sparta.worker.encode.Ladder.Rendition;
import com.sparta.worker.probe.ProbeResult;

/** The ladder (WRK-03, FR-PR-01, BR-PR-01): which renditions, their sizes, rates, keyframes and H.264 levels. */
class LadderTest {

    static final WorkerProperties.Ladder LADDER = new WorkerProperties.Ladder(List.of(1080, 720, 480, 360, 240),
            List.of(5000, 2800, 1400, 800, 400));
    static final WorkerProperties.Cmaf CMAF = new WorkerProperties.Cmaf(4, 2);

    @Test
    void ac1_a1080pSourceGetsEveryStep_highestFirst_withItsBitratesAndLevels() {
        List<Rendition> renditions = Ladder.of(source(1920, 1080, 30), LADDER, CMAF);

        assertThat(renditions).extracting(Rendition::height).containsExactly(1080, 720, 480, 360, 240);
        assertThat(renditions).extracting(Rendition::width).containsExactly(1920, 1280, 854, 640, 426);
        assertThat(renditions).extracting(Rendition::videoKbps).containsExactly(5000, 2800, 1400, 800, 400);
        assertThat(renditions).extracting(Rendition::maxrateKbps).containsExactly(5350, 2996, 1498, 856, 428);
        assertThat(renditions).extracting(Rendition::bufsizeKbps).containsExactly(10000, 5600, 2800, 1600, 800);
        assertThat(renditions).extracting(Rendition::gop).containsOnly(60);
        assertThat(renditions).extracting(Rendition::codecs)
                .containsExactly("avc1.640028", "avc1.64001f", "avc1.64001f", "avc1.64001e", "avc1.64001e");
        assertThat(renditions).extracting(Rendition::folder).containsExactly("v1080", "v720", "v480", "v360", "v240");
    }

    @Test
    void ac2_a720pSourceGets720AndBelowOnly() {
        assertThat(Ladder.of(source(1280, 720, 30), LADDER, CMAF)).extracting(Rendition::height)
                .containsExactly(720, 480, 360, 240);
    }

    @Test
    void a240pSourceGetsOneRendition() {
        assertThat(Ladder.of(source(426, 240, 30), LADDER, CMAF)).extracting(Rendition::height).containsExactly(240);
    }

    @Test
    void theLadderSettingsOrderDoesNotMatter_theRenditionsAreHighestFirst() {
        var shuffled = new WorkerProperties.Ladder(List.of(240, 1080, 480, 720, 360),
                List.of(400, 5000, 1400, 2800, 800));

        assertThat(Ladder.of(source(1920, 1080, 30), shuffled, CMAF))
                .extracting(Rendition::height, Rendition::videoKbps)
                .containsExactly(tuple(1080, 5000), tuple(720, 2800), tuple(480, 1400), tuple(360, 800),
                        tuple(240, 400));
    }

    @Test
    void oddSourceSizesGiveEvenWidths_theAspectRatioKept() {
        assertThat(Ladder.of(source(853, 480, 30), LADDER, CMAF)).extracting(Rendition::width)
                .containsExactly(854, 640, 426);
        assertThat(Ladder.of(source(1918, 1080, 30), LADDER, CMAF).get(1).width()).isEqualTo(1278);
        assertThat(Ladder.of(source(1440, 1080, 30), LADDER, CMAF)).extracting(Rendition::width)   // 4:3
                .containsExactly(1440, 960, 640, 480, 320);
    }

    @Test
    void theFrameRateIsKeptUpTo30_andTheKeyframesFollowIt() {
        List<Rendition> pal = Ladder.of(source(1920, 1080, 25), LADDER, CMAF);
        assertThat(pal).extracting(Rendition::fps).containsOnly(25);
        assertThat(pal).extracting(Rendition::gop).containsOnly(50);

        List<Rendition> fast = Ladder.of(source(1920, 1080, 60), LADDER, CMAF);
        assertThat(fast).extracting(Rendition::fps).containsOnly(30);
        assertThat(fast).extracting(Rendition::gop).containsOnly(60);

        assertThat(Ladder.of(source(1920, 1080, 24), LADDER, new WorkerProperties.Cmaf(6, 3)).getFirst().gop())
                .isEqualTo(72);
    }

    @Test
    void theLevelIsTheLowestThatHoldsTheSizeTheRateAndTheBitrate() {
        // 854x480: 1620 macroblocks; at 25 fps 40 500 a second fits 3.0, at 30 fps it needs 3.1
        assertThat(Ladder.level(854, 480, 25, 1498).name()).isEqualTo("3.0");
        assertThat(Ladder.level(854, 480, 30, 1498).name()).isEqualTo("3.1");
        // wider than 16:9 at 1080: more than level 4.x's 8192 macroblocks a frame
        assertThat(Ladder.level(2520, 1080, 30, 5350).name()).isEqualTo("5.0");
        // a high bitrate alone raises it: 4.0 allows 25 000 kbps (High)
        assertThat(Ladder.level(1920, 1080, 30, 30_000).name()).isEqualTo("4.1");
        assertThatThrownBy(() -> Ladder.level(8192, 4320, 30, 5000)).hasMessageContaining("8192x4320");
    }

    @Test
    void aSourceBelowEveryStepIsAnError() {
        assertThatThrownBy(() -> Ladder.of(source(256, 144, 30), LADDER, CMAF)).hasMessageContaining("144");
    }

    private static ProbeResult source(int width, int height, int fps) {
        return new ProbeResult(width, height, 0, fps, 10.0, "h264", "aac");
    }
}
