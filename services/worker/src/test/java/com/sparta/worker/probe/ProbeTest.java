package com.sparta.worker.probe;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.sparta.contracts.events.ProcessingResult.Reason;

/**
 * The rules and their order on FFprobe's JSON, as FFmpeg 8 writes it for the clips of {@link ProbeRealFfprobeTest}
 * (shortened): the first rule that fails is the reason, and a file FFprobe can't read is NOT_MP4.
 */
class ProbeTest {

    static final List<Integer> LADDER = List.of(1080, 720, 480, 360, 240);
    static final String MP4 = format("mov,mp4,m4a,3gp,3g2,mj2", "isom", "isomiso2avc1mp41", "\"2.000000\"");
    static final String SOUND = """
            {"index": 1, "codec_name": "aac", "codec_type": "audio", "avg_frame_rate": "0/0",
             "duration": "2.000000"}""";

    static String format(String name, String major, String compatible, String duration) {
        return """
                "format": {"filename": "/tmp/job-1/source.mp4", "nb_streams": 2, "format_name": "%s",
                  "duration": %s, "size": "51234",
                  "tags": {"major_brand": "%s", "minor_version": "512", "compatible_brands": "%s"}}"""
                .formatted(name, duration, major, compatible);
    }

    static String picture(int width, int height, String extra) {
        return """
                {"index": 0, "codec_name": "h264", "codec_type": "video", "width": %d, "height": %d,
                 "r_frame_rate": "30/1", "avg_frame_rate": "30/1", "duration": "2.000000",
                 "disposition": {"default": 1, "attached_pic": 0}%s}""".formatted(width, height, extra);
    }

    static String probed(String format, String... streams) {
        return "{\"streams\": [" + String.join(",", streams) + "], " + format + ", \"unknownLater\": {\"a\": 1}}";
    }

    static Probe.Verdict check(String json) throws Exception {
        return new Probe(new Ffprobe((command, folder, timeout) -> json), LADDER).check(Path.of("source.mp4"));
    }

    static Probe.Verdict rejected(Reason reason) {
        return new Probe.Rejected(reason);
    }

    @Test
    void aLandscape720pMp4WithSoundIsAcceptedWithItsFacts() throws Exception {
        assertThat(check(probed(MP4, picture(1280, 720, ""), SOUND)))
                .isEqualTo(new Probe.Accepted(new ProbeResult(1280, 720, 0, 30, 2.0, "h264", "aac")));
    }

    @Test
    void theFirstRuleThatFailsIsTheReason() throws Exception {
        String mov = format("mov,mp4,m4a,3gp,3g2,mj2", "qt  ", "qt  ", "\"2.0\"");
        assertThat(check(probed(mov, picture(720, 1280, "")))).isEqualTo(rejected(Reason.NOT_MP4));
        assertThat(check(probed(MP4, SOUND))).isEqualTo(rejected(Reason.NO_VIDEO));
        assertThat(check(probed(MP4, picture(720, 1280, "")))).isEqualTo(rejected(Reason.NO_AUDIO));
        assertThat(check(probed(MP4, picture(720, 900, ""), SOUND))).isEqualTo(rejected(Reason.NOT_LANDSCAPE));
        assertThat(check(probed(MP4, picture(1600, 900, ""), SOUND)))
                .isEqualTo(rejected(Reason.RESOLUTION_NOT_ACCEPTED));
    }

    @Test
    void onlyTheMp4FamilyWithAnMp4BrandIsMp4() throws Exception {
        String quickTime = format("mov,mp4,m4a,3gp,3g2,mj2", "qt  ", "qt  ", "\"2.0\"");
        String matroska = format("matroska,webm", "isom", "isom", "\"2.0\"");
        String compatibleOnly = format("mov,mp4,m4a,3gp,3g2,mj2", "M4V ", "M4V M4A mp42isom", "\"2.0\"");
        String threeGp = format("mov,mp4,m4a,3gp,3g2,mj2", "3gp4", "3gp4", "\"2.0\"");
        assertThat(check(probed(quickTime, picture(1280, 720, ""), SOUND))).isEqualTo(rejected(Reason.NOT_MP4));
        assertThat(check(probed(matroska, picture(1280, 720, ""), SOUND))).isEqualTo(rejected(Reason.NOT_MP4));
        assertThat(check(probed(threeGp, picture(1280, 720, ""), SOUND))).isEqualTo(rejected(Reason.NOT_MP4));
        assertThat(check(probed(compatibleOnly, picture(1280, 720, ""), SOUND)))
                .isInstanceOf(Probe.Accepted.class);
        assertThat(check("{\"streams\": [" + picture(1280, 720, "") + "," + SOUND + "]}"))
                .isEqualTo(rejected(Reason.NOT_MP4));
    }

    @Test
    void aCoverPictureIsNotTheVideo() throws Exception {
        String cover = """
                {"index": 0, "codec_name": "mjpeg", "codec_type": "video", "width": 1280, "height": 720,
                 "avg_frame_rate": "0/0", "disposition": {"attached_pic": 1}}""";
        assertThat(check(probed(MP4, cover, SOUND))).isEqualTo(rejected(Reason.NO_VIDEO));
    }

