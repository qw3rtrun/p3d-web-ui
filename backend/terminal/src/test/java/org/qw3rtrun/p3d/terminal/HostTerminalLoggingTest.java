package org.qw3rtrun.p3d.terminal;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.turbo.TurboFilter;
import ch.qos.logback.core.read.ListAppender;
import ch.qos.logback.core.spi.FilterReply;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.Marker;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Issue #235: a print costs the logs nothing per block at the production level. Two halves, on the
 * same {@code Sinks} wire as {@link HostTerminalTest}:
 *
 * <ul>
 *   <li>a Logback {@link TurboFilter} records every logging <em>call</em> - it is consulted before
 *       the level check, so it sees the arguments an eager call already built even when the line is
 *       off, which is what makes it proof that nothing was formatted for a disabled level;</li>
 *   <li>a {@link ListAppender} counts what was actually logged at INFO and above, which must be the
 *       same for a 5-block print as for a 50-block one.</li>
 * </ul>
 *
 * The {@code #traffic} logger is not watched: it is the wire log, one DEBUG line per wire line, and
 * its {@code <- ok} arguments are the raw text by design.
 */
class HostTerminalLoggingTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private static final String HOST_TERMINAL = HostTerminal.class.getName();
    private static final String TRAFFIC = HOST_TERMINAL + "#traffic";
    private static final String PUBLISHER_QUEUE = PublisherQueue.class.getName();

    private record Call(Level level, String format, List<Object> params) {
    }

    private final LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
    private final Logger terminalLogger = (Logger) LoggerFactory.getLogger(HOST_TERMINAL);
    private final Logger queueLogger = (Logger) LoggerFactory.getLogger(PUBLISHER_QUEUE);
    private Level terminalLevel;
    private Level queueLevel;

    private final List<Call> calls = Collections.synchronizedList(new ArrayList<>());
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

    private final TurboFilter recorder = new TurboFilter() {
        @Override
        public FilterReply decide(Marker marker, ch.qos.logback.classic.Logger logger, Level level,
                                  String format, Object[] params, Throwable t) {
            String name = logger.getName();
            if (name.startsWith(HOST_TERMINAL) && !name.equals(TRAFFIC) || name.equals(PUBLISHER_QUEUE)) {
                calls.add(new Call(level, format, params == null ? List.of() : Arrays.asList(params)));
            }
            return FilterReply.NEUTRAL;
        }
    };

    @BeforeEach
    void installRecorders() {
        terminalLevel = terminalLogger.getLevel();
        queueLevel = queueLogger.getLevel();
        terminalLogger.setLevel(Level.INFO);
        queueLogger.setLevel(Level.INFO);
        recorder.setContext(context);
        recorder.start();
        context.addTurboFilter(recorder);
        logged.setContext(context);
        logged.start();
        terminalLogger.addAppender(logged);
        queueLogger.addAppender(logged);
    }

    @AfterEach
    void restoreLogging() {
        terminalLogger.detachAppender(logged);
        queueLogger.detachAppender(logged);
        logged.stop();
        context.getTurboFilterList().remove(recorder);
        recorder.stop();
        terminalLogger.setLevel(terminalLevel);
        queueLogger.setLevel(queueLevel);
    }

    /**
     * One print of {@code blocks} plain blocks through to completion, every block answered - a bare
     * {@code ok} mostly and Marlin's advanced form every fifth - returning what was logged at INFO
     * and above during it.
     */
    private List<String> print(int blocks) {
        logged.list.clear();
        Sinks.Many<String> wire = Sinks.many().multicast().onBackpressureBuffer();
        AtomicInteger written = new AtomicInteger();
        var terminal = new HostTerminal(wire::asFlux, out -> Flux.from(out)
                .map(bytes -> new String(bytes, StandardCharsets.US_ASCII))
                .doOnNext(b -> written.incrementAndGet())
                .then());
        terminal.messageFlux().subscribe();
        var source = Flux.range(1, blocks).map(i -> "G1 X" + i);

        StepVerifier.create(terminal.start(source))
                .then(() -> {
                    wire.tryEmitNext("ok\n"); // the session's M110 N0
                    for (int n = 1; n <= blocks; n++) {
                        wire.tryEmitNext(n % 5 == 0 ? "ok N" + n + " P15 B1\n" : "ok\n");
                    }
                })
                .expectComplete()
                .verify(TIMEOUT);
        assertEquals(blocks + 1, written.get(), "the M110 and every block reach the wire");
        terminal.stop();

        return logged.list.stream()
                .filter(e -> e.getLevel().isGreaterOrEqual(Level.INFO))
                .map(e -> e.getLevel() + " " + e.getFormattedMessage())
                .toList();
    }

    @Test
    void aPrintFormatsNothingAndLogsNothingPerBlockAtInfo() {
        List<String> five = print(5);
        List<String> fifty = print(50);

        List<Call> eager;
        synchronized (calls) {
            eager = calls.stream()
                    .filter(c -> c.params().stream().anyMatch(p -> p instanceof String s
                            && (s.startsWith("(s=") || s.startsWith("ok"))))
                    .toList();
        }
        assertAll(
                () -> assertTrue(eager.isEmpty(), eager.size() + " logging call(s) were handed a pre-formatted report"
                + " or a pre-encoded ok, e.g. " + eager.stream().limit(3).toList()),
                () -> assertEquals(five.size(), fifty.size(), "INFO+ lines grew with the print: 5 blocks logged "
                + five.size() + ", 50 blocks logged " + fifty.size() + "; e.g. "
                + fifty.stream().limit(3).toList()));
    }
}
