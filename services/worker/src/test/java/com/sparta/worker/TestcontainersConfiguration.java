package com.sparta.worker;

import org.springframework.boot.test.context.TestConfiguration;

/**
 * Test containers for the worker. It has no database and no Redis (WRK-01);
 * a LocalStack container for SQS and S3 belongs here once PLT-02 is in place.
 */
@TestConfiguration(proxyBeanMethods = false)
class TestcontainersConfiguration {

}
