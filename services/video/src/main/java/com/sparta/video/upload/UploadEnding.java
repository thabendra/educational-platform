package com.sparta.video.upload;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.sparta.video.upload.UploadCredentials.EndState;
import com.sparta.video.upload.UploadStore.UploadRow;

/**
 * What follows an upload's end once its transaction committed (cancel VID-05, the sweeper VID-06; decision D144 a):
 * the S3 multipart upload aborted (3 attempts), the raw thumbnail deleted, and the credential ended (it can only hear
 * the result for 10 minutes) or deleted. None of it throws: a failure is logged, the lifecycle rule (1 day) and the
 * raw cleanup (VID-22) remove what is left, and an unmarked credential still meets a row that is gone.
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class UploadEnding {

    private static final Logger log = LoggerFactory.getLogger(UploadEnding.class);

    private final RawStorage storage;
    private final UploadCredentials credentials;

    public UploadEnding(RawStorage storage, UploadCredentials credentials) {
        this.storage = storage;
        this.credentials = credentials;
    }

    /**
     * @param state how the credential ends (CANCELLED, ENDED); null deletes it (a suspended or removed vendor)
     */
    public void cleanUp(UploadRow upload, EndState state) {
        storage.abort(upload.videoId(), upload.s3UploadId());
        storage.deleteThumbnail(upload.videoId(), upload.thumbnailExt());
        try {
            if (state == null) {
                credentials.delete(upload.credentialHash());
            } else {
                credentials.end(upload.credentialHash(), state);
            }
        } catch (RuntimeException e) {   // Redis down: the row is gone, so a repeat finds the upload ended
            log.atWarn().addKeyValue("event", "upload.credential_not_ended").addKeyValue("videoId", upload.videoId())
                    .log("upload.credential_not_ended: the upload is gone anyway");
        }
    }
}
