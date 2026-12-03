package org.qw3rtrun.p3d.frontend.security;

import org.qw3rtrun.p3d.api.identity.FarmUserDirectory;
import org.qw3rtrun.p3d.api.service.MachineManagementService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.ReactiveAuthenticationManager;
import org.springframework.security.authentication.UserDetailsRepositoryReactiveAuthenticationManager;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.config.web.server.SecurityWebFiltersOrder;
import org.springframework.security.core.userdetails.ReactiveUserDetailsService;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.ServerAuthenticationEntryPoint;
import org.springframework.security.web.server.authentication.HttpStatusServerEntryPoint;
import org.springframework.security.web.server.context.NoOpServerSecurityContextRepository;
import org.springframework.security.web.server.csrf.CookieServerCsrfTokenRepository;
import org.springframework.security.web.server.csrf.CsrfToken;
import org.springframework.security.web.server.savedrequest.NoOpServerRequestCache;
import org.springframework.security.web.server.util.matcher.PathPatternParserServerWebExchangeMatcher;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.server.WebFilter;
import reactor.core.publisher.Mono;

import java.util.Optional;

/**
 * Who may do what to a farm of heaters - plan item D3.
 *
 * <p>The plan's reason for this item is a safety one rather than a data one: <em>a printer is a
 * heater, and an unauthenticated {@code M104 S300} is a safety problem</em>. So the rules below are
 * written around consequence - looking, running a machine, and changing what the farm is - and the
 * default is {@code authenticated()}, so a path nobody thought about is closed rather than open.
 *
 * <p><strong>Two chains, and they share nothing but this file</strong> (issue #181).
 * {@link #farmSecurity} is the browser's: a session cookie, CSRF, a login page, three roles, and
 * {@code anyExchange().authenticated()} last so a path nobody thought about is closed.
 * {@link #slicerSecurity} is a slicer's: scoped to {@code /octoprint/**} by a
 * {@code securityMatcher}, authenticated by an {@code X-Api-Key} header that names a <em>machine</em>
 * rather than a person, and stateless. The ordering between them is load-bearing - see
 * {@link #slicerSecurity} - and the scoping is an exclusion rather than a preference: a request
 * matched by the first chain is never offered to the second.
 *
 * <p><strong>Why the configuration is here and the users are not.</strong> Authenticating a
 * <em>request</em> needs a request, and this submodel is the only one that has one. Who the people
 * are belongs to {@code identity}, which this reaches through {@code FarmUserDirectory} in
 * {@code api} and never names directly.
 */
@Configuration
@EnableWebFluxSecurity
public class SecurityConfiguration {

    // Everything a browser must fetch before logging in. /assets/** is the built UI bundle and has
    // to be here because the login page itself is styled by /assets/p3d-ui.css - it carries no
    // data, and the endpoints it talks to are each guarded on their own.
    private static final String[] PUBLIC = {
            "/login", "/assets/**", "/images/**", "/webjars/**", "/favicon.ico"
    };

    /** Reading the farm: the dashboard, the monitor page, and every stream and query behind them. */
    private static final String[] READ_PAGES = {"/", "/index.html", "/dashboard.html", "/printers/*"};

    /**
     * Changing what the farm *is*: registering a machine, and the pages and form posts that do it.
     *
     * <p>The last entry is the edit page's "Slicer upload" panel rotating a machine's key (#181), and
     * it has to be named here rather than left to be covered by the page beside it: {@code *} does not
     * span a separator, so {@code /printers/*}{@code /edit.html} does not reach it, and a path nobody
     * states falls through to {@code anyExchange().authenticated()} - which every signed-in viewer
     * satisfies. Rotating a key is not a read, and a viewer able to rotate one could break every
     * slicer profile on the farm. Asserted both ways in {@code SlicerUploadPanelTest}.
     */
    private static final String[] ADMIN_PAGES = {
            "/printers/add.html", "/printers/*/edit.html", "/printers/*/upload-key/regenerate"
    };

    /**
     * Where the OctoPrint emulation answers - issue #181. The chain is claimed before the endpoints
     * exist, so there is never a moment when a slicer-facing path is served by the browser's chain.
     */
    private static final String SLICER_API = "/octoprint/**";

