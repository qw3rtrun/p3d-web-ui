package org.qw3rtrun.p3d.frontend;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.qw3rtrun.p3d.api.model.ConnectionDetails;
import org.qw3rtrun.p3d.api.model.Descriptor;
import org.qw3rtrun.p3d.api.model.MachineConnectionState;
import org.qw3rtrun.p3d.api.model.MachineProfile;
import org.qw3rtrun.p3d.api.model.MachineSpec;
import org.qw3rtrun.p3d.api.service.MachineManagementService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.reactive.function.BodyInserters;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The edit page's "Slicer upload" panel - issue #181, the browser's half.
 *
 * <p>Rendered through the real filter chain for the reason
 * {@code FarmSecurityTest.theProfilePageRendersWithAndWithoutAResult} gives: a controller returning a
 * view name is not the view working, and this page now has a {@code ${param.keyRotated}} on it -
 * exactly the shape that answered 500 on the profile page behind three passing tests.
 *
 * <p>Three claims are worth more than the rest. <strong>The key reaches the markup</strong>, because
 * a panel that renders an empty box is the whole feature failing silently. <strong>A rotation is
 * visible in the same breath</strong> - {@code regenerateApiKey} returns the new key precisely
 * because the only moment anybody can act on a rotation is while they are looking at it - and the new
 * key must <em>not</em> be in the redirect that gets them there. And <strong>nobody below
 * {@code ADMIN} reaches any of it</strong>: the page is already in {@code ADMIN_PAGES}, but the
 * rotation's own path is not covered by it by accident, since {@code *} does not span a separator -
 * see {@code SecurityConfiguration.ADMIN_PAGES}.
 *
 * <p>One machine, with a key this test can read and overwrite: a {@link Primary} roster over
 * {@link BootVuejsApplicationTests.Collaborators}' throwing one, which is the same arrangement
 * {@code MonitorPageTest} uses.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({BootVuejsApplicationTests.Collaborators.class, SlicerUploadPanelTest.OneMachine.class})
class SlicerUploadPanelTest {

    private static final UUID MACHINE = UUID.randomUUID();

    private static final String KEY = "the-key-this-machine-started-with";

    /** What the roster holds. Null is a row with no key, which the panel has its own words for. */
    private static final AtomicReference<String> STORED = new AtomicReference<>(KEY);

    /** Cleared by the one test about an id the farm no longer holds. */
    private static final AtomicBoolean ON_THE_ROSTER = new AtomicBoolean(true);

    /** How many keys have been handed out, so each rotation produces a different one. */
    private static final AtomicReference<Integer> ROTATIONS = new AtomicReference<>(0);

    // Deliberately not named `machines`: a bean of the same name is an override, which Spring
    // refuses outright before @Primary gets a say.
    @TestConfiguration
    static class OneMachine {

        @Bean
        @Primary
        MachineManagementService rosterWithOneKeyedMachine() {
            return new MachineManagementService() {
                @Override
                public Optional<Descriptor> fetch(UUID uuid) {
                    return ON_THE_ROSTER.get() ? Optional.of(descriptor()) : Optional.empty();
                }

                @Override
                public Stream<Descriptor> fetchAll() {
                    return ON_THE_ROSTER.get() ? Stream.of(descriptor()) : Stream.of();
                }

                @Override
                public Optional<String> apiKey(UUID uuid) {
                    return ON_THE_ROSTER.get()
                            ? Optional.ofNullable(STORED.get()) : Optional.empty();
                }

                /** Writes, like the real one: the page's claim is that the stored key changed. */
                @Override
                public Optional<String> regenerateApiKey(UUID uuid) {
                    if (!ON_THE_ROSTER.get()) {
                        return Optional.empty();
                    }
                    ROTATIONS.updateAndGet(count -> count + 1);
                    STORED.set("the-rotated-key-" + ROTATIONS.get());
                    return Optional.of(STORED.get());
                }

                @Override
                public Descriptor add(String name, ConnectionDetails connection, MachineSpec spec) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public Optional<Descriptor> update(UUID uuid, String name,
                                                   ConnectionDetails connection, MachineSpec spec) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public void delete(UUID uuid) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public Optional<UUID> machineByApiKey(String apiKey) {
                    throw new UnsupportedOperationException();
                }

                private Descriptor descriptor() {
                    return new Descriptor(MACHINE, "alpha",
                            new ConnectionDetails("localhost", 8099),
                            MachineConnectionState.IDLE, MachineProfile.unknown(),
                            MachineSpec.undeclared());
                }
            };
        }
    }

    @Value("${local.server.port}")
    private int port;

    private WebTestClient web;

