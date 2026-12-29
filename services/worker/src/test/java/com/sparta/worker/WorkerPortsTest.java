package com.sparta.worker;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;

/**
 * The Worker's one web server is the management port (WRK-01: no API): with the real settings the server port and the
 * management port are the same, so Spring Boot runs one server. A RANDOM_PORT test gives each its own random port,
 * so this is checked on the settings, without a server.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(TestJobs.class)
class WorkerPortsTest {

    @Autowired
    Environment environment;

    @Test
    void theServerPortIsTheManagementPort() {
        assertThat(environment.getProperty("server.port"))
                .isEqualTo(environment.getProperty("management.server.port"))
                .isEqualTo(environment.getProperty("sparta.service.management-port"))
                .isEqualTo("8081");
    }
}
