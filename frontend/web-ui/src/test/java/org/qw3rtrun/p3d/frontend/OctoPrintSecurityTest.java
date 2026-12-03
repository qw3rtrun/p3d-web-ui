package org.qw3rtrun.p3d.frontend;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.qw3rtrun.p3d.frontend.security.PrinterApiKeyAuthentication;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.BodyInserters;
import reactor.core.publisher.Mono;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The slicer's filter chain - issue #181, the second of the two pieces.
 *
 * <p>A slicer addresses one printer with one {@code X-Api-Key} header, and that is the <em>only</em>
 * thing that gets it in: no session, no CSRF token, no login form, and no role. So the claims here
 * are about a boundary rather than a feature, and the sharpest of them is the <strong>mutual</strong>
 * one - a browser session is worth nothing under {@code /octoprint/**}, and a printer's key is worth
 * nothing outside it. Two chains that overlapped in either direction would each hand out the other's
 * access, and {@code securityMatcher} scoping is only an exclusion if something says so.
 *
 * <p>{@link Placeholder} stands in for the OctoPrint controller that issue #181's follow-up work
 * adds: nothing is served under this prefix yet, so without it the only observable difference
 * between "authenticated" and "refused" would be 404 against 401 - true, but it would prove nothing
 * about the <em>resolved printer</em>, which is the whole point of authenticating by key. It reads
 * the machine back out of the security context exactly as the real controller will.
 *
 * <p>Bound to a real port, like {@code FarmSecurityTest}, because what is under test includes which
 * cookies the server does and does not issue.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({BootVuejsApplicationTests.Collaborators.class, OctoPrintSecurityTest.Placeholder.class})
class OctoPrintSecurityTest {

    /**
     * A placeholder for the real OctoPrint endpoints, in test scope only. It answers with the
     * machine the key resolved to, which is what the controller added later will read.
     */
    @TestConfiguration
    static class Placeholder {

        // No @Bean method for it: a @Component-annotated member class of a configuration class is
        // registered by the configuration class parser on its own, and declaring it both ways makes
        // two beans with the same mappings - "Ambiguous mapping. Cannot map 'whichMachine' method".
        @RestController
        public static class WhichMachine {

            @GetMapping("/octoprint/api/_which-machine")
            public Mono<String> get() {
                return machine();
            }

            // A POST as well, because a slicer's upload is one and it carries no CSRF token: the
            // farm's chain answers an anonymous write 403 before authentication is consulted, and
            // this chain must not.
            @PostMapping("/octoprint/api/_which-machine")
            public Mono<String> post() {
                return machine();
            }

            private static Mono<String> machine() {
                return ReactiveSecurityContextHolder.getContext()
                        .map(SecurityContext::getAuthentication)
                        .cast(PrinterApiKeyAuthentication.class)
                        .map(authentication -> authentication.machine().toString());
            }
        }
    }

    private static final String PATH = "/octoprint/api/_which-machine";

    @Value("${local.server.port}")
    private int port;

    private WebTestClient web;

    @BeforeEach
    void bindToTheRealServer() {
        web = WebTestClient.bindToServer().baseUrl("http://localhost:" + port)
                .responseTimeout(Duration.ofSeconds(20)).build();
    }

    // ---------------------------------------------------------------- the key gets in

    /** The key names the machine, which is why there is no printer id in the path. */
    @Test
    void aValidKeyAuthenticatesAndNamesItsMachine() {
        web.get().uri(PATH)
                .header("X-Api-Key", BootVuejsApplicationTests.Collaborators.SLICER_KEY)
                .exchange()
                .expectStatus().isOk()
                .expectBody(String.class)
                .isEqualTo(BootVuejsApplicationTests.Collaborators.SLICER_MACHINE.toString());
    }

    /** And a write gets through with no CSRF token, which is the whole reason CSRF is off here. */
    @Test
    void aValidKeyMayWriteWithNoCsrfToken() {
        web.post().uri(PATH)
                .header("X-Api-Key", BootVuejsApplicationTests.Collaborators.SLICER_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{}")
                .exchange()
                .expectStatus().isOk()
                .expectBody(String.class)
                .isEqualTo(BootVuejsApplicationTests.Collaborators.SLICER_MACHINE.toString());
    }

    /**
     * Nothing is remembered between requests: no {@code SESSION} cookie is issued, which is
     * {@code NoOpServerSecurityContextRepository} and the disabled request cache doing their job. A
     * session here would be a row in the farm's database per slicer request, and the
     * {@code WebSessionServerRequestCache} left at its default would have created one on every
     * <em>refused</em> request too.
     */
    @Test
    void nothingIsRememberedBetweenRequests() {
        var cookies = web.get().uri(PATH)
                .header("X-Api-Key", BootVuejsApplicationTests.Collaborators.SLICER_KEY)
                .exchange()
                .expectStatus().isOk()
                .returnResult(String.class)
                .getResponseCookies();

        assertNull(cookies.getFirst("SESSION"),
                "a slicer presents its key every time and must not be given a session: " + cookies);
        assertNull(cookies.getFirst("XSRF-TOKEN"),
                "nor a CSRF token for a chain that does not check one: " + cookies);
    }

    // ---------------------------------------------------------------- and nothing else does

    @Test
    void noKeyIsUnauthorized() {
        web.get().uri(PATH).exchange().expectStatus().isUnauthorized();
    }

    /**
     * An empty header is refused before the lookup is made, not treated as "the machine with no
     * key" - {@code findByApiKey(null)} would be {@code WHERE api_key IS NULL}.
     *
     * <p>Empty rather than whitespace: Netty validates outgoing header values and refuses
     * {@code "   "} at the client, with {@code Validation failed for header 'X-Api-Key'} - so a
     * whitespace-only key cannot reach a server over HTTP at all. The whitespace case is asserted
     * where it can be, on the service itself, in
     * {@code PrinterApiKeyPersistenceTest.theServiceRefusesAnAbsentKeyWithoutAsking}.
     */
    @Test
    void anEmptyKeyIsUnauthorized() {
        web.get().uri(PATH).header("X-Api-Key", "")
                .exchange().expectStatus().isUnauthorized();
    }

    @Test
    void aKeyNobodyHoldsIsUnauthorized() {
        web.get().uri(PATH).header("X-Api-Key", "not a key anybody was given")
                .exchange().expectStatus().isUnauthorized();
    }

    /**
     * An unauthenticated write is <strong>401, not 403</strong>, and the difference is the point:
     * {@code FarmSecurityTest.anAnonymousWriteIsRefusedForWantOfACsrfToken} asserts 403 for the same
     * shape of request under {@code /api-printer/**}, because that chain checks CSRF first. A 403
     * here would mean the browser's chain had been consulted after all.
     */
    @Test
    void anUnauthenticatedWriteIsRefusedForWantOfAKeyAndNotAToken() {
        web.post().uri(PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{}")
                .exchange()
                .expectStatus().isUnauthorized();
    }

    /**
     * The refusal is a bare 401 and never a redirect to the login page. A slicer follows redirects
     * and would receive 200 and a page of HTML - the same failure {@code entryPoint()} splits the
     * browser's chain to avoid, which is worth asserting separately here because this chain reaches
     * it by a different route (its own entry point, not the path test).
     */
    @Test
    void aRefusalIsNotADetourThroughTheLoginPage() {
        var result = web.get().uri(PATH).exchange()
                .expectStatus().isUnauthorized()
                .returnResult(String.class);

        assertNull(result.getResponseHeaders().getLocation(),
                "a slicer must be refused, not redirected");
    }

    // ---------------------------------------------------------------- the two chains do not overlap

    /**
     * <strong>A browser session is worth nothing here.</strong> This is what makes
     * {@code securityMatcher} an exclusion rather than a preference: the request is matched by the
     * slicer chain, so the farm chain - with its session, its {@code ROLE_ADMIN} and its
     * {@code anyExchange().authenticated()} - is never consulted, and an administrator with no key
     * is as anonymous as anyone else.
     */
    @Test
    void aSignedInAdministratorWithNoKeyIsStillRefused() {
        var session = signInAsAdmin();

        web.get().uri(PATH).cookie("SESSION", session)
                .exchange().expectStatus().isUnauthorized();
    }

    /**
     * And the converse: a printer's key is worth nothing outside {@code /octoprint/**}. The header is
     * simply not read by the farm's chain, so the roster still wants a signed-in person - without
     * this, a key leaked into a slicer profile on a shared machine would be a farm-wide credential.
     */
    @Test
    void aKeyDoesNotOpenTheRestOfTheFarm() {
        for (var uri : new String[]{"/api-manager", "/api-farm/stream", "/actuator/health", "/"}) {
            web.get().uri(uri)
                    .header("X-Api-Key", BootVuejsApplicationTests.Collaborators.SLICER_KEY)
                    .exchange()
                    .expectStatus().value(status -> assertTrue(status == 401 || status == 302,
                            uri + " answered " + status + " to a caller holding only a printer key"));
        }
    }

    // ---------------------------------------------------------------- the browser's sign-in

    // The same flow FarmSecurityTest performs, kept short because what is being proved here is only
    // that a genuine session exists to be ignored.
    private String signInAsAdmin() {
        var page = web.get().uri("/login").exchange()
                .expectStatus().isOk().returnResult(String.class);
        var csrf = page.getResponseCookies().getFirst("XSRF-TOKEN");
        assertNotNull(csrf, "the login page must issue a CSRF cookie or no form can be posted");

        var body = new LinkedMultiValueMap<String, String>();
        body.add("username", "admin");
        body.add("password", InMemoryFarmUsers.PASSWORD);
        body.add("_csrf", csrf.getValue());

        var result = web.post().uri("/login")
                .cookie("XSRF-TOKEN", csrf.getValue())
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(BodyInserters.fromFormData(body))
                .exchange()
                .returnResult(String.class);

        var session = result.getResponseCookies().getFirst("SESSION");
        assertNotNull(session, "a successful sign-in must establish a session");
        return session.getValue();
    }
}
