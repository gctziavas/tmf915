package org.etsi.osl.controllers.tmf915.deployment;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** mlflow.docker.allow-any-host is read from configuration. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "mlflow.docker.allow-any-host=true")
class DockerHostAllowAnyHostSpringTest {

    @Autowired
    private DockerHostRegistry registry;

    @Test
    void allowAnyHost_fromConfiguration() {
        assertTrue(registry.isAllowed("tcp://10.9.9.9:2375"));
    }
}
