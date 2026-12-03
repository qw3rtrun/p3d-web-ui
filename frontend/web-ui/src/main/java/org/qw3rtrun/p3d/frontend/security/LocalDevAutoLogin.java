package org.qw3rtrun.p3d.frontend.security;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.web.server.WebFilter;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * Local-run convenience: every request arrives already signed in as the administrator, so the API
 * can be called with no login step at all - issue #90.
 *
 * <p><strong>Active only under the {@code local} Spring profile, and under no other.</strong> It is
 * a {@code @Profile("local")} bean rather than a property switch, so it cannot be turned on by
 * accident in a deployment that merely forgets a flag - the profile itself has to be named. This
 * exists for one reason: a developer calling the API from a terminal or a tool that cannot drive
 * the browser's sign-in form, against a farm on their own machine.
 *
 * <p>It is wired into {@link SecurityConfiguration}'s own chain, at {@code AUTHENTICATION}'s
 * position, rather than left as a bare {@code @Bean WebFilter}. A plain global filter bean runs
 * after Spring Security's chain - that chain is itself one filter, registered at order {@code -100}
 * - so writing the security context from outside it is too late for {@code authorizeExchange} to
 * see the difference; every one of the non-local roles the farm is split by were tested against
 * this before the position was fixed, and the symptom in each case was a 401 or a redirect rather
 * than the admin principal.
 *
 * <p><strong>IMPORTANT - it never overwrites an identity something else established, and the
 * reason is that being wired into a chain does not stop it also being a global filter.</strong>
 * {@code WebHttpHandlerBuilder} collects every {@code WebFilter} bean in the context, so this one
 * runs twice: once inside {@link SecurityConfiguration#farmSecurity} where it is meant to, and once
 * globally <em>after</em> whichever chain matched the request - including
 * {@link SecurityConfiguration#slicerSecurity}, which this is documented as not being part of.
 * Unconditional, that second pass replaced a resolved printer with the administrator: measured live
 * on 2026-12-03 (issue #181) as {@code GET /octoprint/api/printer} answering <strong>500</strong>
 * with {@code Cannot cast UsernamePasswordAuthenticationToken to PrinterApiKeyAuthentication} for a
 * request holding a perfectly good key. Declining when the context already carries an
 * authentication is the fix, and it is the right rule anyway: an auto-login is a convenience for a
 * caller who presented <em>nothing</em>, and a credential that was actually presented outranks it.
 * The farm's own convenience is untouched, because the in-chain copy runs before
 * {@code authorizeExchange} on a context that is still empty. {@code LocalProfileAutoLoginTest} is
 * the guard, and it has to run under the profile - no other test has this bean in its context at
 * all.
 */
@Configuration
@Profile("local")
public class LocalDevAutoLogin {

    static final String USERNAME = "admin";

    @Bean
    public WebFilter localAdminAutoLogin() {
        var admin = new UsernamePasswordAuthenticationToken(
                USERNAME, null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
        var context = Mono.just((SecurityContext) new SecurityContextImpl(admin));
        return (exchange, chain) -> ReactiveSecurityContextHolder.getContext()
                .filter(held -> held.getAuthentication() != null)
                .hasElement()
                .flatMap(authenticated -> authenticated
                        ? chain.filter(exchange)
                        : chain.filter(exchange).contextWrite(
                                ReactiveSecurityContextHolder.withSecurityContext(context)));
    }
}
