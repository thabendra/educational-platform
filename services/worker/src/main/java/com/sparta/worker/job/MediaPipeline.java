package com.sparta.worker.job;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.springframework.stereotype.Component;

import com.sparta.contracts.events.ProcessVideo;
import com.sparta.worker.encode.Encoder;
import com.sparta.worker.encode.Ladder.Rendition;
import com.sparta.worker.probe.Probe;
import com.sparta.worker.probe.ProbeResult;
import com.sparta.worker.thumbnail.Thumbnail;
import com.sparta.worker.upload.StreamUploader;

/**
 * The job's steps, joined (WRK-03, D124, §5.2): what {@link JobRunner} runs between the download and the result.
 *
 * <pre>
 * WRK-04 thumbnail    the card image → its key           THUMBNAIL_MISSING / THUMBNAIL_INVALID → REJECTED
 * WRK-02 probe        the source's facts                 NOT_MP4, NO_AUDIO, … → REJECTED
 * WRK-03 encode       audio, then each rendition from the highest; before each one the raw file is checked
 *                     (WRK-01: gone → no result), and each finished folder starts uploading (WRK-05)
 *        manifests    master.m3u8, manifest.mpd and meta.json in the job's folder
 * WRK-05 finish       every folder waited for, then meta.json → manifest.mpd → master.m3u8: the done marker
 * </pre>
 *
 * An error anywhere fails the try (WRK-06 retries it); the upload still running is cancelled. A try again writes the
 * same keys.
 */
@Component
public class MediaPipeline implements JobSteps {

    /** The job's stream files, under its own folder (wiped after the job). */
    static final String STREAMS = "streams";

    private final Thumbnail thumbnail;
    private final Probe probe;
    private final Encoder encoder;
    private final StreamUploader uploader;

    public MediaPipeline(Thumbnail thumbnail, Probe probe, Encoder encoder, StreamUploader uploader) {
        this.thumbnail = thumbnail;
        this.probe = probe;
        this.encoder = encoder;
        this.uploader = uploader;
    }

    @Override
    public void run(Workspace workspace) throws IOException, InterruptedException, RawMissing, Rejected {
        ProcessVideo job = workspace.job();
        String thumbnailKey = thumbnail.make(job);
        ProbeResult facts = switch (probe.check(workspace.source())) {
            case Probe.Accepted accepted -> accepted.facts();
            case Probe.Rejected rejected -> throw new Rejected(rejected.reason());
        };
        List<Rendition> ladder = encoder.ladder(facts);
        Path streams = Files.createDirectories(workspace.folder().resolve(STREAMS));
        try (StreamUploader.Upload upload = uploader.start(job.videoId())) {
            workspace.checkRaw();
            upload.folder(encoder.audio(job, workspace.source(), facts, streams));
            for (Rendition rendition : ladder) {
                workspace.checkRaw();
                upload.folder(encoder.video(job, workspace.source(), facts, rendition, streams));
            }
            encoder.manifests(ladder, facts, streams);
            Files.writeString(streams.resolve(StreamUploader.META_JSON), meta(job, ladder, facts, thumbnailKey).json(),
                    StandardCharsets.UTF_8);
            upload.finish(streams);
        }
    }

    /** meta.json: what the DONE result tells Video (WRK-06); the length in whole seconds, rounded. */
    static StreamMeta meta(ProcessVideo job, List<Rendition> ladder, ProbeResult facts, String thumbnailKey) {
        String streams = "streams/" + job.videoId() + "/";
        return new StreamMeta(ladder.stream().map(Rendition::height).toList(),
                (int) Math.round(facts.durationSec()), facts.width(), facts.height(),
                streams + StreamUploader.MASTER_M3U8, streams + StreamUploader.MANIFEST_MPD, thumbnailKey);
    }
}
