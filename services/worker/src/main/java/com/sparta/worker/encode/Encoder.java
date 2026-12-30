package com.sparta.worker.encode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.sparta.contracts.events.ProcessVideo;
import com.sparta.worker.WorkerProperties;
import com.sparta.worker.encode.Ladder.Rendition;
import com.sparta.worker.probe.ProbeResult;
import com.sparta.worker.upload.StreamUploader;

import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * Encodes one video's renditions as CMAF (WRK-03, A-16, D120): one FFmpeg run per rendition, into its own folder of
 * {@code streams} (the job's folder), ready for WRK-05's upload of that folder:
 *
 * <pre>
 * {streams}/v1080/init.mp4 seg_00001.m4s … index.m3u8     video: H.264 High, -level from the Ladder, forced keyframes
 * {streams}/audio/init.mp4 seg_00001.m4s … index.m3u8     audio: AAC-LC stereo 48 kHz (D-14)
 * {streams}/master.m3u8, manifest.mpd                      the whole ladder (Manifests), written by {@link #manifests}
 * </pre>
 *
 * FFmpeg's DASH muxer cuts the segments (worker.cmaf.segment-sec) and writes the HLS media playlist; its own
 * per-rendition manifest and master are deleted, so a folder holds only what is uploaded. Every run counts in
 * worker_job_seconds{step=encode} and worker_encode_speed_ratio (the source's length over the run's time; 1 or more
 * is real time) and logs rendition.done.
 */
@Component
public class Encoder {

    private static final Logger log = LoggerFactory.getLogger(Encoder.class);

    /** The DASH muxer's own files, in each folder until the run ends. */
    static final String MUXER_MPD = "stream.mpd";
    static final String MUXER_MASTER = "master.m3u8";
    static final String MUXER_PLAYLIST = "media_0.m3u8";

    private final Ffmpeg ffmpeg;
    private final WorkerProperties settings;
    private final MeterRegistry meters;
    private final Timer time;

    @Autowired
    public Encoder(WorkerProperties settings, MeterRegistry meters) {
        this(new Ffmpeg(Ffmpeg::local, settings.encode().stallTimeout()), settings, meters);
    }

    Encoder(Ffmpeg ffmpeg, WorkerProperties settings, MeterRegistry meters) {
        this.ffmpeg = ffmpeg;
        this.settings = settings;
        this.meters = meters;
        this.time = Timer.builder("worker.job").tag("step", "encode").description("Time of one job step")
                .register(meters);
    }

    /** The renditions of a probed source, highest first (Ladder). */
    public List<Rendition> ladder(ProbeResult source) {
        return Ladder.of(source, settings.ladder(), settings.cmaf());
    }

    /** Encodes one video rendition into {@code streams/v{height}} and gives that folder. */
    public Path video(ProcessVideo job, Path source, ProbeResult facts, Rendition rendition, Path streams)
            throws IOException, InterruptedException {
        return encode(job, source, facts, rendition.folder(), videoArguments(rendition, settings), streams);
    }

    /** Encodes the one audio rendition into {@code streams/audio} and gives that folder. */
    public Path audio(ProcessVideo job, Path source, ProbeResult facts, Path streams)
            throws IOException, InterruptedException {
        return encode(job, source, facts, Manifests.AUDIO, audioArguments(settings), streams);
    }

    /** Writes master.m3u8 and manifest.mpd of the whole ladder into {@code streams} (uploaded last, WRK-05). */
    public void manifests(List<Rendition> renditions, ProbeResult facts, Path streams) throws IOException {
        int audioKbps = settings.audio().bitrateKbps();
        Files.writeString(streams.resolve(StreamUploader.MASTER_M3U8), Manifests.master(renditions, audioKbps),
                StandardCharsets.UTF_8);
        Files.writeString(streams.resolve(StreamUploader.MANIFEST_MPD),
                Manifests.mpd(renditions, audioKbps, facts.durationSec(), settings.cmaf().segmentSec()),
                StandardCharsets.UTF_8);
    }

    static List<String> videoArguments(Rendition rendition, WorkerProperties settings) {
        return List.of("-map", "0:v:0", "-an", "-sn", "-dn",
                "-vf", "scale=" + rendition.width() + ":" + rendition.height(),
                "-r", String.valueOf(rendition.fps()), "-fps_mode", "cfr",
                "-c:v", "libx264", "-profile:v", "high", "-level:v", rendition.level().name(),
                "-preset", settings.encode().preset(), "-pix_fmt", "yuv420p",
                "-b:v", rendition.videoKbps() + "k", "-maxrate", rendition.maxrateKbps() + "k",
                "-bufsize", rendition.bufsizeKbps() + "k",
                "-g", String.valueOf(rendition.gop()), "-keyint_min", String.valueOf(rendition.gop()),
                "-sc_threshold", "0",
                "-force_key_frames", "expr:gte(t,n_forced*" + settings.cmaf().keyframeSec() + ")");
    }

    static List<String> audioArguments(WorkerProperties settings) {
        return List.of("-map", "0:a:0", "-vn", "-sn", "-dn",
                "-c:a", "aac", "-profile:a", "aac_low", "-b:a", settings.audio().bitrateKbps() + "k",
                "-ac", String.valueOf(Manifests.AUDIO_CHANNELS), "-ar", String.valueOf(Manifests.AUDIO_SAMPLE_RATE));
    }

    /** The whole command: the safe start, the input, the stream's arguments, the CMAF segmenter into the folder. */
    static List<String> command(Path source, List<String> arguments, Path folder, WorkerProperties settings) {
        List<String> command = new ArrayList<>(Ffmpeg.start());
        command.addAll(List.of("-i", source.toAbsolutePath().toString()));
        command.addAll(arguments);
        command.addAll(List.of("-map_metadata", "-1", "-map_chapters", "-1",
                "-f", "dash", "-seg_duration", String.valueOf(settings.cmaf().segmentSec()),
                "-use_template", "1", "-use_timeline", "0", "-single_file", "0", "-dash_segment_type", "mp4",
                "-hls_playlist", "1", "-init_seg_name", Manifests.INIT, "-media_seg_name", Manifests.SEGMENT_TEMPLATE,
                folder.resolve(MUXER_MPD).toAbsolutePath().toString()));
        return command;
    }

    private Path encode(ProcessVideo job, Path source, ProbeResult facts, String name, List<String> arguments,
            Path streams) throws IOException, InterruptedException {
        Path folder = Files.createDirectories(streams.resolve(name));
        long started = System.nanoTime();
        ffmpeg.run(command(source, arguments, folder, settings), streams);
        tidy(folder);
        long nanos = System.nanoTime() - started;
        time.record(Duration.ofNanos(nanos));
        double seconds = nanos / 1e9;
        DistributionSummary.builder("worker.encode.speed.ratio").tag("rendition", name)
                .description("The source's length over the encode's time (1 = real time)").register(meters)
                .record(facts.durationSec() / Math.max(seconds, 1e-3));
        log.atInfo().addKeyValue("event", "rendition.done").addKeyValue("jobId", job.jobId())
                .addKeyValue("videoId", job.videoId()).addKeyValue("rendition", name)
                .addKeyValue("seconds", String.format(Locale.ROOT, "%.1f", seconds))
                .log("rendition.done: {} in {} s", name, String.format(Locale.ROOT, "%.1f", seconds));
        return folder;
    }

    /** Keeps the upload's files: the media playlist as index.m3u8, without the muxer's own manifest and master. */
    static void tidy(Path folder) throws IOException {
        Path playlist = folder.resolve(MUXER_PLAYLIST);
        if (!Files.exists(playlist) || !Files.exists(folder.resolve(Manifests.INIT))) {
            throw new Ffmpeg.Failed("ffmpeg ended without " + MUXER_PLAYLIST + " and " + Manifests.INIT + " in "
                    + folder.getFileName());
        }
        Files.move(playlist, folder.resolve(Manifests.INDEX), StandardCopyOption.REPLACE_EXISTING);
        Files.deleteIfExists(folder.resolve(MUXER_MPD));
        Files.deleteIfExists(folder.resolve(MUXER_MASTER));
    }
}
