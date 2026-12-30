package com.sparta.worker.encode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.Container.ExecResult;

import com.sparta.contracts.events.ProcessVideo;
import com.sparta.worker.WorkerProperties;
import com.sparta.worker.encode.Ladder.Rendition;
import com.sparta.worker.probe.ProbeResult;
import com.sparta.worker.upload.StreamUploader;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * WRK-03 through the real FFmpeg of the Worker's image (FfmpegContainer), on generated clips with sound:
 * AC-1 (a 1080p clip: five renditions and one audio, 4 s segments, keyframes at the same moments in all), AC-2 (720p:
 * four), AC-3 (D122: the manifests name only files that exist, FFmpeg plays both to the end, the codec values match
 * the files), AC-4 (a command that stops moving is killed), and the edge cases: 240p, shorter than one segment, a
 * turned source, a file FFmpeg can't read.
 */
class EncodeRealFfmpegTest {

    static final WorkerProperties SETTINGS = new WorkerProperties(1, 300, 3,
            new WorkerProperties.S3("sparta-raw", "sparta-media", 32), LadderTest.LADDER,
            new WorkerProperties.Thumbnail(1280, 85), LadderTest.CMAF, new WorkerProperties.Audio(128),
            new WorkerProperties.Encode("veryfast", 10));
    static final Pattern EXTINF = Pattern.compile("#EXTINF:([0-9.]+),");

    static FfmpegContainer ffmpeg;
    static SimpleMeterRegistry meters;
    static Encoder encoder;
    static Path full;
    static List<Rendition> fullLadder;

    @BeforeAll
    static void makeTheClipsAndEncodeTheFullLadder() throws Exception {
        ffmpeg = new FfmpegContainer();
        meters = new SimpleMeterRegistry();
        encoder = new Encoder(new Ffmpeg(ffmpeg.launcher(), SETTINGS.encode().stallTimeout()), SETTINGS, meters);
        Files.createDirectories(ffmpeg.folder.resolve("clips"));
        clip("1080", "1920x1080", 10, "");
        clip("720", "1280x720", 10, "");
        clip("240", "426x240", 10, "");
        clip("short", "640x360", 3, "");
        clip("turned", "1280x720", 4, "");
        ffmpeg.shell("ffmpeg -v error -display_rotation:v:0 180 -i /work/clips/turned.mp4 -c copy "
                + "/work/clips/upside-down.mp4");
        Files.writeString(ffmpeg.folder.resolve("clips/broken.mp4"), "Week 3 notes: not a video.\n");

        full = ffmpeg.folder.resolve("s1080");
        fullLadder = encodeAll("1080", source(1920, 1080, 10), full);
    }

    @AfterAll
    static void close() throws IOException {
        ffmpeg.close();
    }

