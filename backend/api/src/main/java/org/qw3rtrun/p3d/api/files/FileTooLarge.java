package org.qw3rtrun.p3d.api.files;

/**
 * The store's one refusal: the upload grew past {@code p3d.files.max-bytes} (issue #239).
 *
 * <p><strong>An error signal and not a value, and that is the only exception of its kind on this
 * surface.</strong> Every other refusal here is a sealed value the REST layer maps; this one is
 * decided <em>while the bytes stream</em>, and the only way a {@code Publisher} pipeline can stop
 * reading a body half way through is to fail. So {@link GcodeFileService#store} names it as the
 * one error its {@code Publisher} answers on purpose, and each controller turns it into a 413
 * through {@code Outcomes} at its own edge - one type, caught where it is read, never an
 * exception-to-status table.
 *
 * <p>When it is signalled, nothing of the upload is left: the partial temp file is deleted, no blob
 * is published under any hash, and no row is written. No stack trace - it is an ordinary outcome
 * of a request, not a fault.
 */
public final class FileTooLarge extends RuntimeException {

    private final long limitBytes;

    public FileTooLarge(long limitBytes) {
        super("the file is larger than this farm stores: at most " + limitBytes
                + " bytes (p3d.files.max-bytes)", null, false, false);
        this.limitBytes = limitBytes;
    }

    public long limitBytes() {
        return limitBytes;
    }
}
