package com.sparta.worker.upload;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.sparta.worker.WorkerProperties;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.transfer.s3.S3TransferManager;
import software.amazon.awssdk.transfer.s3.model.CompletedDirectoryUpload;
import software.amazon.awssdk.transfer.s3.model.DirectoryUpload;
import software.amazon.awssdk.transfer.s3.model.FailedFileUpload;
import software.amazon.awssdk.transfer.s3.model.UploadFileRequest;

/**
 * Publishes a job's stream files to sparta-media (WRK-05, §5.2). Each finished rendition's folder starts uploading at
 * once, with worker.s3.parallel-puts PUTs at once, while the next rendition encodes. At the end every folder is waited
 * for; only when all of them are complete do the three final files follow, one after another (D95):
 *
 * <pre>
 * folder(temp/v1080)  folder(temp/v720) ...       streams/{id}/v1080/…, streams/{id}/v720/…   (in the background)
 * finish(temp)        wait for every folder        a failed file → IOException, the try fails (WRK-06)
 *                     meta.json → manifest.mpd → master.m3u8                                  (the done marker last)
 * </pre>
 *
 * master.m3u8 is written last, so the done marker (master.m3u8 and meta.json, WRK-01) means every file is there. A try
 * again writes the same keys. Use one {@link Upload} per job, in try-with-resources: one left unfinished (the encode
 * failed) cancels what is still uploading.
 */
@Component
public class StreamUploader {

    public static final String META_JSON = "meta.json";
    public static final String MANIFEST_MPD = "manifest.mpd";
    public static final String MASTER_M3U8 = "master.m3u8";
    /** In this order, after every rendition (D95). */
    static final List<String> FINAL_FILES = List.of(META_JSON, MANIFEST_MPD, MASTER_M3U8);

    /** The same timer as the job's other steps (JobRunner): worker_job_seconds{step=upload}. */
    static final String STEP_TIME = "worker.job";
    /** worker_upload_objects_total in Prometheus. */
    static final String OBJECTS = "worker.upload.objects";

    private final S3TransferManager transfers;
    private final String mediaBucket;
    private final Timer time;
    private final Counter objectCounter;

    @Autowired
    public StreamUploader(S3TransferManager transfers, WorkerProperties settings, MeterRegistry meters) {
        this(transfers, settings.s3().mediaBucket(), meters);
    }

    StreamUploader(S3TransferManager transfers, String mediaBucket, MeterRegistry meters) {
        this.transfers = transfers;
        this.mediaBucket = mediaBucket;
        this.time = Timer.builder(STEP_TIME).tag("step", "upload").description("Time of one job step")
                .publishPercentileHistogram().register(meters);
        this.objectCounter = Counter.builder(OBJECTS).description("Stream files written to sparta-media").register(meters);
    }

    /** The upload of one job's streams to {@code streams/{videoId}/}. */
    public Upload start(UUID videoId) {
        return new Upload(videoId);
    }

    static String streamKey(UUID videoId, String name) {
        return "streams/" + videoId + "/" + name;
    }

    /** One job's upload: its folders, running, then the final files. Not shared between threads. */
    public final class Upload implements AutoCloseable {

        private record Folder(String name, DirectoryUpload transfer, AtomicInteger files) {
        }

        private final UUID videoId;
        private final List<Folder> folders = new ArrayList<>();
        private boolean ended;

        private Upload(UUID videoId) {
            this.videoId = videoId;
        }

        /**
         * Starts uploading {@code folder} to {@code streams/{videoId}/<folder name>/} and returns at once. Every file
         * gets its headers ({@link ObjectHeaders}); a file of another kind fails this folder (D94).
         */
        public void folder(Path folder) {
            requireOpen();
            String name = folder.getFileName().toString();
            AtomicInteger files = new AtomicInteger();
            DirectoryUpload transfer = transfers.uploadDirectory(request -> request.source(folder)
                    .bucket(mediaBucket).s3Prefix(streamKey(videoId, name))
                    .uploadFileRequestTransformer(file -> {
                        UploadFileRequest built = file.build();
                        file.putObjectRequest(ObjectHeaders.withHeaders(built.putObjectRequest(), built.source()));
                        files.incrementAndGet();
                    }));
            folders.add(new Folder(name, transfer, files));
        }

        /**
         * Waits for every folder, then PUTs meta.json, manifest.mpd and master.m3u8 from {@code finals}, one after
         * another. The time this takes is the upload step's time: what the upload adds to the job after the last
         * encode (worker_job_seconds{step=upload}).
         *
         * @throws IOException when a file still failed after its retries, or a final file is missing: the final files
         *                     are then not written, so there is no done marker and the try fails
         */
        public void finish(Path finals) throws IOException, InterruptedException {
            requireOpen();
            ended = true;
            Timer.Sample started = Timer.start();
            IOException failed = null;
            for (Folder folder : folders) {               // all of them, even after a failure: none still reads files
                IOException problem = await(folder);
                failed = failed == null ? problem : failed;
            }
            if (failed != null) {
                throw failed;
            }
            for (String name : FINAL_FILES) {
                put(finals.resolve(name));
            }
            started.stop(time);
        }

        /** An upload not finished (the encode failed, or finish was interrupted) is cancelled. */
        @Override
        public void close() {
            ended = true;
            for (Folder folder : folders) {
                folder.transfer().completionFuture().cancel(true);
            }
        }

        private IOException await(Folder folder) throws InterruptedException {
            try {
                CompletedDirectoryUpload done = folder.transfer().completionFuture().get();
                List<FailedFileUpload> failures = done.failedTransfers();
                if (!failures.isEmpty()) {
                    FailedFileUpload first = failures.getFirst();
                    return new IOException("stream upload of " + folder.name() + ": " + failures.size()
                            + " files failed after their retries, first " + first.request().source().getFileName(),
                            first.exception());
                }
                objectCounter.increment(folder.files().get());
                return null;
            } catch (ExecutionException e) {
                return new IOException("stream upload of " + folder.name() + " failed", e.getCause());
            } catch (InterruptedException e) {
                close();
                throw e;
            }
        }

        private void put(Path file) throws IOException, InterruptedException {
            if (!Files.isRegularFile(file)) {
                throw new IOException("final stream file missing: " + file.getFileName());
            }
            PutObjectRequest request = ObjectHeaders.withHeaders(PutObjectRequest.builder().bucket(mediaBucket)
                    .key(streamKey(videoId, file.getFileName().toString())).build(), file);
            CompletableFuture<?> done = transfers.uploadFile(upload -> upload.source(file).putObjectRequest(request))
                    .completionFuture();
            try {
                done.get();
            } catch (ExecutionException e) {
                throw new IOException("upload of " + file.getFileName() + " failed", e.getCause());
            } catch (InterruptedException e) {
                done.cancel(true);
                throw e;
            }
            objectCounter.increment();
        }

        private void requireOpen() {
            if (ended) {
                throw new IllegalStateException("the upload of video " + videoId + " has ended");
            }
        }
    }
}
