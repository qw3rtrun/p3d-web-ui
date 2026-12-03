package org.qw3rtrun.p3d.api.service;

import org.qw3rtrun.p3d.api.model.ConnectionDetails;
import org.qw3rtrun.p3d.api.model.Descriptor;
import org.qw3rtrun.p3d.api.model.MachineSpec;

import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

public interface MachineManagementService {

    /**
     * One machine's record, or empty when the farm holds no such machine.
     *
     * <p>Empty is a real answer, not an error: a page left open on a deleted printer will ask for
     * one, which is ordinary rather than a fault. This used to return a {@link Descriptor} and end
     * in {@code orElseThrow}, so {@code GET /api-manager/{uuid}} answered 500 for an unknown id -
     * the same shape {@code GcodeFileService.fetch}/{@code JobService.fetch} already used.
     */
    Optional<Descriptor> fetch(UUID uuid);

    /**
     * Registers a machine nobody has described yet - the default, since registering a printer
     * just plugged in should not require knowing its bed size. A caller that does know passes it
     * to the overload below rather than registering then editing, which would be two transactions
     * for one act.
     */
    default Descriptor add(String name, ConnectionDetails connection) {
        return add(name, connection, MachineSpec.undeclared());
    }

    Descriptor add(String name, ConnectionDetails connection, MachineSpec spec);

    /**
     * Changes what a human declared about a machine: its name, where to dial it, and its spec.
     *
     * <p>Cannot touch the profile - what a machine reported is written from firmware reports
     * alone, so an edit cannot become a claim about what the firmware said. Name and connection
     * are editable here rather than separately because they are the same kind of fact as the
     * spec: things a person knows and the machine does not.
     *
     * <p>Empty when the farm holds no such machine, for the reason {@link #fetch} is: the likeliest
     * caller to meet it is an administrator editing a machine another one has just deleted, which
     * is an ordinary race. Issue #81 - this used to end in {@code orElseThrow}, so
     * {@code PUT /api-manager/{uuid}} answered 500 where the {@code GET} beside it answered 404.
     *
     * @param spec what was declared; {@link org.qw3rtrun.p3d.api.model.MachineSpec#undeclared()}
     *             clears it
     */
    Optional<Descriptor> update(UUID uuid, String name, ConnectionDetails connection, MachineSpec spec);

    Stream<Descriptor> fetchAll();

    /**
     * The machine a slicer's upload key addresses, or empty when no machine holds that key - issue
     * #181.
     *
     * <p>The one question the {@code /octoprint/**} filter chain asks, and the reason this is a
     * {@code UUID} rather than a {@code Descriptor}: what the caller needs is which printer the file
     * is going to, and handing back the projection as well would put a machine's whole record behind
     * a credential whose only job is to say who is calling.
     *
     * <p><strong>A null, blank or unknown key is empty, never an exception.</strong> An absent
     * credential is the ordinary case on this path - it is what a misconfigured slicer and a port
     * scan both look like - and the chain turns empty into 401. Implementations must refuse a blank
     * key <em>before</em> querying: a row with no key must not be reachable by asking for none.
     */
    Optional<UUID> machineByApiKey(String apiKey);

    /**
     * One machine's upload key, or empty when the farm holds no such machine.
     *
     * <p><strong>Deliberately not a field on {@link Descriptor}.</strong> A {@code Descriptor} is the
     * farm's general projection: it is what {@code GET /api-manager} hands every signed-in
     * {@code VIEWER}, what the dashboard's sidebar is built from, and what every page's model
     * carries. A bearer credential on it would be readable by everyone who may look at the farm, and
     * holding one is enough to upload and start a print - the same reasoning that keeps a password
     * hash off {@code UserController.Account}. So the key has a read of its own, and the chain
     * guards that read as {@code ADMIN}.
     *
     * <p>Empty also when the row exists and carries no key, which no row this application wrote ever
     * does - see changeset 5's backfill. The two cases are not distinguished because a caller can do
     * nothing different with them: in both, there is no key to show.
     */
    Optional<String> apiKey(UUID uuid);

    /**
     * Replaces a machine's upload key and returns the new one, or empty when the farm holds no such
     * machine.
     *
     * <p>Returns the key rather than nothing, because the only moment anybody can act on a rotation
     * is while they are looking at the answer - a slicer profile has to be edited to match.
     *
     * <p><strong>Announces nothing.</strong> No replica holds a key: {@code MRegisteredEvent} does
     * not carry one, nothing in {@code core} names it, and the filter chain reads it from the row on
     * every request. So there is no copy to invalidate, and the old key stops working on the next
     * request.
     */
    Optional<String> regenerateApiKey(UUID uuid);

    /**
     * Removes a machine, if it is there.
     *
     * <p><strong>Deliberately returns nothing, and an unknown id is not an error</strong> - issue
     * #81 examined this beside {@link #update} rather than leaving it a third time. A delete is
     * idempotent: the caller asked for the machine to be gone and it is gone, so there is nothing
     * to report and nothing a page could usefully do with a 404 it would get only by losing a race
     * with itself. {@link #fetch} and {@link #update} are different because they answer <em>with</em>
     * the machine, and a caller that is handed nothing has to be told why.
     *
     * <p>The event is published only when a row was actually removed, so a repeat announces nothing.
     */
    void delete(UUID uuid);
}
