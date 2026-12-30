package org.qw3rtrun.p3d.frontend;

import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * The configuration this module's {@code @SpringBootTest} and {@code @WebFluxTest} classes find by
 * searching up the package tree. It exists in test scope only: the application is assembled by
 * {@code StandaloneApp} in {@code :app}, and a second {@code @SpringBootApplication} in main sources
 * sat under its component scan. What the controllers need from other submodels comes from
 * {@link BootVuejsApplicationTests.Collaborators}.
 */
@SpringBootApplication
class WebUiTestApplication {
}
