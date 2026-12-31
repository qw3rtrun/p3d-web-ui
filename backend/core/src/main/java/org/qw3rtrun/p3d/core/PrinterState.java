package org.qw3rtrun.p3d.core;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.qw3rtrun.p3d.api.control.ControlOutcome;
import org.qw3rtrun.p3d.api.control.ControlOutcome.Refusal;
import org.qw3rtrun.p3d.api.model.ConnectionStatus;
import org.qw3rtrun.p3d.api.model.MachineConnectionState;
import org.qw3rtrun.p3d.api.model.MachineProfile;
import org.qw3rtrun.p3d.api.model.MachineSpec;
import org.qw3rtrun.p3d.api.msg.BlockAcknowledged;
import org.qw3rtrun.p3d.api.msg.BlocksAbandoned;
import org.qw3rtrun.p3d.api.msg.ConnectCmd;
import org.qw3rtrun.p3d.api.msg.ConnectionStateChanged;
import org.qw3rtrun.p3d.api.msg.SessionStarted;
import org.qw3rtrun.p3d.g.marlin.command.AbortSDPrint;
import org.qw3rtrun.p3d.g.marlin.command.AbsolutePositioning;
import org.qw3rtrun.p3d.g.marlin.command.AutoHome;
import org.qw3rtrun.p3d.g.marlin.command.BedLeveling;
import org.qw3rtrun.p3d.g.marlin.command.DeleteSDFile;
import org.qw3rtrun.p3d.g.marlin.command.EndstopStates;
import org.qw3rtrun.p3d.g.marlin.command.FactoryReset;
import org.qw3rtrun.p3d.g.marlin.command.FanOff;
import org.qw3rtrun.p3d.g.marlin.command.FullShutdown;
import org.qw3rtrun.p3d.g.marlin.command.GetCurrentPosition;
import org.qw3rtrun.p3d.g.marlin.command.InitSDCard;
import org.qw3rtrun.p3d.g.marlin.command.LinearMoveG1;
import org.qw3rtrun.p3d.g.marlin.command.ListSDCard;
import org.qw3rtrun.p3d.g.marlin.command.PIDAutotune;
import org.qw3rtrun.p3d.g.marlin.command.PauseSDPrint;
import org.qw3rtrun.p3d.g.marlin.command.PositionAutoReport;
import org.qw3rtrun.p3d.g.marlin.command.PrintTravelMoveLimits;
import org.qw3rtrun.p3d.g.marlin.command.RelativePositioning;
import org.qw3rtrun.p3d.g.marlin.command.ReleaseSDCard;
import org.qw3rtrun.p3d.g.marlin.command.ReportHotendTemperature;
import org.qw3rtrun.p3d.g.marlin.command.ReportSDPrintStatus;
import org.qw3rtrun.p3d.g.marlin.command.ReportSettings;
import org.qw3rtrun.p3d.g.marlin.command.RestoreSettings;
import org.qw3rtrun.p3d.g.marlin.command.SaveSettings;
import org.qw3rtrun.p3d.g.marlin.command.SelectSDFile;
import org.qw3rtrun.p3d.g.marlin.command.SetAdvancedSettings;
import org.qw3rtrun.p3d.g.marlin.command.SetAxisStepsPerUnit;
import org.qw3rtrun.p3d.g.marlin.command.SetBedTemperature;
import org.qw3rtrun.p3d.g.marlin.command.SetFanSpeed;
import org.qw3rtrun.p3d.g.marlin.command.SetGetLineNumber;
import org.qw3rtrun.p3d.g.marlin.command.SetHomeOffsets;
import org.qw3rtrun.p3d.g.marlin.command.SetHotendPID;
import org.qw3rtrun.p3d.g.marlin.command.SetHotendTemperature;
import org.qw3rtrun.p3d.g.marlin.command.SetMaxFeedrate;
import org.qw3rtrun.p3d.g.marlin.command.SetPosition;
import org.qw3rtrun.p3d.g.marlin.command.SetStartingAcceleration;
import org.qw3rtrun.p3d.g.marlin.command.StartOrResumeSDPrint;
import org.qw3rtrun.p3d.g.marlin.command.StartSDWrite;
import org.qw3rtrun.p3d.g.marlin.command.StopSDWrite;
import org.qw3rtrun.p3d.g.marlin.command.TemperatureAutoReport;
import org.qw3rtrun.p3d.g.marlin.command.ValidateEEPROMContents;
import org.qw3rtrun.p3d.g.marlin.event.BedMeshReport;
import org.qw3rtrun.p3d.g.marlin.event.CapabilitiesReport;
import org.qw3rtrun.p3d.g.marlin.event.CapabilityRs;
import org.qw3rtrun.p3d.g.marlin.event.EepromReport;
import org.qw3rtrun.p3d.g.marlin.event.EndstopRs;
import org.qw3rtrun.p3d.g.marlin.event.FirmwareInfoRs;
import org.qw3rtrun.p3d.g.marlin.event.HeaterReading;
import org.qw3rtrun.p3d.g.marlin.event.PidTuneRs;
import org.qw3rtrun.p3d.g.marlin.event.PositionRs;
import org.qw3rtrun.p3d.g.marlin.event.SdCardRs;
import org.qw3rtrun.p3d.g.marlin.event.SdPrinting;
import org.qw3rtrun.p3d.g.marlin.event.SettingsRs;
import org.qw3rtrun.p3d.g.marlin.event.TemperatureRs;
import org.qw3rtrun.p3d.g.marlin.event.UnknownCommand;
import org.qw3rtrun.p3d.g.protocol.BusyRs;
import org.qw3rtrun.p3d.g.protocol.ErrorRs;
import org.qw3rtrun.p3d.g.protocol.GRq;
import org.qw3rtrun.p3d.terminal.GSender;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * The printer aggregate: one machine's connection, firmware/capability profile, declared spec,
 * EEPROM settings, SD card state, endstops, PID autotune, last temperature and the auto-reports this
 * session started, plus the dispatch that routes every command and reply through it. One instance per
 * printer, holding no scheduler of its own.
 *
 * <h3>The conversation it opens and closes</h3>
 * {@link #onOnline} sends the two blocks that need no permission ({@code M115}, {@code M155 S1}) and
 * {@link #on(CapabilitiesReport)} sends the rest, deciding the whole {@code M115} answer at once -
 * so the handshake's tail is a property of the machine rather than a constant, with no "is the
 * handshake over yet" state anywhere. It runs once per session, not once per answer: a later
 * {@code M115} in the same, already-established session (typically a manual one from the Terminal
 * tab, #135) is still republished but does not re-send the tail; {@link #onOnline} is what resets
 * the session, so a genuine reconnect runs it again (#154). {@link #quiesce()} is the other end of
 * it, and is deliberately separate from the disconnect intent; both are documented where they are
 * declared (#127).
 *
 * <h3>Threading: every mutator is this machine's thread, and the exceptions are reads</h3>
 * Every method that <em>changes</em> anything here is reached only from that printer's own
 * {@code p3d-printer-<uuid>} thread, because {@link PrinterReactor} routes all of them through its
 * executor (#80 - before it, {@code handle(ConnectCmd)} ran on an HTTP thread and {@link #declared}
 * on the {@code boundedElastic} worker serving a {@code PUT}, so this paragraph was half true and
 * nothing said which half). So {@link #spec} and {@link #g} are plain fields, and
 * {@code connect()}'s "is an attempt already in flight" is serialised rather than merely visible.
 * Four things are still read off another thread and each is published behind one {@code volatile}
 * reference, never read-modify-written off this thread: {@link #blocksInFlight} (a progress poll),
 * {@code hostFeed} (the job this host is streaming, read by {@link #busyWith()} - #227),
 * {@link ConnectionLifecycle}'s transition fields ({@code PrinterReactor.linked()} and
 * {@code busyWith()}), and the one immutable value apiece in the six controls that
 * {@link #snapshot()} reads, which a subscriber attaching does on its own thread -
 * {@link PidAutotuneControl} is read off this thread twice over, by {@code snapshot()} and by
 * {@code PrinterReactor.autotuning()}, and {@link SdCardControl} three times, by {@code snapshot()},
 * by {@link #busyWith()} and by {@code PrinterReactor.printingFromCard()} (#201) - the last two
 * through {@link #isSdPrinting()}. {@link AutoReportControl} is the seventh control and is
 * <em>not</em> one of them: nothing reads it off this thread, so it is a plain field - see its own
 * javadoc.
 *
 * <h3>Profile vs spec</h3>
 * {@link #profile} is what the machine <em>reported</em> (seeded from a {@link MachineProfile},
 * replaced wholesale by each firmware report); {@link #spec} is what a person <em>declared</em>
 * ({@link #declared}, the only thing that changes it). The two are never merged - a firmware
 * reconnect must not erase an override - and resolved only where a caller needs one answer
 * ({@link #extruderCount()}).
 *
 * <h3>Dispatch: a switch, not reflection</h3>
 * {@link #onEvent} and {@link #onCommand} replaced a reflective invoker that resolved a handler by
 * walking the message's supertype graph: renaming a handler below silently unregistered it, with no
 * symptom beyond a {@code No invoker for} at WARN - which is how a real regression (a temperature
 * that simply stopped moving) once reached production. Neither switch is exhaustive in the
 * compiler's sense ({@code GRq} has 295 implementations, and a reply may be any {@code :gcode} type
 * or one of the farm's own events) but every arm is still type-checked, so a renamed or removed
 * handler now fails the build instead.
 *
 * <h3>Both directions default to "pass it on", never "drop it"</h3>
 * An unnamed reply is republished ({@link #republish}) and an unnamed command is sent as given
 * ({@link #passThrough}). Both used to default to a silently dropped, WARN-logged no-op, and that
 * shipped three complete features dead: a position report, then both halves of the Storage tab,
 * each tested and returning 200 with nothing reaching the machine. What this trades away: a command
 * that needed a decision and has no handler is now sent raw rather than dropped.
 *
 * <h3>Every reply moves the connection lifecycle, except two that say something more specific</h3>
 * {@link BusyRs} and {@link ErrorRs} drive their own transition; every other reply calls
 * {@link #heard()}, which is what clears a recoverable {@code ERROR} and leaves {@code BUSY}. This
 * used to fire on any traffic at all, and a live run showed why that is wrong: a previous session's
 * {@code M155 S1} auto-reports and a backlog queued while nothing was listening both arrive at a
 * host whose outbound half is dead - so {@code ONLINE -> IDLE} now waits specifically for
 * {@link #on(BlockAcknowledged)}, the one reply that proves this session's own output is received.
 *
 * <h3>A command with no link is refused outright</h3>
 * Used to be a {@code NullPointerException} ({@link GSender} is held only while linked), surfacing
 * as a 500 that pointed at this aggregate rather than at the unreachable machine.
 *
 * <h3>Every decision is a value the request is answered with</h3>
 * {@link #onCommand} returns a {@link ControlOutcome} and every handler returns its own (#226): a
 * refusal used to stop at the WARN {@code refuse} still logs, so the endpoint answered 200 for a
 * {@code G29} on a machine with no probe. {@code WRONG_STATE} is the machine (no link, no probe,
 * busy, nothing measured); {@code MALFORMED} is the command (no target, a hotend it lacks, a command
 * this route does not carry - the same four {@code PrinterControlService} refuses on the console).
 */
@Slf4j
public class PrinterState implements PrinterAggregate {

    @Getter
    private final UUID id;

    private final ProfileControl profile;

    private final TemperatureControl temperature = new TemperatureControl();

    private final SdCardControl card = new SdCardControl();

    private final EEPROMSettingsControl settings = new EEPROMSettingsControl();

    private final EndstopsControl endstops = new EndstopsControl();
    private final BedMeshControl mesh = new BedMeshControl();

    private final PidAutotuneControl pid = new PidAutotuneControl();

    private final AutoReportControl autoReports = new AutoReportControl();

    // confined to this machine's aggregate thread, like handshakeTailStarted below. One command
    // wide and no wider: #178's apply is an M301 and an M500 in one list, so a refused M301 would
    // otherwise leave its own M500 to store whatever happens to be live. onCommand reads and clears
    // it per command, and the whole list is one task on this thread - so the M500 behind a refused
    // M301 is the next command there can be, and anything else clears the carry unused.
    private boolean applyRefused;

    // confined to this machine's aggregate thread, like every other mutator (#80). Reset in
    // onOnline alongside the controls' own sessionStarted(), so a genuine reconnect runs the tail
    // again; set the moment startReportsFor is about to run, in on(CapabilitiesReport). The gate is
    // purely "has this session's tail already fired" - never "did the answer contain anything new" -
    // see on(CapabilitiesReport)'s javadoc (#154).
    private boolean handshakeTailStarted;

    // how many sessions have started and how many abandonments have crossed, ever - witnesses, not
    // state: JobFeeder compares them across a gap in its watch of updates() (#241), since neither
    // fact is in snapshot(). Confined to this machine's thread, where both are written before the
    // event they count is emitted, and where JobFeeder reads them (an updates() element, which
    // publishOn(executor) delivers there).
    private long sessionsStarted;
    private long abandonments;

    // the job this host is streaming here, or null (#227). Written only by onHostFeed on this
    // machine's thread; volatile because busyWith() is read off it, like the controls' values.
    // Deliberately not reset by onOnline: a link drop ends the feed through JobFeeder's own
    // watcher, which sends the End, and the feeder is the one owner of when a feed is live.
    private volatile HostFeed.Begin hostFeed;

    private final ConnectionLifecycle connection;

    // confined to this machine's aggregate thread: PrinterReactor.declared queues the edit there
    // rather than applying it on the roster's worker (#80). It was volatile for a day, which was
    // a patch over that - the only edge the field had, bought on the way past while investigating
    // #93 and admitted at the time not to be its cause (it moved the measured failure rate not at
    // all, because the write was visible and simply had the wrong value). #93 itself was an
    // announcement undoing an edit 1.5 ms after it and a command refused and never retried, which
    // is MSpecDeclaredEvent's KDoc and is not a threading problem at all.
    @Getter
    private MachineSpec spec;

    public PrinterState(UUID id) {
        this(id, MachineProfile.unknown(), MachineSpec.undeclared());
    }

    public PrinterState(UUID id, MachineProfile seed) {
        this(id, seed, MachineSpec.undeclared());
    }

    public PrinterState(UUID id, MachineProfile seed, MachineSpec declared) {
        this(id, seed, declared, new ConnectionLifecycle());
    }

    public PrinterState(UUID id, MachineProfile seed, MachineSpec declared, ConnectionLifecycle connection) {
        this.id = id;
        this.profile = new ProfileControl(seed);
        this.spec = declared == null ? MachineSpec.undeclared() : declared;
        this.connection = connection;
    }

    /** What this machine reported about itself, never null. */
    public MachineProfile getProfile() {
        return profile.get();
    }

    /**
     * A snapshot of the send window: blocks taken and not yet acknowledged - see plan item C4.
     *
     * <p>The one field here deliberately left {@code volatile} rather than confined (#80): it is
     * written only by {@link #on(BlockAcknowledged)} on this machine's thread and read by a
     * progress timer on another, so it is a value the aggregate <em>publishes</em> rather than a
     * question asked of it. Routing the read through the executor would put a progress poll behind
     * every reply queued ahead of it, for a number that is a snapshot either way.
     */
    @Getter
    private volatile int blocksInFlight;

    /** Records an edit - the only way {@link #spec} changes; never touches the profile. */
    public void declared(MachineSpec declared) {
        this.spec = declared == null ? MachineSpec.undeclared() : declared;
    }

    /** How many tools to believe this machine has - see {@link MachineSpec#extruderCountOr}. */
    public int extruderCount() {
        return spec.extruderCountOr(profile.get());
    }

    /** Where the machine's connection is, as a value a caller can be handed. */
    public ConnectionStatus getConnection() {
        return connection.status();
    }

    /**
     * Whether the last {@code M27} answer, or the print's own start, said a card print is running -
     * {@code SD printing byte}, which Marlin answers for a paused print too. Read off
     * {@link SdCardControl}'s one volatile value, so it is safe from the caller's thread.
     */
    public boolean isSdPrinting() {
        return card.state().printing() instanceof SdPrinting;
    }

    /** Whether an {@code M303} is outstanding on this machine - see {@link PidAutotuneControl}. */
    public boolean isAutotuning() {
        return pid.running() != null;
    }

    /**
     * What this machine is in the middle of that an operation holding the wire must not interrupt,
     * or null when it is free for one - a card print (running or paused), firmware that said
     * {@code busy:} and has not stopped saying so, or a session the firmware has not acknowledged a
     * single block of ({@code ONLINE}), where a transfer could hold the wire without ever reaching
     * it.
     *
     * <p>A job this host is streaming comes first (#227): the firmware rarely says {@code busy:}
     * while a print streams, so without it a {@code G29} or an {@code M303} could start mid-print.
     *
     * <p>Asked for the same reason by three callers and deliberately not three questions:
     * {@code SdUploader} in front of a card write, {@link #handle(PIDAutotune)} in front of a run
     * that blocks the send window for 59 s at three cycles and minutes per cycle on real hardware,
     * and {@link #handle(BedLeveling)}.
     * Volatile reads throughout, so {@code PrinterReactor.busyWith()} can answer it from the caller's
     * thread.
     */
    public String busyWith() {
        var printing = hostPrint();
        if (printing != null) {
            return printing;
        }
        if (isSdPrinting()) {
            return "it is printing from its card";
        }
        var state = connection.state();
        if (state == MachineConnectionState.BUSY) {
            return "its firmware reports it is busy";
        }
        if (state == MachineConnectionState.ONLINE) {
            return "it has not acknowledged anything this session yet";
        }
        return null;
    }

    /** Why this machine is printing a job from this host, or null when no feed is live. */
    private String hostPrint() {
        var feed = hostFeed;
        return feed == null ? null
                : "job " + feed.jobId() + " (" + feed.fileName() + ") is printing on it from this host";
    }

    /** What {@link JobFeeder} says about a feed - see {@link HostFeed}. Always accepted. */
    public ControlOutcome onHostFeed(HostFeed change) {
        return switch (change) {
            case HostFeed.Begin c -> handle(c);
            case HostFeed.End c -> handle(c);
        };
    }

    public ControlOutcome handle(HostFeed.Begin begin) {
        log.info("{} is feeding job {} ({})", id, begin.jobId(), begin.fileName());
        hostFeed = begin;
        return ControlOutcome.accepted(id);
    }

    public ControlOutcome handle(HostFeed.End end) {
        var feed = hostFeed;
        if (feed != null && feed.jobId().equals(end.jobId())) {
            log.info("{} is no longer feeding job {}", id, end.jobId());
            hostFeed = null;
        }
        return ControlOutcome.accepted(id);
    }

    /**
     * Refuses a command that would move the head, or change how the print's own blocks are read,
     * under a job this host is streaming; null when no feed is live. The feed's own blocks go out
     * through {@code PrinterReactor.feed} and never cross {@link #onCommand}, and
     * {@link #handle(CoolDown)} sends its retract through {@link #passThrough} rather than
     * {@link #handle(LinearMoveG1)}, so this gate stops neither the print nor its end.
     */
    private ControlOutcome refusedMidPrint(GRq<?> command, String why) {
        var printing = hostPrint();
        return printing == null ? null : refuse(command, Refusal.WRONG_STATE, why + ", and " + printing);
    }

    /**
     * What a cancelled or failed print leaves behind (#236): fan off, every hotend
     * {@link #extruderCount()} says this machine has to 0 (cooling a tool it lacks is
     * {@code echo:M104 Invalid extruder 1}, measured), the bed to 0, then a 2 mm retract as
     * {@code G92 E0} and {@code G1 E-2}. Never {@code M83}: the host cannot know which E mode the
     * print was in, since its blocks never cross this aggregate, and {@code CoolDownProbe} measured
     * the G92 retract as 2 mm from either mode and a change to neither, where the old {@code M83}
     * left E relative for whatever ran next and a {@code G91}/{@code G90} pair would clear an
     * {@code M83} print just the same. The {@code G1} goes out through {@link #passThrough}, not
     * {@link #handle(LinearMoveG1)}, so {@link #refusedMidPrint} never refuses the feeder's own end
     * of a print. Does not home, park or disable the steppers - each needs a machine fact the farm
     * does not have. Records nothing: no target, fan or E mode is held here, and the machine's own
     * {@code M155} reports bring the targets back through {@link #on(TemperatureRs)}.
     */
    public ControlOutcome handle(CoolDown coolDown) {
        if (!connection.linked() || g == null) {
            log.warn("{} is {}, so job {}'s cool-down was not sent", id, connection.state(), coolDown.jobId());
            return ControlOutcome.wrongState(id, "printer " + id + " is " + connection.state()
                    + ", so the cool-down after job " + coolDown.jobId() + " was not sent");
        }
        log.info("{} cools down after job {}", id, coolDown.jobId());
        var outcomes = new ArrayList<ControlOutcome>();
        outcomes.add(handle(new FanOff(null)));
        for (int tool = 0; tool < extruderCount(); tool++) {
            outcomes.add(setHotend(new SetHotendTemperature(null, BigDecimal.ZERO, null, null, tool), g));
        }
        outcomes.add(setBed(new SetBedTemperature(null, BigDecimal.ZERO), g));
        outcomes.add(passThrough(new SetPosition(null, null, null, null, null, null, null, null, null,
                BigDecimal.ZERO)));
        outcomes.add(passThrough(new LinearMoveG1(null, null, null, null, null, null, null, null, null,
                new BigDecimal("-2"), new BigDecimal("2400"), null)));
        return outcomes.stream().filter(ControlOutcome.Refused.class::isInstance).findFirst()
                .orElse(ControlOutcome.accepted(id));
    }

    /**
     * The preheat a card transfer leads with: the same decision {@link #handle(SetHotendTemperature)}
     * and {@link #handle(SetBedTemperature)} make, for tool 0, written to {@code into} - the
     * transfer's own source - and never to this session's queue, which would order nothing against
     * the exclusive {@code M28} (see {@link SdUploader}). No link check: the transfer's own offer
     * answers a dead session. {@code M104}/{@code M140} only, never the waiting forms.
     */
    public ControlOutcome handle(CardPreheat preheat, GSender into) {
        var hotend = setHotend(new SetHotendTemperature(null, preheat.preheat().hotend(), null, null, 0), into);
        var bed = setBed(new SetBedTemperature(null, preheat.preheat().bed()), into);
        return hotend instanceof ControlOutcome.Refused ? hotend : bed;
    }

    /** The current connection state as the event that would have announced it. */
    public ConnectionStateChanged connectionAsEvent() {
        return connection.current();
    }

    /** Whether a connection is still wanted - what makes a dropped link worth retrying. */
    public boolean wantsToBeConnected() {
        return connection.wanted();
    }

    // no-op until setEmitter() replaces it, so an aggregate can be built and seeded before its
    // reactor exists without throwing.
    private Consumer<Object> emitter = event -> {
    };

    // the live link's sender, held only while there is one. Plain, and confined to this machine's
    // aggregate thread: written by onOnline/onOffline/onGaveUp and read by every command arm, all
    // of which PrinterReactor now reaches through its executor - including handle(ConnectCmd),
    // whose M155 S0 used to be read off this field from an HTTP thread (#80).
    private GSender g;

    public void onEvent(Object event) {
        switch (event) {
            case BlockAcknowledged e -> on(e);
            case BlocksAbandoned e -> on(e);
            case BusyRs<?> e -> on(e);
            case ErrorRs e -> on(e);
            case TemperatureRs<?> e -> {
                heard();
                on(e);
            }
            case FirmwareInfoRs e -> {
                heard();
                on(e);
            }
            case CapabilitiesReport e -> {
                heard();
                on(e);
            }
            case PositionRs e -> {
                heard();
                on(e);
            }
            case SdCardRs<?> e -> {
                heard();
                on(e);
            }
            case SettingsRs<?> e -> {
                heard();
                on(e);
            }
            case EndstopRs<?> e -> {
                heard();
                on(e);
            }
            case PidTuneRs<?> e -> {
                heard();
                on(e);
            }
            case BedMeshReport e -> {
                heard();
                on(e);
            }
            case UnknownCommand e -> {
                heard();
                on(e);
            }
            default -> {
                heard();
                republish(event);
            }
        }
    }

    /** Passes on a reply with no named handler - the inbound counterpart of {@link #passThrough}. */
    private void republish(Object event) {
        log.debug("nothing for the aggregate to decide about {}, passing it on", event);
        emitter.accept(event);
    }

    public ControlOutcome onCommand(GRq<?> command) {
        if (!connection.linked()) {
            log.warn("{} is {}, so {} was not sent", id, connection.state(), command);
            return ControlOutcome.wrongState(id, "printer " + id + " is " + connection.state()
                    + ", so " + command + " was not sent");
        }
        // #178: read and cleared per command, so a refused M301 suppresses exactly the M500 behind
        // it in the same list and nothing further. See the field's own comment.
        var orphanedSave = applyRefused;
        applyRefused = false;
        return switch (command) {
            // decided: refused if incomplete, checked against extruderCount(), scaled for the wire.
            case SetHotendTemperature c -> handle(c);
            case SetBedTemperature c -> handle(c);
            case ReportHotendTemperature c -> handle(c);
            case TemperatureAutoReport c -> handle(c);

            // the other two auto-reports (#127). Named rather than left to the pass-through so a
            // log of what this host asked for reads the same for all three.
            case PositionAutoReport c -> handle(c);
            case ReportSDPrintStatus c -> handle(c);

            // motion, fan, position: no decision yet (see handle(LinearMoveG1) for the bed-volume
            // check that is missing).
            case AutoHome c -> handle(c);
            case LinearMoveG1 c -> handle(c);
            case RelativePositioning c -> handle(c);
            case AbsolutePositioning c -> handle(c);
            case SetFanSpeed c -> handle(c);
            case FanOff c -> handle(c);
            case GetCurrentPosition c -> handle(c);
            case EndstopStates c -> handle(c);

            // PID autotune (#178). Both are decided: M303 has four refusals and M301 may only write
            // a measurement this machine actually produced - see their handlers.
            case PIDAutotune c -> handle(c);
            case SetHotendPID c -> handle(c);

            // G29: refused without a probe, or on a machine that cannot give up its queue.
            case BedLeveling c -> handle(c);

            // EEPROM (#88): M503 needs a decision of its own (see handle(ReportSettings)) and M500
            // needs one only as the second half of #178's apply. M200/M145/M149/G21 are deliberately
            // not named here and reach the machine through the default pass-through.
            case SaveSettings c -> orphanedSave
                    ? refuse(c, Refusal.WRONG_STATE, "the M301 this M500 would have stored was "
                            + "refused, so there is nothing to save and storing what happens to be "
                            + "live is not what anybody asked for")
                    : handle(c);
            case RestoreSettings c -> handle(c);
            case FactoryReset c -> handle(c);
            case ReportSettings c -> handle(c);
            case ValidateEEPROMContents c -> handle(c);
            case SetAxisStepsPerUnit c -> handle(c);
            case SetMaxFeedrate c -> handle(c);
            case PrintTravelMoveLimits c -> handle(c);
            case SetStartingAcceleration c -> handle(c);
            case SetAdvancedSettings c -> handle(c);
            case SetHomeOffsets c -> handle(c);

            // the card; writing one is a stream (M28..M29) that holds the connection, so it goes
            // through PublisherQueue, not here - see the refusal below.
            case InitSDCard c -> handle(c);
            case ReleaseSDCard c -> handle(c);
            case ListSDCard c -> handle(c);
            case DeleteSDFile c -> handle(c);
            case SelectSDFile c -> handle(c);
            case StartOrResumeSDPrint c -> handle(c);
            case PauseSDPrint c -> handle(c);
            case AbortSDPrint c -> handle(c);

            // refused: not dangerous, just commands this route cannot carry correctly.
            case StartSDWrite c -> refuse(c, Refusal.MALFORMED,
                    "M28 turns the wire into a file sink until M29, so "
                    + "every command queued behind it would be written into the file instead of "
                    + "run - use PrinterControl.uploadToCard, which holds the connection");
            case StopSDWrite c -> refuse(c, Refusal.MALFORMED,
                    "M29 ends a transfer this route never began");
            case SetGetLineNumber c -> refuse(c, Refusal.MALFORMED,
                    "the line counter belongs to the send window; an "
                    + "M110 sent as a command moves the firmware's and not the host's, and every "
                    + "block after it is rejected for the rest of the session");
            case FullShutdown c -> refuse(c, Refusal.MALFORMED,
                    "an emergency stop queued behind a print is not one; "
                    + "M112 needs Priority.EMERGENCY, and this route is not that");

            default -> passThrough(command);
        };
    }

    /** Declines a command, loudly and with the reason, as the answer the request gets back (#226). */
    private ControlOutcome refuse(GRq<?> command, Refusal kind, String why) {
        log.warn("{} was not sent to {}: {}", command, id, why);
        return new ControlOutcome.Refused(id, kind, why);
    }

    /** The active hotend's last reading, or null when the machine has not reported one. */
    public HeaterReading getTemperature() {
        return temperature.getHotend();
    }

    /**
     * Everything this aggregate holds, as the events that would have announced it - handed to a
     * late subscriber before anything live (see {@code PrinterReactor.updates()}). Facts only, in a
     * fixed order (connection, profile, card, settings, endstops, mesh, last temperature); nothing that
     * merely <em>happened</em> - a position, a card listing, an acknowledged or abandoned block, a
     * refused autotune - is here, or a late subscriber would see it as having just happened.
     *
     * <p><strong>Everything this method carries is invalidated by {@link SessionStarted}</strong>,
     * which {@link #onOnline} states where it forgets - so a control added here is covered without
     * further work, and a subscriber that attached before a reconnect is told rather than left
     * holding the previous session's answers.
     */
    public List<Object> snapshot() {
        var facts = new ArrayList<Object>();
        facts.add(connection.current());
        facts.addAll(profile.snapshot());
        facts.addAll(card.snapshot());
        facts.addAll(settings.snapshot());
        facts.addAll(endstops.snapshot());
        facts.addAll(mesh.snapshot());
        facts.addAll(pid.snapshot());
        temperature.current().ifPresent(facts::add);
        return facts;
    }

    /**
     * Two decimals, via {@code BigDecimal} rather than {@code String.format}'s locale-sensitive
     * default - which once put {@code M140 S60,00} on the wire under a comma-decimal locale, not a
     * number at all by the spec's sect. 3.1.
     */
    private static BigDecimal wireTemp(BigDecimal celsius) {
        return celsius.setScale(2, RoundingMode.HALF_UP);
    }

    /** {@code M104} - set a hotend's target. Read from {@code T}, not {@code I} (a material-preset index). */
    public ControlOutcome handle(SetHotendTemperature temperature) {
        return setHotend(temperature, g);
    }

    public ControlOutcome handle(SetBedTemperature temperature) {
        return setBed(temperature, g);
    }

    // one decision, two destinations: the session's queue, or a card transfer's own source (#236).
    private ControlOutcome setHotend(SetHotendTemperature temperature, GSender out) {
        log.info("{}", temperature);
        if (temperature.getTemp() == null) {
            return refuse(temperature, Refusal.MALFORMED,
                    "M104 with no S parameter carries no target temperature");
        }
        int index = temperature.getT() == null ? 0 : temperature.getT();
        if (index >= extruderCount()) {
            return refuse(temperature, Refusal.MALFORMED, "this machine has only " + extruderCount()
                    + " extruder(s), but the command's hotend index is " + index);
        }
        out.m104(index, wireTemp(temperature.getTemp()));
        return ControlOutcome.accepted(id);
    }

    private ControlOutcome setBed(SetBedTemperature temperature, GSender out) {
        log.info("{}", temperature);
        if (temperature.getTemp() == null) {
            return refuse(temperature, Refusal.MALFORMED,
                    "M140 with no S parameter carries no target temperature");
        }
        out.m140(wireTemp(temperature.getTemp()));
        return ControlOutcome.accepted(id);
    }

    public ControlOutcome handle(ReportHotendTemperature report) {
        log.info("{}", report);
        g.m105(report.getIndex());
        return ControlOutcome.accepted(id);
    }

    public ControlOutcome handle(TemperatureAutoReport report) {
        log.info("{}", report);
        g.m155(report.getSeconds());
        return ControlOutcome.accepted(id);
    }

    /** {@code M154} - position auto-report. */
    public ControlOutcome handle(PositionAutoReport report) {
        return passThrough(report);
    }

    /** {@code M27} - print status, bare as a read or with an {@code S} period as a subscription. */
    public ControlOutcome handle(ReportSDPrintStatus report) {
        return passThrough(report);
    }

    // ------------------------------------------------------------------ motion, fans, settings

    /** {@code G28} - home the axes the command names, or all of them. */
    public ControlOutcome handle(AutoHome home) {
        var midPrint = refusedMidPrint(home, "homing drags the nozzle across the part");
        return midPrint != null ? midPrint : passThrough(home);
    }

    /** {@code G1}. Not validated against the bed - see the skill's known-debt list. */
    public ControlOutcome handle(LinearMoveG1 move) {
        var midPrint = refusedMidPrint(move, "a move interjected into a print takes the head out from under it");
        return midPrint != null ? midPrint : passThrough(move);
    }

    /** {@code G91} - relative mode, modal; returned together with the move and the {@code G90} back. */
    public ControlOutcome handle(RelativePositioning relative) {
        var midPrint = refusedMidPrint(relative, "G91 is modal and would change how every later block of the print is read");
        return midPrint != null ? midPrint : passThrough(relative);
    }

    /** {@code G90} - absolute mode. The other half of the modal pair above. */
    public ControlOutcome handle(AbsolutePositioning absolute) {
        var midPrint = refusedMidPrint(absolute, "G90 is modal and would change how every later block of the print is read");
        return midPrint != null ? midPrint : passThrough(absolute);
    }

    /** {@code M106} - fan speed, on Marlin's 0..255 PWM scale with the fan index in {@code P}. */
    public ControlOutcome handle(SetFanSpeed fan) {
        return passThrough(fan);
    }

    /** {@code M107} - fan off. */
    public ControlOutcome handle(FanOff fan) {
        return passThrough(fan);
    }

    // ------------------------------------------------------------------------- bed leveling

    /**
     * {@code G29} - a probing leveling pass. Three refusals, none of them measured against a machine
     * with a probe, since there is none in this repository: MarlinSim answers {@code G29} with
     * {@code echo:Unknown command} ({@code BedLevelingProbe}).
     *
     * <ul>
     *   <li><strong>No probe, or no automatic leveling built</strong> -
     *       {@link MachineProfile#hasAutoBedLeveling()}. A firmware that never reported either is
     *       refused too: the page only offers the row on a reported probe, so a request without one
     *       is a stale tab or a caller that is not the page.</li>
     *   <li><strong>An autotune in flight</strong> - it holds the queue for minutes and cannot be
     *       interrupted, so a {@code G29} would not start now, it would start whenever the run
     *       ends, moving the head with nobody expecting it.</li>
     *   <li><strong>A machine that is printing or says it is busy</strong> - {@link #busyWith()}.
     *       A pass drags a probe across the whole bed, which is a crash into a print in progress.
     *       Once a pass is running its own {@code busy:} keepalives make the machine {@code BUSY},
     *       which is what refuses a second one; between the {@code G29} going out and its first
     *       keepalive (Marlin's default interval is two seconds) a second request is not refused,
     *       and queues behind the first.</li>
     * </ul>
     */
    public ControlOutcome handle(BedLeveling leveling) {
        if (!profile.get().hasAutoBedLeveling()) {
            return refuse(leveling, Refusal.WRONG_STATE,
                    "this machine has not reported both Cap:Z_PROBE and Cap:AUTOLEVEL, "
                    + "so it has no probing G29 to run");
        }
        var inFlight = pid.running();
        if (inFlight != null) {
            return refuse(leveling, Refusal.WRONG_STATE,
                    "an autotune is running on this machine (" + inFlight + ") and holds "
                    + "its queue, so this G29 would start whenever that ends, unasked");
        }
        var busy = busyWith();
        if (busy != null) {
            return refuse(leveling, Refusal.WRONG_STATE,
                    "a leveling pass moves the probe across the whole bed, and " + busy);
        }
        return passThrough(leveling);
    }

    // ------------------------------------------------------------------------- the PID autotune

    /**
     * {@code M303} - measure a hotend's thermal loop over several cycles. Four refusals, each
     * measured by {@code PidAutotuneProbe} against MarlinSim on 2026-11-30 (issue #178).
     *
     * <ul>
     *   <li><strong>An index this machine does not have.</strong> {@code M303 E-1} (Marlin's bed),
     *       {@code E-2} (its chamber) and {@code E5} all answer
     *       {@code PID Autotune failed! Bad heater id} - identical wording, and announced
     *       <em>once</em>, as prose with no {@code //action:} line of any kind. So the host refuses
     *       the index itself rather than spending a round trip to be told something
     *       {@code EXTRUDER_COUNT} already says, using the same {@link #extruderCount()} check
     *       {@link #handle(SetHotendTemperature)} makes. <strong>This feature is hotend-only,
     *       permanently</strong> - the bed is deferred as issue #180, and on a machine that
     *       <em>does</em> have {@code PIDTEMPBED} an {@code E-1} would start a bed autotune nothing
     *       here has ever measured.</li>
     *   <li><strong>A run already in flight.</strong> A run cannot be interrupted: {@code M108} and
     *       {@code M104 S0} were each written into a live {@code C10} run and neither aborted it -
     *       both were queued and acknowledged after it ended, 66 s later. So a second {@code M303}
     *       would not overtake the first, it would start minutes later and unasked.</li>
     *   <li><strong>A machine that is printing or says it is busy</strong> - {@link #busyWith()},
     *       the same question a card write asks, because a run holds the send window for its whole
     *       duration exactly as an exclusive transfer does: 58,839 ms for three cycles and 95,740 ms
     *       for ten on the simulator, minutes per cycle on real hardware.</li>
     *   <li><strong>{@code U1}, Marlin's auto-apply flag.</strong> Refused rather than silently
     *       cleared, so a caller that asked for it learns. The review is the feature: a completed
     *       autotune stores nothing by itself (measured - see {@link PidAutotuneControl}), and a
     *       thermal loop written without anybody looking at it is how a heater runs away.</li>
     * </ul>
     *
     * <p>Nothing gates this on a capability, because there is none: no {@code Cap:} line in the
     * simulator's 38-line roster mentions PID under any spelling, so asking and reading the refusal
     * is the only test there is.
     */
    public ControlOutcome handle(PIDAutotune autotune) {
        if (Boolean.TRUE.equals(autotune.getU())) {
            return refuse(autotune, Refusal.MALFORMED,
                    "M303's U flag asks the firmware to apply what it measures without "
                    + "anybody reviewing it; this farm applies constants with an explicit M301, so "
                    + "the run is refused rather than being sent with the flag quietly cleared");
        }
        int heater = autotune.getIndex() == null ? 0 : autotune.getIndex();
        if (heater < 0 || heater >= extruderCount()) {
            return refuse(autotune, Refusal.MALFORMED,
                    "this machine has " + extruderCount() + " extruder(s), so heater index "
                    + heater + " is one the firmware would answer 'PID Autotune failed! Bad heater "
                    + "id' to - a bed or chamber autotune is issue #180 and not this route");
        }
        var inFlight = pid.running();
        if (inFlight != null) {
            return refuse(autotune, Refusal.WRONG_STATE,
                    "an autotune is already running on this machine (" + inFlight + ") and "
                    + "a run cannot be interrupted, so a second M303 would not replace it - it "
                    + "would start minutes later, unasked");
        }
        var busy = busyWith();
        if (busy != null) {
            return refuse(autotune, Refusal.WRONG_STATE,
                    "a run holds the send window for its whole duration - minutes per "
                    + "cycle on real hardware - and " + busy);
        }
        pid.started(heater, autotune.getCount());
        return passThrough(autotune);
    }

    /**
     * {@code M301} - write a hotend's PID constants into live memory. Sent only when a run has
     * finished on this machine and its result has not already been written; the {@code M500} the
     * apply carries behind it is refused with it, since storing whatever happens to be live is not
     * what anybody asked for.
     *
     * <p>This is the server-side half of the browser's disabled Apply button, and it exists because
     * the server is the authority on what an operator may do: the constants arrive on an HTTP body,
     * so a stale tab or a replayed {@code POST} must not write a thermal loop a second time from one
     * measurement. What it does <strong>not</strong> check is that the numbers posted are the ones
     * the machine reported - the gate is that a measurement is outstanding, not that it is being
     * copied faithfully.
     */
    public ControlOutcome handle(SetHotendPID constants) {
        var measured = pid.applicable();
        if (measured == null) {
            applyRefused = true;
            return refuse(constants, Refusal.WRONG_STATE,
                    "no finished autotune is waiting to be applied on this machine - a "
                    + "run that has not finished reports converging working values, a failed one "
                    + "measured nothing, and one already applied must not be written twice");
        }
        var sent = passThrough(constants);
        pid.applied();
        return sent;
    }

    // ----------------------------------------------------------------------------- the EEPROM

    /** {@code M500} - writes the live settings; does not invalidate the held report, since it now matches. */
    public ControlOutcome handle(SaveSettings save) {
        return passThrough(save);
    }

    /**
     * {@code M501} - reload stored settings. Answered by a bare {@code ok} with no announcement, so
     * the held report is silently stale until re-asked - measured against {@code M503} on MarlinSim:
     * <pre>
     * M503 -&gt; M104 S0 B250 F0.00    (stored)
     * M502 -&gt; ok
     * M503 -&gt; M104 S210 B250 F0.10  (defaults, unannounced)
     * M501 -&gt; ok
     * M503 -&gt; M104 S0 B250 F0.00    (back)
     * </pre>
     * So this handler forgets the held report and re-asks - see {@link #reread()} - rather than
     * inventing a "stale" event.
     */
    public ControlOutcome handle(RestoreSettings restore) {
        var sent = passThrough(restore);
        reread();
        return sent;
    }

    /**
     * {@code M502} - load the firmware's compiled-in defaults into live memory; not the same
     * operation as {@code M501} - on MarlinSim the stored settings and the defaults genuinely
     * differ (see {@link #handle(RestoreSettings)}). Neither writes the EEPROM, which is why
     * {@code M501} can undo this and why {@link EEPROMSettingsControl} keeps {@code M504}'s verdict
     * across an invalidation.
     */
    public ControlOutcome handle(FactoryReset reset) {
        var sent = passThrough(reset);
        reread();
        return sent;
    }

    /** Forgets the held report and re-asks, in that order; skipped if this firmware has no {@code M503}. */
    private void reread() {
        settings.invalidated();
        if (settings.reportSupported()) {
            passThrough(new ReportSettings());
        }
    }

    /**
     * {@code M503} - what are your settings. Refused once this firmware has answered
     * {@code Unknown command} to it: a {@code DISABLE_M503} build stores settings but does not
     * report them, and {@code MachineProfile.hasEeprom()} cannot tell the difference - only the
     * refusal, reaching {@link EEPROMSettingsControl#on(UnknownCommand)}, can. Sent bare:
     * {@code M503}, {@code M503 S1}, {@code M503 S} and {@code M503 C} were measured
     * byte-identical, and {@code M503 S0} drops the section headings a tab groups by.
     */
    public ControlOutcome handle(ReportSettings report) {
        if (!settings.reportSupported()) {
            return refuse(report, Refusal.WRONG_STATE,
                    "this firmware answered Unknown command to an M503, which is what a "
                    + "build with DISABLE_M503 does - it stores settings and cannot report them, so "
                    + "there is nothing to ask for until the next session");
        }
        return passThrough(report);
    }

    /** {@code M504} - is the EEPROM intact. The failure text is unmeasured; the simulator cannot be asked for a corrupt one. */
    public ControlOutcome handle(ValidateEEPROMContents validate) {
        return passThrough(validate);
    }

    // ------------------------------------------------ the six settings this feature may change

    /** {@code M92} - steps per unit. Its {@code steps} field writes {@code X}. */
    public ControlOutcome handle(SetAxisStepsPerUnit steps) {
        return passThrough(steps);
    }

    /** {@code M203} - maximum feedrate per axis. */
    public ControlOutcome handle(SetMaxFeedrate feedrate) {
        return passThrough(feedrate);
    }

    /** {@code M201} - maximum acceleration per axis. Its {@code accel} field writes {@code X}. */
    public ControlOutcome handle(PrintTravelMoveLimits limits) {
        return passThrough(limits);
    }

    /** {@code M204} - print, retract and travel acceleration. Its {@code accel} writes {@code P}. */
    public ControlOutcome handle(SetStartingAcceleration acceleration) {
        return passThrough(acceleration);
    }

    /**
     * {@code M205} - jerk and junction deviation. {@code jerk} writes {@code X} and
     * {@code deviation} writes {@code J}.
     */
    public ControlOutcome handle(SetAdvancedSettings advanced) {
        return passThrough(advanced);
    }

    /** {@code M206} - home offsets. Its {@code offset} field writes {@code P}. */
    public ControlOutcome handle(SetHomeOffsets offsets) {
        return passThrough(offsets);
    }

    /** {@code M114} - where is the toolhead. Answered by a {@code PositionRs} into {@link #on}. */
    public ControlOutcome handle(GetCurrentPosition position) {
        return passThrough(position);
    }

    /**
     * {@code M119} - endstop states. Answered by one {@code EndstopReport} into
     * {@link #on(EndstopRs)}, folded from the firmware's several lines by {@code :backend:terminal}
     * (#35); no capability gates it and nothing here refuses it.
     */
    public ControlOutcome handle(EndstopStates report) {
        return passThrough(report);
    }

    // ------------------------------------------------------------------------------- the card

    /** {@code M21} - mount the card. Answered by {@code echo:SD card ok}, or silence if there is none - see {@link #on(SdCardRs)}. */
    public ControlOutcome handle(InitSDCard mount) {
        return passThrough(mount);
    }

    /**
     * {@code M22} - release the card. Should refuse while a print is running from it and does not;
     * {@link SdCardControl} now holds the state ({@code SdPrinting}/{@code SdNotPrinting}) that rule
     * would need, left for its own issue. Forgets the card as a command, not a reply - see
     * {@link SdCardControl#released()}.
     */
    public ControlOutcome handle(ReleaseSDCard release) {
        var sent = passThrough(release);
        card.released();
        return sent;
    }

    /** {@code M20} - list the card, sent bare; the long form changes what {@code SdFileListReader} expects. */
    public ControlOutcome handle(ListSDCard list) {
        return passThrough(list);
    }

    /** {@code M30 <name>} - delete a file from the card. */
    public ControlOutcome handle(DeleteSDFile delete) {
        return passThrough(delete);
    }

    /**
     * {@code M23 <name>} - select a file, half of the pair with {@code M24} that a print is, and
     * the half that carries the name. That is why the pair stands (#109): {@code M23} takes the
     * rest of its line verbatim, where {@code M32} parses its own for parameters, so a {@code p}
     * anywhere in a filename reaches it as {@code P} and turns the print into a subroutine call
     * that runs a second file afterwards.
     */
    public ControlOutcome handle(SelectSDFile select) {
        return passThrough(select);
    }

    /**
     * {@code M24} - start or resume printing the selected file. Measured on a file that is open but
     * not started, it is a <em>resume</em> - {@code //action:resume}, and a
     * {@code //action:prompt_begin Resuming SD} prompt sequence - which is cosmetically wrong and
     * is the price of the pair (#109).
     */
    public ControlOutcome handle(StartOrResumeSDPrint start) {
        var midPrint = refusedMidPrint(start, "a card print started now would interleave with the host's");
        return midPrint != null ? midPrint : passThrough(start);
    }

    /** {@code M25} - pause a print running from the card; the firmware holds it, not the host. */
    public ControlOutcome handle(PauseSDPrint pause) {
        return passThrough(pause);
    }

    /** {@code M524} - abort a print running from the card. */
    public ControlOutcome handle(AbortSDPrint abort) {
        return passThrough(abort);
    }

    /** Sends a command as given - the default arm; the inbound counterpart is {@link #republish}. */
    private ControlOutcome passThrough(GRq<?> command) {
        log.info("{}", command);
        g.send(command);
        return ControlOutcome.accepted(id);
    }

    /**
     * The socket is up: take the sender, forget what the last session taught, say so, and open the
     * conversation - {@code M115}, then {@code M155 S1}.
     *
     * <p>The clear and its {@link SessionStarted} are one action, before the early return rather
     * than after it - that return is for a second {@code onOnline} on a machine already
     * {@code ONLINE}, and that path used to clear both controls and announce nothing at all (#94).
     * The boundary leads the {@code ONLINE} transition for the same reason: a page applying
     * messages in order has to forget the old session before it is told there is a new link.
     * {@link AutoReportControl#sessionStarted()} is cleared here with the rest and therefore
     * strictly before anything records into it.
     *
     * <p><strong>{@code M155 S1} is ungated, and that is a trade rather than an oversight.</strong>
     * {@code AUTOREPORT_TEMP} cannot be known until the {@code M115} answer arrives, so gating it
     * would cost a round trip on every machine in the farm and would lose temperature entirely on a
     * firmware that reports no {@code Cap:} lines at all - and temperature is the one reading the UI
     * cannot work without. The price is one command a pre-1.1.9 firmware answers
     * {@code echo:Unknown command}, which is benign, measured, and republished to the page. The rest
     * of the handshake is capability-gated and sent from {@link #on(CapabilitiesReport)}.
     */
    public void onOnline(GSender g) {
        this.g = g;
        card.sessionStarted();
        settings.sessionStarted();
        endstops.sessionStarted();
        mesh.sessionStarted();
        pid.sessionStarted();
        autoReports.sessionStarted();
        handshakeTailStarted = false;
        applyRefused = false;
        sessionsStarted++;
        emitter.accept(new SessionStarted());
        var change = connection.linkEstablished();
        if (change == null) {
            return;
        }
        log.info("{} is online", id);
        g.firmwareInfo(); //M115
        g.autoReportTemp(1); //M155 S1
        autoReports.temperatureStarted();
        emitter.accept(change);
    }

    /**
     * Turns off every auto-report this session started, and touches nothing else.
     *
     * <p><strong>It deliberately moves no connection state.</strong> A voluntary disconnect ends the
     * <em>intent</em> to be connected, {@code printer_entity.connection_state} records that, and
     * {@code PrinterReactorManager.onRegistered} dials at startup only what the roster says was
     * linked - so a farm shut down by sending every machine a {@code ConnectCmd(false)} would come
     * back up with every machine offline and nothing redialling it, losing the whole of the
     * restart-recovery feature to a shutdown tidy-up. That is why this is a separate operation from
     * {@link #handle(ConnectCmd)} rather than a step inside it, and
     * {@code GracefulShutdownIntegrationTest.aFarmThatSaidGoodbyeStillDialsTheMachineAgainWhenItComesBack}
     * is the test that would catch the shortcut.
     *
     * <p>Idempotent, and a no-op without a link: an involuntary loss ({@link #onOffline},
     * {@link #onGaveUp}) reaches this state, and a block enqueued there would sit in a queue nothing
     * will drain. Sent through {@link #onCommand} so each off-switch goes out by its own named
     * handler and is logged like every other command.
     *
     * @return whether anything was sent
     */
    public boolean quiesce() {
        if (!connection.linked() || g == null) {
            return false;
        }
        var off = autoReports.teardown();
        off.forEach(this::onCommand);
        autoReports.sessionStarted();
        return !off.isEmpty();
    }

    /**
     * Connect/disconnect intent - the socket work is {@link PrinterReactor}'s.
     *
     * <p>The goodbye used to be an inline {@code g.m155(0)} here and has moved to
     * {@link #quiesce()}, which the reactor calls <em>before</em> this: it is two or three commands
     * now rather than one, it has to be the same operation the shutdown path uses, and the socket
     * must not close until it has reached the wire - which is a decision about the transport and
     * therefore the reactor's. Nothing is sent from here, which also keeps this honest about what it
     * does: once {@code disconnectRequested()} has run, {@link #onCommand} refuses everything.
     */
    public void handle(ConnectCmd cmd) {
        if (cmd.connect()) {
            transition(connection.connectRequested());
            return;
        }
        transition(connection.disconnectRequested());
    }

    /** The link went away; retried or not depending on whether a connection is still wanted. */
    public void onOffline(String why) {
        this.g = null;
        transition(connection.linkFailed(why));
    }

    /** The attempts ran out. Nothing retries after this until someone asks again. */
    public void onGaveUp(String why) {
        this.g = null;
        transition(connection.gaveUp(why));
    }

    /** A block this session put on the wire came back - the one proof the outbound half is alive. */
    public void on(BlockAcknowledged ack) {
        blocksInFlight = ack.inFlight();
        transition(connection.blockAcknowledged());
    }

    /**
     * The send window renumbered and the blocks it held went with it - republished, nothing else.
     * Deliberately moves no connection state either way: the {@code Error:}/{@code Resend:} that
     * always precedes this has already reached {@link #on(ErrorRs)} and faulted the connection, so
     * faulting again would put the same fault on the stream twice; and this is not a reply, so it
     * must not call {@link #heard()} either - that used to read "lost some blocks" as "all clear"
     * and jump straight to {@code IDLE} ({@code PrinterStateDispatchTest} pins the fix). See
     * {@link BlocksAbandoned} for why the job built on this cannot resume from its checkpoint.
     */
    public void on(BlocksAbandoned abandoned) {
        log.warn("{}: {} block(s) this host had framed were abandoned when the session was"
                        + " renumbered after a Resend: for line {} it could not answer",
                id, abandoned.blocks(), abandoned.lineNumber());
        abandonments++;
        emitter.accept(abandoned);
    }

    /** Sessions this aggregate has seen start; read on this machine's thread only. */
    long sessionsStarted() {
        return sessionsStarted;
    }

    /** {@link BlocksAbandoned} that have crossed this aggregate; read on this machine's thread only. */
    long abandonments() {
        return abandonments;
    }

    /** {@code busy:} - the machine is working and will not answer for a while. */
    public void on(BusyRs<?> busy) {
        transition(connection.busyReported(busy.getReason()));
    }

    /** {@code Error:} - routine Marlin traffic, a state rather than a lost connection; not republished, since the transition is the announcement. */
    public void on(ErrorRs error) {
        transition(connection.faulted(error.getMessage()));
    }

    public void on(TemperatureRs<?> tempEvent) {
        if (temperature.on(tempEvent)) {
            emitter.accept(tempEvent);
        }
    }

    /** Where the toolhead is - republished and not kept; nothing here reads a position. */
    public void on(PositionRs position) {
        emitter.accept(position);
    }

    /**
     * Anything the card said - one arm for the whole {@link SdCardRs} family, so a reply added to
     * it in {@code :gcode} arrives already routed. Kept in {@link SdCardControl} for
     * {@link #snapshot()} and always republished, unlike a temperature: these answer a question
     * someone just asked.
     */
    public void on(SdCardRs<?> reply) {
        card.on(reply);
        emitter.accept(reply);
    }

    /**
     * One whole settings answer - a {@code SettingsReport} carrying every line of one burst, or an
     * {@code M504} verdict - one arm for the whole {@link SettingsRs} family, kept in
     * {@link EEPROMSettingsControl} and always republished: an unmoved value is still news to
     * whoever just asked for it. One event per read, not one per line: {@code :backend:terminal}
     * folds the lines before they get here (#35), so a 25-line {@code M503} dump and a one-line
     * {@code M92} read-back both reach a subscriber as a single message.
     */
    public void on(SettingsRs<?> reply) {
        settings.on(reply);
        emitter.accept(reply);
    }

    /**
     * One whole {@code M119} answer - an {@code EndstopReport} carrying every endstop the machine
     * named, one arm for the whole {@link EndstopRs} family, kept in {@link EndstopsControl} and
     * republished. One event per read, not one per line: {@code :backend:terminal} folds the heading
     * and the state lines into the report before they get here (#35). Both halves earn their place:
     * the held report is what a page opened after somebody else asked is handed by
     * {@link #snapshot()}, and republishing keeps a page that was already open current - the same
     * reading {@link #on(SdCardRs)} and {@link #on(SettingsRs)} take, since a switch that has not
     * moved is still the answer whoever pressed the button is waiting for.
     */
    public void on(EndstopRs<?> reply) {
        endstops.on(reply);
        emitter.accept(reply);
    }

    /**
     * A whole leveling mesh, folded from its rows by {@code :backend:terminal} - kept in
     * {@link BedMeshControl} for a page opened later, and republished for one already open, as
     * {@link #on(EndstopRs)} does.
     */
    public void on(BedMeshReport report) {
        mesh.on(report);
        emitter.accept(report);
    }

    /**
     * Any line of an autotune - one arm for the whole {@link PidTuneRs} family, so a member added to
     * it in {@code :gcode} arrives already routed. Kept in {@link PidAutotuneControl} for
     * {@link #snapshot()} and the apply gate, and <strong>every member is republished</strong>: the
     * start, each cycle's working figures, each converging result, the completion notice and the
     * refusal are the whole of what a progress readout has to show, and a run reports for 59 s at
     * three cycles and minutes per cycle on real hardware - a reply swallowed here is a page watching
     * a blank panel for the duration.
     */
    public void on(PidTuneRs<?> reply) {
        pid.on(reply);
        emitter.accept(reply);
    }

    /**
     * {@code echo:Unknown command: "…"} - always republished; a named arm that swallowed it would
     * mean a page loses the refusal of every command it sends. Only an {@code M503} refusal means
     * anything to {@link EEPROMSettingsControl} - see {@link #handle(ReportSettings)}.
     */
    public void on(UnknownCommand refusal) {
        settings.on(refusal);
        emitter.accept(refusal);
    }

    public void on(FirmwareInfoRs report) {
        if (profile.on(report)) {
            emitter.accept(report);
        }
    }

    /**
     * One whole {@code M115} answer's capabilities - one arm for the batch since #144, where it was
     * one arm per {@code Cap:} line. Republished only when
     * {@link ProfileControl#on(CapabilitiesReport)} says the batch taught the profile something
     * new, the same reading {@link #on(FirmwareInfoRs)} takes; that half is unaffected by what
     * follows.
     *
     * <p><strong>{@link #startReportsFor} runs once per session, not once per answer (#154).</strong>
     * It is the connection's own {@code M115} - the one {@link #onOnline} sends - that this tail
     * belongs to; a second one arriving later in the same, already-established session (typically a
     * manual {@code M115} typed into the Terminal tab, #135) must not re-send {@code M114},
     * {@code M154 S1} and the rest, because nothing the operator asked for implied that. A genuine
     * reconnect is a different session - {@link #onOnline} clears {@link #handshakeTailStarted} along
     * with the controls' own {@code sessionStarted()} - so its own {@code M115} answer still runs the
     * whole tail, exactly as it always did.
     */
    public void on(CapabilitiesReport report) {
        if (profile.on(report)) {
            emitter.accept(report);
        }
        if (!handshakeTailStarted) {
            handshakeTailStarted = true;
            startReportsFor(report);
        }
    }

    /**
     * The capability-gated tail of the opening handshake: one whole {@code M115} answer in, every
     * block its capabilities permit out. The precondition of each block is exactly the fact that
     * permits it, so there is no "is the handshake finished yet" state and no timer.
     *
     * <p><strong>The whole batch is iterated once, in the firmware's own order, and the loop never
     * consults {@link ProfileControl#on(CapabilitiesReport)}'s return</strong> - so a reconnect's
     * {@code M115} answer sends every gated block again, exactly as the per-line gate always did.
     * That answer is false for a batch whose capabilities have not changed, and a
     * {@link MachineProfile} is seeded from the roster, which persisted every capability the first
     * session reported - so from the second connect onwards, and after every restart, nothing in the
     * answer is news. A gate inside that condition would send nothing at all in production while
     * passing a first-connect test.
     *
     * <p><strong>This method itself runs once per session, guarded by
     * {@link #handshakeTailStarted} in {@link #on(CapabilitiesReport)} (#154).</strong> A second
     * {@code M115} answer arriving later in an already-established session (a manual one from the
     * Terminal tab, #135) finds the flag already set and this method is not called at all for it, so
     * none of the follow-ups below re-fire. That is a different axis from the one above: the loop
     * inside this method still never consults whether anything changed, and a genuine reconnect - a
     * new {@link #onOnline}, which clears the flag - still runs the whole tail again from the first
     * {@code M115} answer of the new session, exactly as before.
     *
     * <p>Two of the four decisions need their reason beside them:
     * <ul>
     *   <li>{@code AUTOREPORT_POS:1} <em>replaces</em> the {@code M114} rather than adding to it - a
     *       report every second supersedes a single read. One second, because a toolhead moves as
     *       fast as a hotend heats;</li>
     *   <li>{@code AUTOREPORT_SD_STATUS:1} <em>adds</em> {@code M27 S3} and does <em>not</em>
     *       suppress the one-shot {@code M27}. Measured: {@code Cap:SDCARD} is line 22 of the
     *       simulator's answer and {@code Cap:AUTOREPORT_SD_STATUS} is line 26, so the card is
     *       announced before the auto-report that would supersede polling it, and a rule that
     *       suppressed the read would have to know a fact that comes later in the same answer. One
     *       extra {@code Not SD printing} on a machine with both is the price of a rule that does
     *       not depend on the order Marlin happens to write its capabilities in - which holds for a
     *       batch exactly as it did for a line, since this loop still decides each capability
     *       without looking at the rest. Three seconds, because a percentage does not move at 1 Hz
     *       and every report is a message on every open SSE stream.</li>
     * </ul>
     *
     * <p>A one-shot read records nothing in {@link AutoReportControl}: a read is not a subscription
     * and has no off-switch. {@link #onCommand} refuses when the link is down, which is right here -
     * an {@code M115} answer can only arrive over a live one.
     */
    private void startReportsFor(CapabilitiesReport report) {
        for (CapabilityRs cap : report.getCapabilities()) {
            switch (cap.getCapability()) {
                case "AUTOREPORT_POS" -> {
                    if (cap.getEnabled()) {
                        onCommand(new PositionAutoReport(1));
                        autoReports.positionStarted();
                    } else {
                        onCommand(new GetCurrentPosition());
                    }
                }
                case "AUTOREPORT_SD_STATUS" -> {
                    if (cap.getEnabled()) {
                        onCommand(new ReportSDPrintStatus(3, false));
                        autoReports.sdStatusStarted();
                    }
                }
                case "SDCARD" -> {
                    if (cap.getEnabled()) {
                        onCommand(new ReportSDPrintStatus());
                    }
                }
                default -> {
                    // the other thirty-five Cap: lines of a MarlinSim M115 answer start nothing. The
                    // vocabulary has exactly three auto-reports; Cap:PROGRESS and Cap:BUILD_PERCENT
                    // are about M73, which is progress travelling host -> printer.
                }
            }
        }
    }

    protected void setEmitter(Consumer<Object> emitter) {
        this.emitter = emitter;
    }

    /** The machine said something, whatever it was. See {@link #onEvent}. */
    private void heard() {
        transition(connection.replyReceived());
    }

    /** Announces a transition, if there was one. A null is "nothing moved" and not a failure. */
    private void transition(ConnectionStateChanged change) {
        if (change == null) {
            return;
        }
        log.info("{}: {} -> {}{}", id, change.from(), change.to(),
                change.reason() == null ? "" : " (" + change.reason() + ")");
        emitter.accept(change);
    }
}
