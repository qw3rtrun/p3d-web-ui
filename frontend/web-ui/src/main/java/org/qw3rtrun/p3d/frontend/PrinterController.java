package org.qw3rtrun.p3d.frontend;

import lombok.RequiredArgsConstructor;
import org.qw3rtrun.p3d.api.control.PrinterControl;
import org.qw3rtrun.p3d.api.model.ConnectionStatus;
import org.qw3rtrun.p3d.api.msg.ConnectCmd;
import org.qw3rtrun.p3d.api.msg.EventMessage;
import org.qw3rtrun.p3d.frontend.command.ApplyPidConstants;
import org.qw3rtrun.p3d.frontend.command.DeleteFile;
import org.qw3rtrun.p3d.frontend.command.HomeAxes;
import org.qw3rtrun.p3d.frontend.command.LevelBed;
import org.qw3rtrun.p3d.frontend.command.ListFiles;
import org.qw3rtrun.p3d.frontend.command.MountCard;
import org.qw3rtrun.p3d.frontend.command.MoveAxes;
import org.qw3rtrun.p3d.frontend.command.MoveToBedCorner;
import org.qw3rtrun.p3d.frontend.command.PauseSdPrint;
import org.qw3rtrun.p3d.frontend.command.PrintFile;
import org.qw3rtrun.p3d.frontend.command.PrinterCommand;
import org.qw3rtrun.p3d.frontend.command.ReadBedMesh;
import org.qw3rtrun.p3d.frontend.command.ReadEndstops;
import org.qw3rtrun.p3d.frontend.command.ReadSettings;
import org.qw3rtrun.p3d.frontend.command.ReleaseCard;
import org.qw3rtrun.p3d.frontend.command.ResumeSdPrint;
import org.qw3rtrun.p3d.frontend.command.StopSdPrint;
import org.qw3rtrun.p3d.frontend.command.SendRawLine;
import org.qw3rtrun.p3d.frontend.command.RequestPosition;
import org.qw3rtrun.p3d.frontend.command.RequestTemperatureReport;
import org.qw3rtrun.p3d.frontend.command.ResetSettingsToDefaults;
import org.qw3rtrun.p3d.frontend.command.RevertSettings;
import org.qw3rtrun.p3d.frontend.command.SetAccelerations;
import org.qw3rtrun.p3d.frontend.command.SetAdvancedMotion;
import org.qw3rtrun.p3d.frontend.command.SetBedTarget;
import org.qw3rtrun.p3d.frontend.command.SetFanSpeed;
import org.qw3rtrun.p3d.frontend.command.SetHomeOffset;
import org.qw3rtrun.p3d.frontend.command.SetHotendTarget;
import org.qw3rtrun.p3d.frontend.command.SetMaxAccelerations;
import org.qw3rtrun.p3d.frontend.command.SetMaxFeedrates;
import org.qw3rtrun.p3d.frontend.command.SetStepsPerUnit;
import org.qw3rtrun.p3d.frontend.command.SetTemperatureAutoReport;
import org.qw3rtrun.p3d.frontend.command.StartPidAutotune;
import org.qw3rtrun.p3d.frontend.command.StoreSettings;
import org.qw3rtrun.p3d.frontend.command.ValidateSettings;
import org.qw3rtrun.p3d.frontend.command.UploadToCard;
import org.qw3rtrun.p3d.g.marlin.event.HeaterReading;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.UUID;