    // ── AC-1 ────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void ac1_a1080pClipGetsFiveRenditionsAndOneAudio_eachOnlyItsOwnFiles() throws Exception {
        assertThat(fullLadder).extracting(Rendition::height).containsExactly(1080, 720, 480, 360, 240);
        assertThat(names(full)).containsExactlyInAnyOrder("v1080", "v720", "v480", "v360", "v240", "audio",
                StreamUploader.MASTER_M3U8, StreamUploader.MANIFEST_MPD);
        for (String folder : List.of("v1080", "v720", "v480", "v360", "v240", "audio")) {
            assertThat(names(full.resolve(folder))).as(folder).containsExactlyInAnyOrder("init.mp4", "index.m3u8",
                    "seg_00001.m4s", "seg_00002.m4s", "seg_00003.m4s");
        }
        String master = Files.readString(full.resolve(StreamUploader.MASTER_M3U8));
        assertThat(master.lines().filter(line -> line.startsWith("#EXT-X-STREAM-INF:"))).hasSize(5);
        String mpd = Files.readString(full.resolve(StreamUploader.MANIFEST_MPD));
        assertThat(Pattern.compile("<Representation id=\"v").matcher(mpd).results()).hasSize(5);
    }

    @Test
    void ac1_theSegmentsAre4Seconds_theLastOneTheRest() throws Exception {
        for (String folder : List.of("v1080", "v720", "v480", "v360", "v240")) {
            assertThat(durations(full.resolve(folder))).as(folder).hasSize(3).satisfies(lengths -> {
                assertThat(lengths.get(0)).isCloseTo(4.0, within(0.01));
                assertThat(lengths.get(1)).isCloseTo(4.0, within(0.01));
                assertThat(lengths.get(2)).isCloseTo(2.0, within(0.05));
            });
        }
        assertThat(durations(full.resolve("audio")).stream().mapToDouble(Double::doubleValue).sum())
                .isCloseTo(10.0, within(0.1));
    }

    @Test
    void ac1_theKeyframesAreAtTheSameMomentsInEveryRendition_every2Seconds() throws Exception {
        for (String folder : List.of("v1080", "v720", "v480", "v360", "v240")) {
            String times = ffmpeg.shell("ffprobe -v error -select_streams v:0 -skip_frame nokey -show_entries "
                    + "frame=pts_time -of default=nw=1:nk=1 " + ffmpeg.inside(full.resolve(folder + "/index.m3u8")))
                    .getStdout();
            assertThat(times.lines().map(Double::parseDouble).toList()).as(folder)
                    .satisfiesExactly(
                            t -> assertThat(t).isCloseTo(0.0, within(0.02)),
                            t -> assertThat(t).isCloseTo(2.0, within(0.02)),
                            t -> assertThat(t).isCloseTo(4.0, within(0.02)),
                            t -> assertThat(t).isCloseTo(6.0, within(0.02)),
                            t -> assertThat(t).isCloseTo(8.0, within(0.02)));
        }
    }

    @Test
    void eachRunIsTimedAndItsSpeedRecorded() {
        assertThat(meters.find("worker.job").tag("step", "encode").timer().count()).isGreaterThanOrEqualTo(6);
        assertThat(meters.find("worker.encode.speed.ratio").tag("rendition", "v1080").summary().count())
                .isGreaterThanOrEqualTo(1);
    }

    // ── AC-2 and the edge cases ─────────────────────────────────────────────────────────────────────

    @Test
    void ac2_a720pClipGets720AndBelowOnly() throws Exception {
        Path streams = ffmpeg.folder.resolve("s720");

        encodeAll("720", source(1280, 720, 10), streams);

        assertThat(names(streams)).contains("v720", "v480", "v360", "v240", "audio").doesNotContain("v1080");
        assertThat(Files.readString(streams.resolve(StreamUploader.MASTER_M3U8)))
                .contains("RESOLUTION=1280x720").doesNotContain("1920x1080");
    }

    @Test
    void a240pClipGetsOneVideoRendition() throws Exception {
        Path streams = ffmpeg.folder.resolve("s240");

        encodeAll("240", source(426, 240, 10), streams);

        assertThat(names(streams)).contains("v240", "audio").doesNotContain("v360");
        assertThat(play(streams.resolve(StreamUploader.MASTER_M3U8)).getExitCode()).isZero();
    }

    @Test
    void aClipShorterThanOneSegmentIsOneSegment() throws Exception {
        Path streams = ffmpeg.folder.resolve("short");

        encodeAll("short", source(640, 360, 3), streams);

        assertThat(names(streams.resolve("v360"))).containsExactlyInAnyOrder("init.mp4", "index.m3u8",
                "seg_00001.m4s");
        assertThat(durations(streams.resolve("v360"))).singleElement().satisfies(length ->
                assertThat(length).isCloseTo(3.0, within(0.05)));
        assertThat(play(streams.resolve(StreamUploader.MANIFEST_MPD)).getExitCode()).isZero();
    }

    @Test
    void aTurnedSourceIsEncodedUpright() throws Exception {
        Path streams = ffmpeg.folder.resolve("upside-down");

        encodeAll("upside-down", new ProbeResult(1280, 720, 180, 30, 4.0, "h264", "aac"), streams);

        String stream = ffmpeg.shell("ffprobe -v error -select_streams v:0 -show_entries stream=width,height:"
                + "stream_side_data=rotation -of default=nw=1 " + ffmpeg.inside(streams.resolve("v720/index.m3u8")))
                .getStdout();
        assertThat(stream).contains("width=1280", "height=720").doesNotContain("rotation=-180", "rotation=180");
    }

    @Test
    void aFileFfmpegCantReadFailsTheTry() {
        Path streams = ffmpeg.folder.resolve("broken");

        assertThatThrownBy(() -> encoder.audio(job(), ffmpeg.folder.resolve("clips/broken.mp4"),
                source(1280, 720, 10), streams)).isExactlyInstanceOf(Ffmpeg.Failed.class)
                .hasMessageContaining("ffmpeg exit code");
    }

    // ── AC-3 ────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void ac3_theManifestsNameOnlyFilesThatExist() throws Exception {
        String master = Files.readString(full.resolve(StreamUploader.MASTER_M3U8));
        List<String> playlists = new ArrayList<>(master.lines().filter(line -> !line.startsWith("#")).toList());
        Matcher audio = Pattern.compile("URI=\"([^\"]+)\"").matcher(master);
        assertThat(audio.find()).isTrue();
        playlists.add(audio.group(1));
        assertThat(playlists).hasSize(6);
        for (String playlist : playlists) {
            Path index = full.resolve(playlist);
            String media = Files.readString(index);
            assertThat(media).as(playlist).contains("#EXT-X-MAP:URI=\"init.mp4\"", "#EXT-X-ENDLIST");
            assertThat(Integer.parseInt(media.replaceAll("(?s).*#EXT-X-VERSION:(\\d+).*", "$1")))
                    .isGreaterThanOrEqualTo(6);
            for (String file : media.lines().filter(line -> !line.isBlank() && !line.startsWith("#")).toList()) {
                assertThat(index.resolveSibling(file)).as(playlist + " → " + file).exists();
            }
        }

        String mpd = Files.readString(full.resolve(StreamUploader.MANIFEST_MPD));
        Matcher templates = Pattern.compile("initialization=\"([^\"]+)\" media=\"([^\"]+)\"").matcher(mpd);
        int checked = 0;
        while (templates.find()) {
            assertThat(full.resolve(templates.group(1))).exists();
            for (int number = 1; number <= 3; number++) {
                assertThat(full.resolve(templates.group(2).replace("$Number%05d$", "%05d".formatted(number))))
                        .exists();
            }
            checked++;
        }
        assertThat(checked).isEqualTo(6);
    }

    @Test
    void ac3_ffmpegPlaysTheHlsAndTheDashManifestToTheEnd() throws Exception {
        for (String manifest : List.of(StreamUploader.MASTER_M3U8, StreamUploader.MANIFEST_MPD)) {
            ExecResult played = play(full.resolve(manifest));
            assertThat(played.getExitCode()).as(manifest + ": " + played.getStderr()).isZero();
            String length = ffmpeg.shell("ffprobe -v error -show_entries format=duration -of csv=p=0 "
                    + ffmpeg.inside(full.resolve(manifest))).getStdout().strip();
            assertThat(Double.parseDouble(length)).as(manifest).isCloseTo(10.0, within(0.2));
        }
    }

    @Test
    void ac3_theCodecValuesOfTheManifestsAreTheFiles() throws Exception {
        for (Rendition rendition : fullLadder) {
            String stream = ffmpeg.shell("ffprobe -v error -select_streams v:0 -show_entries "
                    + "stream=codec_name,profile,level,width,height,pix_fmt -of default=nw=1 "
                    + ffmpeg.inside(full.resolve(rendition.folder() + "/index.m3u8"))).getStdout();
            assertThat(stream).as(rendition.folder()).contains("codec_name=h264", "profile=High",
                    "level=" + rendition.level().idc(), "width=" + rendition.width(),
                    "height=" + rendition.height(), "pix_fmt=yuv420p");
        }
        String audio = ffmpeg.shell("ffprobe -v error -select_streams a:0 -show_entries "
                + "stream=codec_name,profile,channels,sample_rate -of default=nw=1 "
                + ffmpeg.inside(full.resolve("audio/index.m3u8"))).getStdout();
        assertThat(audio).contains("codec_name=aac", "profile=LC", "channels=2", "sample_rate=48000");
    }

    // ── AC-4 ────────────────────────────────────────────────────────────────────────────────────────

    /**
     * A stuck FFmpeg, simulated: it keeps printing its progress block with the same position, never a new one. The
     * watchdog kills it in the container after the stall timeout (2 s here, 10 min on a pod) and the try fails.
     */
    @Test
    void ac4_aRunWithNoProgressIsKilledAfterTheStallTimeout() throws Exception {
        Ffmpeg watched = new Ffmpeg(ffmpeg.launcher(), Duration.ofSeconds(2));
        long started = System.nanoTime();

        assertThatThrownBy(() -> watched.run(List.of("sh", "-c", "while true; do echo frame=60; "
                + "echo out_time_us=2000000; echo progress=continue; sleep 0.2; done # stuck-601"), ffmpeg.folder))
                .isInstanceOf(Ffmpeg.Stalled.class);

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isBetween(Duration.ofSeconds(2),
                Duration.ofSeconds(15));
        String running = ffmpeg.exec("sh", "-c", "for p in /proc/[0-9]*; do tr '\\0' ' ' < $p/cmdline; echo; done")
                .getStdout();
        assertThat(running).doesNotContain("stuck-601");
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    /** As the pipeline will (step 3): audio, then each rendition from the highest, then the manifests. */
    static List<Rendition> encodeAll(String clip, ProbeResult facts, Path streams) throws Exception {
        Path source = ffmpeg.folder.resolve("clips/" + clip + ".mp4");
        Files.createDirectories(streams);
        ProcessVideo job = job();
        List<Rendition> ladder = encoder.ladder(facts);
        encoder.audio(job, source, facts, streams);
        for (Rendition rendition : ladder) {
            encoder.video(job, source, facts, rendition, streams);
        }
        encoder.manifests(ladder, facts, streams);
        return ladder;
    }

    static void clip(String name, String size, int seconds, String extra) throws Exception {
        ffmpeg.shell("ffmpeg -v error -f lavfi -i testsrc2=size=" + size + ":rate=30:duration=" + seconds
                + " -f lavfi -i sine=frequency=440:duration=" + seconds + " -c:v libx264 -preset ultrafast "
                + "-pix_fmt yuv420p -c:a aac -shortest " + extra + " /work/clips/" + name + ".mp4");
    }

    static ExecResult play(Path manifest) throws Exception {
        return ffmpeg.exec("ffmpeg", "-v", "error", "-i", ffmpeg.inside(manifest), "-map", "0", "-f", "null", "-");
    }

    static List<String> names(Path folder) throws IOException {
        try (Stream<Path> files = Files.list(folder)) {
            return files.map(file -> file.getFileName().toString()).toList();
        }
    }

    static List<Double> durations(Path folder) throws IOException {
        return EXTINF.matcher(Files.readString(folder.resolve("index.m3u8"))).results()
                .map(match -> Double.parseDouble(match.group(1))).toList();
    }

    static ProbeResult source(int width, int height, double seconds) {
        return new ProbeResult(width, height, 0, 30, seconds, "h264", "aac");
    }

    static ProcessVideo job() {
        UUID videoId = UUID.randomUUID();
        return new ProcessVideo(UUID.randomUUID(), videoId, 1, "raw/" + videoId + "/source.mp4", null, null);
    }
}
