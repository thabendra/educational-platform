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
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.sparta.contracts.events.ProcessVideo;
import com.sparta.contracts.events.ProcessingResult.Outcome;
import com.sparta.contracts.events.ProcessingResult.Reason;
import com.sparta.worker.WorkerProperties;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * The rules of one job (WRK-01 main flow 2 to 6, WRK-06's retry rule), run by {@link JobPoller} while the message
 * stays hidden:
 *
 * <pre>
 * done marker in sparta-media            → DONE from meta.json, no work      (outcome done_again, AC-3; first, D97)
 * receive count above worker.max-attempts → FAILED at once, no work          (outcome failed,     AC-6)
 * HEAD raw → 404                         → stop: no result                   (outcome raw_missing, AC-4)
 * download raw to the job's temp folder (checked) → {@link JobSteps} (raw checked before each rendition)
 *   → the steps refuse the file          → REJECTED with the reason, no retry (outcome rejected, WRK-02)
 *   → the done marker must now exist     → DONE from meta.json               (outcome done,       AC-1)
 * an error before receive max-attempts   → thrown: the poller lets it go     (outcome retry, worker_retries_total)
 * an error on receive max-attempts or later → FAILED INTERNAL               (outcome failed, FR-PR-06)
 * a result SQS does not accept           → {@link JobHandler.LeaveHidden}     (outcome result_unsent)
 * </pre>
 *
 * The done marker comes first (D97): a try that sent DONE and died before the delete is DONE again, never FAILED,
 * which could reach Video first and delete a published video. Returning means the message is deleted; the result is
 * sent before that (NFR-RE-07). The temp folder is wiped after every job, and a folder a crashed job left is wiped
 * before the next one.
 */
@Component
public class JobRunner implements JobHandler {

    private static final Logger log = LoggerFactory.getLogger(JobRunner.class);
    static final String JOBS = "worker.jobs";
    static final String STEP_TIME = "worker.job";
    /** worker_rejected_total{reason} in Prometheus (WRK-02). */
    static final String REJECTIONS = "worker.rejected";
    /** worker_retries_total in Prometheus: tries let go to run again (WRK-06). */
    static final String RETRIES = "worker.retries";
    static final String FOLDER_PREFIX = "job-";
    /** Never run: without steps the poller is idle. A job reaching it all the same fails its try, quietly retried. */
    private static final JobSteps NO_STEPS = workspace -> {
        throw new IllegalStateException("no job steps (WRK-03)");
    };

    private final MediaStore store;
    private final JobSteps steps;
    private final ResultReporter reporter;
    private final int maxAttempts;
    private final Path temp;
    private final MeterRegistry meters;
    private final Timer download;
    private final Counter retryCounter;

    /**
     * @param steps the step pipeline; none until WRK-03 joins it, and then the poller stays idle, so no job reaches
     *              this runner ({@link JobConsumerConfiguration})
     */
    @Autowired
    public JobRunner(MediaStore store, ObjectProvider<JobSteps> steps, ResultReporter reporter,
            WorkerProperties settings, MeterRegistry meters) {
        this(store, steps.getIfAvailable(() -> NO_STEPS), reporter, settings.maxAttempts(),
                Path.of(System.getProperty("java.io.tmpdir")), meters);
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
        this.retryCounter = Counter.builder(RETRIES).description("Tries let go to run again").register(meters);
    }

    @Override
    public void handle(Job job) throws IOException, InterruptedException, LeaveHidden {
        try {
            try {
                run(job);
            } catch (IOException | RuntimeException e) {
                if (e instanceof ResultReporter.Unsent unsent) {
                    throw unsent;                                // not an error of the job: see below
                }
                if (job.receiveCount() < maxAttempts) {
                    count("retry");
                    retryCounter.increment();
                    throw e;
                }
                lastTryFailed(job, e);
            }
        } catch (ResultReporter.Unsent e) {
            log.atWarn().addKeyValue("event", "job.result_unsent").addKeyValue("jobId", job.message().jobId())
                    .addKeyValue("videoId", job.message().videoId()).addKeyValue("receiveCount", job.receiveCount())
                    .log("job.result_unsent: the message comes back after the visibility timeout");
            count("result_unsent");
            throw new LeaveHidden(e);
        }
    }

    private void run(Job job) throws IOException, InterruptedException {
        ProcessVideo message = job.message();
        UUID videoId = message.videoId();
        if (store.doneMarker(videoId)) {
            String meta = store.meta(videoId);
            reporter.done(message, meta);
            sent(job, Outcome.DONE, null);
            count("done_again");
            return;
        }
        if (job.receiveCount() > maxAttempts) {
            log.atWarn().addKeyValue("event", "job.attempts_used").addKeyValue("jobId", message.jobId())
                    .addKeyValue("videoId", videoId).addKeyValue("receiveCount", job.receiveCount())
                    .log("job.attempts_used: FAILED without processing");
            reporter.failed(message);
            sent(job, Outcome.FAILED, Reason.INTERNAL);
            count("failed");
            return;
        }
        if (!store.rawExists(videoId)) {
            rawMissing(message);
            return;
        }
        wipeLeftovers();
        Path folder = Files.createTempDirectory(temp, FOLDER_PREFIX + message.jobId() + "-");
        try {
            work(job, folder);
        } finally {
            wipe(folder);
        }
    }

    private void work(Job job, Path folder) throws IOException, InterruptedException {
        ProcessVideo message = job.message();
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
            rejected(job, e.reason());
            return;
        }
        if (!store.doneMarker(videoId)) {
            throw new IllegalStateException("the steps ended without the done marker of video " + videoId);
        }
        reporter.done(message, store.meta(videoId));
        sent(job, Outcome.DONE, null);
        count("done");
    }

    /** FR-PR-06: the error came on the last try; FAILED INTERNAL ends the job (Video deletes what was uploaded). */
    private void lastTryFailed(Job job, Exception e) {
        ProcessVideo message = job.message();
        log.atWarn().addKeyValue("event", "job.failed").addKeyValue("jobId", message.jobId())
                .addKeyValue("videoId", message.videoId()).addKeyValue("receiveCount", job.receiveCount())
                .addKeyValue("error", e.getClass().getName()).log("job.failed: the last try failed");
        reporter.failed(message);
        sent(job, Outcome.FAILED, Reason.INTERNAL);
        count("failed");
    }

    /** Sent before the counters: a result that can't be sent is not counted as a rejection. */
    private void rejected(Job job, Reason reason) {
        ProcessVideo message = job.message();
        log.atInfo().addKeyValue("event", "job.rejected").addKeyValue("jobId", message.jobId())
                .addKeyValue("videoId", message.videoId()).addKeyValue("reason", reason.value())
                .log("job.rejected: {}", reason.value());
        reporter.rejected(message, reason);
        sent(job, Outcome.REJECTED, reason);
        Counter.builder(REJECTIONS).tag("reason", reason.value()).description("Files refused, by reason")
                .register(meters).increment();
        count("rejected");
    }

    private static void sent(Job job, Outcome outcome, Reason reason) {
        log.atInfo().addKeyValue("event", "job.result_sent").addKeyValue("jobId", job.message().jobId())
                .addKeyValue("videoId", job.message().videoId()).addKeyValue("outcome", outcome.value())
                .addKeyValue("reason", reason == null ? null : reason.value())
                .addKeyValue("receiveCount", job.receiveCount())
                .log("job.result_sent: {}", outcome.value());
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