/**
 * One machine, over HTTP: its state, its live stream, and the handful of things it can be told.
 *
 * <p>Every handler goes through {@link PrinterControl} ({@code api}), never {@code core} directly -
 * rule 1 of {@code doc/sub_boundaries.txt}. Request bodies are this module's own records
 * ({@code frontend/command}), not a mirror of `:gcode`'s generated classes - binding those here
 * would make the HTTP contract follow the Marlin command set - so each record translates itself via
 * {@code toMarlin()}. See {@link PrinterCommand}.
 *
 * <p><strong>Every command endpoint answers the aggregate's decision through {@link Outcomes}</strong>
 * (#226): 404 for a machine the farm does not hold, 409 for one that cannot take it now, 400 for a
 * command that cannot be sent as given - each with the {@code Refused} record as its body - and 200
 * with an empty body when accepted, which means applied by the aggregate, not reached the wire.
 * Before #226 they answered {@code Mono<Void>}, so a refusal was a 200 and a WARN. Since #230
 * {@code /connect} does too, and the reads and both streams answer 404 for an unknown machine - a
 * stream's decided before a byte of it is written - where all five were a 500; a read never builds
 * a runtime.
 *
 * <p><strong>Every reply is an event, never a return value.</strong> {@code /stream} is the one
 * channel for state the machine reports asynchronously - temperature, position, settings dumps, file
 * listings, upload progress - because a reply can also arrive unasked and a caller waiting only for
 * its own would miss those. {@code getState}/{@code getConnection} are read back directly, the
 * latter being the health signal answered without opening the stream.
 *
 * <p><strong>{@code /settings/*} endpoints change live memory only</strong> unless said otherwise; a
 * null axis/value is left alone, not treated as zero. {@code /store-settings} ({@code M500}) is the
 * one write here whose effect outlives the connection and, like every write under this path, is
 * OPERATOR-only. {@code /settings/revert} ({@code M501}) and {@code /settings/defaults}
 * ({@code M502}) both answer with a bare {@code ok}, so the aggregate re-reads behind them and the
 * new values simply arrive on the stream - a browser must not prompt for a Read afterwards. Measured
 * on MarlinSim: the compiled defaults genuinely differ from a tuned machine's stored settings, so
 * {@code /settings/defaults} followed by {@code /store-settings} is destructive even though neither
 * step is, alone. A firmware built with {@code DISABLE_M503} answers {@code /settings/read} with its
 * own {@code UnknownCommand} naming {@code M503} - there is no capability line for it. {@code
 * /settings/validate} ({@code M504}) reports {@code echo:EEPROM OK} verbatim on success; the failure
 * text has not been observed, which is why nothing here renders a boolean for it.
 *
 * <p><strong>{@code /pid/autotune} and {@code /pid/apply}</strong> ({@code M303}, then {@code M301}
 * plus {@code M500}) are two requests for one operation on purpose, and that is the feature rather
 * than an omission: a completed autotune <strong>stores nothing</strong> - {@code M503} reported the
 * same {@code M301 P22.20 I1.08 D114.00} before and after a finished run - so an operator reviews the
 * constants and applies them explicitly, and Marlin's {@code U1} auto-apply flag is never sent.
 * Bodies are {@code {heater, target, cycles}} and {@code {kp, ki, kd}}.
 * <strong>Hotend only, permanently</strong> - {@code M303 E-1} answers
 * {@code PID Autotune failed! Bad heater id} and {@code M304} answers {@code echo:Unknown command:},
 * so the bed is issue #180. There is no cancel: a run cannot be interrupted and blocks the send
 * window for minutes, which is also why {@code SdStatusPoll} skips a machine that is autotuning.
 *
 * <p><strong>{@code /endstops/read}</strong> ({@code M119}) is the plainest shape on this surface and
 * is worth naming as the one with no gate and no refusal: no {@code Cap:} line reports it and no
 * firmware has been measured declining it, so it is always sent. Its answer is one event - an
 * {@code EndstopReport} carrying every endstop (issue #35) - and the aggregate keeps it, so a panel
 * opened after somebody else pressed the button is handed it without asking again. Which endstops a
 * machine reports, and how many, is the machine's business.
 *
 * <p><strong>{@code /sd/*} endpoints:</strong> card presence is inferred, not reported - {@code
 * /sd/mount} ({@code M21}) succeeds silently and presence shows up as {@code SdCardOk} on the
 * stream. {@code /sd/list} ({@code M20}) returns Marlin's printable extensions only. {@code
 * /sd/print} sends {@code M23} then {@code M24} as one unit, and stays a pair because
 * {@code M32} would read a {@code p} in the filename as a parameter and print a second file after
 * it - #109, measured; {@link PrintFile} carries the capture. {@code /sd/upload}
 * ({@code M28}, the file, {@code M29}) answers when the
 * transfer has <em>started</em>: a real file is minutes of round trips inside the send window, and
 * the wire takes nothing else until {@code M29} closes it. Refusals are 404 (unknown machine or
 * file) or 409 (not connected, or already writing) rather than 500; {@link Outcomes} holds that
 * mapping. Accepted is 200 with an empty body, not 202 - the existing browser/test contract, kept
 * deliberately. A name that would corrupt the block is a 400 raised by {@link UploadToCard}'s
 * compact constructor, before {@code Outcomes} ever sees it. <strong>{@code binary} on that body
 * asks for Marlin's Binary Protocol instead</strong> ({@code M28 B1}, packets, then an {@code M21}
 * because the firmware releases the card when the transfer closes); it defaults to {@code false}
 * when omitted, and a machine that never reported {@code Cap:BINARY_FILE_TRANSFER} - or a file over
 * {@code p3d.sd.binary-max-bytes}, since a binary transfer is held in memory - is a 409 rather than
 * a silent fall back to ASCII: the page disables the checkbox for an incapable machine, but a client
 * that ignored that is told so instead of being given a mode it did not ask for. Which mode actually
 * ran is observable on the stream as {@code SdUploadProgressed.binary}. <strong>{@code trim} on that
 * body asks for comments and blank lines to be dropped</strong> (#146) - a question only a binary
 * transfer has to answer, since the ASCII write loop strips on every transfer and always has, so
 * this is the byte-exact path being asked to behave the same way. It defaults to {@code false} when
 * omitted, keeping a binary transfer byte-exact, and nothing refuses it: there is no capability
 * behind it and no second mode to fall back to. What actually happened is
 * {@code SdUploadProgressed.trimmed}, which an ASCII transfer reports {@code true} as a fact rather
 * than as a choice. {@code /sd/upload/cancel} is not a
 * Reactive Streams cancel: the content stops but {@code M29} still goes out, closing a short but
 * valid file; it answers 200 whether or not anything was running, and its only refusal is 404.
 *
 * <p><strong>{@code /sd/pause}, {@code /sd/resume} and {@code /sd/stop}</strong> (#147) act on
 * whatever the card is already printing, so none of them takes a body. {@code /sd/resume} sends
 * {@code M24} - the same command {@code /sd/print} ends with, which the firmware reads as a resume
 * once a file is selected ({@link PrintFile}'s javadoc carries the capture) - and {@code /sd/stop}
 * sends {@code M524} alone, with no cooldown behind it; see {@link StopSdPrint} for why. None of the
 * three is gated or refused, and that is also the limit of what they report back: Marlin's
 * {@code SD printing byte} answer to {@code M27} does not distinguish a paused print from a running
 * one, so a page cannot tell the two apart and must not pretend to.
 *
 * <p><strong>{@code /emergency-stop} is the second route here that is not a {@link PrinterCommand}</strong>
 * (#147), and for the opposite reason to {@code /terminal} below: {@code M112} has to reach the wire
 * ahead of everything already queued, including an {@code M28} transfer holding it exclusively, which
 * {@code PrinterControl.send} cannot promise for a translated command. It is not the escape hatch
 * {@link PrinterCommand} rules out - it is a named intent with no payload whose only unusual property
 * is its priority.
 *
 * <p><strong>{@code /terminal} is the one endpoint that takes G-code text</strong> (#135), and it is
 * a narrow exception rather than an escape hatch: everything with a shape keeps its own endpoint and
 * its own payload record, and a control that posted to {@code /terminal} to do what a named command
 * should do would be a defect. See {@link PrinterCommand} and §6.3 of
 * {@code doc/specs/INTEGRATION_TESTS_spec.md}. It is at least {@code OPERATOR}, like every other
 * {@code POST} here; its companion {@code /terminal/stream} is readable by a {@code VIEWER}, like
 * every other {@code GET} - so a viewer may watch the console and may not type into it, which
 * {@code FarmSecurityTest} asserts rather than assumes.
 *
 * <p>Both streams are wrapped by {@link SseHeartbeat} inside the found-or-404 decision, so an unknown
 * machine is still 404 before a byte is written and a known one still opens with its snapshot.
 */
