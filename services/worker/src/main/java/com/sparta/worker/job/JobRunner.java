package com.sparta.worker.job;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.UUID;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.sparta.contracts.events.ProcessVideo;
import com.sparta.contracts.events.ProcessingResult.Reason;
import com.sparta.worker.WorkerProperties;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * The rules of one job (WRK-01 main flow 2 to 6), run by {@link JobPoller} while the message stays hidden:
 *
 * <pre>
 * receive count above worker.max-attempts → FAILED at once, no work          (outcome failed,     AC-6)
 * done marker in sparta-media            → DONE from meta.json, no work      (outcome done_again, AC-3)
 * HEAD raw → 404                         → stop: no result                   (outcome raw_missing, AC-4)
 * download raw to the job's temp folder (checked) → {@link JobSteps} (raw checked before each rendition)
 *   → the steps refuse the file          → REJECTED with the reason, no retry (outcome rejected, WRK-02)
 *   → the done marker must now exist     → DONE from meta.json               (outcome done,       AC-1)
 * anything else thrown                   → the poller lets the message go    (outcome retry)
 * </pre>
 *
 * Returning means the message is deleted; the result is sent before that (NFR-RE-07). The temp folder is wiped after
 * every job, and a folder a crashed job left is wiped before the next one.
 */
@Component
public class JobRunner implements JobHandler {

    private static final Logger log = LoggerFactory.getLogger(JobRunner.class);
    static final String JOBS = "worker.jobs";
    static final String STEP_TIME = "worker.job";
    /** worker_rejected_total{reason} in Prometheus (WRK-02). */
    static final String REJECTIONS = "worker.rejected";
    static final String FOLDER_PREFIX = "job-";

    private final MediaStore store;
    private final JobSteps steps;
    private final ResultReporter reporter;
    private final int maxAttempts;
    private final Path temp;
    private final MeterRegistry meters;
    private final Timer download;

    @Autowired
    public JobRunner(MediaStore store, JobSteps steps, ResultReporter reporter, WorkerProperties settings,
            MeterRegistry meters) {
        this(store, steps, reporter, settings.maxAttempts(), Path.of(System.getProperty("java.io.tmpdir")), meters);
    }

    /** @param temp where the job folders go: /tmp, the emptyDir of tmp.sizeLimit (chart) */
    JobRunner(MediaStore store, JobSteps steps, ResultReporter reporter, int maxAttempts, Path temp,
            MeterRegistry meters) {
        this.store = store;
        this.steps = steps;
        this.reporter = reporter;
        this.maxAttempts = maxAttempts;
        this.temp = temp;
        this.meters = meters;
        this.download = Timer.builder(STEP_TIME).tag("step", "download").description("Time of one job step")
                .publishPercentileHistogram().register(meters);
    }

    @Override
    public void handle(Job job) throws IOException, InterruptedException {
        ProcessVideo message = job.message();
        UUID videoId = message.videoId();
        if (job.receiveCount() > maxAttempts) {
            log.atWarn().addKeyValue("event", "job.attempts_used").addKeyValue("jobId", message.jobId())
                    .addKeyValue("videoId", videoId).addKeyValue("receiveCount", job.receiveCount())
                    .log("job.attempts_used: FAILED without processing");
            reporter.failed(message);
            count("failed");
            return;
        }
        if (store.doneMarker(videoId)) {
            reporter.done(message, store.meta(videoId));
            count("done_again");
            return;
        }
        if (!store.rawExists(videoId)) {
            rawMissing(message);
            return;
        }
        wipeLeftovers();
        Path folder = Files.createTempDirectory(temp, FOLDER_PREFIX + message.jobId() + "-");
        try {
            work(message, folder);
        } catch (IOException | RuntimeException e) {
            count("retry");
            throw e;
        } finally {
            wipe(folder);
        }
    }

    private void work(ProcessVideo message, Path folder) throws IOException, InterruptedException {
        UUID videoId = message.videoId();
        try {
            Path source = folder.resolve("source.mp4");
            Timer.Sample started = Timer.start(meters);
            if (!store.download(videoId, source)) {
                throw new JobSteps.RawMissing();
            }
            started.stop(download);
            steps.run(new JobSteps.Workspace(message, folder, source, store));
        } catch (JobSteps.RawMissing e) {
            rawMissing(message);
            return;
        } catch (JobSteps.Rejected e) {
            rejected(message, e.reason());
            return;
        }
        if (!store.doneMarker(videoId)) {
            throw new IllegalStateException("the steps ended without the done marker of video " + videoId);
        }
        reporter.done(message, store.meta(videoId));
        count("done");
    }

    /** Sent before the counters: a result that can't be sent is a failed try (retry), not a rejection. */
    private void rejected(ProcessVideo message, Reason reason) {
        log.atInfo().addKeyValue("event", "job.rejected").addKeyValue("jobId", message.jobId())
                .addKeyValue("videoId", message.videoId()).addKeyValue("reason", reason.value())
                .log("job.rejected: {}", reason.value());
        reporter.rejected(message, reason);
        Counter.builder(REJECTIONS).tag("reason", reason.value()).description("Files refused, by reason")
                .register(meters).increment();
        count("rejected");
    }

    private void rawMissing(ProcessVideo message) {
        log.atInfo().addKeyValue("event", "job.stopped_raw_missing").addKeyValue("jobId", message.jobId())
                .addKeyValue("videoId", message.videoId()).log("job.stopped_raw_missing");
        count("raw_missing");
    }

    private void count(String outcome) {
        Counter.builder(JOBS).tag("outcome", outcome).description("Jobs by how they ended").register(meters)
                .increment();
    }

    /** One job at a time per pod: any job folder still here was left by a crash (the emptyDir outlives it). */
    private void wipeLeftovers() throws IOException {
        try (DirectoryStream<Path> left = Files.newDirectoryStream(temp, FOLDER_PREFIX + "*")) {
            for (Path folder : left) {
                wipe(folder);
            }
        }
    }

    private static void wipe(Path folder) {
        try (Stream<Path> files = Files.walk(folder)) {
            files.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (IOException | UncheckedIOException e) {
            log.atWarn().addKeyValue("event", "job.wipe_failed").addKeyValue("error", e.getClass().getName())
                    .log("job.wipe_failed: the next job tries again");
        }
    }
}
