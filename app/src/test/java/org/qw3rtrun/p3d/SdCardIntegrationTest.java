package org.qw3rtrun.p3d;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The card in the machine - issue #43's {@code SdCard} feature, and the one with the worst
 * history: the Storage tab shipped dead twice, once when its five buttons fell off a
 * {@code default} arm in {@code PrinterState.onCommand} and once more, after that was fixed, when
 * its replies reached the host and never the browser. Every layer looked right both times, every
 * test passed, and both took a live run to find - so each test here asserts <em>both</em> ends of
 * one round trip, the command and the event, because either alone would have passed throughout.
 *
 * <p>The configuration axis is whether there is a card: Marlin has no command that asks, so the
 * farm infers it from {@code echo:SD card ok} answering an {@code M21}. The simulator always has a
 * card, so the no-card replies could not be measured, and the no-card tests assert only the
 * <em>absence</em> of {@code SdCardOk} and {@code SdFileList} - what the page keys on - never the
 * text of whatever else the machine says.
 *
 * <h2>Writing a file to the card - issue #53</h2>
 *
 * <p>The only feature here that is not a round trip: an upload is a whole file streamed through
 * the send window, and the one thing that <strong>takes the wire away from everything else</strong>
 * - between {@code M28} and {@code M29} the firmware stores what it is sent instead of running it,
 * acknowledging each line as if it had run, with nothing on either end reporting the difference. So
 * these tests have a third observable at the same boundary, {@link MockPrinter#written(String)} -
 * the card's file - and the claim is that it differs from {@link MockPrinter#commands()}: the wire
 * carried the transfer plus one interactive command, and only the transfer is in the file.
 *
 * <h2>When a transfer is refused - issue #65</h2>
 *
 * <p>All four of these answers used to be <strong>500</strong> - a file the store lacks, a machine
 * the farm lacks, a machine nothing has dialled, a second transfer onto a card already being
 * written - none a server fault, and 500 is the one answer {@code client.ts} has no path for. Each
 * test asserts the status, the refusal the body states, and that nothing happened to the machine -
 * the third matters most for the disconnected case, which used to answer 200 and then announce a
 * transfer that never started, drawing a progress bar that flipped to failed a moment later. The
 * body's field names are the contract: {@code refusal} is {@code ABSENT} when what was named is not
 * there and {@code WRONG_STATE} when it is there and cannot do this now, {@code reason} the
 * sentence the browser shows - asserted as strings a browser reads, not bound to
 * {@code ControlOutcome}.
 *
 * <p>Nothing here is timed: every mid-transfer assertion stops the machine answering with
 * {@link MockPrinter#holdRepliesFrom(String)} and lets the send window stop the conversation - the
 * same mechanism {@code PrintJobIntegrationTest} uses, since a mock that answers instantly finishes
 * a transfer before the test's next line runs.
 */
class SdCardIntegrationTest extends FarmIntegrationTest {

    /** Mounting a card that is there is announced to the browser as {@code SdCardOk}. */
    @Test
    void mountingAnnouncesTheCardWhenThereIsOne() {
        var printer = machine(MockPrinter.marlin());
        var id = register("has a card", printer);
        var events = connectAndSettle(id, printer);

        command(id, "/sd/mount").expectStatus().isOk();

        await("M21 to reach the machine", () -> printer.sent("M21"));
        events.await("SdCardOk");
    }

    /**
     * The machine still answers (here an {@code EchoMessage}) and the host still publishes it, but
     * nothing claims to be a card - the page shows its empty state because {@code SdCardOk} did not
     * arrive, not because anything said "no".
     */
    @Test
    void mountingAnnouncesNoCardWhenThereIsNone() {
        var printer = machine(MockPrinter.withoutCard());
        var id = register("empty reader", printer);
        var events = connectAndSettle(id, printer);

        command(id, "/sd/mount").expectStatus().isOk();

        await("M21 to reach the machine", () -> printer.sent("M21"));
        quiet();
        assertFalse(events.saw("SdCardOk"),
                "there is no card, so nothing may tell the browser there is one: " + events.types());
    }

    /**
     * {@code M20}'s answer is {@code Begin file list}, an entry per file, {@code End file list};
     * the entries are not claimable replies ({@code TEST.GCO 47} is {@code <word> <number>}, too
     * common a shape to claim), so they reach the transport as lines nothing wanted - before
     * {@code SdFileListReader} existed they were dropped and no listing ever reached a browser.
     * This is that assembly, end to end.
     */
    @Test
    void theCardsContentsReachTheBrowserAsOneMessage() {
        var printer = machine(MockPrinter.marlin())
                .withFile("TEST.GCO", 47)
                .withFile("BENCHY.GCO", 1245678);
        var id = register("listed", printer);
        var events = connectAndSettle(id, printer);

        command(id, "/sd/list").expectStatus().isOk();

        await("M20 to reach the machine", () -> printer.sent("M20"));
        var listing = events.await("SdFileList");

        assertEquals(1, events.types().stream().filter("SdFileList"::equals).count(),
                "three or more lines on the wire are one listing to a browser");
        assertEquals(List.of("TEST.GCO", "BENCHY.GCO"), names(listing));
        assertEquals(47, ((Map<?, ?>) files(listing).getFirst()).get("size"));
    }

    /** An empty card is a listing with nothing in it, not the absence of a listing. */
    @Test
    void anEmptyCardListsAsAnEmptyList() {
        var printer = machine(MockPrinter.marlin());
        var id = register("empty card", printer);
        var events = watch(id);
        connectAndWait(id);

        command(id, "/sd/list").expectStatus().isOk();

        var listing = events.await("SdFileList");
        assertEquals(List.of(), names(listing));
    }

    /** With no card there is no listing to send, so the browser is told nothing. */
    @Test
    void thereIsNoListingWithoutACard() {
        var printer = machine(MockPrinter.withoutCard());
        var id = register("no card to list", printer);
        var events = connectAndSettle(id, printer);

        command(id, "/sd/list").expectStatus().isOk();

        await("M20 to reach the machine", () -> printer.sent("M20"));
        quiet();
        assertFalse(events.saw("SdFileList"),
                "a machine with no card must not appear to have an empty one: " + events.types());
    }

    /**
     * {@code M23} selects and {@code M24} starts, sent as one unit - an {@code M24} before its
     * {@code M23} starts somebody else's print.
     *
     * <p><strong>Two commands by choice, settled in #109 on a measurement.</strong> {@code M32}
     * has carried a filename since #37, so one block is expressible - and must not be used, because
     * the firmware parses {@code M32}'s line for parameters before taking the filename, where
     * {@code M23} takes the rest of its line verbatim. A {@code p} anywhere in the name is read as
     * {@code P}, which to {@code M32} means "call this file as a subroutine". {@code SdPrintProbe}
     * against MarlinSim, 2026-11-10, with a file left open but not started:
     *
     * <pre>
     * &gt;&gt; M23 live.gco   &lt;&lt; File opened: live.gco Size: 22   (open, not started)
     * &gt;&gt; M27            &lt;&lt; SD printing byte 0/22
     * &gt;&gt; M32 cup.gco    &lt;&lt; echo:SUBROUTINE CALL target:"cup.gco" parent:"/LIVE.GCO" pos0
     *                   &lt;&lt; echo:END SUBROUTINE
     *                   &lt;&lt; File opened: LIVE.GCO Size: 22
     *                   &lt;&lt; RAN-cup.gco
     *                   &lt;&lt; RAN-live.gco
     *                   &lt;&lt; Done printing file
     * </pre>
     *
     * <p>One request to print {@code cup.gco} printed {@code cup.gco} and then printed
     * {@code LIVE.GCO}. So the exact-list assertion below is pinning two things at once now: that
     * both halves of the pair arrive, and that this never becomes the one command that looks
     * tidier.
     */
    @Test
    void printingAFileSelectsItAndThenStartsIt() {
        var printer = machine(MockPrinter.marlin()).withFile("TEST.GCO", 47);
        var id = register("printing", printer);
        var events = connectAndSettle(id, printer);

        command(id, "/sd/print", "{\"name\":\"TEST.GCO\"}").expectStatus().isOk();

        await("both commands to reach the machine", () -> printer.sent("M24"));
        assertEquals(List.of("M23 TEST.GCO", "M24"), withoutSdStatusPoll(printer),
                "select then start, and nothing between them");

        var opened = events.await("SdFileOpened");
        assertEquals("TEST.GCO", opened.get("file"));
        assertEquals(47, opened.get("size"));
        events.await("SdFileSelected");
    }

    /**
     * Asserted by listing the card again, not by trusting the delete: Marlin confirms no
     * {@code M30} in a form anything decodes, so "deleted" can only honestly mean "no longer there".
     */
    @Test
    void deletingAFileTakesItOffTheCard() {
        var printer = machine(MockPrinter.marlin())
                .withFile("KEEP.GCO", 100)
                .withFile("DROP.GCO", 200);
        var id = register("deleting", printer);
        var events = connectAndSettle(id, printer);

        command(id, "/sd/delete", "{\"name\":\"DROP.GCO\"}").expectStatus().isOk();
        await("M30 to reach the machine", () -> printer.sent("M30 DROP.GCO"));

        command(id, "/sd/list").expectStatus().isOk();

        await("a listing without the deleted file",
                () -> names(events.payloadOf("SdFileList")).equals(List.of("KEEP.GCO")));
    }

    /**
     * A name reaches the printer verbatim, so a {@code ;} would comment out the rest of the block
     * and a {@code *} would look like the start of a checksum - cheaper to refuse here than
     * discover as nonsense on a card.
     */
    @Test
    void aFilenameThatWouldCorruptTheBlockIsRefused() {
        var printer = machine(MockPrinter.marlin());
        var id = register("validating", printer);
        connectAndSettle(id, printer);

        command(id, "/sd/delete", "{\"name\":\"BAD;NAME.GCO\"}").expectStatus().isBadRequest();

        quiet();
        assertFalse(printer.sent("M30"), "a refused name must not reach the machine");
    }

    /** Releasing the card is {@code M22}, and it goes out as asked. */
    @Test
    void releasingTheCardReachesTheMachine() {
        var printer = machine(MockPrinter.marlin());
        var id = register("releasing", printer);
        connectAndSettle(id, printer);

        command(id, "/sd/release").expectStatus().isOk();

        await("M22 to reach the machine", () -> printer.sent("M22"));
    }

    // ---------------------------------------------------------------- a page opened later - #85

    /**
     * The listing is asked for and answered on one stream; a second stream opens afterwards and the
     * machine says nothing more, so what it shows can only come from what the aggregate holds -
     * before #85 a late page drew an empty table until somebody pressed "list" again.
     */
    @Test
    void aPageOpenedLaterIsHandedTheCard() {
        var printer = machine(MockPrinter.marlin()).withFile("TEST.GCO", 47);
        var id = register("listed earlier", printer);
        var events = connectAndSettle(id, printer);
        command(id, "/sd/list").expectStatus().isOk();
        events.await("SdFileList");

        var late = watch(id);

        var listing = late.await("SdFileList");
        assertEquals(List.of("TEST.GCO"), names(listing));
        assertTrue(late.saw("SdCardOk"), "a listed card is a mounted one: " + late.types());
    }

    /** And once {@code M22} has gone out, a page opened afterwards is not shown a card that is not there. */
    @Test
    void aReleasedCardIsNotHandedToALatePage() {
        var printer = machine(MockPrinter.marlin()).withFile("TEST.GCO", 47);
        var id = register("released earlier", printer);
        var events = connectAndSettle(id, printer);
        command(id, "/sd/list").expectStatus().isOk();
        events.await("SdFileList");
        command(id, "/sd/release").expectStatus().isOk();
        await("M22 to reach the machine", () -> printer.sent("M22"));

        var late = watch(id);

        late.await("ConnectionStateChanged");
        quiet();
        assertFalse(late.saw("SdFileList"), "the card was released: " + late.types());
        assertFalse(late.saw("SdCardOk"), "the card was released: " + late.types());
    }

    /**
     * Issue #94, the Storage half. The card has had this property since the tab shipped: a page
     * watching while the link bounces keeps a listing and a mounted flag from a session that is
     * over, and {@code StorageTab.vue} handled no connection event at all, so nothing on either
     * side marked it.
     *
     * <p>The same {@code SessionStarted} the Settings tab gets - see
     * {@code EepromSettingsIntegrationTest.aSubscriberWatchingAcrossAReconnectIsToldThePreviousSessionEnded}
     * for why it is one event from the aggregate and not a signal per control. This asserts it
     * lands after the listing it invalidates, and that the aggregate has genuinely dropped the
     * card: a page opened after the boundary is shown neither the listing nor the mount.
     */
    @Test
    void aSubscriberWatchingAcrossAReconnectIsToldTheCardBelongedToTheOldSession() {
        var printer = machine(MockPrinter.marlin()).withFile("TEST.GCO", 47);
        var id = register("card across a bounce", printer);
        var watching = connectAndSettle(id, printer);
        command(id, "/sd/list").expectStatus().isOk();
        watching.await("SdFileList");
        var listedAt = watching.types().lastIndexOf("SdFileList");

        dropTheLinkAndWait(id, printer);

        watching.await("SessionStarted");
        assertTrue(watching.types().lastIndexOf("SessionStarted") > listedAt,
                "the boundary has to arrive after the listing it invalidates: " + watching.types());

        try (var late = watch(id)) {
            quiet();
            assertFalse(late.saw("SdFileList"),
                    "the previous session's listing belonged to it: " + late.types());
            assertFalse(late.saw("SdCardOk"),
                    "and so did the knowledge that a card was in: " + late.types());
        }
    }

    // ---------------------------------------------------------------- writing a file to the card

    /**
     * The whole feature is that two lists differ: what reached the machine is {@code M28}, the
     * file, {@code M29} - asserted whole, per §3.3, since a missing {@code M29} is a file left open
     * rather than a visible failure - while what is on the card is the file alone, because
     * everything between the two was stored rather than run.
     */
    @Test
    void writingAFileToTheCardPutsEveryBlockOfItInTheFile() {
        theWholeFileReachesTheCard(MockPrinter.marlin(), "sd-upload");
    }

    /**
     * The acknowledgement dialect is the configuration axis a transfer has, for the reason a print
     * job has it: every line is a round trip through the window, and a bare-{@code ok} machine
     * holds it at one block where {@code ok P15 B3} opens it to three - "the file arrives either
     * way" is a real claim. {@link MockPrinter#withoutCard()} is deliberately not driven, §4.2
     * obeyed rather than a gap: the simulator always has a card, so what a cardless machine answers
     * an {@code M28} has never been measured, and inventing it would be a test of the invention.
     * {@code dualExtruder()} changes nothing - a transfer consults no extruder count.
     */
    @Test
    void aFileReachesTheCardIdenticallyOnAFirmwareThatReportsNoBufferCounts() {
        theWholeFileReachesTheCard(MockPrinter.legacyOk(), "sd-upload-legacy");
    }

    private void theWholeFileReachesTheCard(MockPrinter.Profile profile, String mark) {
        var printer = machine(profile);
        var id = register(profile.label() + " taking a file", printer);
        var file = GcodeFixture.unsliced(mark).named(mark + ".gcode").withBodyLines(6);
        var events = connectAndSettle(id, printer);

        writeToCard(id, file, "UPLOAD.GCO");

        var done = awaitTransfer(events, "DONE");
        closed(printer, "UPLOAD.GCO");

        var expected = new ArrayList<String>();
        expected.add("M28 UPLOAD.GCO");
        expected.addAll(file.blocks());
        expected.add("M29");
        assertEquals(expected, withoutSdStatusPoll(printer),
                "open the file, write it, close it - and nothing else on the wire");

        assertEquals(file.blocks(), printer.written("UPLOAD.GCO"),
                "what is on the card has to be the file and not the traffic that carried it");

        assertEquals("UPLOAD.GCO", done.get("file"), "the name the card knows it by");
        assertEquals(file.sizeBytes(), number(done.get("bytesTotal")),
                "the denominator a progress figure is divided by");
        assertEquals((long) file.blocks().size(), number(done.get("blocksSent")));

        // The reply half: both are decoded types nothing in this suite had exercised end to end
        // before - see the measurement in MockPrinter's M28 arm.
        assertEquals("UPLOAD.GCO", events.await("SdWritingToFile").get("file"),
                "the machine's own confirmation of which file it opened never reached the browser");
        events.await("SdDoneSaving");
    }

    /**
     * Every line of a transfer is a round trip inside the send window, so a real file takes minutes
     * and a request held open for one would time out. Proved by stopping the machine answering
     * rather than timing anything: once held, the transfer <em>cannot</em> finish, so a 200 while
     * the file is still open is a claim no loaded runner can turn into a race.
     */
    @Test
    void theRequestIsAnsweredWhenTheTransferStartsAndNotWhenItEnds() {
        var printer = machine(MockPrinter.marlin());
        var id = register("answers early", printer);
        var file = GcodeFixture.unsliced("sd-upload-early").named("early.gcode").withBodyLines(24);
        var blocks = file.blocks();
        printer.holdRepliesFrom(blocks.get(5));
        var events = connectAndSettle(id, printer);

        writeToCard(id, file, "EARLY.GCO");

        var onTheWire = stalled(printer, blocks.get(5));

        assertFalse(printer.sent("M29"),
                "the transfer finished, so the request proves nothing: " + printer.commands());
        assertEquals("EARLY.GCO", printer.writingTo(),
                "the request was answered, and the file is still open on the card");
        assertTrue(onTheWire < blocks.size(),
                "the whole file went out before the machine stopped answering, so there was never"
                        + " anything in flight to answer early about: " + printer.commands());
        assertNotNull(transferIn(events, "UPLOADING"),
                "a page has to be told a transfer is running before it can draw one: "
                        + transferStates(events));

        printer.answerFreely();
        awaitTransfer(events, "DONE");
    }

    /**
     * {@code M28} turns the wire into a file sink, so a command from any other source landing
     * between it and {@code M29} is written into the G-code rather than executed, and acknowledged
     * exactly as if it had run - nothing on either end reports it, and the fault surfaces hours
     * later as nonsense mid-print. {@code SdUploadProbe} measured this against MarlinSim as 675
     * bytes against 687, with exclusivity and without; this is the same claim at the level of the
     * whole assembly.
     *
     * <p>The interactive command is posted while the machine is not answering, so it is in the
     * priority queue before anything can be released - a 200 from {@code /report-temp} means the
     * {@code M105} is already applied on the aggregate's executor (§4.4). What it does next is the
     * assertion: it must wait for {@code M29} and must not appear in the file.
     *
     * <p>It is the priority being proved here, not the exclusivity - established by mutation rather
     * than reading: replacing {@code addExclusivePublisher} with {@code addPublisher} in
     * {@code PrinterReactor.uploadToCard} leaves this test green, and demoting the transfer from
     * {@code REALTIME} to {@code BACKGROUND} fails it. Priority decides who gets the <em>next</em>
     * unit of demand; exclusivity covers what priority cannot - a source handed demand before the
     * transfer was queued and still holding it. That case cannot be produced from here, since every
     * source this farm has is request-driven and spends what it is given at once; producing it
     * needs a deliberately slow publisher, which is {@code SdUploadProbe}'s {@code SlowSource} (675
     * bytes against 687) and what {@code PublisherQueueExclusivityTest} builds in
     * {@code :backend:terminal}. Exclusivity is therefore belt over braces today, and this is the
     * braces.
     */
    @Test
    void theMachineTakesNothingElseWhileAFileIsGoingOntoTheCard() {
        var printer = machine(MockPrinter.marlin());
        var id = register("exclusive", printer);
        var file = GcodeFixture.unsliced("sd-upload-excl").named("excl.gcode").withBodyLines(24);
        var blocks = file.blocks();
        printer.holdRepliesFrom(blocks.get(5));
        var events = connectAndSettle(id, printer);

        writeToCard(id, file, "EXCL.GCO");
        stalled(printer, blocks.get(5));

        command(id, "/report-temp").expectStatus().isOk();
        printer.answerFreely();

        awaitTransfer(events, "DONE");
        closed(printer, "EXCL.GCO");
        await(() -> "M105 to reach the machine after the transfer. It received "
                + printer.commands(), () -> printer.sent("M105"));

        assertEquals(blocks, printer.written("EXCL.GCO"),
                "an interactive command sent mid-transfer was written into the file instead of"
                        + " being run, which is the corruption exclusivity exists to prevent");

        var received = printer.commands();
        assertTrue(received.indexOf("M105") > received.indexOf("M29"),
                "M105 reached the wire before the file was closed: " + received);
    }

    /**
     * Tearing the transfer out would end the exclusive hold with the file still open, so the next
     * command given to the machine would be written into it - the corruption the feature exists to
     * prevent, caused by the button meant to stop it. The claim with teeth: the card holds a short
     * but <em>closed</em> file, and the very next interactive command is <em>run</em>, not stored.
     */
    @Test
    void cancellingATransferStopsItAndStillClosesTheFile() {
        var printer = machine(MockPrinter.marlin());
        var id = register("stopped mid-transfer", printer);
        var file = GcodeFixture.unsliced("sd-upload-stop").named("stop.gcode").withBodyLines(40);
        var blocks = file.blocks();
        printer.holdRepliesFrom(blocks.get(5));
        var events = connectAndSettle(id, printer);

        writeToCard(id, file, "STOPPED.GCO");
        stalled(printer, blocks.get(5));

        command(id, "/sd/upload/cancel").expectStatus().isOk();
        printer.answerFreely();

        var cancelled = awaitTransfer(events, "CANCELLED");
        closed(printer, "STOPPED.GCO");
        events.await("SdDoneSaving");

        var onCard = printer.written("STOPPED.GCO");
        assertFalse(onCard.isEmpty(), "nothing was written at all, so nothing was stopped");
        assertTrue(onCard.size() < blocks.size(),
                "the whole file went onto the card anyway - the cancel only stopped it on paper: "
                        + onCard.size() + " of " + blocks.size() + " blocks");
        assertEquals(blocks.subList(0, onCard.size()), onCard,
                "what did get written has to be the start of the file, in order");
        assertEquals("M29", withoutSdStatusPoll(printer).getLast(),
                "the close has to be the last thing on the wire: " + printer.commands());
        assertEquals((long) onCard.size(), number(cancelled.get("blocksSent")),
                "the page is told how much got there, and it has to be how much got there");

        // The teeth: the file is closed, so the next command is executed; torn out instead, it
        // would have been stored, acknowledged, and invisible from here.
        command(id, "/report-temp").expectStatus().isOk();
        await(() -> "M105 to reach the machine. It received " + printer.commands(),
                () -> printer.sent("M105"));
        quiet();

        assertEquals(onCard, printer.written("STOPPED.GCO"),
                "the next command after a cancel was written into the file, so the file was left"
                        + " open: " + printer.written("STOPPED.GCO"));
    }

    /**
     * Measured rather than read: a probe wrote a file called {@code test}, got an empty listing
     * back, and the first conclusion was that the simulator was broken. It was not - Marlin lists
     * only {@code .gcode}, {@code .gco} and {@code .g}; anything else is on the card, prints by
     * exact name, and is invisible to every listing and therefore undeletable from a page. Asserted
     * by listing the card, the only honest way to say "it can be found".
     */
    @Test
    void aNameTheCardWouldNotListGetsAnExtension() {
        var printer = machine(MockPrinter.marlin());
        var id = register("naming", printer);
        var file = GcodeFixture.unsliced("sd-upload-name").named("name.gcode").withBodyLines(2);
        var events = connectAndSettle(id, printer);

        writeToCard(id, file, "BENCHY");

        var done = awaitTransfer(events, "DONE");
        closed(printer, "BENCHY.GCO");

        assertEquals("BENCHY.GCO", done.get("file"),
                "the page shows what is really on the card, not what was typed");
        assertEquals("M28 BENCHY.GCO", withoutSdStatusPoll(printer).getFirst(),
                "the extension has to be on the wire, not only in the report");

        command(id, "/sd/list").expectStatus().isOk();
        await(() -> "a listing containing the uploaded file. The card listed "
                        + names(events.payloadOf("SdFileList")),
                () -> names(events.payloadOf("SdFileList")).contains("BENCHY.GCO"));
    }

    // ------------------------------------------------- the short-name fallback - issue #148

    /**
     * {@code LongFileNameProbe} against MarlinSim, 2026-11-21: a name sent to {@code M28} that is
     * not already DOS 8.3 - a base over eight characters, here twenty-four - is echoed
     * {@code Now fresh file: <name>} and then immediately {@code open failed, File: <name>.}; the
     * line still answers {@code ok}, nothing is written, and every line sent afterwards runs live
     * instead of landing in a file, because the firmware never entered its write state. A machine
     * that has never reported {@code Cap:LFN_WRITE} - every {@link MockPrinter#marlin()} printer, and
     * the measured truth of the simulator itself - must therefore never be asked to open that name;
     * {@code SdUploader} has to generate one that already fits before {@code M28} goes out.
     *
     * <p>The generated name itself is not pinned to a literal here - it is a hash, and re-deriving
     * one by hand would make this a test of the test. What is pinned is the DOS 8.3 shape and the
     * three places that name has to agree: the wire, the progress event, and the card's own storage
     * key.
     */
    @Test
    void aNameLongerThanDos83IsShortenedBeforeM28GoesOut() {
        var printer = machine(MockPrinter.marlin());
        var id = register("needs a short name", printer);
        var file = GcodeFixture.unsliced("sd-upload-longname").named("longname.gcode").withBodyLines(2);
        var events = connectAndSettle(id, printer);

        writeToCard(id, file, "a_very_long_benchy_name.gco");

        var done = awaitTransfer(events, "DONE");

        var opened = withoutSdStatusPoll(printer).getFirst();
        assertTrue(opened.startsWith("M28 "), "the first block of a transfer is always the open: " + opened);
        var wireName = opened.substring("M28 ".length());

        assertDos83Shape(wireName);
        assertFalse(wireName.equalsIgnoreCase("a_very_long_benchy_name.gco"),
                "the long name must never reach the wire on a machine that cannot write one");

        assertEquals(wireName, done.get("file"),
                "the page has to be told the name that is really on the card, not what was typed");
        assertFalse(printer.written(wireName).isEmpty(),
                "the shortened name is what the content actually landed under on the card");
    }

    /**
     * The pair with the test above, and since issue #214 its reversal: a machine that reported
     * {@code Cap:LFN_WRITE} gets the stored file's short name too. It could open the long name, but a
     * bare {@code M20} would list it back under FAT's own 8.3 alias, which no stored file is called,
     * so the Storage tab could never say the file is on the card.
     */
    @Test
    void aMachineThatReportsLfnWriteGetsTheShortNameToo() {
        var printer = machine(MockPrinter.withLongFilenameWrite());
        var id = register("can write a long name", printer);
        var file = GcodeFixture.unsliced("sd-upload-longname-ok").named("longname-ok.gcode").withBodyLines(2);
        var events = connectAndSettle(id, printer);

        writeToCard(id, file, "a_very_long_benchy_name.gco");

        var done = awaitTransfer(events, "DONE");

        var opened = withoutSdStatusPoll(printer).getFirst();
        assertTrue(opened.startsWith("M28 "), "the first block of a transfer is always the open: " + opened);
        var wireName = opened.substring("M28 ".length());

        assertDos83Shape(wireName);
        assertEquals(wireName, done.get("file"));
        assertFalse(printer.written(wireName).isEmpty());
    }

    /**
     * The shape {@code LongFileNameProbe} measured as the only one this simulator opens without
     * refusing: a base of at most eight characters, an extension of at most three, both drawn from
     * {@code A-Z0-9} only - a space was enough on its own to trigger {@code open failed} even at
     * seven base characters, so the check is exact rather than "looks short enough".
     */
    private static void assertDos83Shape(String name) {
        var dot = name.lastIndexOf('.');
        assertTrue(dot > 0, "a card name always has an extension: " + name);
        var base = name.substring(0, dot);
        var ext = name.substring(dot + 1);
        assertTrue(base.length() <= 8, "base too long for DOS 8.3: " + name);
        assertTrue(ext.length() <= 3, "extension too long for DOS 8.3: " + name);
        assertTrue((base + ext).matches("[A-Za-z0-9~]+"),
                "a character outside A-Z0-9~ was enough to make this simulator refuse the open: " + name);
    }

    /**
     * A client written before issue #216 still sends a card name, and this one could never have been
     * a filename: a {@code ;} in an {@code M28} would open a file named half of it. The field is
     * ignored now rather than refused, and the file opens under the short name it was given when it
     * landed - so nothing the client typed can reach the wire.
     */
    @Test
    void aCardNameAnOlderClientStillSendsIsIgnored() {
        var printer = machine(MockPrinter.marlin());
        var id = register("ignoring an old name", printer);
        var events = connectAndSettle(id, printer);
        var stored = idOf(upload(GcodeFixture.unsliced("sd-upload-bad").named("bad.gcode")));

        command(id, "/sd/upload", "{\"fileId\":\"" + stored + "\",\"name\":\"BAD;NAME.GCO\"}")
                .expectStatus().isOk();

        var done = awaitTransfer(events, "DONE");
        assertEquals("BAD.GCO", done.get("file"), "the stored file's short name, not the one sent");
        assertFalse(printer.sent("M28 BAD;NAME.GCO"), "the name in the body must not reach the wire");
    }

    // ---------------------------------------------------------------- refusals - issue #65

    /**
     * Used to be a 500: {@code SdUploader.start} threw {@code IllegalArgumentException}, uncaught
     * in {@code :frontend:web-ui}, and the browser showed nothing useful - an ordinary
     * stale-picker outcome, not a server fault. The second half makes this more than a status
     * assertion: a refusal that still sent {@code M28} would leave a file open on the card with
     * nothing to close it, and every next command would be written into it.
     */
    @Test
    void writingAFileTheFarmDoesNotHoldIsRefusedAsNotFound() {
        var printer = machine(MockPrinter.marlin());
        var id = register("asked for a file it has not got", printer);
        var events = connectAndSettle(id, printer);

        var refusal = absent(command(id, "/sd/upload",
                "{\"fileId\":\"" + UUID.randomUUID() + "\"}"));
        assertEquals(id.toString(), refusal.get("machineId"), "the refusal names the machine asked");

        quiet();
        assertFalse(printer.sent("M28"),
                "a file that does not exist opened one on the card: " + printer.commands());
        assertNull(printer.writingTo());
        assertFalse(events.saw("SdUploadProgressed"),
                "a transfer that was refused must not be announced as one: " + events.types());
    }

    /**
     * The witness is the registered printer beside it: the claim is not only that the request was
     * refused but that the file went to <em>nobody</em> - an id falling back to "whichever machine
     * is around" would be the worst version of this bug, invisible from the status alone.
     */
    @Test
    void writingToTheCardOfAMachineTheFarmDoesNotHaveIsRefusedAsNotFound() {
        var witness = machine(MockPrinter.marlin());
        var id = register("a bystander", witness);
        connectAndSettle(id, witness);
        var stored = idOf(upload(GcodeFixture.unsliced("sd-upload-nomachine").named("nomachine.gcode")));
        var nobody = UUID.randomUUID();

        var refusal = absent(command(nobody, "/sd/upload",
                "{\"fileId\":\"" + stored + "\"}"));
        assertEquals(nobody.toString(), refusal.get("machineId"));

        quiet();
        assertEquals(List.of(), withoutSdStatusPoll(witness),
                "a transfer addressed to nobody reached a machine that was not asked");
    }

    /**
     * Never was a 500, which made it the worst of the four: the request answered 200, the transfer
     * registered, {@code UPLOADING} went out, and the failure arrived a moment later as
     * {@code SdUploadProgressed(FAILED)} from inside {@code PrinterReactor.uploadToCard} - a
     * progress panel for a transfer that never began, flipped to failed. 409, not 404, because the
     * machine is <em>there</em>: connecting it and asking again is the whole fix, and 404 would say
     * it does not exist.
     */
    @Test
    void writingToTheCardOfAMachineThatIsNotConnectedIsRefusedAsAConflict() {
        var printer = machine(MockPrinter.marlin());
        var id = register("never dialled", printer);
        var events = watch(id);
        var file = GcodeFixture.unsliced("sd-upload-offline").named("offline.gcode").withBodyLines(4);
        var stored = idOf(upload(file));

        wrongState(command(id, "/sd/upload",
                "{\"fileId\":\"" + stored + "\"}"));

        quiet();
        assertFalse(printer.sessionOpen(), "a refused transfer dialled the machine anyway");
        assertEquals(List.of(), printer.commands());
        assertFalse(events.saw("SdUploadProgressed"),
                "a transfer that never started was announced to the browser as one: "
                        + events.types());
    }

    /**
     * One at a time is not a policy, it is what {@code M28} does to the wire: a second {@code M28}
     * between the first one and its {@code M29} is written into the first file and acknowledged as
     * if it had run. So the claim with teeth is the card's contents - the first file holds the
     * first file, the second name was never opened. Stated by stopping the machine answering, not
     * by timing: the first transfer cannot finish, so the second request is demonstrably made while
     * it runs.
     */
    @Test
    void aSecondTransferIsRefusedWhileTheFirstIsStillRunning() {
        var printer = machine(MockPrinter.marlin());
        var id = register("one card at a time", printer);
        var file = GcodeFixture.unsliced("sd-upload-first").named("first.gcode").withBodyLines(24);
        var blocks = file.blocks();
        printer.holdRepliesFrom(blocks.get(5));
        var events = connectAndSettle(id, printer);

        writeToCard(id, file, "FIRST.GCO");
        stalled(printer, blocks.get(5));

        var second = idOf(upload(GcodeFixture.unsliced("sd-upload-second")
                .named("second.gcode").withBodyLines(2)));
        var refusal = wrongState(command(id, "/sd/upload",
                "{\"fileId\":\"" + second + "\"}"));
        assertEquals(id.toString(), refusal.get("machineId"));

        printer.answerFreely();
        awaitTransfer(events, "DONE");
        closed(printer, "FIRST.GCO");

        assertEquals(1, printer.commands().stream().filter(c -> c.startsWith("M28")).count(),
                "the refused request opened a second file on the card: " + printer.commands());
        assertEquals(blocks, printer.written("FIRST.GCO"),
                "the first file has to be the first file, whole");
        assertEquals(List.of(), printer.written("SECOND.GCO"),
                "the refused transfer wrote a file anyway");
    }

    /** The only refusal this endpoint has - everything else about it is deliberately an acceptance, see below. */
    @Test
    void stoppingATransferOnAMachineTheFarmDoesNotHaveIsRefusedAsNotFound() {
        var nobody = UUID.randomUUID();

        var refusal = absent(command(nobody, "/sd/upload/cancel"));

        assertEquals(nobody.toString(), refusal.get("machineId"));
    }

    /**
     * Pinned because the obvious reading of #65 is that every "you cannot do that" becomes a 409,
     * and this one must not: the page's Cancel button and the machine's state are different clocks,
     * and a transfer that finished while the click was in flight is not an operator error - 409
     * would warn somebody whose file arrived. The second assertion is the other half: accepting it
     * must put nothing on the wire, no {@code M29} for a file nobody opened.
     */
    @Test
    void stoppingATransferThatIsNotRunningIsStillAccepted() {
        var printer = machine(MockPrinter.marlin());
        var id = register("nothing to stop", printer);
        connectAndSettle(id, printer);

        command(id, "/sd/upload/cancel").expectStatus().isOk();

        quiet();
        assertEquals(List.of(), withoutSdStatusPoll(printer),
                "a cancel with nothing to cancel reached the machine: " + printer.commands());
    }

    // ---------------------------------------------------------------- reading a refusal

    /**
     * Both halves asserted every time: the status is what a client branches on, {@code refusal}
     * says <em>which</em> kind it was - a mapping regressed to answering 404 for everything would
     * pass on the status alone.
     */
    private static Map<String, Object> absent(WebTestClient.ResponseSpec response) {
        return refusal(response.expectStatus().isNotFound(), "ABSENT");
    }

    /** A 409 whose body says what state the machine is actually in. */
    private static Map<String, Object> wrongState(WebTestClient.ResponseSpec response) {
        return refusal(response.expectStatus().isEqualTo(HttpStatus.CONFLICT), "WRONG_STATE");
    }

    private static Map<String, Object> refusal(WebTestClient.ResponseSpec response, String kind) {
        var body = json(response);
        assertEquals(kind, body.get("refusal"), "the wrong kind of refusal: " + body);
        var reason = (String) body.get("reason");
        assertNotNull(reason, "a refusal with no sentence in it is one the browser cannot show");
        assertFalse(reason.isBlank(), "a refusal with no sentence in it is one the browser "
                + "cannot show: " + body);
        return body;
    }

    // ------------------------------------------------- writing a file to the card as packets

    /**
     * The binary transfer, and the assertion is what is <em>not</em> on the wire: two commands, the
     * switch and the remount, with the whole file in between as packets that never become blocks.
     *
     * <p>Four observables, because the three features that shipped dead here each passed everything
     * but one of them - the commands, the bytes on the card, the event the browser got, and the
     * card still being readable afterwards.
     *
     * <p>The card's copy is compared <strong>byte for byte</strong>, which the ASCII path cannot
     * promise and this one can: it is the same array that was uploaded, not a re-assembly of the
     * G-code lines the host parsed out of it. Measured against MarlinSim on 2026-11-16 - 250 bytes
     * sent, {@code MBP.GCO 250} listed.
     */
    @Test
    void writingAFileAsPacketsPutsItOnTheCardByteForByte() {
        var printer = machine(MockPrinter.marlin());
        var id = register("takes packets", printer);
        var file = GcodeFixture.unsliced("mbp-upload").named("mbp.gcode").withBodyLines(12);
        var events = connectAndSettle(id, printer);
        printer.forget();

        writeToCard(id, file, "BINARY.GCO", true);

        var done = awaitTransfer(events, "DONE");

        assertEquals(List.of("M28 B1", "M21"), withoutSdStatusPoll(printer),
                "the switch and the remount are the only two blocks a binary transfer writes;"
                        + " everything else was packets");

        assertArrayEquals(file.bytes(), printer.binaryWritten("BINARY.GCO"),
                "a binary transfer is a copy, so the card's file has to be the uploaded bytes");
        assertTrue(printer.written("BINARY.GCO").isEmpty(),
                "the ASCII file sink must never have opened: " + printer.written("BINARY.GCO"));

        assertEquals(Boolean.TRUE, done.get("binary"),
                "the browser is told which protocol actually ran, not which was asked for");
        assertEquals("BINARY.GCO", done.get("file"));
        assertEquals(file.sizeBytes(), number(done.get("bytesTotal")));
        assertEquals(file.sizeBytes(), number(done.get("bytesSent")),
                "a cumulative byte count has to arrive at the file's size exactly, and once");

        assertFalse(printer.inBinaryMode(),
                "the stream was left in binary mode, so every later command is packet noise");
        assertEquals(0, printer.packetsBeforeSwitch(),
                "a packet was written before the machine said it had switched - on a real Marlin"
                        + " those bytes are read as ASCII and become garbage commands");
    }

    /**
     * The {@code M21} the transfer sends last, and the only test that can tell it apart from
     * ceremony: the firmware <em>releases</em> the card when a binary transfer closes, so without
     * the remount every later {@code M20} answers {@code echo:No media} and the Storage tab stops
     * listing for the rest of the session. Measured 2026-11-16; see {@code MockPrinter.cardMounted}.
     */
    @Test
    void theCardIsStillListableAfterABinaryTransferBecauseTheTransferRemountsIt() {
        var printer = machine(MockPrinter.marlin());
        var id = register("remounts after packets", printer);
        var file = GcodeFixture.unsliced("mbp-remount").named("remount.gcode").withBodyLines(4);
        var events = connectAndSettle(id, printer);

        writeToCard(id, file, "REMOUNT.GCO", true);
        awaitTransfer(events, "DONE");

        assertTrue(printer.cardMounted(),
                "the transfer released the card and never put it back");

        command(id, "/sd/list").expectStatus().isOk();

        var listing = events.await("SdFileList");
        assertTrue(names(listing).contains("REMOUNT.GCO"),
                "the file is on the card and the card cannot be read: " + names(listing));
    }

    /**
     * Asking for a protocol the firmware never reported is <strong>refused</strong>, not quietly
     * downgraded to ASCII: the server is the authority on what an operator may do, and answering
     * 200 for a mode nobody asked for would hide a client that ignored its own disabled checkbox.
     *
     * <p>The pair with {@link #writingAFileAsPacketsPutsItOnTheCardByteForByte} is the point - the
     * same request, the same flag, accepted by one machine and refused by the other, which is the
     * only shape that proves the capability is read rather than assumed.
     *
     * <p>And nothing may be left behind: the last assertions are that no transfer was started and
     * that an ASCII upload still works afterwards, because a refusal that had already claimed the
     * one-at-a-time slot would block the machine's uploads for the rest of its life.
     */
    @Test
    void aMachineThatNeverReportedBinaryTransferIsRefusedRatherThanDowngraded() {
        var printer = machine(MockPrinter.withoutBinaryTransfer());
        var id = register("no binary transfer", printer);
        var file = GcodeFixture.unsliced("mbp-refused").named("refused.gcode").withBodyLines(4);
        var events = connectAndSettle(id, printer);
        printer.forget();

        var stored = idOf(upload(file));
        var refusal = json(uploadStored(id, stored, true)
                .expectStatus().isEqualTo(HttpStatus.CONFLICT));

        assertEquals("WRONG_STATE", refusal.get("refusal"));
        assertTrue(((String) refusal.get("reason")).contains("BINARY_FILE_TRANSFER"),
                "the refusal has to name the capability the operator is missing: " + refusal);

        quiet();
        assertFalse(printer.sent("M28"),
                "a refused transfer must not have touched the machine: " + printer.commands());
        assertNull(transferIn(events, "UPLOADING"),
                "a refused transfer must not draw a progress bar: " + transferStates(events));

        // The slot is clean, so the machine can still take the file the way it does support. The
        // same stored file, so the same card name it was given when it landed (issue #214).
        uploadStored(id, stored, false).expectStatus().isOk();
        var done = awaitTransfer(events, "DONE");
        assertEquals(Boolean.FALSE, done.get("binary"));
        assertEquals(file.blocks(), printer.written("REFUSED.GCO"));
    }

    /**
     * The ASCII path is untouched by the new branch, event field included. Worth its own test rather
     * than trusting the older ones: they predate the flag and would pass with the branch inverted,
     * since none of them looks at {@code binary}.
     */
    @Test
    void anAsciiTransferStillSaysItWasAsciiAndStillWritesBlocks() {
        var printer = machine(MockPrinter.marlin());
        var id = register("still ascii", printer);
        var file = GcodeFixture.unsliced("mbp-ascii").named("ascii.gcode").withBodyLines(6);
        var events = connectAndSettle(id, printer);
        printer.forget();

        writeToCard(id, file, "PLAIN.GCO", false);
        var done = awaitTransfer(events, "DONE");

        assertEquals(Boolean.FALSE, done.get("binary"));
        assertFalse(printer.sent("M28 B1"), "the ASCII path must not switch protocol");
        assertNull(printer.binaryWritten("PLAIN.GCO"), "nothing was written as packets");
        assertEquals(file.blocks(), printer.written("PLAIN.GCO"));
        assertEquals(Boolean.TRUE, done.get("trimmed"),
                "the ASCII write loop always strips comments - GcodeLines.blockOf, unconditional - "
                        + "so this is a fact about every ASCII transfer, not a choice this request made");
    }

    // ---------------------------------------------------- stripping comments - issue #146

    /**
     * Issue #146's "Trim GCode" checkbox. The ASCII path already drops comments and blank lines on
     * every transfer ({@code GcodeLines.blockOf}, unconditional - see the assertion above); the one
     * place that was still a straight byte copy is a binary transfer, which the class javadoc on
     * {@code SdUploader} calls out as byte-exact by design. {@code trim} asks a binary transfer to
     * go through the same tokenizer-driven strip instead, so the card gets the content the ASCII
     * path would have sent, as packets rather than as blocks.
     */
    @Test
    void aTrimmedBinaryTransferDropsCommentsAndBlankLinesFromTheCard() {
        var printer = machine(MockPrinter.marlin());
        var id = register("trimmed binary", printer);
        var file = GcodeFixture.cura("mbp-trim").named("trim.gcode").withBodyLines(6);
        var events = connectAndSettle(id, printer);
        printer.forget();

        writeToCard(id, file, "TRIM.GCO", true, true);

        var done = awaitTransfer(events, "DONE");

        var expected = (String.join("\n", file.blocks()) + "\n").getBytes(StandardCharsets.UTF_8);
        assertArrayEquals(expected, printer.binaryWritten("TRIM.GCO"),
                "a trimmed binary transfer has to carry the same comment-stripped content the ASCII"
                        + " path already sends, not the stored file verbatim");
        assertEquals(Boolean.TRUE, done.get("trimmed"),
                "the browser has to be told this transfer actually stripped comments");
    }

    /**
     * The pair, pinning the default on a file that actually has something to strip:
     * {@link #writingAFileAsPacketsPutsItOnTheCardByteForByte} makes the same claim with a
     * comment-free fixture, which cannot tell "byte-exact" apart from "nothing to drop anyway".
     */
    @Test
    void anUntrimmedBinaryTransferStaysByteExactEvenWithCommentsInTheFile() {
        var printer = machine(MockPrinter.marlin());
        var id = register("untrimmed binary", printer);
        var file = GcodeFixture.cura("mbp-untrimmed").named("untrimmed.gcode").withBodyLines(6);
        var events = connectAndSettle(id, printer);
        printer.forget();

        // Eight characters, DOS 8.3's own base limit: MockPrinter.marlin() never reports
        // Cap:LFN_WRITE, so a longer name (e.g. "UNTRIMMED.GCO") would be shortened before it
        // reached the wire and binaryWritten would have to be asked under that generated name
        // instead - a different claim from the one this test makes.
        writeToCard(id, file, "VERBATIM.GCO", true);

        var done = awaitTransfer(events, "DONE");

        assertArrayEquals(file.bytes(), printer.binaryWritten("VERBATIM.GCO"),
                "the default must stay byte-exact, comments included - that invariant is the whole"
                        + " reason binary mode exists beside the ASCII path");
        assertEquals(Boolean.FALSE, done.get("trimmed"));
    }

    /**
     * Exclusivity, in the packet phase. The ASCII transfer has this test already and the mechanism
     * is shared - {@code addExclusivePublisher} - but the risk is new and specific: during a binary
     * transfer the exclusive publisher emits <strong>nothing at all</strong>, and a queue that
     * handed its demand on while the head was merely quiet would let an {@code M105} from the
     * temperature poller land between two packets, where the firmware is mid-header and reads it as
     * payload. Nothing on either end would report it.
     *
     * <p>Nothing here is timed: {@link MockPrinter#holdPacketsAfter(int)} stops the machine
     * answering once the file is open on the card and none of it written, and the protocol's window
     * is one packet deep, so the transfer <em>cannot</em> proceed until the machine is released.
     */
    @Test
    void theMachineTakesNothingElseWhileAFileGoesOntoTheCardAsPackets() {
        var printer = machine(MockPrinter.marlin());
        var id = register("exclusive packets", printer);
        var file = GcodeFixture.unsliced("mbp-exclusive").named("exclusive.gcode").withBodyLines(12);
        // SYNC, QUERY and OPEN answered, then silence - the file is open and the first block is
        // waiting for an acknowledgement that will not come until answerFreely().
        printer.holdPacketsAfter(3);
        var events = connectAndSettle(id, printer);
        printer.forget();

        writeToCard(id, file, "EXCLUSIVE.GCO", true);

        await("the transfer to stall with the file open on the card",
                () -> printer.parkedReplies() > 0);

        command(id, "/sd/mount").expectStatus().isOk();
        quiet();

        assertFalse(printer.sent("M21"),
                "a command reached the machine in the middle of a binary transfer, where its bytes"
                        + " are read as packet payload: " + printer.commands());

        printer.answerFreely();
        awaitTransfer(events, "DONE");

        var commands = withoutSdStatusPoll(printer);
        assertEquals("M28 B1", commands.getFirst());
        assertTrue(commands.indexOf("M21") < commands.lastIndexOf("M21"),
                "the transfer's own remount and the operator's held M21 should both be there,"
                        + " the operator's last: " + commands);
    }

    // ---------------------------------------------------------- preheating while it transfers (#186)

    /**
     * <strong>The order on the wire is the whole feature.</strong>
     *
     * <p>A transfer takes minutes and so does heating a nozzle, so the point of this option is to
     * overlap them. {@code M28} turns the wire into a file sink until {@code M29} and
     * {@code PrinterReactor.uploadToCard} is {@code addExclusivePublisher}, which takes the
     * connection when it is <em>called</em> rather than when its {@code Mono} is subscribed - so a
     * preheat issued a moment too late does not preheat at all: it is written into the G-code file
     * as two junk lines, acknowledged exactly as if it had run, and nothing anywhere reports it.
     * That failure answers 200, emits every event this test could ask for, and leaves a cold
     * printer. It is the shape of the three features this repository has shipped dead.
     *
     * <p>So both halves are asserted and neither is sufficient: the two commands appear
     * <em>before</em> {@code M28} in what the machine received, and they do <em>not</em> appear in
     * what the card stored. The sibling assertion is
     * {@link #theMachineTakesNothingElseWhileAFileIsGoingOntoTheCard()}, which pins the same
     * inequality the other way round for an {@code M105} that arrives mid-transfer.
     */
    @Test
    void thePreheatReachesTheWireBeforeTheFileSinkOpens() {
        var printer = machine(MockPrinter.marlin());
        var id = register("preheat-order", printer);
        var file = GcodeFixture.prusaSlicerWithConfig("preheat-order").named("pre.gcode");
        var events = connectAndSettle(id, printer);

        writeToCard(id, file, "PRE.GCO", false, false, true);

        awaitTransfer(events, "DONE");
        closed(printer, "PRE.GCO");

        var executed = beforeTheSinkOpened(printer);
        var hotend = commandStarting(executed, "M104");
        var bed = commandStarting(executed, "M140");

        assertNotNull(hotend, "no M104 was executed before the file sink opened. The machine"
                + " received " + withoutSdStatusPoll(printer));
        assertNotNull(bed, "no M140 was executed before the file sink opened. The machine"
                + " received " + withoutSdStatusPoll(printer));
        assertTrue(hotend.contains("S" + file.preheatHotend()),
                "the first-layer hotend target must be the one the file named: " + hotend);
        assertTrue(bed.contains("S" + file.preheatBed()),
                "the first-layer bed target must be the one the file named: " + bed);

        assertEquals(file.blocks(), printer.written("PRE.GCO"),
                "a preheat line was stored in the file instead of being executed, which is the"
                        + " corruption M28's exclusivity exists to prevent");
    }

    /**
     * The same for a binary transfer, where the opening line is {@code M28 B1} and the driver starts
     * waiting for {@code echo:Switching to Binary Protocol} at subscribe. The preheat has to be out
     * before that, for the same reason and with one extra consequence: an ASCII line landing between
     * {@code M28 B1} and the packets is not a junk line in a file, it is a mis-framed packet stream.
     */
    @Test
    void thePreheatGoesOutBeforeABinaryTransferSwitchesProtocol() {
        var printer = machine(MockPrinter.marlin());
        var id = register("preheat-binary", printer);
        var file = GcodeFixture.prusaSlicerWithConfig("preheat-binary").named("preb.gcode");
        var events = connectAndSettle(id, printer);

        writeToCard(id, file, "PREB.GCO", true, false, true);

        awaitTransfer(events, "DONE");

        var executed = beforeTheSinkOpened(printer);

        assertNotNull(commandStarting(executed, "M104"),
                "the preheat was sent into a binary transfer already in progress, or not at all."
                        + " The machine received " + withoutSdStatusPoll(printer));
        assertNotNull(commandStarting(executed, "M140"),
                "the machine received " + withoutSdStatusPoll(printer));
    }

    /**
     * Unticked is the default and must send nothing. A file that names its first-layer temperatures
     * is <em>not</em> permission to heat a machine nobody asked to heat - a 200 that silently warms
     * up a printer in a room is worse than a feature that does not work.
     */
    @Test
    void aTransferThatDidNotAskToPreheatSendsNoTemperature() {
        var printer = machine(MockPrinter.marlin());
        var id = register("preheat-off", printer);
        var file = GcodeFixture.prusaSlicerWithConfig("preheat-off").named("off.gcode");
        var events = connectAndSettle(id, printer);

        writeToCard(id, file, "OFF.GCO", false, false, false);

        awaitTransfer(events, "DONE");
        closed(printer, "OFF.GCO");

        var executed = beforeTheSinkOpened(printer);
        assertNull(commandStarting(executed, "M104"),
                "the file named a first-layer temperature and nobody asked for it: " + executed);
        assertNull(commandStarting(executed, "M140"), executed.toString());
        assertNull(preheatOf(awaitTransfer(events, "DONE")),
                "nothing was preheated, so the event must not claim anything was");
    }

    /**
     * Asking to preheat a file that says nothing is not an error and must not stop the transfer. A
     * Cura file has no settings fence at all, so this is the common case rather than the edge: the
     * file's own start G-code heats the printer when the print begins, which is why skipping is
     * harmless and refusing would not be.
     */
    @Test
    void preheatingAFileThatNamesNoTemperatureStillTransfersIt() {
        var printer = machine(MockPrinter.marlin());
        var id = register("preheat-unknown", printer);
        var file = GcodeFixture.cura("preheat-unknown").named("unknown.gcode");
        var events = connectAndSettle(id, printer);

        writeToCard(id, file, "UNK.GCO", false, false, true);

        var done = awaitTransfer(events, "DONE");
        closed(printer, "UNK.GCO");

        assertEquals(file.blocks(), printer.written("UNK.GCO"),
                "the transfer itself must be untouched by a preheat that had nothing to send");
        var executed = beforeTheSinkOpened(printer);
        assertNull(commandStarting(executed, "M104"),
                "there was no first-layer temperature to send: " + executed);
        assertNull(commandStarting(executed, "M140"), executed.toString());
        assertNull(preheatOf(done),
                "the event must say nothing was preheated rather than reporting a zero");
    }

    /**
     * {@code first_layer_temperature = 215,215}: the whole list is stored (asserted in
     * {@code GcodeFileIntegrationTest}) and <strong>one</strong> command goes out, for tool 0 - v1's
     * decision. Two commands would be the defensible other answer; sending {@code S215,215} as a
     * single value would not be, and is what a reader that forgot the list shape produces.
     */
    @Test
    void aDualExtruderSlicePreheatsToolZeroOnly() {
        var printer = machine(MockPrinter.dualExtruder());
        var id = register("preheat-dual", printer);
        var file = GcodeFixture.prusaSlicerDualExtruder("preheat-dual").named("dual.gcode");
        var events = connectAndSettle(id, printer);

        writeToCard(id, file, "DUAL.GCO", false, false, true);

        awaitTransfer(events, "DONE");
        closed(printer, "DUAL.GCO");

        var executed = beforeTheSinkOpened(printer);
        var hotends = executed.stream().filter(c -> c.startsWith("M104")).toList();
        assertEquals(1, hotends.size(), "tool 0 only in v1: " + executed);
        assertTrue(hotends.getFirst().contains("S215"),
                "the comma list must be read as a list, not sent whole: " + hotends.getFirst());
        assertFalse(hotends.getFirst().contains("215,215"),
                "the per-extruder list reached the wire as one value: " + hotends.getFirst());
        // #236: the preheat is decided by the aggregate now and carried in the transfer's own
        // source, so these exact bytes - the aggregate's M104/M140 format - must be the last two
        // commands the machine executed before its file sink opened.
        assertEquals(List.of("M104 S215.00 T0", "M140 S60.00"),
                executed.subList(executed.size() - 2, executed.size()),
                "the preheat's bytes, immediately ahead of the M28: " + executed);
    }

    /**
     * What actually ran, at the SSE boundary - the same rule {@code binary} and {@code trimmed}
     * follow, and for the same reason: the request says what was asked for and only the event can
     * say what happened. The Storage tab renders it as a badge beside those two.
     */
    @Test
    void theEventSaysWhatWasPreheated() {
        var printer = machine(MockPrinter.marlin());
        var id = register("preheat-event", printer);
        var file = GcodeFixture.prusaSlicerWithConfig("preheat-event").named("ev.gcode");
        var events = connectAndSettle(id, printer);

        writeToCard(id, file, "EV.GCO", false, false, true);

        var done = awaitTransfer(events, "DONE");
        var preheat = preheatOf(done);

        assertNotNull(preheat, "a transfer that preheated must say so: " + done);
        assertEquals(240.0, ((Number) preheat.get("hotend")).doubleValue());
        assertEquals(75.0, ((Number) preheat.get("bed")).doubleValue());
    }

    /**
     * A refused transfer must leave the machine cold, and the file here is one that <em>could</em>
     * have been preheated from - so this fails if the preheat sits anywhere in front of the
     * refusals.
     *
     * <p>The one it is really aimed at is <strong>the web layer</strong>: a preheat implemented in
     * {@code PrinterController} beside the request it arrived on would read the temperatures, send
     * them, and only then discover the request names no file. The refusal chosen is therefore the
     * earliest one there is - a body with no {@code fileId}, refused as a 400 by
     * {@code UploadToCard}'s own constructor (a bad card name was, until #216 removed the field) -
     * because the earliest refusal is the one a misplaced preheat beats. Heating a printer and then answering 400 leaves
     * it hot with nothing coming and no reason for anyone to look.
     */
    @Test
    void aRefusedTransferPreheatsNothing() {
        var printer = machine(MockPrinter.marlin());
        var id = register("preheat-refused", printer);
        var file = GcodeFixture.prusaSlicerWithConfig("preheat-refused").named("ref.gcode");
        connectAndSettle(id, printer);
        idOf(upload(file));

        command(id, "/sd/upload", "{\"binary\":false,\"trim\":false,\"preheat\":true}")
                .expectStatus().isBadRequest();

        quiet();
        var received = withoutSdStatusPoll(printer);
        assertNull(commandStarting(received, "M104"),
                "the transfer was refused and the printer was heated anyway: " + received);
        assertNull(commandStarting(received, "M140"), received.toString());
        assertFalse(printer.sent("M28"), "a refused request must not reach the machine: " + received);
    }

    /**
     * What the machine <strong>executed</strong>, which is everything up to the {@code M28} - and the
     * only honest place to look for a preheat.
     *
     * <p>{@link MockPrinter#commands()} records every line the machine received, and during an ASCII
     * transfer that includes the file's own content: every fixture here ends
     * {@code M104 S0}{@code /}{@code M84}, so "the machine received no {@code M104}" is false of a
     * correct implementation and this cut is what makes the question answerable. Past the
     * {@code M28} a line is not a command at all - it is bytes in a file - which is exactly the
     * confusion the feature can fail into, so the boundary the assertion needs and the boundary the
     * bug lives on are the same one.
     */
    private static List<String> beforeTheSinkOpened(MockPrinter printer) {
        var received = withoutSdStatusPoll(printer);
        for (int i = 0; i < received.size(); i++) {
            if (received.get(i).startsWith("M28")) {
                return received.subList(0, i);
            }
        }
        return fail("the file sink never opened, so there was no transfer: " + received);
    }

    /** The first command with this code, or null - {@code M104} matches {@code M104 T0 S240}. */
    private static String commandStarting(List<String> received, String code) {
        return received.stream()
                .filter(c -> c.equals(code) || c.startsWith(code + " "))
                .findFirst().orElse(null);
    }

    /** What the transfer reported it preheated, or null. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> preheatOf(Map<String, Object> progressed) {
        return (Map<String, Object>) progressed.get("preheat");
    }

    // ---------------------------------------------------------------- driving one transfer

    /** Puts a file in the store and asks the machine to write it to its card, as a browser does. */
    private void writeToCard(UUID id, GcodeFixture file, String cardName) {
        writeToCard(id, file, cardName, false);
    }

    /**
     * The same, naming the protocol. Spelled out at every call site rather than defaulted, because
     * which protocol ran is the one thing these tests are about and a default would hide it.
     */
    private void writeToCard(UUID id, GcodeFixture file, String cardName, boolean binary) {
        writeToCard(id, file, cardName, binary, false);
    }

    /** The same, also naming whether comments were asked to be stripped - issue #146. */
    private void writeToCard(UUID id, GcodeFixture file, String cardName, boolean binary, boolean trim) {
        var stored = idOf(upload(storedAs(file, cardName)));
        uploadStored(id, stored, binary, trim).expectStatus().isOk();
    }

    /** The same, also naming whether to preheat from the file's own first layer - issue #186. */
    private void writeToCard(UUID id, GcodeFixture file, String cardName, boolean binary,
                             boolean trim, boolean preheat) {
        var stored = idOf(upload(storedAs(file, cardName)));
        uploadStored(id, stored, binary, trim, preheat).expectStatus().isOk();
    }

    /**
     * The fixture stored under the name the test wants on the card. Since issue #214 the card name is
     * the stored file's short name, chosen when it lands, so a test that names a card name in 8.3 gets
     * exactly that name by storing the file under it.
     */
    private static GcodeFixture storedAs(GcodeFixture file, String cardName) {
        return file.named(cardName);
    }

    /** The request itself, unasserted - for the tests whose subject is the refusal. */
    private WebTestClient.ResponseSpec uploadStored(UUID id, UUID stored, boolean binary) {
        return uploadStored(id, stored, binary, false);
    }

    /**
     * The same, also naming {@code trim} - and <strong>not</strong> {@code preheat}, which stays
     * omitted from the body here the way an older client would leave it out. Every refusal test and
     * every pre-#186 test goes through this overload, so the server's own default for a missing
     * flag is exercised by all of them rather than asserted once.
     */
    private WebTestClient.ResponseSpec uploadStored(UUID id, UUID stored, boolean binary,
                                                    boolean trim) {
        return command(id, "/sd/upload",
                "{\"fileId\":\"" + stored + "\",\"binary\":" + binary + ",\"trim\":" + trim + "}");
    }

    /** The same, spelling out {@code preheat} - issue #186. */
    private WebTestClient.ResponseSpec uploadStored(UUID id, UUID stored, boolean binary,
                                                    boolean trim, boolean preheat) {
        return command(id, "/sd/upload",
                "{\"fileId\":\"" + stored + "\",\"binary\":" + binary + ",\"trim\":" + trim
                        + ",\"preheat\":" + preheat + "}");
    }

    /**
     * Not the same moment as the {@code SdUploadProgressed} that reports the end: that one fires
     * when the <em>source</em> is exhausted ({@code M29} handed to the queue), and the block still
     * has to be written, read and stored at the far end - waiting on the state alone was a race
     * that would have passed on a developer's machine every time.
     */
    private static void closed(MockPrinter printer, String cardName) {
        await(() -> "the file on the card to be closed. The machine received " + printer.commands()
                        + " and is writing to " + printer.writingTo(),
                () -> printer.sent("M29") && printer.writingTo() == null);
        assertFalse(printer.written(cardName).isEmpty(),
                "a file was closed on the card and it was not " + cardName
                        + ". The machine received " + printer.commands());
    }

    /** Waits for an {@code SdUploadProgressed} in this state, and hands back its payload. */
    private Map<String, Object> awaitTransfer(Events events, String state) {
        await(() -> "an SdUploadProgressed in state " + state
                        + ". The stream carried " + transferStates(events),
                () -> transferIn(events, state) != null);
        return transferIn(events, state);
    }

    /**
     * Not {@code Events.payloadOf}, which answers with the most recent of a type: a transfer emits
     * several {@code SdUploadProgressed} and only the last is terminal, so "did it ever say
     * UPLOADING" and "did it end DONE" are different questions about the same type.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> transferIn(Events events, String state) {
        for (var message : events.all()) {
            if ("SdUploadProgressed".equals(message.get("type"))) {
                var event = (Map<String, Object>) message.get("event");
                if (state.equals(event.get("state"))) {
                    return event;
                }
            }
        }
        return null;
    }

    /** Every state the stream reported, in order - the evidence a failure here needs. */
    @SuppressWarnings("unchecked")
    private static List<String> transferStates(Events events) {
        return events.all().stream()
                .filter(m -> "SdUploadProgressed".equals(m.get("type")))
                .map(m -> (String) ((Map<String, Object>) m.get("event")).get("state"))
                .toList();
    }

    // ---------------------------------------------------------------- reading the listing payload

    @SuppressWarnings("unchecked")
    private static List<Object> files(Map<String, Object> listing) {
        return listing == null ? List.of() : (List<Object>) listing.get("files");
    }

    private static List<String> names(Map<String, Object> listing) {
        return files(listing).stream().map(f -> (String) ((Map<?, ?>) f).get("name")).toList();
    }

}