@RestController
@RequestMapping("/api-printer/{id}")
@RequiredArgsConstructor
public class PrinterController {

    private final PrinterControl printers;
    private final SseHeartbeat heartbeat;

    // A known machine that has reported nothing is 200 with an empty body, as it always was.
    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ResponseEntity<HeaterReading>> getState(@PathVariable UUID id) {
        return Outcomes.found(printers.state(id), reading -> reading
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.ok().build()));
    }

    @GetMapping(value = "/connection", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ResponseEntity<ConnectionStatus>> getConnection(@PathVariable UUID id) {
        return Outcomes.found(printers.connection(id), ResponseEntity::ok);
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Mono<ResponseEntity<Flux<ServerSentEvent<EventMessage>>>> getUpdates(@PathVariable UUID id) {
        return Outcomes.stream(Mono.from(printers.updates(id)).map(heartbeat::beat));
    }

    @PostMapping("/set-temp")
    public Mono<ResponseEntity<?>> setTemp(@PathVariable UUID id,
                                           @RequestBody Mono<SetHotendTarget> command) {
        return send(id, command);
    }

    @PostMapping("/set-bed-temp")
    public Mono<ResponseEntity<?>> setBedTemp(@PathVariable UUID id,
                                              @RequestBody Mono<SetBedTarget> command) {
        return send(id, command);
    }

    @PostMapping("/auto-report-temp")
    public Mono<ResponseEntity<?>> autoReportTemp(@PathVariable UUID id,
                                                  @RequestBody Mono<SetTemperatureAutoReport> command) {
        return send(id, command);
    }

    @PostMapping("/report-temp")
    public Mono<ResponseEntity<?>> reportTemp(@PathVariable UUID id) {
        return send(id, new RequestTemperatureReport(null));
    }

    // G28: naming no axis homes everything, Marlin's own default.
    @PostMapping("/home")
    public Mono<ResponseEntity<?>> home(@PathVariable UUID id,
                                        @RequestBody Mono<HomeAxes> command) {
        return send(id, command);
    }

    // A relative move reaches the machine as G91, the move, G90 - sent as one unit (see MoveAxes)
    // so nothing can land between them and be read in the wrong mode.
    @PostMapping("/move")
    public Mono<ResponseEntity<?>> move(@PathVariable UUID id,
                                        @RequestBody Mono<MoveAxes> command) {
        return send(id, command);
    }

    // One corner of the manual levelling wizard (#175): hop, travel, descend, as one request so
    // nothing can interleave a descend between the hop and the travel - see MoveToBedCorner.
    @PostMapping("/bed-corner")
    public Mono<ResponseEntity<?>> moveToBedCorner(@PathVariable UUID id,
                                                   @RequestBody Mono<MoveToBedCorner> command) {
        return send(id, command);
    }

    // G29, bare - the configured probing pass of whichever leveling build the machine has (see
    // LevelBed). 200 means accepted, not finished: a pass holds the command queue for as long as the
    // probe takes, answering echo:busy: processing throughout, so the browser watches the connection
    // go BUSY and back. A 409 on a machine without Cap:Z_PROBE and Cap:AUTOLEVEL, or one that is
    // busy, printing or autotuning. Nothing is stored; /store-settings is the M500.
    @PostMapping("/bed-leveling")
    public Mono<ResponseEntity<?>> levelBed(@PathVariable UUID id,
                                            @RequestBody Mono<LevelBed> command) {
        return send(id, command);
    }

    // M420 V1 - the mesh the firmware holds, printed; it arrives on /stream as one BedMeshReport,
    // as G29's own printout does. A read: no S, Z or L word can ride on it - see ReadBedMesh.
    @PostMapping("/bed-leveling/mesh")
    public Mono<ResponseEntity<?>> readBedMesh(@PathVariable UUID id,
                                               @RequestBody Mono<ReadBedMesh> command) {
        return send(id, command);
    }

    // M303 (#178). One POST is one M303 and nothing else - nothing preheats, polls or reads settings
    // alongside it. 200 means the run was accepted, not that it finished: it takes 59 s for three
    // cycles on the simulator and minutes per cycle on real hardware, blocking the send window
    // throughout, and everything it has to say arrives on /stream as PidTuneStarted, a PidTuneCycle
    // per cycle, a converging PidTuneResult and then PidTuneFinished or PidTuneFailed. There is no
    // cancel endpoint and there must not be one: M108 and M104 S0 were each written into a live run
    // and neither aborted it (both were queued and answered after it ended), so /emergency-stop is
    // the only way out and it halts the whole machine.
    @PostMapping("/pid/autotune")
    public Mono<ResponseEntity<?>> startPidAutotune(@PathVariable UUID id,
                                                    @RequestBody Mono<StartPidAutotune> command) {
        return send(id, command);
    }

    // M301 then M500 (#178), as one list so nothing lands between the write and the save - see
    // ApplyPidConstants. A measurement is not a change: a completed autotune stores nothing, so this
    // is the operator's explicit second action and the only thing that makes a tuned loop take
    // effect. Refused by the aggregate when no finished run is waiting, or when its result has
    // already been written; the browser's disabled button is advice, not the gate.
    @PostMapping("/pid/apply")
    public Mono<ResponseEntity<?>> applyPidConstants(@PathVariable UUID id,
                                                     @RequestBody Mono<ApplyPidConstants> command) {
        return send(id, command);
    }

    // Marlin's 0..255 scale; zero is sent as M107, not M106 S0.
    @PostMapping("/fan")
    public Mono<ResponseEntity<?>> fan(@PathVariable UUID id,
                                       @RequestBody Mono<SetFanSpeed> command) {
        return send(id, command);
    }

    // A POST with a body, not a link a stray GET could trigger - this write outlives the connection.
    @PostMapping("/store-settings")
    public Mono<ResponseEntity<?>> storeSettings(@PathVariable UUID id,
                                                 @RequestBody Mono<StoreSettings> command) {
        return send(id, command);
    }

    // M503's dump arrives as one SettingsReport, kept by the aggregate so a tab opened late still
    // gets the report rather than an empty table.
    @PostMapping("/settings/read")
    public Mono<ResponseEntity<?>> readSettings(@PathVariable UUID id) {
        return send(id, new ReadSettings());
    }

    // M119. Answers as one EndstopReport; a tab opened late still gets the last-known report from
    // the aggregate's kept run, same as /settings/read. Nothing gates it - no capability names it
    // and no refusal of it has been measured.
    @PostMapping("/endstops/read")
    public Mono<ResponseEntity<?>> readEndstops(@PathVariable UUID id) {
        return send(id, new ReadEndstops());
    }

    @PostMapping("/settings/revert")
    public Mono<ResponseEntity<?>> revertSettings(@PathVariable UUID id) {
        return send(id, new RevertSettings());
    }

    @PostMapping("/settings/defaults")
    public Mono<ResponseEntity<?>> resetSettingsToDefaults(@PathVariable UUID id) {
        return send(id, new ResetSettingsToDefaults());
    }

    // The verdict arrives on the stream as an EepromReport carrying the firmware's words verbatim.
    @PostMapping("/settings/validate")
    public Mono<ResponseEntity<?>> validateSettings(@PathVariable UUID id) {
        return send(id, new ValidateSettings());
    }

    // M92, steps per millimetre: live memory only, so an operator can try a value and print before
    // committing it with /store-settings. A null axis is left alone - it is not the same as zero.
    @PostMapping("/settings/steps-per-unit")
    public Mono<ResponseEntity<?>> setStepsPerUnit(@PathVariable UUID id,
                                                   @RequestBody Mono<SetStepsPerUnit> command) {
        return send(id, command);
    }

    // M203, mm/second - not the same unit as a move's F, which is mm/minute.
    @PostMapping("/settings/max-feedrate")
    public Mono<ResponseEntity<?>> setMaxFeedrates(@PathVariable UUID id,
                                                   @RequestBody Mono<SetMaxFeedrates> command) {
        return send(id, command);
    }

    // M201, mm/s^2 - the hardware ceiling; Marlin applies the lower of this and /settings/acceleration.
    @PostMapping("/settings/max-acceleration")
    public Mono<ResponseEntity<?>> setMaxAccelerations(@PathVariable UUID id,
                                                       @RequestBody Mono<SetMaxAccelerations> command) {
        return send(id, command);
    }

    // M204 P R T - clamped by /settings/max-acceleration, so a value above that ceiling changes nothing.
    @PostMapping("/settings/acceleration")
    public Mono<ResponseEntity<?>> setAccelerations(@PathVariable UUID id,
                                                    @RequestBody Mono<SetAccelerations> command) {
        return send(id, command);
    }

    // M205 B S T J - the jerk words it also carries are deliberately not exposed: a build using
    // junction deviation ignores them while appearing to accept them.
    @PostMapping("/settings/advanced")
    public Mono<ResponseEntity<?>> setAdvancedMotion(@PathVariable UUID id,
                                                     @RequestBody Mono<SetAdvancedMotion> command) {
        return send(id, command);
    }

    // M206 X Y Z, added to every position after homing - a null axis is left alone, not zeroed.
    @PostMapping("/settings/home-offset")
    public Mono<ResponseEntity<?>> setHomeOffset(@PathVariable UUID id,
                                                 @RequestBody Mono<SetHomeOffset> command) {
        return send(id, command);
    }

    // M114's answer arrives on the stream as PositionReported, not from this call.
    @PostMapping("/position")
    public Mono<ResponseEntity<?>> position(@PathVariable UUID id) {
        return send(id, new RequestPosition());
    }

    // M21 is also the only way to tell whether a card is present: success shows up as SdCardOk on
    // the stream (the machine's own "echo:SD card ok"), anything else reads as no card.
    @PostMapping("/sd/mount")
    public Mono<ResponseEntity<?>> mountCard(@PathVariable UUID id) {
        return send(id, new MountCard());
    }

    @PostMapping("/sd/release")
    public Mono<ResponseEntity<?>> releaseCard(@PathVariable UUID id) {
        return send(id, new ReleaseCard());
    }

    // M20's listing arrives on the stream as one SdFileList, assembled from the several lines the
    // firmware writes.
    @PostMapping("/sd/list")
    public Mono<ResponseEntity<?>> listFiles(@PathVariable UUID id) {
        return send(id, new ListFiles());
    }

    @PostMapping("/sd/delete")
    public Mono<ResponseEntity<?>> deleteFile(@PathVariable UUID id,
                                              @RequestBody Mono<DeleteFile> command) {
        return send(id, command);
    }

    @PostMapping("/sd/print")
    public Mono<ResponseEntity<?>> printFile(@PathVariable UUID id,
                                             @RequestBody Mono<PrintFile> command) {
        return send(id, command);
    }

    // The three that act on whatever is already printing, so none takes a body. M24 here is a
    // resume, which is the same command /sd/print ends with - see ResumeSdPrint.
    @PostMapping("/sd/pause")
    public Mono<ResponseEntity<?>> pauseSdPrint(@PathVariable UUID id) {
        return send(id, new PauseSdPrint());
    }

    @PostMapping("/sd/resume")
    public Mono<ResponseEntity<?>> resumeSdPrint(@PathVariable UUID id) {
        return send(id, new ResumeSdPrint());
    }

    @PostMapping("/sd/stop")
    public Mono<ResponseEntity<?>> stopSdPrint(@PathVariable UUID id) {
        return send(id, new StopSdPrint());
    }

    // Progress and completion both arrive on the stream as SdUploadProgressed; the bytes themselves
    // are posted to /api-files first and only named here (see UploadToCard).
    @PostMapping("/sd/upload")
    public Mono<ResponseEntity<?>> uploadToCard(@PathVariable UUID id,
                                                @RequestBody Mono<UploadToCard> command) {
        return command.flatMap(c -> Mono.from(
                        printers.uploadToCard(id, c.fileId(), c.binary(), c.trim(), c.preheat())))
                .map(Outcomes::of);
    }

    @PostMapping("/sd/upload/cancel")
    public Mono<ResponseEntity<?>> cancelCardUpload(@PathVariable UUID id) {
        return Mono.from(printers.cancelCardUpload(id)).map(Outcomes::of);
    }

    @PostMapping("/connect")
    public Mono<ResponseEntity<?>> connect(@PathVariable UUID id, @RequestBody Mono<ConnectCmd> cmd) {
        return cmd.flatMap(c -> Mono.from(printers.connect(id, c))).map(Outcomes::of);
    }

    // Not a PrinterCommand, and deliberately so: M112 has to go out ahead of everything already
    // queued, including an SD transfer holding the wire, which is the one thing send() cannot
    // promise - so this is PrinterControl's own call rather than a record with a toMarlin().
    @PostMapping("/emergency-stop")
    public Mono<ResponseEntity<?>> emergencyStop(@PathVariable UUID id) {
        return Mono.from(printers.emergencyStop(id)).map(Outcomes::of);
    }

    // The Terminal tab's typed line (#135) - the one body on this surface that is G-code rather than
    // a description of an intent, and so the one that is not a PrinterCommand. Every gate it passes
    // is in core, and all three of its refusals come back through Outcomes: 404 for a machine the
    // farm does not hold, 400 for a line that must never reach a wire, 409 for no link.
    @PostMapping("/terminal")
    public Mono<ResponseEntity<?>> sendLine(@PathVariable UUID id,
                                            @RequestBody Mono<SendRawLine> command) {
        return command.flatMap(c -> Mono.from(printers.sendRaw(id, c.line())))
                .map(Outcomes::of);
    }

    // A second long-lived stream per machine, deliberately separate from /stream: raw wire lines in
    // both directions, which are high-volume, are fanned out to no dashboard, and include the lines
    // no decoder claimed and the acknowledgements the monitor stream withholds as flow control.
    // Unlike /stream it replays a bounded scrollback, because a console's content is its scrollback.
    @GetMapping(value = "/terminal/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Mono<ResponseEntity<Flux<ServerSentEvent<EventMessage>>>> terminal(@PathVariable UUID id) {
        return Outcomes.stream(Mono.from(printers.traffic(id)).map(heartbeat::beat));
    }

    private Mono<ResponseEntity<?>> send(UUID id, Mono<? extends PrinterCommand> command) {
        return command.flatMap(c -> send(id, c));
    }

    // The only place a request body becomes G-code; PrinterControl.send takes the resulting list
    // as a unit, which is what lets MoveAxes#toMarlin() answer with G91/move/G90 safely.
    private Mono<ResponseEntity<?>> send(UUID id, PrinterCommand command) {
        return Mono.from(printers.send(id, command.toMarlin())).map(Outcomes::of);
    }
}
