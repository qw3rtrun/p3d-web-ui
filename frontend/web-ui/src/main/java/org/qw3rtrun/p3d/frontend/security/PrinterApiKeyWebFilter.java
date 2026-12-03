package org.qw3rtrun.p3d.frontend.security;

import org.qw3rtrun.p3d.api.service.MachineManagementService;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Turns an {@code X-Api-Key} header into the printer it addresses - the authentication half of the
 * {@code /octoprint/**} chain, issue #181.
 *
 * <p><strong>It never refuses anything itself.</strong> A missing, blank or unknown key simply
 * leaves the security context empty, and the chain's own {@code anyExchange().authenticated()} plus
 * {@code HttpStatusServerEntryPoint(UNAUTHORIZED)} produce the 401. That keeps one place deciding
 * what an unauthenticated request is worth, the same reason this module has no
 * {@code @ExceptionHandler}: a filter writing its own status would be a second mapping to drift from
 * the first, and it would have to guess what the chain in front of it had already decided.
 *
 * <p><strong>It is positioned at {@code SecurityWebFiltersOrder.AUTHENTICATION}</strong>, exactly as
 * {@code LocalDevAutoLogin}'s filter is and for the same measured reason: Spring Security's whole
 * chain is itself one filter at order {@code -100}, so a context written from a bare global
 * {@code @Bean WebFilter} lands after {@code authorizeExchange} has already looked.
 *
 * <p><strong>The lookup is blocking JDBC and is scheduled off the event loop.</strong> One indexed
 * query per request on this path, on {@code boundedElastic}; {@code Mono.fromSupplier} alone would
 * run it on whichever thread subscribed, which for a filter is a Netty event loop. The consequence
 * worth stating is that <em>the rest of the exchange continues on that worker</em> - a
 * {@code subscribeOn} upstream of a {@code flatMap} moves everything the inner publisher does as
 * well - which is correct here rather than merely tolerable: what will live under this prefix is a
 * multipart upload being written to the file store, which is work that belongs on
 * {@code boundedElastic} anyway. A request with no key never touches it.
 *
 * <p><strong>Nothing is cached.</strong> The key is read from the row on every request, so a
 * rotation takes effect on the next one. At forty machines that is one unique-index hit per slicer
 * upload, which is the cheapest thing in an operation that then moves tens of megabytes.
 */
final class PrinterApiKeyWebFilter implements WebFilter {

    static final String HEADER = "X-Api-Key";

    private final MachineManagementService machines;

    PrinterApiKeyWebFilter(MachineManagementService machines) {
        this.machines = machines;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        var key = exchange.getRequest().getHeaders().getFirst(HEADER);
        if (key == null || key.isBlank()) {
            return chain.filter(exchange);
        }
        return Mono.fromSupplier(() -> machines.machineByApiKey(key))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(resolved -> resolved
                        .map(id -> chain.filter(exchange).contextWrite(
                                ReactiveSecurityContextHolder.withAuthentication(
                                        new PrinterApiKeyAuthentication(id))))
                        .orElseGet(() -> chain.filter(exchange)));
    }
}
