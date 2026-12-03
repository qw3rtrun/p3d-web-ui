package org.qw3rtrun.p3d.frontend.security;

import org.springframework.security.authentication.AbstractAuthenticationToken;

import java.util.List;
import java.util.UUID;

/**
 * A request that proved, with an {@code X-Api-Key} header, which printer it is for - issue #181.
 *
 * <p><strong>The principal is a machine, not a person</strong>, and that is the whole of what this
 * credential says. A slicer uploading over the OctoPrint API is not acting as anybody: there is no
 * account behind the key, nothing to show on a profile page, and no second machine it could ask
 * about. So {@link #getPrincipal()} is the machine's {@code UUID} and the OctoPrint controller reads
 * it from there rather than taking an id from the path - which is the point of addressing a printer
 * by key, since a slicer that could name the machine would not need one.
 *
 * <p><strong>No authorities, deliberately.</strong> The {@code /octoprint/**} chain authorises on
 * {@code authenticated()} alone, so an empty authority list is exactly what is being asserted:
 * holding a printer's key lets you reach that printer's OctoPrint surface and nothing else. A
 * {@code FarmRole} here would be a claim about a person, and there is none - mapping a key to
 * {@code ROLE_OPERATOR} would make a slicer's token answer every {@code /api-printer/**} endpoint
 * for every machine in the farm the moment somebody widened a path matcher.
 *
 * <p>It is never written to a session - the chain uses {@code NoOpServerSecurityContextRepository} -
 * so this type is not part of the serialised-session hazard the known-debt list names.
 */
public final class PrinterApiKeyAuthentication extends AbstractAuthenticationToken {

    private final UUID machine;

    /**
     * Public so a controller test can put one in a reactive security context without standing the
     * whole filter chain up - the type carries no credential, and asserting authentication only
     * means anything inside a context something wrote, which outside this package is a test.
     */
    public PrinterApiKeyAuthentication(UUID machine) {
        super(List.of());
        this.machine = machine;
        setAuthenticated(true);
    }

    /** Which printer the request is for. */
    public UUID machine() {
        return machine;
    }

    /**
     * Nothing. The key was consumed resolving {@link #machine()} and is not carried any further -
     * a credential kept on an authentication is one more place it can be logged.
     */
    @Override
    public Object getCredentials() {
        return null;
    }

    @Override
    public Object getPrincipal() {
        return machine;
    }
}
