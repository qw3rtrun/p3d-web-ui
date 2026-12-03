package org.qw3rtrun.p3d.frontend;

import org.junit.jupiter.api.Test;
import org.qw3rtrun.p3d.api.model.BedVolume;
import org.qw3rtrun.p3d.api.model.ConnectionDetails;
import org.qw3rtrun.p3d.api.model.Descriptor;
import org.qw3rtrun.p3d.api.model.MachineConnectionState;
import org.qw3rtrun.p3d.api.model.MachineProfile;
import org.qw3rtrun.p3d.api.model.MachineSpec;
import org.qw3rtrun.p3d.api.service.MachineManagementService;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The JSON the management API carries, in both directions (plan item B4).
 *
 * <p>Pinned for the reason {@code PrinterCommandBindingTest} exists: the browser is not compiled by
 * this build, so a field that stops binding fails nowhere - and a silently-dropped bed size here
 * means a machine never gets matched to a job it could print.
 *
 * <p>The assertion that matters most is the last one: B4's "what was discovered is distinguishable
 * from what was typed" has to hold at the edge, not just in the schema.
 */
class MachineSpecBindingTest {

    private final UUID id = UUID.randomUUID();
    private final AtomicReference<MachineSpec> declared = new AtomicReference<>();
    private final AtomicReference<String> renamedTo = new AtomicReference<>();
    /** Cleared by the one test about an id the farm does not hold. */
    private final AtomicBoolean onTheRoster = new AtomicBoolean(true);

    private static final String KEY = "a-slicer-upload-key";
    private static final String ROTATED = "the-rotated-key";

    private static final MachineProfile REPORTED =
            new MachineProfile(Map.of("FIRMWARE_NAME", "Marlin 2.1.2", "EXTRUDER_COUNT", "1"),
                    Map.of("EEPROM", true), LocalDateTime.of(2026, 1, 1, 12, 0));

    private Descriptor described() {
        return new Descriptor(id, renamedTo.get() == null ? "a printer" : renamedTo.get(),
                new ConnectionDetails("localhost", 8099), MachineConnectionState.OFFLINE,
                REPORTED, declared.get() == null ? MachineSpec.undeclared() : declared.get());
    }

    private WebTestClient client() {
        MachineManagementService management = new MachineManagementService() {
            @Override
            public Optional<Descriptor> fetch(UUID uuid) {
                return Optional.of(described());
            }

            @Override
            public Descriptor add(String name, ConnectionDetails connection, MachineSpec spec) {
                renamedTo.set(name);
                declared.set(spec);
                return described();
            }

            @Override
            public Optional<Descriptor> update(UUID uuid, String name, ConnectionDetails connection, MachineSpec spec) {
                if (!onTheRoster.get()) {
                    return Optional.empty();
                }
                renamedTo.set(name);
                declared.set(spec);
                return Optional.of(described());
            }

            @Override
            public Stream<Descriptor> fetchAll() {
                return Stream.of(described());
            }

            @Override
            public void delete(UUID uuid) {
            }

            @Override
            public Optional<UUID> machineByApiKey(String apiKey) {
                return KEY.equals(apiKey) ? Optional.of(id) : Optional.empty();
            }

            @Override
            public Optional<String> apiKey(UUID uuid) {
                return onTheRoster.get() ? Optional.of(KEY) : Optional.empty();
            }

            @Override
            public Optional<String> regenerateApiKey(UUID uuid) {
                return onTheRoster.get() ? Optional.of(ROTATED) : Optional.empty();
            }
        };
        return WebTestClient.bindToController(new FDMPrinterManagementController(management)).build();
    }

    @Test
    void aCreateCarriesTheDeclaredSpec() {
        client().post().uri("/api-manager")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""
                        {"name":"a printer","host":"localhost","port":8099,
                         "spec":{"bedVolume":{"x":220,"y":220,"z":250},"extruderCount":2,
                                 "nozzleDiameters":[0.4,0.6],"materials":["PETG"],"tags":["prusa-shelf"]}}""")
                .exchange()
                .expectStatus().isOk();

        assertEquals(new BedVolume(220, 220, 250), declared.get().bedVolume());
        assertEquals(2, declared.get().extruderCount());
        assertEquals(List.of(0.4, 0.6), declared.get().nozzleDiameters());
        assertEquals(Set.of("PETG"), declared.get().materials());
        assertEquals(Set.of("prusa-shelf"), declared.get().tags());
    }

    /** Registering a printer you have just plugged in must not require knowing its bed size. */
    @Test
    void aCreateWithoutASpecDeclaresNothingRatherThanFailing() {
        client().post().uri("/api-manager")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""
                        {"name":"a printer","host":"localhost","port":8099}""")
                .exchange()
                .expectStatus().isOk();

