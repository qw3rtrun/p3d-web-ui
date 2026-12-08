package org.qw3rtrun.p3d.core;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.qw3rtrun.p3d.g.marlin.command.ReportSDPrintStatus;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.List;

/**
 * Asks every connected, SD-capable machine {@code M27} again, every three seconds - because on this
 * farm's printers nothing else ever will. Issue #147.
 *
 * <h2>Why a host-side timer and not {@code M27 S3}</h2>
 * Marlin can report print status on its own, and {@code PrinterState.startReportsFor} subscribes to
 * it with {@code M27 S3} where the firmware says it can. These machines say it cannot. Probed
 * 2026-11-21 with {@code :backend:terminal:probeHandshake} against the live simulator on
 * {@code localhost:8099}: {@code Cap:AUTOREPORT_SD_STATUS:0}, and {@code M27 S1} sent anyway was
 * <em>accepted</em> - byte-identical to a bare {@code M27} - and then produced <strong>0 unsolicited
 * lines in 3400 ms</strong>. There is no signal on the wire to learn from, which is the measurement
 * {@code AutoReportControl}'s javadoc records and the reason the handshake reads the {@code Cap:}
 * line rather than asking.
 *
 * <p>So the one-shot form is sent repeatedly instead. Without this, {@code M27} went out exactly
 * once per session - from the {@code Cap:SDCARD} branch of {@code PrinterState.startReportsFor} -
 * and a print's progress ({@code SdPrinting(position, size)}) stayed whatever that single read
 * found, however the print was started: the Storage tab's Print button ({@code M23}+{@code M24}),
 * or the printer's own screen, which the host hears about through nothing but {@code M27}.
 *
 * <p>Three seconds is not a new number: it is the period {@code PrinterState.startReportsFor}
 * already chose for {@code M27 S3} on firmware that supports the subscription, for the reason
 * stated there - a percentage does not move at 1 Hz, and every report is a message on every open
 * SSE stream. Configurable as {@code p3d.printer.sd-status-poll-interval}, the way
 * {@code JobFeeder.reportProgress} takes {@code p3d.jobs.progress-interval}.
 *
 * <p>It adds no event type and no emission: {@code SdCardControl} already folds the answer into the
 * aggregate's state and {@code PrinterState.on(SdCardRs)} already emits every card reply, so it
 * reaches {@code PrinterControl.updates(id)} and the farm-wide stream as it arrives. On the wire a
 * pass is indistinguishable from a browser asking once.
 *
 * <h2>Threading, and a pass at forty machines</h2>
 * A {@code @Scheduled} method on a singleton, so a pass runs on a {@code scheduling-} thread and
 * nothing here blocks. Each call it makes is already reached from several threads elsewhere:
 * {@code runtimeOf} is {@code synchronized} around a map lookup, {@code linked()},
 * {@code profile()} and {@code autotuning()} are volatile reads answered from the caller's thread by
 * contract, and {@code handle(List)} hops onto the machine's own executor itself. So forty printers
 * cost forty volatile reads and at most forty one-line commands every three seconds, each onto its
 * own machine's queue, with nothing shared but the monitor.
 *
 * <p><strong>The {@code Mono} is subscribed</strong>, which is the whole of why this class has a
 * test: {@code PrinterReactor.handle} is cold, so a pass that merely composes it asks nothing of
 * anybody - the dead-feature failure this layer has shipped three times.
 *
 * <p><strong>A machine that cannot answer right now is skipped, not queued, and there are two such
 * cases.</strong> Both hold the wire for minutes, so an {@code M27} queued meanwhile cannot go out -
 * it waits, and every pass adds another.
 *
 * <ul>
 *   <li><strong>An upload</strong> holds the connection exclusively. Measured 2026-11-26 against the
 *       simulator: an 8.5-minute binary transfer released <strong>178 queued {@code M27}s in the
 *       three seconds after its {@code M21}</strong>, a burst a printer behind ESP3D has no reason to
 *       survive.</li>
 *   <li><strong>An autotune</strong> (#178, finding 8) does the same thing for the same reason, and
 *       the burst above is the measurement that says so. A run blocks the command queue for its whole
 *       duration - {@code 58,839 ms} for three cycles and {@code 95,740 ms} for ten on the simulator,
 *       minutes per cycle on real hardware - and what a host writes into one is <em>queued, not
 *       lost</em>: an {@code M105} and an {@code M108} written 81 s and 66 s before a {@code C10} run
 *       ended were both acknowledged within 5 ms of its own {@code ok}. At a three-second period a
 *       ten-cycle run would therefore release some thirty {@code M27}s at once, and a long run on
 *       real hardware proportionately more.</li>
 * </ul>
 *
 * <p>The status is asked again on the first pass after whichever of the two ends.
 *
 * <p>Known costs, named rather than fixed. A machine that <em>does</em> report
 * {@code Cap:AUTOREPORT_SD_STATUS:1} has {@code M27 S3} running and gets this poll as well, so it
 * answers twice as often as it needs to. No machine in this farm does, and suppressing it would mean
 * a second capability accessor on {@code MachineProfile} for a case nothing has measured.
 *
 * <p><strong>And a pass can land inside the opening handshake of any session after the
 * first</strong> (#192). {@code reactor.linked()} is true from {@code ONLINE}, which
 * {@code PrinterState.onOnline} reaches before it queues {@code M115}, and the profile is one of the
 * few things a new session does <em>not</em> forget - so a redial, or a restart that seeded the
 * profile from the roster, is eligible for the whole {@code M115} round trip, while the
 * capability-gated tail that carries {@code M114} and the handshake's own {@code M27} is queued only
 * when that answer arrives. Only a machine whose roster row carries no {@code Cap:SDCARD} is immune,
 * its profile being {@code MachineProfile.unknown()} until the same aggregate task that queues the
 * tail replaces it.
 *
 * <p>Reproduced in the assembled application, 2026-12-08: {@code :app:bootRun} against MarlinSim on
 * {@code localhost:8099} with {@code p3d.printer.sd-status-poll-interval=60} and
 * {@code HostTerminal#traffic} at {@code DEBUG}, driven through
 * {@code POST /api-printer/{id}/connect} for thirty connect/disconnect cycles - sixty milliseconds
 * rather than the production three seconds because the window between {@code M155 S1} going out and
 * {@code M114} following it is three to five milliseconds on loopback, and that ratio is what makes
 * the coincidence likely enough to observe. <strong>Seven of the twenty-nine complete sessions</strong>
 * put a tick between the two, framed as {@code N1 M110 N0*124}, {@code N1 M115*39},
 * {@code N2 M155 S1*98}, {@code N3 M27*21}, {@code N4 M114*35}. The opening five blocks per session:
 *
 * <pre>
 *  17 x  [M110 N0, M115, M155 S1, M114, M27, M110 N0]
 *   5 x  [M110 N0, M115, M155 S1, M114, M27, M27]
 *   4 x  [M110 N0, M115, M155 S1, M27, M114, M27]
 *   3 x  [M110 N0, M115, M155 S1, M27, M114, M110 N0]
 *   1 x  [M110 N0]
 * </pre>
 *
 * The trailing {@code M110 N0} is the spec 7.2 resynchronisation that thirty rapid redials to one
 * simulator instance provoke ({@code Error:Line Number is not Last Line Number+1, Last Line: 0} /
 * {@code Resend: 1}); it appears in clean and interleaved sessions alike and is not part of this
 * finding.
 *
 * <p>Left alone because the interleaving is measured to cost one block and nothing else:
 * {@code :backend:terminal:probeHandshakeInterleave}, 2026-12-08, against
 * {@code FIRMWARE_NAME:Marlin bugfix-2.1.x (Nov 18 2026 11:55:10) MACHINE_TYPE:MarlinSim} on
 * {@code localhost:8099}. Two numbered runs over two sockets: the inserted {@code M27} answered
 * {@code Not SD printing} / {@code ok N3 P15 B3}, numbering stayed 1:1 and in order, the interleaved
 * run less its insertion was identical to the control, and neither produced an {@code Error:} or a
 * {@code Resend:}. Suppressing the tick would mean this scheduler reading whether the session's tail
 * has fired, and {@code PrinterState.handshakeTailStarted} is confined to the aggregate thread by
 * design - a reader on another thread is a design change rather than a field modifier, the wrong
 * price for one harmless block. What would change it: evidence the extra block can displace or
 * renumber a handshake block, or a real firmware that answers it differently.
 */
@Slf4j
@RequiredArgsConstructor
public class SdStatusPoll {

    private final PrinterDirectory directory;
    private final PrinterReactorManager reactors;
    private final SdUploader uploads;

    @Scheduled(fixedDelayString = "${p3d.printer.sd-status-poll-interval:3000}")
    public void askEveryCard() {
        for (var entry : directory.all()) {
            var reactor = reactors.runtimeOf(entry.id());
            if (reactor == null || !reactor.linked() || !reactor.profile().hasSdCard()
                    || uploads.writing(entry.id()) || reactor.autotuning()) {
                continue;
            }
            reactor.handle(List.of(new ReportSDPrintStatus()))
                    .subscribe(ignored -> {
                    }, cause -> log.debug("the SD status poll of {} ended in {}",
                            entry.id(), cause.toString()));
        }
    }
}
