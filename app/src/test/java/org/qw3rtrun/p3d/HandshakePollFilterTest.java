package org.qw3rtrun.p3d;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link FarmIntegrationTest#withoutPolledSdStatus(List)} against the command logs it has to tell
 * apart - issue #192, the flake that opened it, and the four other positions the same tick can
 * reach.
 *
 * <h2>Why this is a unit test and not an integration test</h2>
 * Everything else in this module asserts at a boundary (§3 of the integration-test spec), and that
 * is right: a feature proved by a mock of its own middle is not proved. But this is not a feature -
 * it is the one helper that decides which lines of a command log a feature's assertion is allowed to
 * see, and the input it has to get right is <strong>a capture that a test cannot reproduce on
 * demand</strong>. The flake needs a three-second scheduled tick to land inside a sub-millisecond
 * handshake; reproducing it would mean either tuning the poll's period for this file (tried twice
 * in this module's history, reverted twice - see {@code application-test.properties} and
 * {@code PrintStatusIntegrationTest}'s class javadoc, because a forked Spring context turns a
 * different handful of unrelated tests red each run) or a production seam that exists for the test's
 * benefit. So the capture is the input, written down verbatim, and this is the test that it is read
 * correctly. {@code HandshakeIntegrationTest} remains the proof that the handshake itself is right.
 *
 * <h2>The capture</h2>
 * {@code HandshakeIntegrationTest.aDroppedLinkSendsNoTeardownOverASocketThatHasGone}, CI, PR #191 -
 * a frontend-only change, so this was a pre-existing backend timing fact rather than that PR's:
 *
 * <pre>
 * expected: &lt;[M110 N0, M115, M155 S1, M114, M27]&gt;
 * but was:  &lt;[M110 N0, M115, M155 S1, M27, M114, M27]&gt;
 * </pre>
 *
 * <p>Why that stray is {@code SdStatusPoll}'s and not a second handshake tail, why it can only
 * happen on a session after the first, and why nothing can land <em>between</em> {@code M114} and
 * the handshake's own {@code M27}, are all in the helper's own javadoc.
 */
class HandshakePollFilterTest {

    /** The handshake {@code MockPrinter.marlin()} causes: {@code Cap:AUTOREPORT_POS:0}, {@code Cap:SDCARD:1}. */
    private static final List<String> HANDSHAKE =
            List.of("M110 N0", "M115", "M155 S1", "M114", "M27");

    /**
     * The failure the issue was opened for, read correctly. The stray sits where a poll tick lands
     * on a redial - after {@code M155 S1}, before the tail the {@code M115} answer had not arrived
     * to cause yet.
     */
    @Test
    void thePollsTickBeforeTheTailIsDroppedAndTheHandshakesOwnIsKept() {
        assertEquals(HANDSHAKE, FarmIntegrationTest.withoutPolledSdStatus(
                        List.of("M110 N0", "M115", "M155 S1", "M27", "M114", "M27")),
                "the M27 before M114 is a poll tick; the one after it is the block"
                        + " Cap:SDCARD:1 caused");
    }

    /** A clean run is left exactly as it arrived - the control, and the common case. */
    @Test
    void anUnpollutedHandshakeIsUnchanged() {
        assertEquals(HANDSHAKE, FarmIntegrationTest.withoutPolledSdStatus(HANDSHAKE),
                "nothing may be dropped from a log the poll never reached");
    }

    /**
     * The position the old {@code ConnectivityIntegrationTest} rule did handle - a tick arriving
     * after the whole handshake, in the moment between the test's await passing and its read.
     */
    @Test
    void aTickAfterTheWholeHandshakeIsDropped() {
        assertEquals(HANDSHAKE, FarmIntegrationTest.withoutPolledSdStatus(
                        List.of("M110 N0", "M115", "M155 S1", "M114", "M27", "M27")),
                "a second M27 behind the handshake's own cannot be a second Cap:SDCARD:1");
    }

    /**
     * And the position neither rule had thought of: {@code connectAndSettle}'s {@code forget()} runs
     * between the handshake and the test's own request, so a tick that lands just after it is the
     * <em>first</em> thing in the cleared log, ahead of the next session's {@code M110 N0}.
     */
    @Test
    void aTickAtTheHeadOfAClearedLogIsDropped() {
        assertEquals(HANDSHAKE, FarmIntegrationTest.withoutPolledSdStatus(
                        List.of("M27", "M110 N0", "M115", "M155 S1", "M114", "M27")),
                "an M27 with nothing in front of it was asked by the poll, not by a capability");
    }

    /**
     * A machine that reports its own position: the tail is {@code M154 S1} then {@code M27}, so the
     * block that marks the handshake's {@code M27} is the other branch of the same {@code if}.
     * Without this the filter would be right about one profile and silently wrong about the other.
     */
    @Test
    void theTailOfAPositionReportingMachineAnchorsItsM27Too() {
        assertEquals(List.of("M110 N0", "M115", "M155 S1", "M154 S1", "M27"),
                FarmIntegrationTest.withoutPolledSdStatus(
                        List.of("M110 N0", "M115", "M155 S1", "M27", "M154 S1", "M27", "M27")),
                "M154 S1 replaces M114 and the M27 behind it is still the handshake's");
    }

    /**
     * {@code M27 S3} and {@code M27 S0} are a subscription and its off-switch, not a read, and the
     * filter must not touch either. {@code withoutSdStatusPoll} beside it drops on equality for the
     * same reason; this is that choice asserted rather than described, because a filter written as
     * {@code startsWith("M27")} would pass every other test in this file.
     */
    @Test
    void theParameterisedFormsAreNotTheOneShotRead() {
        assertEquals(List.of("M110 N0", "M115", "M155 S1", "M114", "M27", "M27 S3"),
                FarmIntegrationTest.withoutPolledSdStatus(
                        List.of("M110 N0", "M115", "M155 S1", "M114", "M27", "M27 S3")),
                "an auto-report subscription is not a poll tick");
        assertEquals(List.of("M155 S0", "M27 S0"), FarmIntegrationTest.withoutPolledSdStatus(
                        List.of("M27", "M155 S0", "M27 S0")),
                "nor is its off-switch, and the bare read in front of them still goes");
    }

    /**
     * What the filter must <em>not</em> buy: a block that is not a bare {@code M27} survives
     * wherever it is, so a stray teardown or a sixth gated block still fails the assertion that
     * reads this. The whole value of filtering precisely rather than by prefix.
     */
    @Test
    void anythingThatIsNotABareReadSurvives() {
        assertEquals(List.of("M110 N0", "M115", "M155 S1", "M114", "M27", "M155 S0"),
                FarmIntegrationTest.withoutPolledSdStatus(
                        List.of("M110 N0", "M115", "M155 S1", "M114", "M27", "M155 S0")),
                "an M155 S0 after a dropped link is the failure #127 was opened for and must not"
                        + " be filterable");
    }
}
