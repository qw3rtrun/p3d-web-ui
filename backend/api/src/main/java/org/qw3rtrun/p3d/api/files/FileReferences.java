package org.qw3rtrun.p3d.api.files;

import java.util.Optional;
import java.util.UUID;

/**
 * Who still needs a stored file - asked by {@link GcodeFileService#delete} before it forgets one
 * (#240). Declared here and implemented by whichever module holds references, so the file store
 * names no such module: today that is {@code jobs}, whose live jobs hold a file id with no foreign
 * key. Blocking, like every other persistence call behind {@code api}.
 *
 * <p>Asked while the store holds the file against {@link GcodeFileService#withFile}, so an
 * implementation must not call back into the store.
 */
@FunctionalInterface
public interface FileReferences {

    /** Nothing holds anything - a store assembled without a module that keeps references. */
    FileReferences NONE = fileId -> Optional.empty();

    /** What holds this file now, or empty when it may be deleted. */
    Optional<Hold> holdOn(UUID fileId);

    /**
     * @param holder what holds it - a job id today
     * @param reason a sentence that can be shown to a user, naming the holder and why
     */
    record Hold(UUID holder, String reason) {
    }
}
