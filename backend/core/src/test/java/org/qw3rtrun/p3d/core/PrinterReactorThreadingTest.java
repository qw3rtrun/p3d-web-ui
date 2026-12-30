package org.qw3rtrun.p3d.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.qw3rtrun.p3d.api.control.ControlOutcome;
import org.qw3rtrun.p3d.api.model.ConnectionDetails;
import org.qw3rtrun.p3d.api.model.ConnectionStatus;
import org.qw3rtrun.p3d.api.model.MachineConnectionState;
import org.qw3rtrun.p3d.api.model.MachineProfile;
import org.qw3rtrun.p3d.api.model.MachineSpec;
import org.qw3rtrun.p3d.api.msg.ConnectCmd;
import org.qw3rtrun.p3d.api.msg.EventMessage;
import org.qw3rtrun.p3d.api.msg.MFirmwareReportedEvent;
import org.qw3rtrun.p3d.api.msg.MRegisteredEvent;
import org.qw3rtrun.p3d.api.msg.ManagementEvent;
import org.qw3rtrun.p3d.g.marlin.event.FirmwareInfoRs;
import org.qw3rtrun.p3d.g.marlin.event.HeaterReading;
import org.qw3rtrun.p3d.g.protocol.GRq;
import org.qw3rtrun.p3d.terminal.GSender;
import org.qw3rtrun.p3d.terminal.HostTerminal;
import org.qw3rtrun.p3d.terminal.TerminalManager;
import org.springframework.context.ApplicationEventPublisher;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.net.ConnectException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A printer gets its own thread, its listeners get another one, and everything that moves the
 * aggregate happens on the first of them - issues #54 and #80. Before #54, every
 * {@code PrinterReactor} was handed {@code Schedulers.single()} (the JVM-wide shared scheduler, not
 * a fresh thread), so every machine's replies, every command and every roster
 * {@code @Transactional} write shared one thread - invisible with one printer in the test farm,
 * the farm's bottleneck with forty auto-reporting once a second.
 *
 * <p>Eight properties, each with a hard bound so a broken one fails rather than hangs. Isolation:
 * one machine's slow hop does not delay another's replies; a slow listener still sees one
 * aggregate's events in the order produced; a released printer leaves no thread behind, and does
 * not even when the release races another thread mid-emission. Confinement (#80, where #54 reached
 * the reply path only): a command arriving on a foreign thread is applied on the aggregate's
 * thread, so is what the retry chain's own hooks decide - whichever thread the retry companion
 * happens to call them from (#187) - and a disconnect racing a connect leaves no dial running.
 *
 * <p>Ordering is per aggregate and deliberately not global - nothing in the farm decides anything
 * from "A spoke before B" - so one test asserts in-order for a single machine and another asserts
 * two machines are explicitly not ordered against each other. The confinement tests assert on
 * thread <em>names</em>, which is possible only because {@link PrinterThreads#virtualPerPrinter()}
 * spells the whole UUID into them.
 */
class PrinterReactorThreadingTest {

    private final PrinterDirectory directory = new PrinterDirectory();

    private final Map<UUID, PrinterState> aggregates = new ConcurrentHashMap<>();

    // frees any listener this test deliberately parked; counted down before teardown runs, so a
    // failed assertion ends the test instead of leaving a stuck listener blocking teardown.
    private final CountDownLatch release = new CountDownLatch(1);

    private final List<Runnable> teardown = new CopyOnWriteArrayList<>();

    @AfterEach
    void letGo() {
        release.countDown();
        teardown.forEach(Runnable::run);
    }

    private UUID theFarmHas(String name) {
        var id = UUID.randomUUID();
        directory.onRegistered(new MRegisteredEvent(id, name, "localhost", 8099,
                MachineProfile.unknown(), MachineSpec.undeclared(),
                MachineConnectionState.OFFLINE, LocalDateTime.now()));
        return id;
    }

    private PrinterState aggregate(UUID id) {
        return aggregates.computeIfAbsent(id, PrinterState::new);
    }

    // a distinguishable reply the aggregate will not suppress: PrinterState.on(FirmwareInfoRs) only
    // announces a changed profile, so each needs a different firmware string.
    private static FirmwareInfoRs firmware(String which) {
        return new FirmwareInfoRs(Map.of("FIRMWARE_NAME", which));
    }

    /** Which machine an event published to the application bus is about, or null. */
    private static UUID machineIn(Object event) {
        return switch (event) {
            case EventMessage message -> message.id();
            case ManagementEvent management -> management.getMachineId();
            default -> null;
        };
    }

    private PrinterReactorManager managerOn(PrinterThreads threads, ApplicationEventPublisher roster) {
        return new PrinterReactorManager(directory, this::aggregate, roster,
                ConnectionPolicy.standard(), threads, Schedulers.parallel());
    }

    // opens a machine's runtime and keeps every update, dropping the replay seed (the current
    // connection state every subscriber gets on attach) - waiting for it also proves the
    // subscription is live before the test emits anything.
    private LinkedBlockingQueue<EventMessage> watch(PrinterReactorManager manager, UUID id)
            throws InterruptedException {
        var seen = new LinkedBlockingQueue<EventMessage>();
        Disposable subscription = manager.openReactor(id).updates().subscribe(seen::add);
        teardown.add(subscription::dispose);
        assertNotNull(seen.poll(10, TimeUnit.SECONDS),
                "the replay seed never arrived, so nothing is watching " + id);
        return seen;
    }

    /**
     * One machine's slow hop does not delay another machine's replies - and does not delay its own.
     * Machine A's roster listener is held on a latch (standing in for a slow {@code @Transactional}
     * write); machine B's reply then has to reach B's own subscriber while A's listener is stuck.
     * Replies are driven onto each machine's own aggregate scheduler, the same hop
     * {@code PrinterReactor.gEvent()} makes with {@code publishOn(executor)} - faithful only because
     * if both printers shared one scheduler (as before #54, and as
     * {@link PrinterThreads#shared(reactor.core.scheduler.Scheduler)} still arranges), B's reply
     * would queue behind A's stuck task and the test would hang rather than fail correctly. The
     * second half asserts A's own replies keep flowing while A's own listener is stuck (property 2,
     * reusing the same stuck listener). It checks what arrived, not how many: counting two messages
     * would pass today only because {@code PrinterState.heard()} happens to announce nothing for an
     * {@code OFFLINE} machine, and a lifecycle change nearby could make {@code alpha-1} alone produce
     * two while {@code alpha-2} never arrives, with the count still passing.
     */
    @Test
    void oneMachinesStuckListenerDelaysNeitherTheOtherMachineNorItsOwnReplies() throws Exception {
        var alpha = theFarmHas("alpha");
        var beta = theFarmHas("beta");
        var threads = new Recorded(PrinterThreads.virtualPerPrinter());
        var listenerIsStuck = new CountDownLatch(1);
        var manager = managerOn(threads, event -> {
            if (alpha.equals(machineIn(event))) {
                listenerIsStuck.countDown();
                park(release);
            }
        });
        teardown.add(() -> {
            manager.release(alpha);
            manager.release(beta);
        });

        var fromAlpha = watch(manager, alpha);
        var fromBeta = watch(manager, beta);

        threads.aggregateOf(alpha).schedule(() -> aggregate(alpha).onEvent(firmware("alpha-1")));
        assertTrue(listenerIsStuck.await(10, TimeUnit.SECONDS),
                "alpha's roster listener was never reached, so nothing is being held and the rest "
                        + "of this test would prove nothing");

        threads.aggregateOf(beta).schedule(() -> aggregate(beta).onEvent(firmware("beta-1")));
        var betasReply = fromBeta.poll(5, TimeUnit.SECONDS);
        assertNotNull(betasReply, "beta's reply never reached beta's subscriber while alpha's "
                + "listener was held - the farm is back on one thread");
        assertEquals(beta, betasReply.id());

        threads.aggregateOf(alpha).schedule(() -> aggregate(alpha).onEvent(firmware("alpha-2")));
        var secondFromAlpha = drain(fromAlpha, 2, Duration.ofSeconds(5));
        assertTrue(carries(secondFromAlpha, alpha, firmware("alpha-2")),
                "alpha's own replies have to keep flowing while alpha's listener is stuck: a "
                        + "listener is not allowed to stop the machine it is listening to. "
                        + "Expected alpha-2's FirmwareInfoRs on alpha's stream; it carried "
                        + secondFromAlpha);
    }

    // whether one machine's stream actually carried this reply, rather than that many arrived.
    private static boolean carries(List<EventMessage> messages, UUID machine, Object event) {
        return messages.stream()
                .anyMatch(message -> machine.equals(message.id()) && event.equals(message.event()));
    }

    /**
     * A few hundred events out of one aggregate reach a slow listener in the order it produced them -
     * held by each machine having exactly one listener consumer thread, not by {@code @Async} (a
     * {@code ThreadPoolTaskExecutor} with more than one thread reorders freely). Asserted on the
     * roster's facts, not the farm stream: the farm queue is bounded and allowed to drop (and will,
     * genuinely, at three hundred events against a slow listener), while the roster queue is
     * lossless, so it alone can promise "exactly these, in exactly this order". Uses
     * {@code FirmwareInfoRs} because the aggregate emits one per distinct firmware string with no
     * socket, retry or clock needed.
     */
    @Test
    void oneAggregatesEventsReachASlowListenerInOrder() throws Exception {
        var machine = theFarmHas("alpha");
        var events = 300;
        var heard = new ArrayList<String>();
        var all = new CountDownLatch(events);
        var manager = managerOn(PrinterThreads.virtualPerPrinter(), event -> {
            if (event instanceof MFirmwareReportedEvent report) {
                // slow enough that two consumer threads would overtake each other; short enough that
                // three hundred of these are a fraction of a second.
                LockSupport.parkNanos(300_000L);
                heard.add(report.firmware().get("FIRMWARE_NAME"));
                all.countDown();
            }
        });
        teardown.add(() -> manager.release(machine));
        manager.openReactor(machine);

        var produced = new ArrayList<String>();
        for (var i = 0; i < events; i++) {
            var which = "Marlin 2.1." + i;
            produced.add(which);
            aggregate(machine).onEvent(firmware(which));
        }

        assertTrue(all.await(30, TimeUnit.SECONDS),
                "only " + (events - all.getCount()) + " of " + events
                        + " roster facts arrived - the lossless hand-off dropped some");
        assertEquals(produced, heard,
                "the roster saw this machine's facts in a different order from the one the "
                        + "aggregate decided them in");
    }

    /**
     * A released printer leaves no thread behind - a scheduler created per reactor and never
     * disposed is a thread per deleted printer, the same leak {@code release()} closes for sockets
     * and sinks. Platform threads stand in for virtual ones, the only dishonest part: virtual threads
     * are not enumerable by any supported API, but {@code stop()} disposing the scheduler and
     * {@code shutdownNow()} terminating the executor's worker is identical either way, so
     * {@code Thread.ofPlatform()...daemon()} (daemon, so a leak fails rather than hangs the JVM)
     * stands in for {@code Thread.ofVirtual()}. {@link #bothSchedulersOfAReleasedPrinterAreDisposed()}
     * is the production-exact half of the same claim.
     */
    @Test
    void aReleasedPrinterLeavesNoThreadBehind() throws Exception {
        var machine = theFarmHas("alpha");
        var aggregateThread = "p3d-printer-" + machine;
        var listenerThread = "p3d-listener-" + machine;
        var threads = new Recorded(new PrinterThreads() {

            @Override
            public Scheduler aggregateOf(UUID printer) {
                return platform("p3d-printer-" + printer);
            }

            @Override
            public Scheduler listenersOf(UUID printer) {
                return platform("p3d-listener-" + printer);
            }
        });
        var manager = managerOn(threads, event -> {
        });
        teardown.add(() -> manager.release(machine));

        var reactor = manager.openReactor(machine);
        // a single-thread executor's thread exists once given something to do: a connection query
        // subscribes on the aggregate's, an event puts items on the listener hand-off.
        assertNotNull(reactor.connection().block(Duration.ofSeconds(10)));
        aggregate(machine).onEvent(firmware("Marlin 2.1.2"));
        assertTrue(awaitThread(aggregateThread, true), "the aggregate's thread was never started");
        assertTrue(awaitThread(listenerThread, true), "the listener's thread was never started");

        manager.release(machine);

        assertTrue(awaitThread(aggregateThread, false),
                "the aggregate's thread outlived the printer it was named for");
        assertTrue(awaitThread(listenerThread, false),
                "the listener's thread outlived the printer it was named for");
    }

    // the production factory's own schedulers are the ones disposed - nothing substituted, recorded
    // on the way out so the test holds the same two objects the reactor was given.
    @Test
    void bothSchedulersOfAReleasedPrinterAreDisposed() throws Exception {
        var machine = theFarmHas("alpha");
        var threads = new Recorded(PrinterThreads.virtualPerPrinter());
        var manager = managerOn(threads, event -> {
        });
        teardown.add(() -> manager.release(machine));

        var reactor = manager.openReactor(machine);
        assertNotNull(reactor.connection().block(Duration.ofSeconds(10)));
        assertFalse(threads.aggregateOf(machine).isDisposed(),
                "nothing has released this printer yet, so the test below would prove nothing");

        manager.release(machine);

        assertTrue(awaitDisposed(threads.aggregateOf(machine)),
                "the aggregate's scheduler was never disposed, so its thread is still there");
        assertTrue(awaitDisposed(threads.listenersOf(machine)),
                "the listener's scheduler was never disposed, so its thread is still there");
    }

    /**
     * A release that lands while another thread is emitting still completes the update stream - one
     * thread later than the bug {@code disposeWhenIdle} closed. {@code stop()} only parks a
     * {@code StreamEnd} in the outbox, and {@code Outbox.emit} drains only when nobody else already
     * is; a machine deleted mid-conversation has its own thread inside that loop publishing a reply,
     * so {@code stop()} returns with the marker still queued, the disposal runs at once on an empty
     * queue, and the {@code onComplete} produced a moment later by the other thread is submitted to a
     * scheduler that has already gone - a browser on a just-deleted printer then waits forever.
     * {@code PrinterReactorManagerTest.aReleasedReactorCompletesItsUpdateStream} does not catch this
     * because nothing else is emitting there and the ordering comes out right by accident. The
     * collision is forced, not hoped for, the way {@code PrinterReactorEmissionTest} forces its own:
     * a subscriber blocks inside {@code tryEmitNext}, holding the emitting thread inside the drain,
     * while the release happens from this thread.
     *
     * @see #onTheCallersThread()
     */
    @Test
    void aStopThatRacesAnEmissionStillCompletesTheUpdateStream() throws Exception {
        var machine = theFarmHas("alpha");
        var threads = new Recorded(onTheCallersThread());
        var manager = managerOn(threads, event -> {
        });
        var insideTheSink = new CountDownLatch(1);
        var releaseHasReturned = new CountDownLatch(1);
        var completed = new CountDownLatch(1);
        var failed = new AtomicReference<Throwable>();
        var seen = new LinkedBlockingQueue<EventMessage>();
        // first, so a failed assertion frees the held thread before anything else tears down.
        teardown.add(releaseHasReturned::countDown);
        teardown.add(() -> manager.release(machine));

        Disposable subscription = manager.openReactor(machine).updates().subscribe(
                message -> {
                    seen.add(message);
                    if (message.event() instanceof FirmwareInfoRs) {
                        insideTheSink.countDown();
                        park(releaseHasReturned);
                    }
                },
                failed::set,
                completed::countDown);
        teardown.add(subscription::dispose);
        assertNotNull(seen.poll(10, TimeUnit.SECONDS),
                "the replay seed never arrived, so nothing is watching " + machine);

        var emitting = new Thread(() -> aggregate(machine).onEvent(firmware("alpha-1")), "held-emitter");
        emitting.start();
        assertTrue(insideTheSink.await(10, TimeUnit.SECONDS),
                "no thread is held inside the outbox, so the release below would publish the "
                        + "StreamEnd itself and this test would prove nothing");

        manager.release(machine);
        releaseHasReturned.countDown();
        emitting.join(TimeUnit.SECONDS.toMillis(15));

        assertTrue(completed.await(10, TimeUnit.SECONDS),
                "the update stream of a released printer never completed"
                        + (failed.get() == null ? "" : " - it failed with " + failed.get())
                        + ", so a browser watching this deleted machine is still waiting. It saw "
                        + seen);
        assertTrue(awaitDisposed(threads.aggregateOf(machine)),
                "the aggregate's scheduler was never disposed, so its thread is still there");
        assertTrue(awaitDisposed(threads.listenersOf(machine)),
                "the listener's scheduler was never disposed, so its thread is still there");
    }

    /**
     * A command arriving on a foreign thread is applied on the aggregate's thread - the command-path
     * mirror of {@link #oneMachinesStuckListenerDelaysNeitherTheOtherMachineNorItsOwnReplies()},
     * which only ever proved it for replies. Issue #80: {@code handleConnectCmd} and
     * {@code declared} used to touch the aggregate from whoever called them (an HTTP worker and the
     * roster's {@code boundedElastic} worker respectively), so "one aggregate, one thread" was half
     * true and the next reader of {@link PrinterThreads} had no way to tell which half.
     *
     * <p>Asserted on the thread the aggregate was actually touched from, which is assertable only
     * because {@code PrinterThreads.virtualPerPrinter()} names it {@code p3d-printer-<uuid>} in
     * full. The dial never answers, so the only touches are the ones the two calls make:
     * {@code handle(ConnectCmd)}, {@code connect()}'s own {@code wantsToBeConnected()} gate, and
     * {@code declared(spec)}. No socket, no retry, nothing to time out on.
     */
    @Test
    void aCommandArrivingOnAForeignThreadIsAppliedOnTheAggregatesThread() throws Exception {
        var machine = UUID.randomUUID();
        var watched = new Watched(machine, 3);
        var threads = new Recorded(PrinterThreads.virtualPerPrinter());
        var reactor = reactorOver(machine, watched, new ScriptedDial(Mono.never()), threads);

        onAThreadCalled("foreign-connect", () -> reactor.handleConnectCmd(new ConnectCmd(true)));
        onAThreadCalled("foreign-declare", () -> reactor.declared(MachineSpec.undeclared()));

        assertTrue(watched.counted.await(10, TimeUnit.SECONDS),
                "the aggregate was touched only " + watched.touches.size() + " times, so the "
                        + "assertion below would prove nothing. It saw " + watched.touches);
        assertEquals(Set.of("p3d-printer-" + machine), Set.copyOf(watched.threads()),
                "a command has to reach the aggregate on the aggregate's own thread; these did "
                        + "not: " + watched.touches);
    }

    /**
     * A disconnect that races a connect leaves no dial running - issue #80's own acceptance,
     * decided rather than raced. The interleaving is forced with latches instead of hoped for: the
     * aggregate is held inside {@code handle(ConnectCmd(true))} until the disconnect has been
     * issued from another thread, which is the exact ordering the unconfined version loses on.
     *
     * <p>Unconfined, the disconnect runs to completion on the caller's thread while the connect is
     * still half-applied - it finds {@code attempts} null, disposes nothing, and the connect then
     * dials a machine the operator has just told to stop, with nothing left to cancel it.
     * Confined, the disconnect is a task queued behind the connect on the one aggregate thread, so
     * it runs second and disposes the chain the connect started. Both decisions are made; only one
     * of them is last, and that is the whole of what serialising buys.
     *
     * <p>Quiescence is a barrier task on the same executor rather than a sleep: single-threaded and
     * FIFO, so a task submitted after the disconnect cannot run before it.
     */
    @Test
    void aDisconnectThatRacesAConnectLeavesNoDialRunning() throws Exception {
        var machine = UUID.randomUUID();
        var connectIsBeingApplied = new CountDownLatch(1);
        var disconnectHasBeenIssued = new CountDownLatch(1);
        var watched = new Watched(machine, 1) {

            @Override
            public void handle(ConnectCmd cmd) {
                if (cmd.connect()) {
                    connectIsBeingApplied.countDown();
                    park(disconnectHasBeenIssued);
                }
                super.handle(cmd);
            }
        };
        teardown.add(disconnectHasBeenIssued::countDown);
        var dial = new ScriptedDial(Mono.never());
        var threads = new Recorded(PrinterThreads.virtualPerPrinter());
        var reactor = reactorOver(machine, watched, dial, threads);

        var connector = onAThreadCalled("connector",
                () -> reactor.handleConnectCmd(new ConnectCmd(true)));
        assertTrue(connectIsBeingApplied.await(10, TimeUnit.SECONDS),
                "nothing is held mid-connect, so there is no race here to decide");
        reactor.handleConnectCmd(new ConnectCmd(false));
        disconnectHasBeenIssued.countDown();
        connector.join(TimeUnit.SECONDS.toMillis(15));
        assertTrue(quiet(threads.aggregateOf(machine)),
                "the aggregate's thread never drained what this test put on it");
        // a second barrier, because since #127 shutting the socket is a task of its own: the
        // disconnect sends this session's goodbye first and queues the close behind the flush, so
        // the close is submitted while the first barrier is already ahead of it in the queue. One
        // thread, FIFO, so a second barrier is strictly after it - no sleep and no hoping.
        assertTrue(quiet(threads.aggregateOf(machine)),
                "the aggregate's thread never drained the close the disconnect queued");

        assertEquals(0, dial.live.get(),
                "a dial was still running after the operator said disconnect - the connect that "
                        + "raced it started a chain the disconnect had already decided not to want, "
                        + "and nothing is left to cancel it");
        assertFalse(watched.wantsToBeConnected(),
                "the disconnect was issued second, so it is the decision that stands");
    }

    /**
     * The retry chain <em>moves</em> the aggregate on the aggregate's thread too, which is the half
     * issue #80's own list of three offenders missed. {@code doBeforeRetry(signal -> onOffline(...))}
     * and {@code doOnError(cause -> onGaveUp(...))} are the two hooks that write, and both reach
     * {@link PrinterState} through {@code executor} rather than from whatever thread the retry
     * companion happens to be running on.
     *
     * <p><strong>Asserted on the two writes alone, and that is the fix for #187 rather than a
     * loosening.</strong> This test used to assert that <em>every</em> touch the retry chain makes
     * is on this machine's thread, including {@code filter(cause -> wantsToBeConnected())}'s read -
     * and that was flaky, because where a companion hook runs is not something {@code retryWhen}
     * promises. {@link #aRetryHookRunningOnTheBackoffSchedulerStillMovesTheAggregateOnItsOwnThread()}
     * is the deterministic form of the interleaving that caught it, and the authority on why a read
     * is allowed where a write is not.
     */
    @Test
    void theRetryChainMovesTheAggregateOnTheAggregatesThread() throws Exception {
        var machine = UUID.randomUUID();
        var watched = new Watched(machine, 1);
        var threads = new Recorded(PrinterThreads.virtualPerPrinter());
        var refused = new ScriptedDial(Mono.error(() -> new ConnectException("Connection refused")));
        var reactor = new PrinterReactor(refused, watched, event -> {
        }, new ConnectionPolicy(2, Duration.ofMillis(1), Duration.ofMillis(5)),
                threads.aggregateOf(machine), threads.listenersOf(machine), Schedulers.parallel());
        teardown.add(reactor::stop);

        reactor.handleConnectCmd(new ConnectCmd(true));

        assertTrue(watched.gaveUp.await(10, TimeUnit.SECONDS),
                "the attempts never ran out, so the retry hooks under test never fired. The "
                        + "aggregate saw " + watched.touches);
        assertEquals(Set.of("p3d-printer-" + machine),
                Set.copyOf(watched.threadsOf("onOffline", "onGaveUp")),
                "the retry's own hooks have to move the aggregate on its thread as well; these "
                        + "did not: " + watched.touches);
    }

    /**
     * A retry hook running on the backoff scheduler still moves the aggregate on the aggregate's
     * own thread - issue #187, and the interleaving is forced rather than waited for.
     *
     * <p><strong>Where a {@code retryWhen} companion hook runs is not the thread that delivered the
     * failure, and {@code publishOn} cannot make it so.</strong> {@code RetryBackoffSpec} is a
     * {@code concatMap} over the failure signals: it calls {@code filter} and {@code doBeforeRetry}
     * from that drain loop, and the drain loop is entered by whichever of two threads gets there
     * first - the one delivering the next failure (this machine's own, thanks to
     * {@code publishOn(executor)}), or the one that completed the previous backoff and is still
     * inside {@code resubscribe} (the {@code retries} scheduler's). Normally the first wins by
     * microseconds, which is why the old assertion passed ~11 runs in 12 and failed in CI under load.
     *
     * <p>Forced here: the dial holds the resubscribing thread inside its own {@code doFinally} -
     * which {@code FluxDoFinally} runs <em>after</em> propagating the error, so the refusal has
     * already been handed to {@code executor} - until this machine's thread has drained it. The
     * failure signal is therefore queued on the companion while the backoff thread owns the next
     * drain, so {@code onOffline} (attempt 2) and {@code onGaveUp} (attempt 3) are both reached from
     * {@code backoff-1}. Against the unconfined version this fails every run naming that thread.
     *
     * <p><strong>{@code filter}'s read is deliberately still answered from the companion's thread</strong>
     * and asserted to have been, so the force cannot silently stop working. A predicate decides
     * synchronously whether another dial happens, so hopping it would mean blocking a scheduler
     * thread for an answer; it is one volatile read of {@code ConnectionLifecycle.wanted}, on the
     * same terms as {@code linked()}, and the cost of reading it a microsecond stale is one dial
     * that {@code connect()}'s own gate and the disconnect behind it already undo. The writes have
     * no such excuse: {@code PrinterState.onOffline}/{@code onGaveUp} null out {@code g}, a
     * <em>plain</em> field every command arm reads on this machine's thread.
     */
    @Test
    void aRetryHookRunningOnTheBackoffSchedulerStillMovesTheAggregateOnItsOwnThread()
            throws Exception {
        var machine = UUID.randomUUID();
        var aggregateThread = "p3d-printer-" + machine;
        var watched = new Watched(machine, 1);
        var threads = new Recorded(PrinterThreads.virtualPerPrinter());
        var executor = threads.aggregateOf(machine);
        // a scheduler of its own rather than Schedulers.parallel(), so a hook that ran on it is
        // named in the failure message instead of being one of N shared workers.
        var backoff = Schedulers.newSingle("backoff");
        teardown.add(backoff::dispose);
        var refused = new HeldDial(executor);
        var reactor = new PrinterReactor(refused, watched, event -> {
        }, new ConnectionPolicy(3, Duration.ofMillis(1), Duration.ofMillis(5)),
                executor, threads.listenersOf(machine), backoff);
        teardown.add(reactor::stop);

        reactor.handleConnectCmd(new ConnectCmd(true));

        assertTrue(watched.gaveUp.await(15, TimeUnit.SECONDS),
                "the attempts never ran out, so the retry hooks under test never fired. The "
                        + "aggregate saw " + watched.touches);
        assertTrue(watched.threadsOf("wantsToBeConnected").stream()
                        .anyMatch(thread -> !aggregateThread.equals(thread)),
                "every retry hook still ran on the aggregate's own thread, so the interleaving "
                        + "this test exists to force did not happen and the assertion below would "
                        + "prove nothing. The aggregate saw " + watched.touches);
        assertEquals(Set.of(aggregateThread), Set.copyOf(watched.threadsOf("onOffline", "onGaveUp")),
                "a retry hook may run on the backoff scheduler, but what it does to the aggregate "
                        + "may not; these did: " + watched.touches);
    }

    /**
     * A dial that always refuses, and from the second attempt on holds the thread that resubscribed
     * it until the aggregate's own thread has drained that refusal - see the test that uses it.
     *
     * <p>The barrier is a task of the test's own on the aggregate's scheduler, not a sleep: the
     * refusal was handed to that scheduler before this callback ran, and the scheduler is
     * single-threaded and FIFO, so a marker queued now cannot run before it.
     */
    private static final class HeldDial extends TerminalManager {

        private final Scheduler aggregate;
        private final AtomicInteger attempts = new AtomicInteger();

        private HeldDial(Scheduler aggregate) {
            super(new ConnectionDetails("localhost", 1));
            this.aggregate = aggregate;
        }

        @Override
        public Mono<HostTerminal> connect() {
            return Mono.<HostTerminal>error(() -> new ConnectException("Connection refused"))
                    .doFinally(signal -> {
                        if (attempts.incrementAndGet() > 1) {
                            holdUntilTheAggregateHasCaughtUp();
                        }
                    });
        }

        private void holdUntilTheAggregateHasCaughtUp() {
            var drained = new CountDownLatch(1);
            try {
                aggregate.schedule(drained::countDown);
            } catch (RejectedExecutionException alreadyGone) {
                return;
            }
            park(drained);
        }
    }

    /**
     * A query arriving on a foreign thread reads the aggregate on the aggregate's thread - issue
     * #138, the read-side half of the same claim the two tests above make for the write side.
     * {@link PrinterReactor#connection()} and {@link PrinterReactor#state()} were
     * {@code Mono.defer(...).publishOn(executor)}, which moves where the answer is <em>delivered</em>
     * and not where the aggregate is <em>read</em>: a deferred supplier runs on whichever thread
     * subscribes. So both read from the caller's, while the class javadoc named three other methods
     * as the deliberate exceptions and therefore claimed these two were not.
     *
     * <p>Driven from a named foreign thread so a caller-thread read fails naming
     * {@code foreign-query} rather than passing by luck on the aggregate's own, and asserted on
     * thread names like the confinement tests above. The dial never answers and no other call here
     * reads either value, so the two recorded reads are these two queries alone.
     */
    @Test
    void aQueryArrivingOnAForeignThreadReadsTheAggregateOnTheAggregatesThread() throws Exception {
        var machine = UUID.randomUUID();
        var read = new Read(machine);
        var threads = new Recorded(PrinterThreads.virtualPerPrinter());
        var reactor = reactorOver(machine, read, new ScriptedDial(Mono.never()), threads);
        var status = new AtomicReference<ConnectionStatus>();
        var answered = new CountDownLatch(1);

        onAThreadCalled("foreign-query", () -> {
            status.set(reactor.connection().block(Duration.ofSeconds(10)));
            // empty, deliberately: nothing has reported a temperature, and state() answers with no
            // reading rather than a sentinel one. The read still happened.
            reactor.state().block(Duration.ofSeconds(10));
            answered.countDown();
        });

        assertTrue(answered.await(15, TimeUnit.SECONDS),
                "neither query answered, so there is nothing to assert about. The aggregate was "
                        + "read by " + read.readBy);
        assertNotNull(status.get(), "connection() answered nothing, so the assertion below would "
                + "be about a read that never happened");
        assertEquals(2, read.readBy.size(),
                "one read each is expected from connection() and state(); the aggregate saw "
                        + read.readBy);
        assertEquals(Set.of("p3d-printer-" + machine), Set.copyOf(read.readBy),
                "a query has to read the aggregate on the aggregate's own thread, the same as a "
                        + "command; these did not: " + read.readBy);
    }

    /** Runs {@code what} on a named thread of its own and returns it, started. */
    private Thread onAThreadCalled(String name, Runnable what) {
        var thread = new Thread(what, name);
        thread.start();
        return thread;
    }

    /** Waits for everything already queued on a single-threaded scheduler to have run. */
    private static boolean quiet(Scheduler scheduler) throws InterruptedException {
        var drained = new CountDownLatch(1);
        scheduler.schedule(drained::countDown);
        return drained.await(10, TimeUnit.SECONDS);
    }

    /** A reactor on this machine's own threads, with no manager and no socket in the way. */
    private PrinterReactor reactorOver(UUID machine, PrinterState aggregate, TerminalManager dial,
                                       PrinterThreads threads) {
        var reactor = new PrinterReactor(dial, aggregate, event -> {
        }, ConnectionPolicy.standard(), threads.aggregateOf(machine),
                threads.listenersOf(machine), Schedulers.parallel());
        teardown.add(reactor::stop);
        return reactor;
    }

    /**
     * An aggregate that records which thread touched it, and <em>which call</em> did - because the
     * two halves are held to different standards. Every public mutator is overridden, plus
     * {@code wantsToBeConnected()}, the one read {@code connect()} and the retry's own filter make
     * before deciding to dial. The reads deliberately answered from the caller's thread
     * ({@code blocksInFlight}, {@code linked}, {@code snapshot}) are <em>not</em> overridden, so
     * recording one would be a failure rather than noise.
     */
    private static class Watched extends PrinterState {

        /** One call into the aggregate: what was called, and the thread that called it. */
        private record Touch(String what, String thread) {

            @Override
            public String toString() {
                return what + " on " + thread;
            }
        }

        private final List<Touch> touches = new CopyOnWriteArrayList<>();
        private final CountDownLatch counted;
        private final CountDownLatch gaveUp = new CountDownLatch(1);

        private Watched(UUID id, int expected) {
            super(id);
            this.counted = new CountDownLatch(expected);
        }

        private void touched(String what) {
            touches.add(new Touch(what, Thread.currentThread().getName()));
            counted.countDown();
        }

        /** Every thread that touched the aggregate, in the order the touches happened. */
        private List<String> threads() {
            return touches.stream().map(Touch::thread).toList();
        }

        /** The same, for named calls only - how a test holds a mutation to a stricter rule than a read. */
        private List<String> threadsOf(String... what) {
            var wanted = Set.of(what);
            return touches.stream()
                    .filter(touch -> wanted.contains(touch.what()))
                    .map(Touch::thread)
                    .toList();
        }

        @Override
        public void handle(ConnectCmd cmd) {
            touched("handle(ConnectCmd)");
            super.handle(cmd);
        }

        @Override
        public void declared(MachineSpec spec) {
            touched("declared");
            super.declared(spec);
        }

        @Override
        public boolean wantsToBeConnected() {
            touched("wantsToBeConnected");
            return super.wantsToBeConnected();
        }

        @Override
        public void onEvent(Object event) {
            touched("onEvent");
            super.onEvent(event);
        }

        @Override
        public ControlOutcome onCommand(GRq<?> command) {
            touched("onCommand");
            return super.onCommand(command);
        }

        @Override
        public void onOnline(GSender sender) {
            touched("onOnline");
            super.onOnline(sender);
        }

        @Override
        public void onOffline(String why) {
            touched("onOffline");
            super.onOffline(why);
        }

        @Override
        public void onGaveUp(String why) {
            touched("onGaveUp");
            super.onGaveUp(why);
            gaveUp.countDown();
        }
    }

    /**
     * An aggregate that records which thread <em>read</em> it, where {@link Watched} records which
     * thread moved it. Kept separate rather than folded in: {@code getConnection()} is also what
     * {@code PrinterReactor.linked()} answers from, on the caller's thread by design, so recording
     * it belongs to the one test that knows nothing else is asking.
     */
    private static final class Read extends PrinterState {

        private final List<String> readBy = new CopyOnWriteArrayList<>();

        private Read(UUID id) {
            super(id);
        }

        @Override
        public ConnectionStatus getConnection() {
            readBy.add(Thread.currentThread().getName());
            return super.getConnection();
        }

        @Override
        public HeaterReading getTemperature() {
            readBy.add(Thread.currentThread().getName());
            return super.getTemperature();
        }
    }

    /**
     * A dial that answers with whatever it is given and counts how many chains are live at once -
     * {@code TerminalManager} is a class rather than an interface, and its constructor only builds a
     * {@code TcpClient}, so nothing here opens a socket.
     */
    private static final class ScriptedDial extends TerminalManager {

        private final Mono<HostTerminal> answer;
        private final AtomicInteger live = new AtomicInteger();

        private ScriptedDial(Mono<HostTerminal> answer) {
            super(new ConnectionDetails("localhost", 1));
            this.answer = answer;
        }

        @Override
        public Mono<HostTerminal> connect() {
            return answer.doOnSubscribe(subscription -> live.incrementAndGet())
                    .doFinally(signal -> live.decrementAndGet());
        }
    }

    /**
     * Production's scheduler with the caller's thread in place of its own - needed because the test
     * above needs two properties no stock scheduler has together: a subscriber running inline inside
     * {@code tryEmitNext} ({@code Schedulers.immediate()} gives this), and a disposal that actually
     * costs something ({@code immediate()}'s {@code dispose()} is a no-op). So this is production's
     * {@code Schedulers.fromExecutorService} with the same {@code dispose() -> shutdownNow()}, only
     * the thread pool underneath runs tasks on whoever submitted them - a task submitted after
     * {@code shutdownNow()} is refused with {@code RejectedExecutionException}, same as the real one,
     * so an {@code onComplete} submitted to a disposed scheduler never reaches anybody either way.
     */
    private static PrinterThreads onTheCallersThread() {
        return new PrinterThreads() {

            @Override
            public Scheduler aggregateOf(UUID printer) {
                return inline("p3d-printer-" + printer);
            }

            @Override
            public Scheduler listenersOf(UUID printer) {
                return inline("p3d-listener-" + printer);
            }
        };
    }

    private static Scheduler inline(String name) {
        return Schedulers.fromExecutorService(new CallerRuns(name), name);
    }

    /** An {@code ExecutorService} with no threads of its own that can still be shut down. */
    private static final class CallerRuns extends AbstractExecutorService {

        private final String name;
        private final AtomicBoolean down = new AtomicBoolean();

        private CallerRuns(String name) {
            this.name = name;
        }

        @Override
        public void execute(Runnable command) {
            if (down.get()) {
                throw new RejectedExecutionException(name + " has been shut down");
            }
            command.run();
        }

        @Override
        public void shutdown() {
            down.set(true);
        }

        @Override
        public List<Runnable> shutdownNow() {
            down.set(true);
            // nothing is ever queued, because nothing is ever deferred.
            return List.of();
        }

        @Override
        public boolean isShutdown() {
            return down.get();
        }

        @Override
        public boolean isTerminated() {
            return down.get();
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return down.get();
        }
    }

    /**
     * Remembers which scheduler each machine was handed, since the real factory hands out a new one
     * per call (deliberate in production - a reactor owns what it asked for) and a test otherwise has
     * no way to name the object under test. Single-use per machine: asking again after a release
     * returns the disposed one, which is what the disposal assertions want.
     */
    private static final class Recorded implements PrinterThreads {

        private final PrinterThreads delegate;
        private final Map<UUID, Scheduler> aggregates = new ConcurrentHashMap<>();
        private final Map<UUID, Scheduler> listeners = new ConcurrentHashMap<>();

        private Recorded(PrinterThreads delegate) {
            this.delegate = delegate;
        }

        @Override
        public Scheduler aggregateOf(UUID printer) {
            return aggregates.computeIfAbsent(printer, delegate::aggregateOf);
        }

        @Override
        public Scheduler listenersOf(UUID printer) {
            return listeners.computeIfAbsent(printer, delegate::listenersOf);
        }
    }

    // production's shape with a platform thread in it - see the test that uses it.
    private static Scheduler platform(String name) {
        return Schedulers.fromExecutorService(
                Executors.newSingleThreadExecutor(Thread.ofPlatform().name(name).daemon().factory()),
                name);
    }

    private static boolean awaitThread(String name, boolean present) throws InterruptedException {
        var deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            if (threadNames().contains(name) == present) {
                return true;
            }
            Thread.sleep(20);
        }
        return threadNames().contains(name) == present;
    }

    private static Set<String> threadNames() {
        return Thread.getAllStackTraces().keySet().stream()
                .map(Thread::getName)
                .collect(Collectors.toSet());
    }

    private static boolean awaitDisposed(Scheduler scheduler) throws InterruptedException {
        var deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            if (scheduler.isDisposed()) {
                return true;
            }
            Thread.sleep(20);
        }
        return scheduler.isDisposed();
    }

    /** Takes {@code wanted} items, or as many as arrive before the deadline. */
    private static List<EventMessage> drain(LinkedBlockingQueue<EventMessage> queue, int wanted,
                                            Duration within) throws InterruptedException {
        var taken = new ArrayList<EventMessage>();
        var deadline = System.nanoTime() + within.toNanos();
        while (taken.size() < wanted) {
            var remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                break;
            }
            var next = queue.poll(remaining, TimeUnit.NANOSECONDS);
            if (next == null) {
                break;
            }
            taken.add(next);
        }
        return taken;
    }

    /** Blocks the calling thread until {@link #letGo()} frees it, or the test has gone wrong. */
    private static void park(CountDownLatch until) {
        try {
            if (!until.await(30, TimeUnit.SECONDS)) {
                throw new AssertionError("a parked listener was never released");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
