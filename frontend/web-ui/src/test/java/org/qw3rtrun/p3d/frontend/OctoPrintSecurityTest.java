package org.qw3rtrun.p3d.frontend;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.reactive.function.BodyInserters;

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
 * <p><strong>Every assertion runs against the real controller.</strong> A test-scope
 * {@code Placeholder} stood in for it while the chain was built, and it is deleted now rather than
 * kept beside the real thing: what it existed to prove was not "a 200 happened" - that would be
 * true of any handler - but <em>which printer the key resolved to</em>, and
 * {@code GET /octoprint/api/job} proves exactly that through the production code path, since
 * {@code Collaborators.forMachine} answers for the slicer's machine and throws for any other. A
 * second, parallel surface under this prefix would be a place for the two to drift.
 *
 * <p>Bound to a real port, like {@code FarmSecurityTest}, because what is under test includes which
 * cookies the server does and does not issue.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(BootVuejsApplicationTests.Collaborators.class)
class OctoPrintSecurityTest {

    /**
     * The read that is scoped to a machine. {@code /octoprint/api/version} would do for every
     * assertion about <em>whether</em> a caller gets in, and proves nothing about <em>which</em>
     * printer it got into.
     */
    private static final String PATH = "/octoprint/api/job";

    /** The write. A slicer's upload is a {@code POST} carrying no CSRF token. */
    private static final String WRITE = "/octoprint/api/files/local";

    @Value("${local.server.port}")
    private int port;

    private WebTestClient web;

    @BeforeEach
    void bindToTheRealServer() {
        web = WebTestClient.bindToServer().baseUrl("http://localhost:" + port)
                .responseTimeout(Duration.ofSeconds(20)).build();
    }

    // ---------------------------------------------------------------- the key gets in

    /**
     * The key names the machine, which is why there is no printer id in the path. The body is the
     * proof: {@code Collaborators.forMachine} answers only for the slicer's own machine and throws
     * for every other, so a controller reading the wrong id would be a 500 rather than a 200 with
     * somebody else's job in it.
     */
    @Test
    void aValidKeyAuthenticatesAndNamesItsMachine() {
        web.get().uri(PATH)
                .header("X-Api-Key", BootVuejsApplicationTests.Collaborators.SLICER_KEY)
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.job.file.name")
                .isEqualTo(BootVuejsApplicationTests.Collaborators.SLICER_MACHINES_JOB);
    }

    /**
     * And a write gets through with no CSRF token, which is the whole reason CSRF is off here.
     *
     * <p>Asserted as <strong>400</strong>, deliberately: the body carries no {@code file} part, so
     * reaching the controller is exactly what a 400 means - the same reasoning
     * {@code BootVuejsApplicationTests} uses when it treats a 500 as the useful signal. A 401 or a
     * 403 would mean the request never got there, which is what this test is about.
     */
    @Test
    void aValidKeyMayWriteWithNoCsrfToken() {
        web.post().uri(WRITE)
                .header("X-Api-Key", BootVuejsApplicationTests.Collaborators.SLICER_KEY)
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData("print", "true"))
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error").exists();
    }

    /**
     * The capability probe answers to any valid key and is <strong>not</strong> {@code permitAll}.
     * It is the one endpoint here that needs no printer, which is exactly why it would have been
     * the easy one to carve an exception out of - and a slicer-facing path served by no chain at
     * all is how a prefix stops being a boundary.
     */
    @Test
    void theVersionProbeIsBehindTheKeyLikeEverythingElse() {
        web.get().uri("/octoprint/api/version")
                .header("X-Api-Key", BootVuejsApplicationTests.Collaborators.SLICER_KEY)
                .exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.api").isEqualTo("0.1");

        web.get().uri("/octoprint/api/version").exchange().expectStatus().isUnauthorized();
    }

    /** The other scoped read, for the same reason - a slicer's "Test connection" calls it. */
    @Test
    void thePrinterProbeAnswersUnderAValidKey() {
        web.get().uri("/octoprint/api/printer")
                .header("X-Api-Key", BootVuejsApplicationTests.Collaborators.SLICER_KEY)
                .exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.state.flags.printing").isEqualTo(true);
    }

    /**
     * An unmapped path under this prefix is an ordinary 404 - <strong>authenticated</strong>, so
     * nothing is behind the chain by accident, and not swallowed by a catch-all. There is no SPA
     * fallback here, which is what this asserts rather than assumes.
     */
    @Test
    void anUnmappedSlicerPathIsNotFoundRatherThanHandled() {
        web.get().uri("/octoprint/api/settings")
                .header("X-Api-Key", BootVuejsApplicationTests.Collaborators.SLICER_KEY)
                .exchange().expectStatus().isNotFound();

        web.get().uri("/octoprint/api/settings").exchange().expectStatus().isUnauthorized();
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
        web.post().uri(WRITE)
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData("print", "true"))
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
