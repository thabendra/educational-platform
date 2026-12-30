package com.sparta.worker.job;

import java.io.IOException;
import java.nio.file.Path;

import com.sparta.contracts.events.ProcessVideo;
import com.sparta.contracts.events.ProcessingResult.Reason;

/**
 * The work between the download and the done marker (D79): WRK-04 thumbnail, WRK-02 probe, WRK-03 encode with WRK-05
 * upload, and last meta.json and the master manifests in sparta-media (the done marker). {@link JobRunner} gives the
 * steps a {@link Workspace} and, when they return, reports DONE from the marker they wrote; a file they refuse is
 * reported REJECTED ({@link Rejected}).
 */
@FunctionalInterface
public interface JobSteps {

    /**
     * The raw file is gone: the vendor deleted the video while it was prepared (FR-PR-03). The job stops without a
     * result; Video already handles the delete.
     */
    final class RawMissing extends Exception {

        public RawMissing() {
            super("the raw file is gone");
        }
    }

    /**
     * The file can't be published (WRK-02 probe, WRK-04 thumbnail): a known result, not an error, so it is reported
     * REJECTED with the reason and never retried (§5.2, D88).
     */
    final class Rejected extends Exception {

        private final Reason reason;

        /** @param reason a rejection reason of events.yaml: not INTERNAL (that is FAILED) or UNKNOWN */
        public Rejected(Reason reason) {
            super("rejected: " + reason);
            if (reason == null || reason == Reason.INTERNAL || reason == Reason.UNKNOWN) {
                throw new IllegalArgumentException("not a rejection reason: " + reason);
            }
            this.reason = reason;
        }

        public Reason reason() {
            return reason;
        }
    }

    /**
     * One job's place to work.
     *
     * <p>{@code folder} is the job's own temp folder (in the emptyDir, wiped after the job); {@code source} is the raw
     * file, downloaded and checked. Call {@link #checkRaw} before each rendition.
     */
    final class Workspace {

        private final ProcessVideo job;
        private final Path folder;
        private final Path source;
        private final MediaStore store;

        Workspace(ProcessVideo job, Path folder, Path source, MediaStore store) {
            this.job = job;
            this.folder = folder;
            this.source = source;
            this.store = store;
        }

        public ProcessVideo job() {
            return job;
        }

        public Path folder() {
            return folder;
        }

        public Path source() {
            return source;
        }

        /** HEAD raw/{videoId}/source.mp4 (WRK-01: before each rendition). */
        public void checkRaw() throws RawMissing {
            if (!store.rawExists(job.videoId())) {
                throw new RawMissing();
            }
        }
    }

    void run(Workspace workspace) throws IOException, InterruptedException, RawMissing, Rejected;
}
