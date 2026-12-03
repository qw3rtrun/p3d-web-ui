package org.qw3rtrun.p3d.frontend;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.time.Duration;

/**
 * The {@code local} profile's auto-login, and the one thing it must not do - issue #181.
 *
 * <p>{@code LocalDevAutoLogin} is declared as a {@code @Bean WebFilter}, and <strong>a
 * {@code WebFilter} bean is a global filter as well as whatever a chain does with it</strong>:
 * {@code WebHttpHandlerBuilder} collects every such bean from the context, and Spring Security's
 * whole chain is itself one filter at order {@code -100}, so the global copy runs
 * <em>after</em> the chain that a request was matched by. Under the {@code local} profile that copy
 * was overwriting whatever the chain had authenticated, including a resolved printer - measured
 * live on 2026-12-03 as {@code GET /octoprint/api/printer} answering <strong>500</strong> with
 * {@code Cannot cast UsernamePasswordAuthenticationToken to PrinterApiKeyAuthentication}, against a
 * valid key, on a build whose every other test was green.
 *
 * <p>Nothing could have caught that except a run under the profile, which is why this class exists
 * and why it is bound to a real port: {@code OctoPrintSecurityTest} runs under no profile, so the
 * global filter is not even in its context.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("local")
@Import(BootVuejsApplicationTests.Collaborators.class)
class LocalProfileAutoLoginTest {

    @Value("${local.server.port}")
    private int port;

    private WebTestClient web;

    @BeforeEach
    void bindToTheRealServer() {
        web = WebTestClient.bindToServer().baseUrl("http://localhost:" + port)
                .responseTimeout(Duration.ofSeconds(20)).build();
    }

    /**
     * <strong>A printer key still names a printer under the local profile.</strong> The body is the
     * claim: {@code Collaborators.forMachine} throws for any machine but the slicer's own, so a
     * request whose identity was replaced by the administrator reads as a 500 rather than as
     * somebody else's job.
     */
    @Test
    void anAutoLoginDoesNotOverwriteAResolvedPrinter() {
        web.get().uri("/octoprint/api/job")
                .header("X-Api-Key", BootVuejsApplicationTests.Collaborators.SLICER_KEY)
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.job.file.name")
                .isEqualTo(BootVuejsApplicationTests.Collaborators.SLICER_MACHINES_JOB);
    }

    /** And a slicer still needs a real key: no auto-login could say which machine it meant. */
    @Test
    void theAutoLoginIsStillNoSubstituteForAKey() {
        web.get().uri("/octoprint/api/job").exchange().expectStatus().isUnauthorized();
    }

    /**
     * The convenience itself is unchanged - a browser arrives signed in as the administrator. The
     * useful signal is <strong>500</strong>: the roster stub throws on every call, so reaching it
     * proves the request got past authorisation, where a 401 or a 302 would prove it did not.
     */
    @Test
    void aBrowserStillArrivesSignedInAsTheAdministrator() {
        web.get().uri("/api-manager").exchange().expectStatus().is5xxServerError();
    }
}