    /**
     * The slicer's chain: an {@code X-Api-Key} header, no session, no CSRF, no login page - issue
     * #181.
     *
     * <p><strong>{@code @Order(1)} is what makes the scoping real.</strong> Spring sorts the
     * {@code List<SecurityWebFilterChain>} it injects into Spring Security's own configuration by
     * {@code @Order}, and {@code WebFilterChainProxy} uses the <em>first</em> chain whose matcher
     * accepts the exchange and no others. So this one is consulted first, claims
     * {@code /octoprint/**} outright, and {@link #farmSecurity}'s {@code anyExchange().authenticated()}
     * is never evaluated against such a request - which also means a browser session is worth
     * <em>nothing</em> here: a signed-in administrator with no key gets the same 401 an anonymous
     * caller does, asserted rather than assumed in {@code OctoPrintSecurityTest}.
     *
     * <p>Three things are turned off rather than left at their defaults, and the third is the one
     * that matters:
     * <ul>
     *   <li><strong>CSRF</strong>, because this caller is not a browser and has no cookie to forge
     *       against - a token is only protection where the credential travels automatically.</li>
     *   <li><strong>The security context repository</strong>, because a slicer presents its
     *       credential on every request and has nowhere to keep a cookie. Nothing is saved and
     *       nothing is loaded.</li>
     *   <li><strong>The request cache.</strong> Its default is
     *       {@code WebSessionServerRequestCache}, whose {@code getMatchingRequest} calls
     *       {@code exchange.getSession()} - so leaving it in place would have every unauthenticated
     *       {@code /octoprint/**} request touch the <em>database-backed</em> session store, which is
     *       both the session this chain is declared not to create and a JDBC round trip bought for
     *       nothing. A saved request only exists to be replayed after a login form, and there is no
     *       form here.</li>
     * </ul>
     *
     * <p>{@code LocalDevAutoLogin} is deliberately <em>not</em> added to this chain. Under the
     * {@code local} profile a browser arrives signed in as the administrator; a slicer still needs a
     * real key, because the key is also what says <em>which machine</em> and no auto-login could
     * supply that.
     */
    @Bean
    @Order(1)
    public SecurityWebFilterChain slicerSecurity(ServerHttpSecurity http,
                                                 MachineManagementService machines) {
        return http
                .securityMatcher(new PathPatternParserServerWebExchangeMatcher(SLICER_API))
                .securityContextRepository(NoOpServerSecurityContextRepository.getInstance())
                .csrf(ServerHttpSecurity.CsrfSpec::disable)
                .formLogin(ServerHttpSecurity.FormLoginSpec::disable)
                .httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
                .logout(ServerHttpSecurity.LogoutSpec::disable)
                .requestCache(cache -> cache.requestCache(NoOpServerRequestCache.getInstance()))
                .addFilterAt(new PrinterApiKeyWebFilter(machines),
                        SecurityWebFiltersOrder.AUTHENTICATION)
                .authorizeExchange(ex -> ex.anyExchange().authenticated())
                .exceptionHandling(e -> e.authenticationEntryPoint(
                        new HttpStatusServerEntryPoint(HttpStatus.UNAUTHORIZED)))
                .build();
    }