    @Test
    void theRotationDecidesTheDisplayedShape() throws Exception {
        String matrix90 = ", \"side_data_list\": [{\"side_data_type\": \"Display Matrix\", \"rotation\": -90}]";
        String matrix180 = ", \"side_data_list\": [{\"side_data_type\": \"Display Matrix\", \"rotation\": 180}]";
        String tag270 = ", \"tags\": {\"rotate\": \"270\"}";
        assertThat(check(probed(MP4, picture(1920, 1080, matrix90), SOUND))).isEqualTo(rejected(Reason.NOT_LANDSCAPE));
        assertThat(check(probed(MP4, picture(1920, 1080, tag270), SOUND))).isEqualTo(rejected(Reason.NOT_LANDSCAPE));
        assertThat(check(probed(MP4, picture(1920, 1080, matrix180), SOUND)))
                .isEqualTo(new Probe.Accepted(new ProbeResult(1920, 1080, 180, 30, 2.0, "h264", "aac")));
        assertThat(check(probed(MP4, picture(1080, 1920, matrix90), SOUND)))
                .isEqualTo(new Probe.Accepted(new ProbeResult(1920, 1080, 270, 30, 2.0, "h264", "aac")));
    }

    @Test
    void squareIsNotLandscape() throws Exception {
        assertThat(check(probed(MP4, picture(720, 720, ""), SOUND))).isEqualTo(rejected(Reason.NOT_LANDSCAPE));
    }

    @Test
    void everyLadderHeightIsAcceptedAndNoOther() throws Exception {
        for (int height : LADDER) {
            assertThat(check(probed(MP4, picture(height * 16 / 9, height, ""), SOUND)))
                    .isInstanceOf(Probe.Accepted.class);
        }
        for (int height : new int[] {1440, 900, 576, 719}) {
            assertThat(check(probed(MP4, picture(height * 2, height, ""), SOUND)))
                    .isEqualTo(rejected(Reason.RESOLUTION_NOT_ACCEPTED));
        }
    }

    @Test
    void theFirstSoundTrackIsUsed() throws Exception {
        String second = """
                {"index": 2, "codec_name": "opus", "codec_type": "audio"}""";
        Probe.Verdict verdict = check(probed(MP4, picture(1280, 720, ""), SOUND, second));
        assertThat(((Probe.Accepted) verdict).facts().audioCodec()).isEqualTo("aac");
    }

    @Test
    void aVariableFrameRateIsRoundedAndAMissingAverageFallsBackToTheBaseRate() throws Exception {
        String ntsc = picture(1280, 720, "")
                .replace("\"avg_frame_rate\": \"30/1\"", "\"avg_frame_rate\": \"30000/1001\"");
        String noAverage = picture(1280, 720, "").replace("\"avg_frame_rate\": \"30/1\"", "\"avg_frame_rate\": \"0/0\"")
                .replace("\"r_frame_rate\": \"30/1\"", "\"r_frame_rate\": \"25/1\"");
        assertThat(((Probe.Accepted) check(probed(MP4, ntsc, SOUND))).facts().fps()).isEqualTo(30);
        assertThat(((Probe.Accepted) check(probed(MP4, noAverage, SOUND))).facts().fps()).isEqualTo(25);
    }

    @Test
    void noLengthOrNoFrameRateIsNotMp4() throws Exception {
        String noFrames = picture(1280, 720, "").replace("\"30/1\"", "\"0/0\"");
        String noLength = picture(1280, 720, "").replace("\"duration\": \"2.000000\",", "");
        for (String duration : new String[] {"\"0.000000\"", "\"N/A\"", "null"}) {
            String format = format("mov,mp4,m4a,3gp,3g2,mj2", "isom", "isom", duration);
            assertThat(check(probed(format, noLength, SOUND))).isEqualTo(rejected(Reason.NOT_MP4));
        }
        assertThat(check(probed(MP4, noFrames, SOUND))).isEqualTo(rejected(Reason.NOT_MP4));
        assertThat(check(probed(MP4, picture(0, 0, ""), SOUND))).isEqualTo(rejected(Reason.NOT_MP4));
    }

    @Test
    void theStreamsLengthIsUsedWhenTheContainerHasNone() throws Exception {
        String format = format("mov,mp4,m4a,3gp,3g2,mj2", "isom", "isom", "\"N/A\"");
        assertThat(((Probe.Accepted) check(probed(format, picture(1280, 720, ""), SOUND))).facts().durationSec())
                .isEqualTo(2.0);
    }

    @Test
    void whatFfprobeCantReadIsNotMp4() throws Exception {
        Probe failing = new Probe(new Ffprobe((command, folder, timeout) -> {
            throw new Ffprobe.Unreadable("exit code 1");
        }), LADDER);
        assertThat(failing.check(Path.of("source.mp4"))).isEqualTo(rejected(Reason.NOT_MP4));
        assertThat(check("not json {")).isEqualTo(rejected(Reason.NOT_MP4));
        assertThat(check("{}")).isEqualTo(rejected(Reason.NOT_MP4));
    }

    @Test
    void ffprobeIsAskedForTheFileOnlyWithoutTheNetworkWithinTwoMinutes() throws Exception {
        Path source = Path.of("job-1", "source.mp4");
        List<List<String>> asked = new ArrayList<>();
        new Probe(new Ffprobe((command, folder, timeout) -> {
            asked.add(command);
            assertThat(timeout).isEqualTo(Duration.ofMinutes(2));
            return "{}";
        }), LADDER).check(source);
        assertThat(asked).containsExactly(List.of("ffprobe", "-v", "error", "-protocol_whitelist", "file",
                "-show_format", "-show_streams", "-of", "json", source.toAbsolutePath().toString()));
    }
}
