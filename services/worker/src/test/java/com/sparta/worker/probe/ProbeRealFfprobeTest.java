package com.sparta.worker.probe;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

import com.sparta.contracts.events.ProcessingResult.Reason;

/**
 * AC-1 to AC-3 through the real FFprobe (D84): the FFmpeg of the Worker's image (deploy/docker/Dockerfile.service:
 * eclipse-temurin:25-jre with Ubuntu's ffmpeg package), in a container without a network. FFmpeg in the same
 * container makes the clips; each file is probed as a job's source.mp4, with the arguments the Worker uses.
 */
@Testcontainers
class ProbeRealFfprobeTest {

    /** The same base and package as the Worker's image (JAVA_VERSION and EXTRA_PACKAGES=ffmpeg). */
    static final ImageFromDockerfile IMAGE = new ImageFromDockerfile("sparta-worker-ffmpeg-test", false)
            .withDockerfileFromBuilder(image -> image.from("eclipse-temurin:25-jre")
                    .run("apt-get update && apt-get install -y --no-install-recommends ffmpeg "
                            + "&& rm -rf /var/lib/apt/lists/*")
                    .build());

    @Container
    static final GenericContainer<?> FFMPEG = new GenericContainer<>(IMAGE).withNetworkMode("none")
            .withCommand("sleep", "infinity");

    static final String CLIP = "-f lavfi -i testsrc=size=%s:rate=30:duration=2";
    static final String SOUND = "-f lavfi -i sine=duration=2";
    static final String H264 = "-c:v libx264 -preset ultrafast -pix_fmt yuv420p";
    static final String HTTP_PLAYLIST = "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4,\nhttp://example.com/a.ts\n"
            + "#EXT-X-ENDLIST\n";
    static final String HTTP_CONCAT = "ffconcat version 1.0\nfile http://example.com/movie.mp4\n";

    @TempDir
    static Path clips;
    static Probe probe;

    @BeforeAll
    static void makeTheClips() throws Exception {
        make("ok720", CLIP.formatted("1280x720") + " " + SOUND + " " + H264 + " -c:a aac -shortest");
        make("no-sound", CLIP.formatted("1280x720") + " " + H264 + " -an");
        make("no-picture", SOUND + " -c:a aac -vn");
        make("vertical", CLIP.formatted("720x1280") + " " + SOUND + " " + H264 + " -c:a aac -shortest");
        make("square", CLIP.formatted("720x720") + " " + SOUND + " " + H264 + " -c:a aac -shortest");
        make("900p", CLIP.formatted("1600x900") + " " + SOUND + " " + H264 + " -c:a aac -shortest");
        make("quicktime", CLIP.formatted("1280x720") + " " + SOUND + " " + H264 + " -c:a aac -shortest -f mov");
        shell("ffmpeg -v error -display_rotation:v:0 90 -i /clips/ok720.mp4 -c copy /clips/rotated.mp4"
                + " && ffmpeg -v error -display_rotation:v:0 180 -i /clips/ok720.mp4 -c copy /clips/upside-down.mp4");
        for (String name : List.of("ok720", "no-sound", "no-picture", "vertical", "square", "900p", "quicktime",
                "rotated", "upside-down")) {
            FFMPEG.copyFileFromContainer("/clips/" + name + ".mp4", clips.resolve(name + ".mp4").toString());
        }
        Files.writeString(clips.resolve("text.mp4"), "Week 3 notes: not a video.\n");
        Files.writeString(clips.resolve("playlist.mp4"), HTTP_PLAYLIST);
        Files.writeString(clips.resolve("concat.mp4"), HTTP_CONCAT);
        probe = new Probe(new Ffprobe(ProbeRealFfprobeTest::inContainer), ProbeTest.LADDER);
    }

    static void make(String name, String arguments) throws Exception {
        shell("ffmpeg -v error " + arguments + " /clips/" + name + ".mp4");
    }

    static ExecResult shell(String command) throws Exception {
        ExecResult result = FFMPEG.execInContainer("sh", "-c", "mkdir -p /clips && " + command);
        assertThat(result.getExitCode()).as(result.getStderr()).isZero();
        return result;
    }