    @BeforeEach
    void bindToTheRealServerWithAFreshKey() {
        web = WebTestClient.bindToServer().baseUrl("http://localhost:" + port)
                .responseTimeout(Duration.ofSeconds(20)).build();
        STORED.set(KEY);
        ON_THE_ROSTER.set(true);
    }

    private String editPage(Session session) {
        return editPage(session, "");
    }

    private String editPage(Session session, String query) {
        var body = session.get("/printers/" + MACHINE + "/edit.html" + query)
                .expectStatus().isOk()
                .expectBody(String.class).returnResult().getResponseBody();
        assertNotNull(body, "the edit page rendered nothing at all");
        return body;
    }

    // ---------------------------------------------------------------- what an admin sees

    /** The point of the whole panel: a key an administrator can select and paste. */
    @Test
    void theKeyIsOnThePageForAnAdministrator() {
        var page = editPage(new Session().signIn("admin"));

        assertTrue(page.contains("Slicer upload"), "the panel should be named");
        assertTrue(page.contains(KEY), "the key itself must be on the page: " + page);
        assertTrue(page.contains("X-Api-Key"),
                "and the header a slicer sends it as, which is what makes it debuggable");
    }

    /**
     * The host half of a slicer profile. The server knows no externally-reachable name of its own,
     * so the page offers the authority this request carried - asserted as <em>this test's own
     * port</em>, which is random, so nothing but the request could have produced it.
     */
    @Test
    void theUrlOfferedIsTheOneThisRequestArrivedOn() {
        var page = editPage(new Session().signIn("admin"));

        assertTrue(page.contains("http://localhost:" + port + "/octoprint"),
                "the panel should suggest the address this page was reached on, with the "
                        + "/octoprint prefix the emulation answers under: " + page);
    }

    /** A row with no key says so, rather than rendering an empty box and a key-shaped silence. */
    @Test
    void aMachineWithNoKeyStoredSaysSoAndOffersToGenerateOne() {
        STORED.set(null);

        var page = editPage(new Session().signIn("admin"));

        assertTrue(page.contains("This machine has no upload key stored"),
                "the absence should be stated: " + page);
        assertTrue(page.contains("Generate a key"),
                "and the button should say what pressing it will do, not 'Regenerate'");
    }

    /**
     * The {@code ${param.keyRotated}} trap, which is why this is rendered rather than asserted on a
     * {@code Location}: an empty list is not null and Thymeleaf reads it as true, so a bare
     * {@code th:if} would render the alert on a URL with no query string and throw inside it.
     */
    @Test
    void thePanelRendersWithAndWithoutTheRotationFlag() {
        var session = new Session().signIn("admin");

        assertFalse(editPage(session).contains("This machine has a new upload key"),
                "nothing was rotated, so no alert");
        assertTrue(editPage(session, "?keyRotated").contains("This machine has a new upload key"),
                "and the flag should produce one");
    }

    // ---------------------------------------------------------------- rotating it

    /** Rotating replaces the stored key and lands the administrator on the new one. */
    @Test
    void rotatingTheKeyStoresANewOneAndShowsIt() {
        var session = new Session().signIn("admin");
        assertTrue(editPage(session).contains(KEY), "the premise: the old key is showing");

        var result = session.rotate().returnResult(String.class);

        assertEquals(HttpStatus.SEE_OTHER, result.getStatus(),
                "a Thymeleaf redirect: after a POST is post-redirect-get");
        var location = result.getResponseHeaders().getLocation();
        assertNotNull(location);
        assertEquals("/printers/" + MACHINE + "/edit.html?keyRotated", location.toString());

        var rotated = STORED.get();
        assertFalse(KEY.equals(rotated), "the stored key should have changed");

        var page = editPage(session, "?keyRotated");
        assertTrue(page.contains(rotated), "the new key must be on the page it lands on: " + page);
        assertFalse(page.contains(KEY), "and the old one must be gone: " + page);
    }

    /**
     * And the new key is not in the redirect. A query string lands in the browser's history, in the
     * {@code Referer} of whatever the page loads next, and in every access log on the way - so the
     * one place the key may appear is the body of the page that re-read it.
     */
    @Test
    void theRotatedKeyIsNotCarriedInTheRedirect() {
        var session = new Session().signIn("admin");

        var location = session.rotate().returnResult(String.class)
                .getResponseHeaders().getLocation();

        assertNotNull(location);
        assertFalse(location.toString().contains(STORED.get()),
                "a credential must not travel in a URL: " + location);
    }

    /** An id the farm no longer holds is a 404, not a redirect to a page that will itself 404. */
    @Test
    void rotatingAKeyForAMachineTheFarmDoesNotHaveIsNotFound() {
        var session = new Session().signIn("admin");
        ON_THE_ROSTER.set(false);

        session.rotate().expectStatus().isNotFound();
    }

    // ---------------------------------------------------------------- who may not

