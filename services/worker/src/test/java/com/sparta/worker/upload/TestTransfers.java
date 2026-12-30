package com.sparta.worker.upload;

import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.transfer.s3.S3TransferManager;

/** The Worker's own CRT client and transfer manager (TransferConfiguration) for tests in other packages. */
public final class TestTransfers {

    private TestTransfers() {
    }

    public static S3AsyncClient crt(AwsCredentialsProvider credentials, Region region, String endpoint) {
        return TransferConfiguration.crtClient(credentials, () -> region, 32, endpoint, true).build();
    }

    public static S3TransferManager manager(S3AsyncClient client) {
        return new TransferConfiguration().streamTransferManager(client);
    }
}
