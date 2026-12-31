package org.qw3rtrun.p3d.frontend;

import org.junit.jupiter.api.Test;
import org.qw3rtrun.p3d.api.control.ControlOutcome;
import org.qw3rtrun.p3d.api.control.PrinterControl;
import org.qw3rtrun.p3d.api.model.ConnectionStatus;
import org.qw3rtrun.p3d.api.msg.ConnectCmd;
import org.qw3rtrun.p3d.api.msg.EventMessage;
import org.qw3rtrun.p3d.g.code.core.GEncoder;
import org.qw3rtrun.p3d.g.marlin.event.HeaterReading;
import org.qw3rtrun.p3d.g.protocol.GRq;
import org.reactivestreams.Publisher;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The JSON the browser posts, and the G-code it becomes.
 *
 * <p>A contract the Java build cannot see: {@code client.ts} sends {@code {index, temp}},
 * {@code {temp}}, {@code {period}}, {@code {connect}}, and {@code vue-tsc} only checks that file
 * against itself, not against these records. Not hypothetical: {@code /auto-report-temp} once bound
 * `:gcode`'s generated class, whose property is {@code seconds}, so the {@code period} chosen
 * matched no field and every request silently asked for the firmware's default instead - the
 * argument for request bodies being this module's own records rather than Marlin's.
 *
 * <p>Asserted as the command that comes out, not the record that bound: the controller translates
 * before calling {@link PrinterControl}, so a field that binds but is dropped on the way to Marlin
 * reads here as a missing {@code S2} - the stronger assertion.
 */
class PrinterCommandBindingTest {

    private final UUID id = UUID.randomUUID();

    /** A machine the farm does not hold - the double answers nothing about it (#230). */
    private final UUID nobody = UUID.randomUUID();
    private final AtomicReference<List<String>> received = new AtomicReference<>(List.of());
    private final AtomicReference<ConnectCmd> connected = new AtomicReference<>();

    /** What the upload endpoint asked for, as {@code fileId -> name on the card}. */
    private final AtomicReference<String> uploaded = new AtomicReference<>();

    /** Which mode the upload endpoint asked for - null until it has been asked at all, so a test can tell "bound false" from "never reached". */
    private final AtomicReference<Boolean> uploadBinary = new AtomicReference<>();

    /** Whether the upload endpoint asked for comments to be stripped (#146) - null on the same terms as {@link #uploadBinary}. */
    private final AtomicReference<Boolean> uploadTrim = new AtomicReference<>();

    /** Whether the upload endpoint asked to preheat from the file's first layer (#186) - null on the same terms as {@link #uploadBinary}. */
    private final AtomicReference<Boolean> uploadPreheat = new AtomicReference<>();

    private final AtomicBoolean cancelled = new AtomicBoolean();

    /** Whether the emergency-stop route reached the runtime (#147) - the one control that is not a command. */
    private final AtomicBoolean halted = new AtomicBoolean();

    /** What the stubbed runtime answers an emergency stop with; accepted unless a test says otherwise. */
    private final AtomicReference<ControlOutcome> haltAnswers = new AtomicReference<>();

    /** The line the terminal endpoint handed to the runtime - null until it has been asked at all. */
    private final AtomicReference<String> typed = new AtomicReference<>();

    /** What the stubbed runtime answers a typed line with; accepted unless a test says otherwise. */
    private final AtomicReference<ControlOutcome> rawAnswers = new AtomicReference<>();

    // What the stubbed runtime answers an upload with (accepted unless a test says otherwise) - a
    // field rather than a second stub class, since the refusal tests want the real controller and
    // Jackson encoding, asserting only the status and body bytes a browser can see.
    private final AtomicReference<ControlOutcome> uploadAnswers = new AtomicReference<>();

    /** What the stubbed runtime answers a command with (#226); accepted unless a test says otherwise. */
    private final AtomicReference<ControlOutcome> sendAnswers = new AtomicReference<>();