        assertEquals(MachineSpec.undeclared(), declared.get());
    }

    @Test
    void aPutReplacesTheWholeDeclaration() {
        client().put().uri("/api-manager/" + id)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""
                        {"name":"renamed","host":"elsewhere","port":9000,
                         "spec":{"extruderCount":3,"tags":["loud"]}}""")
                .exchange()
                .expectStatus().isOk();

        assertEquals("renamed", renamedTo.get());
        assertEquals(3, declared.get().extruderCount());
        assertEquals(Set.of("loud"), declared.get().tags());
        assertNull(declared.get().bedVolume(), "a bed left out of a PUT is a bed cleared");
        assertEquals(List.of(), declared.get().nozzleDiameters());
    }

    /**
     * Issue #81: the handler's half of it. An edit of an id the roster answers empty for is a
     * <strong>404 with an empty body</strong>, exactly as the {@code GET} beside it - it used to be
     * a 500, because the roster's {@code update} ended in {@code orElseThrow} and "no such machine"
     * had no value to arrive as. The empty body is part of the claim for the reason it is on the
     * {@code GET}: {@code client.ts} calls {@code response.json()} on whatever arrives.
     */
    @Test
    void anEditOfAMachineTheFarmDoesNotHaveIsNotFound() {
        onTheRoster.set(false);

        client().put().uri("/api-manager/" + id)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""
                        {"name":"renamed","host":"elsewhere","port":9000}""")
                .exchange()
                .expectStatus().isNotFound()
                .expectBody().isEmpty();

        assertNull(renamedTo.get(), "and nothing was touched on the way to deciding that");
    }

    /** What the farm reports back carries both halves, separately. */
    @Test
    void aFetchCarriesWhatWasReportedAndWhatWasDeclaredApart() {
        declared.set(new MachineSpec(null, 2, List.of(), Set.of(), Set.of()));

        client().get().uri("/api-manager/" + id)
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.spec.extruderCount").isEqualTo(2)
                .jsonPath("$.profile.firmware.EXTRUDER_COUNT").isEqualTo("1")
                .jsonPath("$.profile.firmware.FIRMWARE_NAME").isEqualTo("Marlin 2.1.2");
    }

    // A `profile` in the body is ignored, not honoured - the payload has no such field, so Jackson
    // drops it. Failing here means somebody added a way to claim the firmware said something it
    // did not, taking B4's whole distinction with it.
    @Test
    void aRequestCannotDeclareWhatTheMachineReported() {
        client().put().uri("/api-manager/" + id)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""
                        {"name":"a printer","host":"localhost","port":8099,
                         "profile":{"firmware":{"FIRMWARE_NAME":"a lie"},"capabilities":{},
                                    "learnedAt":"2026-01-01T12:00:00"}}""")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.profile.firmware.FIRMWARE_NAME").isEqualTo("Marlin 2.1.2");
    }

    // ---------------------------------------------------------------- the slicer upload key (#181)

    /**
     * The key has a read of its own, and the shape it answers in is pinned here for the reason every
     * other contract on this surface is: the browser is not compiled by this build, so the edit
     * page's "Slicer upload" panel would simply show nothing if the field were renamed.
     */
    @Test
    void anUploadKeyIsReadBackUnderItsOwnField() {
        client().get().uri("/api-manager/" + id + "/api-key")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.apiKey").isEqualTo(KEY);
    }

    /** And rotating it answers with the new one, because that is the only moment anybody can copy it. */
    @Test
    void rotatingAnUploadKeyAnswersWithTheNewOne() {
        client().post().uri("/api-manager/" + id + "/api-key/regenerate")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.apiKey").isEqualTo(ROTATED);
    }

    /**
     * <strong>The key must not ride on {@link Descriptor}.</strong> That projection is what
     * {@code GET /api-manager} hands every signed-in {@code VIEWER} and what every page's sidebar is
     * built from, while holding this key is enough to upload a file and start a print - the same
     * reasoning that keeps a password hash off {@code UserController.Account}. Asserted on the body
     * rather than on the record's shape, because the failure guarded against is somebody adding a
     * component to {@code Descriptor}, which would compile, look right, and publish every printer's
     * credential to anyone who may look at the farm.
     */
    @Test
    void theRosterProjectionCarriesNoKey() {
        var one = client().get().uri("/api-manager/" + id)
                .exchange().expectStatus().isOk()
                .expectBody(String.class).returnResult().getResponseBody();
        var all = client().get().uri("/api-manager")
                .exchange().expectStatus().isOk()
                .expectBody(String.class).returnResult().getResponseBody();

        for (var body : List.of(String.valueOf(one), String.valueOf(all))) {
            assertFalse(body.contains(KEY),
                    "a slicer upload key must never leave on the roster projection: " + body);
            assertFalse(body.toLowerCase().contains("apikey"),
                    "nor a field that would carry one: " + body);
        }
    }

    /** An id the farm does not hold answers 404 with an empty body, like every other read here. */
    @Test
    void anUploadKeyForAMachineTheFarmDoesNotHaveIsNotFound() {
        onTheRoster.set(false);

        client().get().uri("/api-manager/" + id + "/api-key")
                .exchange()
                .expectStatus().isNotFound()
                .expectBody().isEmpty();

        client().post().uri("/api-manager/" + id + "/api-key/regenerate")
                .exchange()
                .expectStatus().isNotFound()
                .expectBody().isEmpty();
    }
}
