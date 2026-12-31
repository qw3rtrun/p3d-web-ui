package org.qw3rtrun.p3d.api.files;

import java.util.UUID;

/**
 * What a caller gets back from asking the store to forget a file (#240): it is gone, or a stated
 * refusal. The store's twin of {@code JobOutcome} and {@code ControlOutcome}, mapped to a status by
 * {@code Outcomes} in {@code frontend} - an exhaustive switch, so a third variant is a compile error
 * there.
 *
 * <p>An id the farm does not hold is {@link Deleted}, not a refusal: the caller asked for the file to
 * be gone and it is, so the delete stays idempotent like the roster's.
 */
public sealed interface FileOutcome {

    /** The file is not in the store - removed now, or never there. */
    record Deleted(UUID fileId) implements FileOutcome {
    }

    /**
     * The file stays, row and bytes, because something still needs it.
     *
     * @param heldBy what holds it - a job id today
     * @param reason a sentence that can be shown to a user, naming the holder
     */
    record Refused(UUID fileId, UUID heldBy, String reason) implements FileOutcome {
    }

    static FileOutcome deleted(UUID fileId) {
        return new Deleted(fileId);
    }
}