    private WebTestClient client() {
        PrinterControl control = new PrinterControl() {
            // nobody is the machine the farm does not hold: every read and stream answers no
            // element, every command ABSENT - PrinterControl's absence rule (#230).
            @Override
            public Publisher<Optional<HeaterReading>> state(UUID id) {
                return id.equals(nobody) ? Mono.empty() : Mono.just(Optional.empty());
            }

            @Override
            public Publisher<Publisher<EventMessage>> updates(UUID id) {
                return id.equals(nobody) ? Mono.empty()
                        : Mono.just(Flux.just(new EventMessage(id, "Hello", "a snapshot")));
            }

            @Override
            public Publisher<Publisher<EventMessage>> traffic(UUID id) {
                return id.equals(nobody) ? Mono.empty() : Mono.just(Flux.empty());
            }

            @Override
            public Publisher<ControlOutcome> send(UUID id, List<GRq<?>> commands) {
                received.set(commands.stream()
                        .map(c -> GEncoder.INSTANCE.encode(c.encode()))
                        .toList());
                var answer = sendAnswers.get();
                return Mono.just(answer == null ? ControlOutcome.accepted(id) : answer);
            }

            @Override
            public Publisher<ControlOutcome> sendRaw(UUID id, String line) {
                typed.set(line);
                var answer = rawAnswers.get();
                return Mono.just(answer == null ? ControlOutcome.accepted(id) : answer);
            }

            @Override
            public Publisher<ControlOutcome> connect(UUID id, ConnectCmd command) {
                if (id.equals(nobody)) {
                    return Mono.just(ControlOutcome.absent(id, "the farm has no machine " + id));
                }
                connected.set(command);
                return Mono.just(ControlOutcome.accepted(id));
            }

            @Override
            public Publisher<ConnectionStatus> connection(UUID id) {
                return id.equals(nobody) ? Mono.empty()
                        : Mono.just(ConnectionStatus.offline(LocalDateTime.of(2026, 12, 31, 12, 0)));
            }

            @Override
            public Publisher<ControlOutcome> uploadToCard(UUID id, UUID fileId, boolean binary,
                                                         boolean trim, boolean preheat) {
                uploaded.set(fileId.toString());
                uploadBinary.set(binary);
                uploadTrim.set(trim);
                uploadPreheat.set(preheat);
                var answer = uploadAnswers.get();
                return Mono.just(answer == null ? ControlOutcome.accepted(id) : answer);
            }

            @Override
            public Publisher<ControlOutcome> cancelCardUpload(UUID id) {
                cancelled.set(true);
                return Mono.just(ControlOutcome.accepted(id));
            }

            @Override
            public Publisher<ControlOutcome> emergencyStop(UUID id) {
                halted.set(true);
                var answer = haltAnswers.get();
                return Mono.just(answer == null ? ControlOutcome.accepted(id) : answer);
            }
        };
        return WebTestClient.bindToController(new PrinterController(control, new SseHeartbeat(Duration.ofSeconds(15)))).build();
    }

    private void post(String path, String json) {
        client().post().uri("/api-printer/" + id + path)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(json)
                .exchange()
                .expectStatus().isOk();
    }

    /** The one command the request became. */
    private String sent() {
        var commands = received.get();
        assertEquals(1, commands.size(), () -> "expected one command, got " + commands);
        return commands.getFirst();
    }

    /** {@code client.setHotendTarget(index, temp)}. */
    @Test
    void theHotendPayloadBindsBothFields() {
        post("/set-temp", "{\"index\":1,\"temp\":210.5}");

        assertEquals("M104 S210.5 T1", sent());
    }

    /** {@code client.stopHeating(index)} - the same shape, asking for zero. */
    @Test
    void stoppingAHotendIsATargetOfZero() {
        post("/set-temp", "{\"index\":0,\"temp\":0}");

        assertEquals("M104 S0 T0", sent());
    }

    /** {@code client.setBedTarget(temp)}. */
    @Test
    void theBedPayloadBinds() {
        post("/set-bed-temp", "{\"temp\":60}");

        assertEquals("M140 S60", sent());
    }

    // client.autoReportTemperature(period) - the one that was silently dropping its argument; S2
    // is the whole point of this test.
    @Test
    void theAutoReportPeriodArrives() {
        post("/auto-report-temp", "{\"period\":2}");

        assertEquals("M155 S2", sent());
    }

    /** {@code client.api(uuid).connect()} and {@code disconnect()} - 200 with an empty body, like every accepted command. */
    @Test
    void theConnectPayloadBinds() {
        client().post().uri("/api-printer/" + id + "/connect")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"connect\":true}")
                .exchange()
                .expectStatus().isOk()
                .expectBody().isEmpty();
        assertEquals(new ConnectCmd(true), connected.get());

