package org.qw3rtrun.p3d.core;

import org.qw3rtrun.p3d.api.control.ControlOutcome;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** The aggregate's decision as the request will be answered with it (#226): a kind and a sentence, or accepted. */
final class OutcomeAssertions {

    private OutcomeAssertions() {
    }

    static ControlOutcome.Refused assertRefused(ControlOutcome.Refusal kind, ControlOutcome outcome) {
        var refused = assertInstanceOf(ControlOutcome.Refused.class, outcome,
                "expected a " + kind + " refusal and got " + outcome);
        assertEquals(kind, refused.refusal(), "the wrong kind of refusal: " + refused);
        assertNotNull(refused.reason(), "a refusal with no sentence is one a browser cannot show");
        assertFalse(refused.reason().isBlank(), "a blank reason: " + refused);
        return refused;
    }

    static void assertAccepted(ControlOutcome outcome) {
        assertInstanceOf(ControlOutcome.Accepted.class, outcome, "expected accepted and got " + outcome);
    }
}
