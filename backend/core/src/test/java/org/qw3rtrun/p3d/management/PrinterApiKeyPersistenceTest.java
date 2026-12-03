package org.qw3rtrun.p3d.management;

import org.junit.jupiter.api.Test;
import org.qw3rtrun.p3d.api.model.ConnectionDetails;
import org.qw3rtrun.p3d.api.service.MachineManagementService;
import org.qw3rtrun.p3d.management.model.PrinterEntity;
import org.qw3rtrun.p3d.management.service.PrinterRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashSet;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The slicer upload key, written down and read back - issue #181.
 *
 * <p>Against the real Liquibase schema rather than one Hibernate generated, like
 * {@code PrinterProfilePersistenceTest} beside it, and for the same reason: the column, its length
 * and its unique constraint are changeset 5's and nothing else's. Not {@code @DataJpaTest}, which
 * Spring Boot 4 does not ship.
 *
 * <p>What is asserted is the three things a credential has to get right: every registered machine
 * has one, no two machines share one, and the lookup that a filter chain will make answers the right
 * machine - plus the one thing a rotation has to get right, which is that the <em>stored</em> value
 * moved and the old one stops resolving.
 */
@SpringBootTest
@Transactional
class PrinterApiKeyPersistenceTest {

    @Autowired
    private PrinterRepository repo;

    @Autowired
    private MachineManagementService management;

    private PrinterEntity registered() {
        return repo.save(new PrinterEntity(UUID.randomUUID(), "a printer", "localhost", 8099));
    }

    /** A key is minted at registration, not on first use - a machine with none could not be uploaded to. */
    @Test
    void aFreshlyRegisteredMachineAlreadyHasAKey() {
        var key = registered().getApiKey();

        assertNotNull(key, "registering a machine must give it an upload key");
        assertFalse(key.isBlank());
    }

    /**
     * 43 characters of URL-safe Base64 - 256 bits, no padding, nothing outside
     * {@code [A-Za-z0-9_-]}. Asserted because the key travels in a header, through a shell and
     * sometimes into a query string, and because a {@code UUID} would pass every other test here
     * while being a structured identifier rather than a secret.
     */
    @Test
    void aKeyIsUrlSafeAndLongEnoughToBeHopeless() {
        var key = registered().getApiKey();

        assertEquals(43, key.length(), "32 random bytes, URL-safe Base64 without padding: " + key);
        assertTrue(key.matches("[A-Za-z0-9_-]+"), key);
    }

    @Test
    void twoMachinesDoNotShareAKey() {
        var keys = new HashSet<String>();
        for (int i = 0; i < 50; i++) {
            keys.add(registered().getApiKey());
        }

        assertEquals(50, keys.size(), "every machine gets its own key");
    }

    /** The lookup the {@code /octoprint/**} filter chain makes, through the repository it makes it with. */
    @Test
    void aKeyFindsTheMachineThatHoldsIt() {
        var mine = registered();
        var somebodyElses = registered();
        repo.flush();

        assertEquals(mine.getId(), repo.findByApiKey(mine.getApiKey()).orElseThrow().getId());
        assertEquals(somebodyElses.getId(),
                repo.findByApiKey(somebodyElses.getApiKey()).orElseThrow().getId());
    }

    @Test
    void aKeyNobodyHoldsFindsNothing() {
        registered();
        repo.flush();

        assertEquals(Optional.empty(), repo.findByApiKey("not a key anybody was given"));
    }

    /**
     * {@code regenerateApiKey()} has to move the <em>stored</em> value, not just the field - which is
     * why this flushes and reads back rather than asserting on the object it called.
     */
    @Test
    void rotatingAKeyReplacesTheStoredValue() {
        var id = registered().getId();
        var before = repo.findById(id).orElseThrow().getApiKey();
        repo.flush();

        repo.findById(id).orElseThrow().regenerateApiKey();
        repo.flush();

        var after = repo.findById(id).orElseThrow().getApiKey();
        assertNotEquals(before, after, "a rotation that leaves the stored key alone is not one");
        assertEquals(43, after.length());
    }

    /** And the old one stops resolving the moment it is replaced - there is no cache to outlive it. */
    @Test
    void theOldKeyStopsWorking() {
        var id = registered().getId();
        var before = repo.findById(id).orElseThrow().getApiKey();
        repo.flush();

        repo.findById(id).orElseThrow().regenerateApiKey();
        repo.flush();

        assertEquals(Optional.empty(), repo.findByApiKey(before));
    }

    // ---------------------------------------------------------------- through the service

    /**
     * The whole of what the filter chain calls. A blank or null key is refused <em>before</em> the
     * query, because {@code findByApiKey(null)} is {@code WHERE api_key IS NULL} - on a database
     * that somehow held a keyless row, a caller offering no credential at all would otherwise be
     * handed whichever machine that was.
     */
    @Test
    void theServiceRefusesAnAbsentKeyWithoutAsking() {
        registered();

        assertEquals(Optional.empty(), management.machineByApiKey(null));
        assertEquals(Optional.empty(), management.machineByApiKey(""));
        assertEquals(Optional.empty(), management.machineByApiKey("   "));
    }

    @Test
    void theServiceResolvesAKeyToItsMachine() {
        var machine = management.add("a printer", new ConnectionDetails("localhost", 8099));
        var key = management.apiKey(machine.uuid()).orElseThrow();

        assertEquals(Optional.of(machine.uuid()), management.machineByApiKey(key));
    }

    @Test
    void theServiceRotatesAndTheOldKeyIsGone() {
        var machine = management.add("a printer", new ConnectionDetails("localhost", 8099));
        var before = management.apiKey(machine.uuid()).orElseThrow();

        var after = management.regenerateApiKey(machine.uuid()).orElseThrow();

        assertNotEquals(before, after);
        assertEquals(Optional.empty(), management.machineByApiKey(before));
        assertEquals(Optional.of(machine.uuid()), management.machineByApiKey(after));
        assertEquals(Optional.of(after), management.apiKey(machine.uuid()));
    }

    /** An id the farm does not hold answers empty from both verbs, like every other id-addressed read here. */
    @Test
    void aMachineTheFarmDoesNotHaveHasNoKeyAndCannotRotateOne() {
        var nobody = UUID.randomUUID();

        assertEquals(Optional.empty(), management.apiKey(nobody));
        assertEquals(Optional.empty(), management.regenerateApiKey(nobody));
    }
}