    /**
     * The Worker's command, run in the container on a copy of the file named like a job's raw file. The output comes
     * back on the exec's own pipe, so the folder is not needed there.
     */
    static String inContainer(List<String> command, Path folder, Duration timeout)
            throws Ffprobe.Unreadable, IOException, InterruptedException {
        ExecResult result = FFMPEG.execInContainer(inside(command).toArray(String[]::new));
        if (result.getExitCode() != 0) {
            throw new Ffprobe.Unreadable("exit code " + result.getExitCode());
        }
        return result.getStdout();
    }

    static List<String> inside(List<String> command) {
        List<String> inside = new ArrayList<>(command);
        String job = "/tmp/job-" + UUID.randomUUID() + "-source.mp4";
        FFMPEG.copyFileToContainer(MountableFile.forHostPath(inside.getLast()), job);
        inside.set(inside.size() - 1, job);
        return inside;
    }

    static Probe.Verdict check(String name) throws Exception {
        return probe.check(clips.resolve(name + ".mp4"));
    }

    @Test
    void ac1ALandscape720pMp4WithSoundIsAcceptedWithHeight720() throws Exception {
        Probe.Verdict verdict = check("ok720");
        assertThat(verdict).isInstanceOf(Probe.Accepted.class);
        ProbeResult facts = ((Probe.Accepted) verdict).facts();
        assertThat(facts.height()).isEqualTo(720);
        assertThat(facts).extracting(ProbeResult::width, ProbeResult::rotation, ProbeResult::fps,
                ProbeResult::videoCodec, ProbeResult::audioCodec).containsExactly(1280, 0, 30, "h264", "aac");
        assertThat(facts.durationSec()).isBetween(1.9, 2.2);
    }

    @Test
    void ac2FilesThatCantBePublishedAreRejectedWithTheirReason() throws Exception {
        assertThat(check("no-sound")).isEqualTo(new Probe.Rejected(Reason.NO_AUDIO));
        assertThat(check("no-picture")).isEqualTo(new Probe.Rejected(Reason.NO_VIDEO));
        assertThat(check("vertical")).isEqualTo(new Probe.Rejected(Reason.NOT_LANDSCAPE));
        assertThat(check("square")).isEqualTo(new Probe.Rejected(Reason.NOT_LANDSCAPE));
        assertThat(check("rotated")).isEqualTo(new Probe.Rejected(Reason.NOT_LANDSCAPE));
        assertThat(check("900p")).isEqualTo(new Probe.Rejected(Reason.RESOLUTION_NOT_ACCEPTED));
        assertThat(check("quicktime")).isEqualTo(new Probe.Rejected(Reason.NOT_MP4));
        assertThat(check("text")).isEqualTo(new Probe.Rejected(Reason.NOT_MP4));
    }

    @Test
    void aVideoTurnedUpsideDownStaysLandscape() throws Exception {
        ProbeResult upright = ((Probe.Accepted) check("ok720")).facts();
        assertThat(check("upside-down")).isEqualTo(new Probe.Accepted(new ProbeResult(1280, 720, 180, upright.fps(),
                upright.durationSec(), "h264", "aac")));
    }

    @Test
    void ac3FilesThatPointAtTheNetworkAreRejected() throws Exception {
        assertThat(check("playlist")).isEqualTo(new Probe.Rejected(Reason.NOT_MP4));
        assertThat(check("concat")).isEqualTo(new Probe.Rejected(Reason.NOT_MP4));
    }

    /**
     * FFmpeg's concat reader refuses a URL by itself; with that guard switched off the whitelist still stops it
     * before any connection: the network is never tried, whatever reader a file finds.
     */
    @Test
    void ac3TheWhitelistStopsTheNetworkBeforeAnyConnection() throws Exception {
        List<String> command = new ArrayList<>(inside(Ffprobe.command(clips.resolve("concat.mp4"))));
        command.addAll(command.size() - 1, List.of("-safe", "0"));
        ExecResult result = FFMPEG.execInContainer(command.toArray(String[]::new));
        assertThat(result.getExitCode()).isNotZero();
        assertThat(result.getStderr()).contains("Protocol 'http' not on whitelist 'file'");
    }
}