    /**
     * The page is already {@code ADMIN} through {@code ADMIN_PAGES} - confirmed rather than
     * re-implemented, since the panel on it now carries a credential.
     */
    @Test
    void anOperatorAndAViewerAreRefusedThePageEntirely() {
        for (var who : List.of("operator", "viewer")) {
            new Session().signIn(who).get("/printers/" + MACHINE + "/edit.html")
                    .expectStatus().isForbidden();
        }
    }

    /**
     * And the rotation's own path, which is the one that was <em>not</em> covered by the page's rule:
     * {@code *} does not span a separator, so {@code /printers/*}{@code /edit.html} never matches
     * {@code /printers/{id}/upload-key/regenerate} and an unstated path falls through to
     * {@code anyExchange().authenticated()}, which every signed-in viewer satisfies. Nothing but a
     * test can tell that apart from the rule being there.
     */
    @Test
    void anOperatorAndAViewerMayNotRotateAKeyEither() {
        for (var who : List.of("operator", "viewer")) {
            new Session().signIn(who).rotate().expectStatus().isForbidden();
        }
        assertEquals(KEY, STORED.get(), "and nothing was rotated on the way to deciding that");
    }

    /** A form post with no CSRF field is refused by the filter that issued the token. */
    @Test
    void aRotationWithoutTheCsrfFieldIsRefused() {
        var session = new Session().signIn("admin");

        session.rotateWithoutCsrf().expectStatus().isForbidden();
        assertEquals(KEY, STORED.get(), "the stored key must be untouched");
    }

    // ---------------------------------------------------------------- and not cached

    /**
     * Spring Security's own default header writers already answer this - asserted rather than assumed
     * and rather than adding a second copy of it, because the page now carries a credential and
     * "something else already does it" is the kind of claim that stops being true quietly.
     */
    @Test
    void thePageCarryingTheKeyIsNotStoredByAnyCache() {
        var headers = new Session().signIn("admin")
                .get("/printers/" + MACHINE + "/edit.html")
                .expectStatus().isOk()
                .returnResult(String.class).getResponseHeaders();

        var cacheControl = headers.getCacheControl();
        assertNotNull(cacheControl, "a page with a key on it must say how it may be cached");
        assertTrue(cacheControl.contains("no-store"),
                "and the answer must be: not at all - " + cacheControl);
    }

    // ---------------------------------------------------------------- the browser's flow

    // One browser's cookies, carried the way a browser carries them - the same shape
    // FarmSecurityTest uses, since the hand-off between the filter that issues the CSRF token and
    // the one that checks it is the part most likely to be wrong.
    private final class Session {

        private String csrf;
        private String sessionCookie;

        Session signIn(String username) {
            var issued = web.get().uri("/login").exchange()
                    .expectStatus().isOk()
                    .returnResult(String.class);
            var token = issued.getResponseCookies().getFirst("XSRF-TOKEN");
            assertNotNull(token, "the login page must issue a CSRF cookie");
            csrf = token.getValue();

            var result = form("/login", "username", username,
                    "password", InMemoryFarmUsers.PASSWORD).returnResult(String.class);
            assertEquals(HttpStatus.FOUND, result.getStatus(), "sign-in should redirect");
            var session = result.getResponseCookies().getFirst("SESSION");
            assertNotNull(session, "a successful sign-in must establish a session");
            sessionCookie = session.getValue();
            return this;
        }

        /** The panel's own button, posted as the browser posts it. */
        WebTestClient.ResponseSpec rotate() {
            return form("/printers/" + MACHINE + "/upload-key/regenerate");
        }

        WebTestClient.ResponseSpec rotateWithoutCsrf() {
            return cookies(web.post().uri("/printers/" + MACHINE + "/upload-key/regenerate")
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(BodyInserters.fromFormData(new LinkedMultiValueMap<>()))).exchange();
        }

        WebTestClient.ResponseSpec form(String uri, String... pairs) {
            var body = new LinkedMultiValueMap<String, String>();
            for (int i = 0; i < pairs.length; i += 2) {
                body.add(pairs[i], pairs[i + 1]);
            }
            body.add("_csrf", csrf);
            return cookies(web.post().uri(uri)
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(BodyInserters.fromFormData(body))).exchange();
        }

        WebTestClient.ResponseSpec get(String uri) {
            return cookies(web.get().uri(uri)).exchange();
        }

        private WebTestClient.RequestHeadersSpec<?> cookies(
                WebTestClient.RequestHeadersSpec<?> spec) {
            if (csrf != null) {
                spec = spec.cookie("XSRF-TOKEN", csrf);
            }
            if (sessionCookie != null) {
                spec = spec.cookie("SESSION", sessionCookie);
            }
            return spec;
        }
    }
}