        post("/connect", "{\"connect\":false}");
        assertEquals(new ConnectCmd(false), connected.get());
    }

    // ------------------------------------------------- a machine the farm does not hold (#230)

    /** {@code /connect} answers like every other command: 404 and the {@code ABSENT} refusal. */
    @Test
    void connectingAnUnknownMachineIsNotFoundWithTheRefusal() {
        client().post().uri("/api-printer/" + nobody + "/connect")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"connect\":true}")
                .exchange()
                .expectStatus().isNotFound()
                .expectBody().jsonPath("$.refusal").isEqualTo("ABSENT");
    }

    /** The two JSON reads 404 with an empty body, as {@code Outcomes.found} answers every lookup. */
    @Test
    void readingAnUnknownMachineIsNotFound() {
        client().get().uri("/api-printer/" + nobody).accept(MediaType.APPLICATION_JSON)
                .exchange().expectStatus().isNotFound().expectBody().isEmpty();
        client().get().uri("/api-printer/" + nobody + "/connection").accept(MediaType.APPLICATION_JSON)
                .exchange().expectStatus().isNotFound().expectBody().isEmpty();
    }

    // Decided before the stream opens: an EventSource fails for good on a 404, and reconnects for
    // ever to a 200 stream that ends at once.
    @Test
    void watchingAnUnknownMachineIsNotFoundOnBothStreams() {
        client().get().uri("/api-printer/" + nobody + "/stream").accept(MediaType.TEXT_EVENT_STREAM)
                .exchange().expectStatus().isNotFound();
        client().get().uri("/api-printer/" + nobody + "/terminal/stream").accept(MediaType.TEXT_EVENT_STREAM)
                .exchange().expectStatus().isNotFound();
    }

    // #241 wraps the stream in SseHeartbeat; the data frame on the wire must not change with it -
    // data and nothing else, no event: or id: line - and a stream that ends still ends the response.
    @Test
    void aKnownMachinesStreamIsStillBareDataFrames() {
        var body = client().get().uri("/api-printer/" + id + "/stream").accept(MediaType.TEXT_EVENT_STREAM)
                .exchange()
                .expectStatus().isOk()
                .expectBody(String.class).returnResult().getResponseBody();

        assertNotNull(body);
        assertTrue(body.startsWith("data:{"), body);
        assertTrue(body.contains("\"a snapshot\""), body);
        assertFalse(body.contains("event:") || body.contains("id:") || body.contains(":heartbeat"), body);
    }

    /** A known machine that has reported nothing: 200 and an empty body, as before #230. */
    @Test
    void aKnownMachineWithNoReadingAnswersAnEmptyOk() {
        client().get().uri("/api-printer/" + id).accept(MediaType.APPLICATION_JSON)
                .exchange().expectStatus().isOk().expectBody().isEmpty();
    }

    @Test
    void aKnownMachinesConnectionIsJson() {
        client().get().uri("/api-printer/" + id + "/connection").accept(MediaType.APPLICATION_JSON)
                .exchange()
                .expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_JSON)
                .expectBody()
                .jsonPath("$.state").isEqualTo("OFFLINE")
                .jsonPath("$.attempt").isEqualTo(0);
    }

    /** The stream still routes as SSE now that it is a {@code ResponseEntity}, and carries what the runtime emits. */
    @Test
    void aKnownMachinesStreamCarriesItsEvents() {
        var events = client().get().uri("/api-printer/" + id + "/stream")
                .accept(MediaType.TEXT_EVENT_STREAM)
                .exchange()
                .expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM)
                .returnResult(EventMessage.class)
                .getResponseBody();

        StepVerifier.create(events)
                .assertNext(event -> {
                    assertEquals(id, event.id());
                    assertEquals("Hello", event.type());
                })
                .verifyComplete();
    }

    // ------------------------------------------------- the Marlin-screen controls

    /** {@code POST /home} with no axis named means all of them. */
    @Test
    void homingBindsItsAxesAndDefaultsToAll() {
        post("/home", "{}");
        assertEquals("G28", sent());

        post("/home", "{\"x\":true,\"z\":true}");
        assertEquals("G28 X Z", sent());
    }

    // Null and zero differ on the wire: null is an axis the move does not mention, zero in
    // relative mode means "do not move this axis" - a binding that defaulted null to zero would
    // turn a single-axis jog into a move of everything.
    @Test
    void aJogBindsItsAxesAndItsMode() {
        post("/move", "{\"x\":10,\"feedRate\":3000,\"relative\":true}");

        assertEquals(List.of("G91", "G1 X10 F3000", "G90"), received.get());
    }

    /** An absolute move is the same payload without the flag. */
    @Test
    void anAbsoluteMoveBinds() {
        post("/move", "{\"x\":0,\"y\":0,\"feedRate\":6000}");

        assertEquals("G1 X0 Y0 F6000", sent());
    }

    /**
     * {@code POST /bed-corner} - the levelling wizard's one request per corner (#175). The browser
     * computes the coordinates from the declared bed volume and posts all six fields.
     *
     * <p>Asserted as the three lines <em>in order</em>, because the order is the safety property:
     * one request rather than three {@code /move} calls is what stops another operator's jog, or a
     * second tab, interleaving a descend to check height between the hop and the XY travel - which
     * would drag the nozzle across the bed at 0.2mm. {@code PrinterControl.send} takes the list as a
     * unit.
     */
    @Test
    void theBedCornerPayloadBindsAsHopTravelDescend() {
        post("/bed-corner", "{\"x\":30,\"y\":30,\"travelZ\":5,\"checkZ\":0.2,"
                + "\"xyFeedRate\":3000,\"zFeedRate\":600}");

        assertEquals(List.of("G1 Z5 F600", "G1 X30 Y30 F3000", "G1 Z0.2 F600"), received.get());
    }

    /**
     * {@code POST /pid/autotune} - the body {@code client.ts} sends, {@code {heater, target, cycles}}
     * (issue #178). The figures are the operator's: a host that clamped or substituted either would
     * make the browser's inputs a decoration.
     */
    @Test
    void thePidAutotunePayloadBinds() {
        post("/pid/autotune", "{\"heater\":0,\"target\":200,\"cycles\":3}");
        assertEquals("M303 E0 C3 S200", sent());

        post("/pid/autotune", "{\"heater\":0,\"target\":240,\"cycles\":8}");
        assertEquals("M303 E0 C8 S240", sent());
    }

    /** {@code POST /bed-leveling} - the body {@code client.ts} sends is empty, and becomes one {@code G29}. */
    @Test
    void theBedLevelingPayloadBindsAsABareG29() {
        post("/bed-leveling", "{}");

        assertEquals("G29", sent());
    }

    /** {@code POST /bed-leveling/mesh} - an empty body, becoming the read. */
    @Test
    void theBedMeshReadBindsAsM420V1() {
        post("/bed-leveling/mesh", "{}");

        assertEquals("M420 V1", sent());
    }

    /**
     * The optional field, which is the one that fails. {@code cycles} omitted must leave the
     * {@code C} word out - Marlin's own default is five, and omitting the word is how a request asks
     * for it. Boxed, so Jackson 3's {@code FAIL_ON_NULL_FOR_PRIMITIVES} does not turn an absent field
     * into a 400 the way a declared {@code int} would.
     */
    @Test
    void anAutotuneWithNoCycleCountStillBinds() {
        post("/pid/autotune", "{\"heater\":0,\"target\":200}");

        assertEquals("M303 E0 S200", sent());
    }

    /**
     * {@code POST /pid/apply} - {@code {kp, ki, kd}}, becoming the {@code M301} and the {@code M500}
     * as one list, in that order and adjacent. The {@code M500} is the half worth asserting: without
     * it the constants are lost at the next power cycle, and the machine prints correctly until it is
     * switched off.
     */
    @Test
    void thePidApplyPayloadBindsAsTheWriteAndTheSave() {
        post("/pid/apply", "{\"kp\":33.28,\"ki\":10.95,\"kd\":25.29}");

        assertEquals(List.of("M301 E0 P33.28 I10.95 D25.29", "M500"), received.get());
    }

    /**
     * A body with a gain missing reaches no machine rather than becoming a 500 or an {@code M301}
     * with a word left out - the record binds straight from the body, so a partial set is a harmless
     * omission by construction.
     */
    @Test
    void anIncompletePidApplyBindsAndSendsNothing() {
        post("/pid/apply", "{\"kp\":33.28}");

        assertEquals(List.of(), received.get());
    }

    /** {@code POST /fan} on Marlin's 0..255 scale, not a percentage. */
    @Test
    void theFanPayloadBinds() {
        post("/fan", "{\"index\":0,\"speed\":128}");
        assertEquals("M106 S128 P0", sent());

        post("/fan", "{\"speed\":0}");
        assertEquals("M107", sent());
    }

    /** {@code POST /store-settings} takes an empty object - a deliberate write, not a link. */
    @Test
    void storingSettingsBinds() {
        post("/store-settings", "{}");
        assertEquals("M500", sent());
    }

    /** {@code POST /position} carries no body; the answer arrives on the stream. */
    @Test
    void askingForThePositionNeedsNoBody() {
        client().post().uri("/api-printer/" + id + "/position").exchange().expectStatus().isOk();

        assertEquals("M114", sent());
    }

    /** {@code POST /report-temp} carries no body at all. */
    @Test
    void anOnDemandReportNeedsNoBody() {
        client().post().uri("/api-printer/" + id + "/report-temp").exchange().expectStatus().isOk();

        assertEquals("M105", sent());
    }

    // ------------------------------------------------- the Settings tab

    // No body, not {}: a @RequestBody on any of these would answer 400 to a request the browser is
    // entitled to make, and client.ts happens to send {} so the mistake would otherwise hide.
    @Test
    void theFourSettingsOperationsNeedNoBody() {
        client().post().uri("/api-printer/" + id + "/settings/read").exchange().expectStatus().isOk();
        assertEquals("M503", sent());

        client().post().uri("/api-printer/" + id + "/settings/revert").exchange().expectStatus().isOk();
        assertEquals("M501", sent());

        client().post().uri("/api-printer/" + id + "/settings/defaults").exchange().expectStatus().isOk();
        assertEquals("M502", sent());

        client().post().uri("/api-printer/" + id + "/settings/validate").exchange().expectStatus().isOk();
        assertEquals("M504", sent());
    }

    // Asserted as the wire text, not the record, so a field written under the wrong letter shows
    // up here - home offset is the one that would catch it, since its generated class's first
    // parameter writes P, the tool index.
    @Test
    void everySettingPayloadBindsAndKeepsItsLetter() {
        post("/settings/steps-per-unit", "{\"x\":81}");
        assertEquals("M92 X81", sent());

        post("/settings/max-feedrate", "{\"x\":250,\"z\":5}");
        assertEquals("M203 X250 Z5", sent());

        post("/settings/max-acceleration", "{\"x\":2500}");
        assertEquals("M201 X2500", sent());

        post("/settings/acceleration", "{\"print\":2000,\"retract\":3000,\"travel\":4000}");
        assertEquals("M204 P2000 R3000 T4000", sent());

        post("/settings/advanced", "{\"minSegmentTimeUs\":20000,\"junctionDeviation\":0.02}");
        assertEquals("M205 B20000 J0.02", sent());

        post("/settings/home-offset", "{\"z\":-0.1}");
        assertEquals("M206 Z-0.1", sent());
    }

    // Not as a zero: client.ts sends only the fields the operator typed, and an absent field
    // binding to something would mean M92 X81 Y0 Z0 E0 stopping three axes, or M206 X0 Y0 Z-0.1
    // silently re-homing two nobody mentioned.
    @Test
    void anAbsentFieldSendsNoWord() {
        post("/settings/steps-per-unit", "{\"e\":500}");
        assertEquals("M92 E500", sent());

        post("/settings/home-offset", "{\"z\":-0.1}");
        assertTrue(!sent().contains("X"), "an unmentioned axis must not be zeroed");
    }

    // BigDecimal, so 0.013 is not rounded and 80.00 is not shortened to 80 - a real machine's
    // junction deviation is three decimal places, and normalising it would be making up digits.
    @Test
    void aSettingKeepsThePrecisionItWasSentWith() {
        post("/settings/advanced", "{\"junctionDeviation\":0.013}");
        assertEquals("M205 J0.013", sent());

        post("/settings/steps-per-unit", "{\"z\":400.00}");
        assertEquals("M92 Z400.00", sent());
    }

    // ------------------------------------------------- the Storage tab

    /** The three that ask for nothing and so carry no body. */
    @Test
    void mountReleaseAndListNeedNoBody() {
        client().post().uri("/api-printer/" + id + "/sd/mount").exchange().expectStatus().isOk();
        assertEquals("M21", sent());

        client().post().uri("/api-printer/" + id + "/sd/release").exchange().expectStatus().isOk();
        assertEquals("M22", sent());

        client().post().uri("/api-printer/" + id + "/sd/list").exchange().expectStatus().isOk();
        assertEquals("M20", sent());
    }

    @Test
    void theDeletePayloadBindsItsName() {
        post("/sd/delete", "{\"name\":\"BENCHY.GCO\"}");

        assertEquals("M30 BENCHY.GCO", sent());
    }

    /**
     * Printing is two commands, so this is the one SD request that is not a single line - and two
     * by choice rather than by accident: #109 and {@code PrintFile} say why one {@code M32} is not
     * it.
     */
    @Test
    void thePrintPayloadBecomesSelectThenStart() {
        post("/sd/print", "{\"name\":\"BENCHY.GCO\"}");

        assertEquals(List.of("M23 BENCHY.GCO", "M24"), received.get());
    }

    /**
     * The three controls over a print already running (#147). No body on any of them - they act on
     * whatever the card is printing, so there is nothing to name - and each is one line, including
     * the resume: {@code M24} is the same command {@code /sd/print} ends with, which is what makes it
     * a resume rather than a second start.
     */
    @Test
    void pauseResumeAndStopNeedNoBodyAndAreOneLineEach() {
        client().post().uri("/api-printer/" + id + "/sd/pause").exchange().expectStatus().isOk();
        assertEquals("M25", sent());

        client().post().uri("/api-printer/" + id + "/sd/resume").exchange().expectStatus().isOk();
        assertEquals("M24", sent());

        client().post().uri("/api-printer/" + id + "/sd/stop").exchange().expectStatus().isOk();
        assertEquals("M524", sent());
    }

    /**
     * The emergency stop is deliberately <em>not</em> on the command path (#147), which is the whole
     * assertion: {@code M112} has to overtake whatever is queued, so it reaches
     * {@link PrinterControl#emergencyStop} and nothing reaches {@code send}. A route written as a
     * {@code PrinterCommand} would pass every other test and queue behind an SD transfer.
     */
    @Test
    void theEmergencyStopBypassesTheCommandPath() {
        client().post().uri("/api-printer/" + id + "/emergency-stop").exchange().expectStatus().isOk();

        assertTrue(halted.get());
        assertEquals(List.of(), received.get(),
                "an emergency stop must not queue behind the commands it exists to overtake");
    }

    /** A machine the farm does not hold is 404 here like everywhere else, with its reason in the body. */
    @Test
    void anEmergencyStopForAnUnknownMachineIsNotFound() {
        haltAnswers.set(ControlOutcome.absent(id, "there is no printer " + id));

        client().post().uri("/api-printer/" + id + "/emergency-stop")
                .exchange()
                .expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.refusal").isEqualTo("ABSENT")
                .jsonPath("$.reason").isEqualTo("there is no printer " + id);
    }

    // The status is the point: the check lives in a record's compact constructor and throws
    // IllegalArgumentException, so a body that fails to construct is a 400 decoding failure, where
    // the same exception thrown later in a handler would be a 500. The payload is the injection
    // itself: a filename is a bare rest-of-line string, so "a.gco\nM112" is a delete and an
    // emergency stop.
    @Test
    void aFilenameCarryingANewlineIsRejectedAsABadRequest() {
        client().post().uri("/api-printer/" + id + "/sd/delete")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"name\":\"a.gco\\nM112\"}")
                .exchange()
                .expectStatus().isBadRequest();

        assertEquals(List.of(), received.get(), "nothing may reach the printer");
    }

    // Names a stored file and nothing else; carries no bytes - those go to /api-files first, two
    // requests rather than one, so the same file can go to a second machine without being sent
    // again - and no card name, which is the stored file's own short name (issues #214, #216).
    @Test
    void theUploadPayloadNamesAStoredFile() {
        var fileId = UUID.randomUUID();

        post("/sd/upload", "{\"fileId\":\"" + fileId + "\"}");

        assertEquals(fileId.toString(), uploaded.get());
        assertEquals(List.of(), received.get(), "an upload is not a command on the send path");
    }

    // The mode is the browser's choice and the server's to refuse, so it has to bind - a flag that
    // looked bound and was dropped on the way through would run the ASCII path while the page said
    // binary, which only SdUploadProgressed.binary would ever have disagreed with.
    @Test
    void theUploadPayloadCarriesTheChoiceOfMode() {
        var fileId = UUID.randomUUID();

        post("/sd/upload", "{\"fileId\":\"" + fileId + "\",\"binary\":true}");

        assertEquals(Boolean.TRUE, uploadBinary.get());
    }

    // A body with no "binary" binds false, which is the server default on purpose: the capable path
    // is opt-in over the wire even though the page ticks the box, so a client written against the
    // older contract keeps getting the mode it was written for rather than a silently different one.
    @Test
    void anUploadThatSaysNothingAboutTheModeIsAscii() {
        var fileId = UUID.randomUUID();

        post("/sd/upload", "{\"fileId\":\"" + fileId + "\"}");

        assertEquals(Boolean.FALSE, uploadBinary.get(),
                "an omitted flag must not bind as \"whatever the server prefers\"");
    }

    // Issue #146's "Trim GCode". Binds on the same terms as binary and for the same reason: the only
    // place the answer is observable afterwards is SdUploadProgressed.trimmed, so a flag dropped at
    // this hop would run a byte-exact transfer while the page said otherwise.
    @Test
    void theUploadPayloadCarriesTheChoiceToStripComments() {
        var fileId = UUID.randomUUID();

        post("/sd/upload", "{\"fileId\":\"" + fileId + "\","
                + "\"binary\":true,\"trim\":true}");

        assertEquals(Boolean.TRUE, uploadTrim.get());
    }

    // A body with no "trim" binds false: byte-exactness is what a binary transfer is for, so a
    // client written against the older contract keeps getting it. Jackson 3 rejects an omitted
    // primitive outright, which is why the record's field is boxed - this is the case that fails
    // if it stops being.
    @Test
    void anUploadThatSaysNothingAboutTrimmingKeepsTheStoredBytes() {
        var fileId = UUID.randomUUID();

        post("/sd/upload", "{\"fileId\":\"" + fileId + "\",\"binary\":true}");

        assertEquals(Boolean.FALSE, uploadTrim.get(),
                "an omitted flag must not bind as \"whatever the server prefers\"");
    }

    // Issue #186's preheat, which binds on exactly the same terms as the other two flags. It carries
    // no temperature on purpose: the server reads the file's own first layer, so this hop is the
    // whole of what the browser gets to say.
    @Test
    void theUploadPayloadCarriesTheChoiceToPreheat() {
        var fileId = UUID.randomUUID();

        post("/sd/upload", "{\"fileId\":\"" + fileId + "\","
                + "\"binary\":false,\"trim\":false,\"preheat\":true}");

        assertEquals(Boolean.TRUE, uploadPreheat.get());
    }

    // The case that actually fails if the record's field stops being boxed, and the one every
    // existing client sends: no "preheat" at all. It must bind false rather than 400, and false
    // rather than "heat it anyway" - a 200 that silently warms a printer up in a room is worse than
    // an option nobody can reach.
    @Test
    void anUploadThatSaysNothingAboutPreheatingHeatsNothing() {
        var fileId = UUID.randomUUID();

        post("/sd/upload", "{\"fileId\":\"" + fileId + "\"}");

        assertEquals(Boolean.FALSE, uploadPreheat.get(),
                "an omitted flag must not bind as \"whatever the server prefers\"");
    }

    // A client written before #216 still sends a name. It is ignored, not refused - even one that
    // could never have been a filename, since nothing reads it any more.
    @Test
    void aNameAnOlderClientStillSendsIsIgnored() {
        var fileId = UUID.randomUUID();

        post("/sd/upload", "{\"fileId\":\"" + fileId + "\",\"name\":\"a.gco\\nM112\"}");

        assertEquals(fileId.toString(), uploaded.get());
    }

    /** Cancelling needs no body, and is fine when nothing is running. */
    @Test
    void cancellingAnUploadNeedsNoBody() {
        client().post().uri("/api-printer/" + id + "/sd/upload/cancel").exchange().expectStatus().isOk();

        assertTrue(cancelled.get());
    }

    /** A request naming no file is a bad request, not a transfer of nothing. */
    @Test
    void anUploadWithNoFileIsRejectedAsABadRequest() {
        client().post().uri("/api-printer/" + id + "/sd/upload")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"binary\":true}")
                .exchange()
                .expectStatus().isBadRequest();

        assertNull(uploaded.get());
    }

    @Test
    void anEmptyFilenameIsRejectedAsABadRequest() {
        client().post().uri("/api-printer/" + id + "/sd/print")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"name\":\"\"}")
                .exchange()
                .expectStatus().isBadRequest();

        assertEquals(List.of(), received.get(), "nothing may reach the printer");
    }

    // ------------------------------------------------- the Terminal tab (issue #135)

    /**
     * The one body on this surface that is G-code rather than a description of an intent, so there
     * is no {@code toMarlin()} between the browser and the wire - what binds is what is sent.
     *
     * <p>Asserted as the string that reached {@link PrinterControl#sendRaw}, and asserted to have
     * reached nothing else: a typed line that arrived through {@code send} would be a line the
     * aggregate interpreted, which is the whole thing this route exists not to do.
     */
    @Test
    void theTypedLineBindsAndIsNotTranslated() {
        post("/terminal", "{\"line\":\"M105\"}");

        assertEquals("M105", typed.get());
        assertEquals(List.of(), received.get(),
                "a typed line must not go down the command path, where it would be interpreted");
    }

    /**
     * A line with spaces and an argument in it, which is most of what an operator types - the
     * trimming and the character gate belong to {@code core}, so the web layer must hand the line
     * over exactly as it arrived rather than tidying it.
     */
    @Test
    void theTypedLineArrivesVerbatim() {
        post("/terminal", "{\"line\":\"  M117 Hello World \"}");

        assertEquals("  M117 Hello World ", typed.get(),
                "the gate is in core, so the controller must not pre-trim what it will judge");
    }

    /**
     * The console's stream exists and is served as SSE. Only that it routes - what it carries is
     * {@code EventStreamContractTest}'s subject, and that it ends when the machine is released is
     * {@code PrinterReactorManagerTest}'s.
     */
    @Test
    void theTerminalStreamIsMappedAsAnEventStream() {
        client().get().uri("/api-printer/" + id + "/terminal/stream")
                .accept(MediaType.TEXT_EVENT_STREAM)
                .exchange()
                .expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM);
    }

    // The one place on this surface where a 400 comes back as a body rather than as a Jackson
    // decoding failure, so refusal and reason have to be where client.ts looks for them - the same
    // two fields the upload refusals below are asserted on. The 400 itself is Outcomes' new arm:
    // MALFORMED had no mapping until #135 and the switch over Refusal is what made that a compile
    // error there rather than a 500 here.
    @Test
    void aRefusedLineIsABadRequestWithItsReasonInTheBody() {
        rawAnswers.set(ControlOutcome.malformed(id, "';' at position 5"));

        client().post().uri("/api-printer/" + id + "/terminal")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"line\":\"M117 hi;M112\"}")
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.machineId").isEqualTo(id.toString())
                .jsonPath("$.refusal").isEqualTo("MALFORMED")
                .jsonPath("$.reason").isEqualTo("';' at position 5");
    }

    /** And a machine with no link is 409 on this route like every other - "not now", not "not valid". */
    @Test
    void aLineToAnUnconnectedMachineIsAConflict() {
        rawAnswers.set(ControlOutcome.wrongState(id, "printer " + id + " is not connected"));

        client().post().uri("/api-printer/" + id + "/terminal")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"line\":\"M105\"}")
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.CONFLICT)
                .expectBody()
                .jsonPath("$.refusal").isEqualTo("WRONG_STATE");
    }

    // ------------------------------------------------- the refusals (issue #65)

    /** Posts an upload the runtime will answer with {@code outcome}, and hands back the response. */
    private WebTestClient.ResponseSpec uploadAnswering(ControlOutcome outcome) {
        uploadAnswers.set(outcome);
        return client().post().uri("/api-printer/" + id + "/sd/upload")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"fileId\":\"" + UUID.randomUUID() + "\"}")
                .exchange();
    }

    // Used to be a 500: the uploader threw IllegalArgumentException for a file the store does not
    // hold, nothing classified it. refusal and reason are what client.ts reads, uncompiled against
    // this build, so the field names are what can rot silently.
    @Test
    void anAbsentUploadTargetIsNotFoundWithItsReasonInTheBody() {
        uploadAnswering(ControlOutcome.absent(id, "there is no file to upload"))
                .expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.machineId").isEqualTo(id.toString())
                .jsonPath("$.refusal").isEqualTo("ABSENT")
                .jsonPath("$.reason").isEqualTo("there is no file to upload");
    }

    // 409, not 404: the printer is there, and connecting it is all the operator has to do - a 404
    // here would tell somebody their machine does not exist because it happened to be unplugged.
    @Test
    void anUploadToAMachineInTheWrongStateIsAConflict() {
        uploadAnswering(ControlOutcome.wrongState(id, "printer " + id + " is not connected"))
                .expectStatus().isEqualTo(HttpStatus.CONFLICT)
                .expectBody()
                .jsonPath("$.machineId").isEqualTo(id.toString())
                .jsonPath("$.refusal").isEqualTo("WRONG_STATE")
                .jsonPath("$.reason").isEqualTo("printer " + id + " is not connected");
    }

    // ------------------------------------------- what a command is answered with (issue #226)

    /** Posts {@code json} to {@code path}, with the runtime answering the command with {@code outcome}. */
    private WebTestClient.ResponseSpec commandAnswering(String path, String json, ControlOutcome outcome) {
        sendAnswers.set(outcome);
        return client().post().uri("/api-printer/" + id + path)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(json)
                .exchange();
    }

    // The browser contract every command endpoint held before #226 and still holds when accepted:
    // 200 and nothing at all in the body.
    @Test
    void anAcceptedCommandIsOkWithAnEmptyBody() {
        commandAnswering("/set-temp", "{\"index\":0,\"temp\":200}", ControlOutcome.accepted(id))
                .expectStatus().isOk()
                .expectBody().isEmpty();
    }

    // Used to be a 200 and a WARN: the aggregate refused the G29 and the browser was told it went.
    @Test
    void aCommandTheMachineCannotTakeNowIsAConflictWithItsReasonInTheBody() {
        commandAnswering("/bed-leveling", "{}", ControlOutcome.wrongState(id,
                "this machine has not reported both Cap:Z_PROBE and Cap:AUTOLEVEL"))
                .expectStatus().isEqualTo(HttpStatus.CONFLICT)
                .expectBody()
                .jsonPath("$.machineId").isEqualTo(id.toString())
                .jsonPath("$.refusal").isEqualTo("WRONG_STATE")
                .jsonPath("$.reason").isEqualTo(
                        "this machine has not reported both Cap:Z_PROBE and Cap:AUTOLEVEL");
    }

    @Test
    void aCommandThatCannotBeSentAsGivenIsABadRequestWithItsReasonInTheBody() {
        commandAnswering("/set-temp", "{\"index\":1,\"temp\":210}", ControlOutcome.malformed(id,
                "this machine has only 1 extruder(s), but the command's hotend index is 1"))
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.machineId").isEqualTo(id.toString())
                .jsonPath("$.refusal").isEqualTo("MALFORMED")
                .jsonPath("$.reason").isEqualTo(
                        "this machine has only 1 extruder(s), but the command's hotend index is 1");
    }

    // Used to be a 500 out of openReactor's IllegalArgumentException.
    @Test
    void aCommandToAMachineTheFarmDoesNotHoldIsNotFoundWithItsReasonInTheBody() {
        commandAnswering("/pid/apply", "{\"kp\":22.2,\"ki\":1.08,\"kd\":114}",
                ControlOutcome.absent(id, "the farm has no machine " + id))
                .expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.machineId").isEqualTo(id.toString())
                .jsonPath("$.refusal").isEqualTo("ABSENT")
                .jsonPath("$.reason").isEqualTo("the farm has no machine " + id);
    }
}
