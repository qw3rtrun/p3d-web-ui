package org.qw3rtrun.p3d.core;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.qw3rtrun.p3d.api.model.ConnectionDetails;
import org.qw3rtrun.p3d.g.marlin.event.BareTemperatureRs;
import org.qw3rtrun.p3d.g.marlin.event.HeaterReading;
import org.qw3rtrun.p3d.terminal.TerminalManager;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.scheduler.Schedulers;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Issue #235: an event on {@code updates()} costs no INFO line, however many subscribers watch it. */
class PrinterReactorLoggingTest {

    private final Logger logger = (Logger) LoggerFactory.getLogger(PrinterReactor.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private Level previous;

    private PrinterState printer;
    private PrinterReactor reactor;

    @BeforeEach
    void build() {
        previous = logger.getLevel();
        logger.setLevel(Level.INFO);
        appender.start();
        logger.addAppender(appender);
        printer = new PrinterState(UUID.randomUUID());
        reactor = new PrinterReactor(new TerminalManager(new ConnectionDetails("localhost", 1)),
                printer, event -> {
        }, ConnectionPolicy.standard(), Schedulers.immediate(), Schedulers.parallel());
    }

    @AfterEach
    void letGo() {
        reactor.stop();
        logger.detachAppender(appender);
        logger.setLevel(previous);
    }

    @Test
    void anEventReachingTwoSubscribersLogsNothingAtInfo() {
        Disposable first = reactor.updates().subscribe();
        Disposable second = reactor.updates().subscribe();
        for (int i = 0; i < 5; i++) {
            printer.onEvent(temperature("21" + i + ".00"));
        }
        first.dispose();
        second.dispose();

        var perEvent = appender.list.stream()
                .filter(e -> e.getLevel().isGreaterOrEqual(Level.INFO))
                .map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.startsWith("<- "))
                .toList();
        assertEquals(java.util.List.of(), perEvent, "one INFO line per subscriber per event");
    }

    private static BareTemperatureRs temperature(String hotend) {
        return new BareTemperatureRs(new HeaterReading(new BigDecimal(hotend), new BigDecimal("210.00"), 127),
                null, null, null, null, null, null, Map.of());
    }
}