    // LOWEST_PRECEDENCE is what an un-annotated @Bean already is; stated since #181 because the
    // ordering between this chain and slicerSecurity is now load-bearing, and a default that has to
    // hold is worth writing down.
    @Bean
    @Order(Ordered.LOWEST_PRECEDENCE)
    public SecurityWebFilterChain farmSecurity(ServerHttpSecurity http,
                                               ReactiveUserDetailsService users,
                                               PasswordEncoder encoder,
                                               @Qualifier("localAdminAutoLogin")
                                               Optional<WebFilter> localAutoLogin) {
        // Present only under the "local" profile - see LocalDevAutoLogin. Positioned at
        // AUTHENTICATION so authorizeExchange sees the admin principal it writes; absent under
        // every other profile, which is what makes this strictly additive.
        localAutoLogin.ifPresent(filter -> http.addFilterAt(filter, SecurityWebFiltersOrder.AUTHENTICATION));
        return http
                .authenticationManager(authentication(users, encoder))
                .csrf(csrf -> csrf
                        .csrfTokenRepository(CookieServerCsrfTokenRepository.withHttpOnlyFalse())
                        // See the note on csrfCookieWebFilter() for why the handler is stated.
                        .csrfTokenRequestHandler(
                                new org.springframework.security.web.server.csrf
                                        .ServerCsrfTokenRequestAttributeHandler()))
                .authorizeExchange(ex -> ex
                        .pathMatchers(PUBLIC).permitAll()

                        // The actuator carries the beans, the build and the module structure.
                        .pathMatchers("/actuator/**").hasRole("ADMIN")

                        // The people roster: reading the account list is reconnaissance.
                        .pathMatchers("/api-users/**").hasRole("ADMIN")

                        // A printer's slicer upload key is a bearer credential: holding it is
                        // enough to upload a file and start a print on that machine. It has a read
                        // of its own rather than a field on Descriptor, and that read is ADMIN -
                        // stated *before* the general GET /api-manager/** rule below, which is
                        // VIEWER, or it would be readable by everyone who may look at the farm.
                        .pathMatchers(HttpMethod.GET, "/api-manager/*/api-key").hasRole("ADMIN")

                        // Changing what the farm is.
                        .pathMatchers(ADMIN_PAGES).hasRole("ADMIN")
                        .pathMatchers(HttpMethod.POST, "/api-manager/**").hasRole("ADMIN")
                        .pathMatchers(HttpMethod.PUT, "/api-manager/**").hasRole("ADMIN")
                        .pathMatchers(HttpMethod.DELETE, "/api-manager/**").hasRole("ADMIN")

                        // Running the machines - the M104 S300 boundary.
                        .pathMatchers(HttpMethod.POST, "/api-printer/**").hasAnyRole("OPERATOR", "ADMIN")
                        .pathMatchers(HttpMethod.POST, "/api-jobs/**").hasAnyRole("OPERATOR", "ADMIN")
                        .pathMatchers(HttpMethod.DELETE, "/api-jobs/**").hasAnyRole("OPERATOR", "ADMIN")
                        .pathMatchers(HttpMethod.POST, "/api-files/**").hasAnyRole("OPERATOR", "ADMIN")
                        .pathMatchers(HttpMethod.DELETE, "/api-files/**").hasAnyRole("OPERATOR", "ADMIN")

                        // Looking.
                        .pathMatchers(HttpMethod.GET, READ_PAGES).hasAnyRole("VIEWER", "OPERATOR", "ADMIN")
                        .pathMatchers(HttpMethod.GET, "/api-farm/**", "/api-manager/**",
                                "/api-printer/**", "/api-jobs/**", "/api-files/**")
                        .hasAnyRole("VIEWER", "OPERATOR", "ADMIN")

                        // A path nobody has thought about is closed, not open.
                        .anyExchange().authenticated())
                .formLogin(form -> form.loginPage("/login"))
                .logout(logout -> logout.logoutUrl("/logout"))
                .exceptionHandling(e -> e.authenticationEntryPoint(entryPoint()))
                .build();
    }

    // A browser is sent to /login; a fetch or EventSource under /api-* or /actuator gets a bare 401
    // instead. Without this split, form login's single entry point is a 302 that a fetch follows
    // and receives 200 and a page of HTML - an expired session then looks like a parse error, not
    // "logged out", and a test asserting "this endpoint is protected" passes against a 200.
    private static ServerAuthenticationEntryPoint entryPoint() {
        var unauthorized = new HttpStatusServerEntryPoint(HttpStatus.UNAUTHORIZED);
        var toLogin = new org.springframework.security.web.server.authentication
                .RedirectServerAuthenticationEntryPoint("/login");
        return (exchange, denied) -> {
            var path = exchange.getRequest().getPath().value();
            var isMachineCaller = path.startsWith("/api-") || path.startsWith("/actuator");
            return isMachineCaller
                    ? unauthorized.commence(exchange, denied)
                    : toLogin.commence(exchange, denied);
        };
    }

    // The encoder is handed over explicitly because the manager's default - a delegating encoder
    // reading a {bcrypt} prefix off the hash - finds no prefix on this farm's unprefixed
    // BCryptPasswordEncoder hashes and throws, answering 500 instead of "wrong password". The bean
    // comes from identity, the module that writes the hashes, so one scheme both writes and checks.
    private static ReactiveAuthenticationManager
            authentication(ReactiveUserDetailsService users, PasswordEncoder encoder) {
        var manager = new UserDetailsRepositoryReactiveAuthenticationManager(users);
        manager.setPasswordEncoder(encoder);
        return manager;
    }

    @Bean
    public ReactiveUserDetailsService farmUserDetails(FarmUserDirectory users) {
        return new FarmUserDetailsService(users);
    }

    // CookieServerCsrfTokenRepository writes XSRF-TOKEN lazily, only when something subscribes to
    // the token - without this filter forcing that subscription, the browser never receives the
    // cookie and every POST from client.js is rejected with 403. The standard WebFlux workaround.
    @Bean
    public WebFilter csrfCookieWebFilter() {
        return (exchange, chain) -> {
            Mono<CsrfToken> token = exchange.getAttribute(CsrfToken.class.getName());
            return token == null ? chain.filter(exchange)
                    : token.doOnSuccess(t -> {}).then(chain.filter(exchange));
        };
    }
}
